package com.physmod.lights.client;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.vertex.PoseStack;
import com.physmod.PhysMod;
import com.physmod.config.PhysModClientConfig;
import com.physmod.config.PhysModServerConfig;
import com.physmod.mixin.lights.LightTextureAccessor;
import com.physmod.postfx.client.ClientPostFxManager;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;
import org.joml.FrustumIntersection;
import org.joml.Matrix3f;
import org.joml.Matrix4d;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL30;
import org.lwjgl.system.MemoryStack;

import java.nio.FloatBuffer;

/**
 * 4-pass deferred screen-space colored lighting renderer for Forge 1.20.1:
 * <ol>
 *   <li>G-Buffer ({@code RGBA32F}): world normal + signed view depth (negative = first-person hand)</li>
 *   <li>Surfaces ({@code RGBA16F}): additive RGB + associative alpha darkening, with an
 *       <b>isolated full-res pass</b> (per CustomLights 1.0.5) for shadowed/animated lights so ordinary
 *       sphere/cone lights stay at half/quarter resolution</li>
 *   <li>Atmosphere ({@code RGBA16F}): volumetric raymarching / analytic sphere scatter + luminosity</li>
 *   <li>Composite: 4×4 depth-aware bilateral upsample + smooth small-light fade-out + view-bobbing
 *       {@code WorldEye}/{@code HandEye} compensation + full GL state restoration</li>
 * </ol>
 * Derived from {@code cotiipriv/customlights} (CC0-1.0) with FrontMine isolated full-res, shader
 * warmup, Embeddium/Oculus compat, and VS2 shipyard-space shadow extensions.
 */
public final class LightRenderer {

    public static final int MAX_LIGHTS = 256;

    /** Minimum screen-space radius (pixels) before a light is culled. */
    private static final float MIN_PIXELS = 1.0f;
    /** Screen-space radius (pixels) where smooth fade-in reaches 100%. */
    private static final float FADE_PIXELS = 3.5f;
    /** Minimum screen-space radius (pixels) before a distant retained beacon/landmark is culled. */
    private static final float MIN_DISTANT_PIXELS = 0.25f;
    /** Screen-space radius (pixels) where a distant retained light reaches 100% fade-in. */
    private static final float FADE_DISTANT_PIXELS = 1.5f;
    /** Minimum screen-space radius for volumetric atmosphere. */
    private static final float MIN_HAZE_PIXELS = 4.0f;
    /** Screen-space radius where atmosphere smooth fade-in reaches 100%. */
    private static final float FADE_HAZE_PIXELS = 8.0f;
    /** Minimum screen-space radius for distant retained light volumetric atmosphere. */
    private static final float MIN_DISTANT_HAZE_PIXELS = 0.25f;
    /** Screen-space radius where distant retained light atmosphere reaches 100%. */
    private static final float FADE_DISTANT_HAZE_PIXELS = 1.5f;
    /** 5-plane frustum mask (L/R/B/T/Near, skipping vanilla Far plane so DH/distant lights beyond 4*RD stay visible). */
    private static final int DISTANT_FRUSTUM_MASK =
            FrustumIntersection.PLANE_MASK_NX
                    | FrustumIntersection.PLANE_MASK_PX
                    | FrustumIntersection.PLANE_MASK_NY
                    | FrustumIntersection.PLANE_MASK_PY
                    | FrustumIntersection.PLANE_MASK_NZ;
    /** Above this many hazy lights, each shares the raymarch sample budget. */
    private static final int HAZE_SHARE = 8;
    /** Maximum eye-adapted surface gain outside True Darkness (prevents harsh torch blowout). */
    private static final float MAX_SURFACE_GAIN = 2.1f;
    /** Maximum surface gain when True Darkness floor recovery already restores full albedo in composite.fsh. */
    private static final float MAX_DARKNESS_SURFACE_GAIN = 1.35f;
    /** Temporary affine lightmap floor (8/255 ≈ 0.031) applied when True Darkness zeros out the lightmap. */
    private static final int DARKNESS_FLOOR_BYTE = 8;
    private static final float DARKNESS_FLOOR_FLOAT = DARKNESS_FLOOR_BYTE / 255.0f;
    /** Threshold below which the darkest lightmap texel (0,0) indicates an active darkness mod (strictly < DARKNESS_FLOOR_BYTE). */
    private static final int DARKNESS_DETECT_MAX_BYTE = 6;

    private static final long STARTED_NANOS = System.nanoTime();
    private static final Direction[] NEIGHBOURS = {
            null, Direction.UP, Direction.DOWN, Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST
    };

    private static final LightFrame FRAME = new LightFrame();
    private static final Matrix4f WORLD_PROJECTION = new Matrix4f();
    private static final Matrix4f VIEW_ROTATION = new Matrix4f();
    private static final Matrix4f VIEW_PROJECTION = new Matrix4f();
    private static final Matrix4f HAND_PROJECTION = new Matrix4f();
    private static final Matrix4f LAST_VIEW_PROJECTION = new Matrix4f();
    private static final Matrix4f INVERSE = new Matrix4f();
    private static final Matrix4f EYE_INVERSE = new Matrix4f();
    private static final Matrix3f VIEW_TO_WORLD = new Matrix3f();
    private static final Matrix4d SCRATCH_SHIP_MAT_D = new Matrix4d();
    private static final Matrix4f SCRATCH_SHIP_MAT_F = new Matrix4f();
    private static final FrustumIntersection FRUSTUM = new FrustumIntersection();
    private static final Vector4f CORNER = new Vector4f();
    private static final Vector4f EYE = new Vector4f();
    private static final int[] SCISSOR = new int[4];
    private static final float[] POINT = new float[3];
    private static final BlockPos.MutableBlockPos SCRATCH_POS = new BlockPos.MutableBlockPos();

    private static final LongOpenHashSet VISIBLE_SECTIONS = new LongOpenHashSet();
    private static final Long2IntOpenHashMap VANILLA_LIGHT = new Long2IntOpenHashMap();
    private static long vanillaLightTime = Long.MIN_VALUE;
    private static float cameraLight = 1.0f;
    private static float eyeAdaptationGain = 1.0f;
    private static long lastAdaptNanos = 0L;

    private static final CopyTarget WORLD_DEPTH = new CopyTarget();
    private static final CopyTarget SCENE_COPY = new CopyTarget();
    private static final FloatTarget GBUFFER = new FloatTarget(GL30.GL_RGBA32F, GL11.GL_NEAREST);
    private static final FloatTarget GBUFFER_FULL = new FloatTarget(GL30.GL_RGBA32F, GL11.GL_NEAREST);
    // Linear filtering lets composite.fsh test 2x2 neighborhood emptiness in a single lookup
    private static final FloatTarget LIGHTING = new FloatTarget(GL30.GL_RGBA16F, GL11.GL_LINEAR);
    private static final FloatTarget LIGHTING_FULL = new FloatTarget(GL30.GL_RGBA16F, GL11.GL_NEAREST);
    private static final FloatTarget HAZE = new FloatTarget(GL30.GL_RGBA16F, GL11.GL_LINEAR);

    @Nullable
    private static LightShader gbufferShader;
    @Nullable
    private static LightShader surfaceShader;
    @Nullable
    private static LightShader atmosphereShader;
    @Nullable
    private static LightShader compositeShader;
    private static int vertexArray;
    private static boolean shaderFailed;
    private static boolean shadersWarmedUp;
    private static boolean reloadRequested;

    @Nullable
    private static Camera camera;
    private static float partialTick;
    private static boolean worldCaptured;
    private static boolean fabulousDepthCaptured;
    private static boolean handDrawn;
    private static boolean hasLastView;
    private static boolean sectionsKnown;
    private static float frameVanillaRd = 128.0f;
    private static float frameEffectiveMaxDist = 512.0f;
    /** Active True Darkness compatibility lift floor (0 when vanilla lightmap is not zeroed). */
    private static float activeDarknessFloor;
    @Nullable
    private static Object sodiumRenderer;

    public static int lastCollected;
    public static int lastDrawn;
    public static int lastFullDrawn;
    public static int lastHazy;

    private LightRenderer() {
    }

    public static boolean isEnabled() {
        return PhysModClientConfig.isLightsEnabled();
    }

    public static LightQuality quality() {
        return LightQuality.fromIndex(PhysModClientConfig.getLightsQualityIndex());
    }

    public static boolean shaderFailed() {
        return shaderFailed;
    }

    /** Active True Darkness compatibility lift floor (0 when vanilla lightmap is not lifted). */
    public static float getActiveDarknessFloor() {
        return activeDarknessFloor;
    }

    /** Seconds since mod startup (monotonic, wrapped every hour for float precision). */
    public static double elapsedSeconds() {
        return ((System.nanoTime() - STARTED_NANOS) / 1.0e9d) % 3600.0d;
    }

    /** Camera-relative world position to clip space of the last frame (for Phase 7.2 gizmos). */
    public static boolean project(final float x, final float y, final float z, final Vector4f out) {
        if (!hasLastView) {
            return false;
        }
        out.set(x, y, z, 1.0f);
        LAST_VIEW_PROJECTION.transform(out);
        return true;
    }

    /** Pre-compiles all 4 GLSL programs on the render thread to eliminate first-light frame stalls. */
    public static void warmupIfNeeded() {
        if (reloadRequested) {
            reloadRequested = false;
            deleteShaders();
            shaderFailed = false;
            shadersWarmedUp = false;
        }
        if (shadersWarmedUp || shaderFailed) {
            return;
        }
        if (Minecraft.getInstance().getMainRenderTarget() == null) {
            return;
        }
        if (ensureShaders()) {
            shadersWarmedUp = true;
            PhysMod.LOGGER.info("FrontMine Lights: GLSL #version 150 shaders warmed up (4 programs ready)");
        }
    }

    /** Schedules shader recompilation on the next client tick (e.g. after F3+T resource reload). */
    public static void requestShaderReload() {
        reloadRequested = true;
    }

    /** Resets per-frame capture state (e.g. on disconnect). */
    public static void resetFrameState() {
        worldCaptured = false;
        fabulousDepthCaptured = false;
        handDrawn = false;
        hasLastView = false;
        camera = null;
        sodiumRenderer = null;
        sectionsKnown = false;
        frameVanillaRd = 128.0f;
        frameEffectiveMaxDist = 512.0f;
        activeDarknessFloor = 0.0f;
        cameraLight = 1.0f;
        eyeAdaptationGain = 1.0f;
        lastAdaptNanos = 0L;
        VISIBLE_SECTIONS.clear();
        VANILLA_LIGHT.clear();
        FRAME.clear();
    }

    /** Frees all OpenGL resources on client shutdown. */
    public static void shutdown() {
        resetFrameState();
        deleteShaders();
        WORLD_DEPTH.free();
        SCENE_COPY.free();
        GBUFFER.free();
        GBUFFER_FULL.free();
        LIGHTING.free();
        LIGHTING_FULL.free();
        HAZE.free();
        OcclusionGrids.shutdown();
        shadersWarmedUp = false;
    }

    private static void deleteShaders() {
        if (gbufferShader != null) {
            gbufferShader.delete();
            gbufferShader = null;
        }
        if (surfaceShader != null) {
            surfaceShader.delete();
            surfaceShader = null;
        }
        if (atmosphereShader != null) {
            atmosphereShader.delete();
            atmosphereShader = null;
        }
        if (compositeShader != null) {
            compositeShader.delete();
            compositeShader = null;
        }
        LightGl.deleteVertexArray(vertexArray);
        vertexArray = 0;
    }

    /**
     * Called from {@code DynamicTextureMixin} (priority 1500: strictly AFTER True Darkness / Hardcore
     * Darkness's default-priority upload hook, and strictly BEFORE GPU upload).
     *
     * <p>When a darkness mod zeros out the vanilla lightmap, world geometry would render as pure
     * {@code (0,0,0)} into {@code SceneColor}, making multiplicative deferred lighting invisible
     * ({@code 0 * light = 0}). Lifting the lightmap by an invertible affine floor
     * {@code F + c * (1 - F)} preserves full block/entity/VS2-ship albedo for our custom lights and
     * flashlights, while {@code composite.fsh} restores 100% pitch-black True Darkness everywhere
     * outside our lights.
     */
    public static void onDynamicTextureUpload(final DynamicTexture texture, final NativeImage pixels) {
        if (pixels.getWidth() != 16 || pixels.getHeight() != 16) {
            return;
        }
        final Minecraft mc = Minecraft.getInstance();
        if (mc.gameRenderer == null) {
            return;
        }
        final LightTexture lt = mc.gameRenderer.lightTexture();
        if (!(lt instanceof LightTextureAccessor acc) || acc.frontmine$getLightTexture() != texture) {
            return;
        }
        final boolean needNvg = ClientPostFxManager.hasActiveNightVision();
        if (!isEnabled() || shaderFailed || LightShaderCompat.isShaderPackInUse()
                || (!ClientLightManager.hasEnabledLightInCurrentDim() && !needNvg)) {
            activeDarknessFloor = 0.0f;
            return;
        }
        final int c00 = pixels.getPixelRGBA(0, 0);
        final int max00 = Math.max(c00 & 0xFF, Math.max((c00 >> 8) & 0xFF, (c00 >> 16) & 0xFF));
        if (max00 > DARKNESS_DETECT_MAX_BYTE) {
            activeDarknessFloor = 0.0f;
            return;
        }
        final int span = 255 - DARKNESS_FLOOR_BYTE;
        for (int s = 0; s < 16; s++) {
            for (int b = 0; b < 16; b++) {
                final int abgr = pixels.getPixelRGBA(b, s);
                final int a = abgr & 0xFF000000;
                final int r = DARKNESS_FLOOR_BYTE + ((abgr & 0xFF) * span + 127) / 255;
                final int g = DARKNESS_FLOOR_BYTE + (((abgr >> 8) & 0xFF) * span + 127) / 255;
                final int bl = DARKNESS_FLOOR_BYTE + (((abgr >> 16) & 0xFF) * span + 127) / 255;
                pixels.setPixelRGBA(b, s, a | (bl << 16) | (g << 8) | r);
            }
        }
        activeDarknessFloor = DARKNESS_FLOOR_FLOAT;
    }

    // ── Frame hooks (GameRendererMixin + AFTER_LEVEL) ──────────────────

    /** Called at {@code GameRenderer.renderLevel} HEAD. */
    public static void beginFrame(final Camera frameCamera, final float partial) {
        if (LightShaderCompat.isRenderingShadowPass()) {
            return;
        }
        camera = frameCamera;
        partialTick = partial;
        worldCaptured = false;
        fabulousDepthCaptured = false;
        handDrawn = false;
    }

    /**
     * Called from {@code RenderLevelStageEvent.Stage.AFTER_WEATHER} ({@code EventPriority.LOWEST})
     * when Fabulous graphics ({@link Minecraft#useShaderTransparency()}) is active.
     *
     * <p>In Fabulous mode, {@code LevelRenderer.transparencyChain.process()} runs right after
     * {@code AFTER_WEATHER} and overwrites {@code mainRenderTarget}'s depth buffer with a uniform
     * {@code 0.6} full-screen quad before {@code GameRendererMixin.frontmine$afterWorld} executes.
     * Blitting main world depth here preserves true terrain, entity, and 3D-prop depth while
     * restoring the exact active {@code WEATHER_TARGET} FBO bindings.</p>
     */
    public static void captureFabulousWorldDepth() {
        if (!Minecraft.useShaderTransparency() || LightShaderCompat.isRenderingShadowPass()) {
            return;
        }
        if (!isEnabled() || shaderFailed || camera == null
                || (!ClientLightManager.hasEnabledLightInCurrentDim()
                        && activeDarknessFloor <= 0.0f
                        && !ClientPostFxManager.hasActiveNightVision())) {
            return;
        }
        final int w = LightGl.mainWidth();
        final int h = LightGl.mainHeight();
        if (w <= 0 || h <= 0) {
            return;
        }
        final int prevDraw = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        final int prevRead = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
        boolean ok = false;
        try {
            LightGl.noScissor();
            WORLD_DEPTH.ensure(w, h);
            WORLD_DEPTH.copyFromMain(GL11.GL_DEPTH_BUFFER_BIT);
            ok = true;
        } finally {
            if (prevDraw == prevRead) {
                LightGl.bindFramebuffer(GL30.GL_FRAMEBUFFER, prevDraw);
            } else {
                LightGl.bindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevRead);
                LightGl.bindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDraw);
            }
        }
        fabulousDepthCaptured = ok;
    }

    /** Called from {@code GameRendererMixin} right after {@code LevelRenderer.renderLevel} (before {@code renderItemInHand}). */
    public static void afterWorld(final PoseStack poseStack, final Matrix4f projection) {
        if (LightShaderCompat.isRenderingShadowPass()) {
            return;
        }
        VIEW_ROTATION.set(poseStack.last().pose());
        WORLD_PROJECTION.set(projection);
        LAST_VIEW_PROJECTION.set(projection).mul(VIEW_ROTATION);
        hasLastView = true;

        if (!isEnabled() || shaderFailed || camera == null
                || (!ClientLightManager.hasEnabledLightInCurrentDim()
                        && activeDarknessFloor <= 0.0f
                        && !ClientPostFxManager.hasActiveNightVision())) {
            fabulousDepthCaptured = false;
            return;
        }
        final int w = LightGl.mainWidth();
        final int h = LightGl.mainHeight();
        if (w <= 0 || h <= 0) {
            fabulousDepthCaptured = false;
            return;
        }
        if (Minecraft.useShaderTransparency() && !LightShaderCompat.isShaderPackInUse()) {
            final boolean captured = fabulousDepthCaptured;
            fabulousDepthCaptured = false;
            if (!captured || WORLD_DEPTH.width != w || WORLD_DEPTH.height != h) {
                // Fabulous transparencyChain already overwrote mainRenderTarget depth with uniform 0.6;
                // skip lighting cleanly this frame instead of rendering a phantom 0.6 plane.
                return;
            }
            captureSections();
            worldCaptured = true;
            return;
        }
        fabulousDepthCaptured = false;
        LightGl.noScissor();
        WORLD_DEPTH.ensure(w, h);
        WORLD_DEPTH.copyFromMain(GL11.GL_DEPTH_BUFFER_BIT);
        captureSections();
        LightGl.bindMainWrite(false);
        worldCaptured = true;
    }

    /** Called at {@code GameRenderer.renderItemInHand} HEAD. */
    public static void beforeHand() {
        if (LightShaderCompat.isRenderingShadowPass()) {
            return;
        }
        // W5: vanilla only renders (and re-projects) the first-person hand in first-person view;
        // in third person no hand depth exists, so HasHand must stay 0.
        // Also skip HandDepth when Point Blank has an active muzzle flash / ADS reticle (whose
        // translucent quads write solid rectangles into HandDepth).
        handDrawn = !LightShaderCompat.isShaderPackInUse()
                && Minecraft.getInstance().options.getCameraType().isFirstPerson()
                && !com.physmod.compat.PointBlankCompat.shouldSkipHandDepth();
    }

    /** Called at {@code GameRenderer.renderLevel} RETURN (after world + hand have been rendered). */
    public static void afterHand(@Nullable final Matrix4f projection) {
        if (LightShaderCompat.isRenderingShadowPass()) {
            return;
        }
        fabulousDepthCaptured = false;
        FRAME.clear();
        lastCollected = 0;
        lastDrawn = 0;
        lastFullDrawn = 0;
        lastHazy = 0;
        if (!worldCaptured) {
            return;
        }
        worldCaptured = false;
        if (!isEnabled() || camera == null) {
            return;
        }

        if (handDrawn && projection != null) {
            HAND_PROJECTION.set(projection);
        } else {
            HAND_PROJECTION.set(WORLD_PROJECTION);
        }

        final double timeSec = elapsedSeconds();
        ClientLightManager.collect(FRAME, camera, partialTick, timeSec);
        lastCollected = FRAME.size();
        final boolean needNvg = ClientPostFxManager.hasActiveNightVision();
        final boolean needDarkRestore = activeDarknessFloor > 0.0f && !needNvg;
        if ((FRAME.size() == 0 && !needDarkRestore) || !ensureShaders()) {
            return;
        }

        final int width = LightGl.mainWidth();
        final int height = LightGl.mainHeight();
        if (width <= 0 || height <= 0) {
            return;
        }

        final LightQuality q = quality();
        VIEW_PROJECTION.set(WORLD_PROJECTION).mul(VIEW_ROTATION);
        FRUSTUM.set(VIEW_PROJECTION);

        final int hazy = FRAME.size() > 0 ? prepareLights(width, height, q) : 0;
        if (FRAME.size() == 0 && !needDarkRestore) {
            return;
        }

        OcclusionGrids.beginFrame();
        SCENE_COPY.ensure(width, height);
        SCENE_COPY.copyFromMain(GL11.GL_COLOR_BUFFER_BIT | GL11.GL_DEPTH_BUFFER_BIT);

        LightGl.depthTest(false);
        LightGl.depthMask(false);
        LightGl.cull(false);
        LightGl.bindVertexArray(vertexArray);
        try {

        final int mainDivisor = q.lightDivisor;
        final int lowW = divide(width, mainDivisor);
        final int lowH = divide(height, mainDivisor);
        final int hazeW = divide(width, q.hazeDivisor);
        final int hazeH = divide(height, q.hazeDivisor);
        final float timeFloat = (float) timeSec;
        boolean useIsolatedFull = false;

        if (FRAME.size() > 0) {
        // Partition lights for isolated full-res pass (ONLY small shadowed lights on HIGH):
        // Large lights (>30% screen) and non-shadowed/animated lights stay on half/quarter-res
        // LIGHTING and rely on composite.fsh's 4x4 depth-aware bilateral upsample — keeping FPS
        // smooth even when flying directly inside a huge shadowed light.
        int detailedCount = 0;
        for (int i = 0; i < FRAME.size(); i++) {
            final RenderLight light = FRAME.get(i);
            if (isDetailed(light, q)) {
                detailedCount++;
            }
        }

        useIsolatedFull = q.lightDivisor > 1 && detailedCount > 0;

        // ── Pass 1: Main G-Buffer (half/quarter-res, or full-res on ULTRA) ──
        renderGBuffer(GBUFFER, width, height, lowW, lowH, mainDivisor, timeFloat);
        LightGl.bindTexture(4, GBUFFER.texture);

        // ── Pass 2a: Main Surface pass (normal/large lights if isolated, else all lights) ──
        LightGl.blend(true);
        LIGHTING.ensure(lowW, lowH);
        LIGHTING.bindAndClear(lowW, lowH);
        LightGl.blendAddDarken();
        LightGl.useProgram(surfaceShader.program);
        sceneUniforms(surfaceShader, width, height, timeFloat);
        surfaceShader.set2f("TargetSize", lowW, lowH);
        for (int i = 0; i < FRAME.size(); i++) {
            final RenderLight light = FRAME.get(i);
            if (useIsolatedFull && isDetailed(light, q)) {
                continue;
            }
            if (!scissor(light, lowW, lowH, 1)) {
                continue;
            }
            LightGl.scissor(SCISSOR[0], SCISSOR[1], SCISSOR[2], SCISSOR[3]);
            lightUniforms(surfaceShader, light);
            occlusionUniforms(surfaceShader, light);
            surfaceShader.set4f("LightColor",
                    light.red * light.surfaceGain,
                    light.green * light.surfaceGain,
                    light.blue * light.surfaceGain,
                    light.intensity);
            GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
            lastDrawn++;
        }
        LightGl.noScissor();

        // ── Pass 2b: Isolated Full-Res Surface pass (ONLY compact shadowed lights on HIGH) ──
        if (useIsolatedFull) {
            renderGBuffer(GBUFFER_FULL, width, height, width, height, 1, timeFloat);
            LightGl.bindTexture(4, GBUFFER_FULL.texture);

            LightGl.blend(true);
            LIGHTING_FULL.ensure(width, height);
            LIGHTING_FULL.bindAndClear(width, height);
            LightGl.blendAddDarken();
            LightGl.useProgram(surfaceShader.program);
            sceneUniforms(surfaceShader, width, height, timeFloat);
            surfaceShader.set2f("TargetSize", width, height);
            for (int i = 0; i < FRAME.size(); i++) {
                final RenderLight light = FRAME.get(i);
                if (!isDetailed(light, q)) {
                    continue;
                }
                if (!scissor(light, width, height, 1)) {
                    continue;
                }
                LightGl.scissor(SCISSOR[0], SCISSOR[1], SCISSOR[2], SCISSOR[3]);
                lightUniforms(surfaceShader, light);
                occlusionUniforms(surfaceShader, light);
                surfaceShader.set4f("LightColor",
                        light.red * light.surfaceGain,
                        light.green * light.surfaceGain,
                        light.blue * light.surfaceGain,
                        light.intensity);
                GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
                lastFullDrawn++;
                lastDrawn++;
            }
            LightGl.noScissor();
            // Restore main G-Buffer on unit 4 for atmosphere & bilateral upsampling in composite
            LightGl.bindTexture(4, GBUFFER.texture);
        }

        // ── Pass 3: Volumetric Atmosphere (always at q.hazeDivisor: 1/8 LOW, 1/4 MED/HIGH, 1/2 ULTRA) ──
        final boolean hasHaze = hazy > 0;
        if (hasHaze) {
            LightGl.blend(true);
            HAZE.ensure(hazeW, hazeH);
            HAZE.bindAndClear(hazeW, hazeH);
            LightGl.blendAddDarken();
            LightGl.useProgram(atmosphereShader.program);
            sceneUniforms(atmosphereShader, width, height, timeFloat);
            atmosphereShader.set2f("TargetSize", hazeW, hazeH);
            float lastFarDist = -1.0f;
            for (int i = 0; i < FRAME.size(); i++) {
                final RenderLight light = FRAME.get(i);
                if (light.hazeSteps <= 0 || !scissor(light, hazeW, hazeH, 2)) {
                    continue;
                }
                final float farDist = light.retainDistant
                        ? Math.max(frameVanillaRd, (float) Math.min(
                                frameEffectiveMaxDist + light.boundRadius * 2.0d + 64.0d,
                                light.sortDistance + light.boundRadius * 2.0d + 64.0d))
                        : frameVanillaRd;
                if (farDist != lastFarDist) {
                    atmosphereShader.set1f("FarDistance", farDist);
                    lastFarDist = farDist;
                }
                LightGl.scissor(SCISSOR[0], SCISSOR[1], SCISSOR[2], SCISSOR[3]);
                lightUniforms(atmosphereShader, light);
                occlusionUniforms(atmosphereShader, light);
                atmosphereShader.set1i("AtmosphereSteps", light.hazeSteps);
                GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
                lastHazy++;
            }
            LightGl.noScissor();
        }
        } // end if (FRAME.size() > 0)

        // ── Pass 4: Final Composite (4x4 bilateral upsample + isolated full-res merge + True Darkness restore) ──
        if (lastDrawn > 0 || lastHazy > 0 || needDarkRestore) {
            LightGl.bindMainWrite(true);
            LightGl.colorMask(true, true, true, false);
            LightGl.blendOver();
            LightGl.blend(false);
            LightGl.useProgram(compositeShader.program);
            sceneUniforms(compositeShader, width, height, timeFloat);
            LightGl.bindTexture(0, SCENE_COPY.color);
            LightGl.bindTexture(1, WORLD_DEPTH.depth);
            LightGl.bindTexture(2, SCENE_COPY.depth);
            LightGl.bindTexture(3, lastDrawn > 0 ? LIGHTING.texture : 0);
            LightGl.bindTexture(4, (lastDrawn > 0 || lastHazy > 0) ? GBUFFER.texture : 0);
            LightGl.bindTexture(5, lastHazy > 0 ? HAZE.texture : 0);
            LightGl.bindTexture(6, (useIsolatedFull && lastFullDrawn > 0) ? LIGHTING_FULL.texture : 0);
            compositeShader.set1f("AreaLight", cameraLight);
            compositeShader.set1f("DarknessFloor", activeDarknessFloor);
            compositeShader.set1i("SkipDarkRestore", needNvg ? 1 : 0);
            compositeShader.set1i("SceneColor", 0);
            compositeShader.set1i("WorldDepth", 1);
            compositeShader.set1i("HandDepth", 2);
            compositeShader.set1i("Lighting", 3);
            compositeShader.set1i("Atmosphere", 5);
            compositeShader.set1i("LightingFull", 6);
            compositeShader.set1i("HasHand", handDrawn ? 1 : 0);
            compositeShader.set1i("HasLights", lastDrawn > 0 ? 1 : 0);
            compositeShader.set1i("HasAtmosphere", lastHazy > 0 ? 1 : 0);
            compositeShader.set1i("HasFullLighting", (useIsolatedFull && lastFullDrawn > 0) ? 1 : 0);
            compositeShader.set2f("TargetSize", lowW, lowH);
            compositeShader.set2f("HazeSize", hazeW, hazeH);
            GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
        }

        } finally {
        // ── Full GL State Restoration (S15: always runs, even if a pass throws) ──
        LightGl.unbindVertexArray();
        LightGl.activeTexture(8);
        GL11.glBindTexture(GL12.GL_TEXTURE_3D, 0);
        LightGl.activeTexture(7);
        GL11.glBindTexture(GL12.GL_TEXTURE_3D, 0);
        for (int unit = 6; unit >= 0; unit--) {
            LightGl.bindTexture(unit, 0);
        }
        LightGl.useProgram(0);
        LightShaderCompat.forgetBoundShader();
        LightGl.bindMainWrite(true);

        LightGl.noScissor();
        LightGl.colorMask(true, true, true, true);
        LightGl.defaultBlend();
        LightGl.blend(false);
        LightGl.cull(true);
        LightGl.depthMask(true);
        LightGl.depthTest(true);
        }
    }

    private static void renderGBuffer(
            final FloatTarget target,
            final int screenW, final int screenH,
            final int targetW, final int targetH,
            final int divisor,
            final float timeFloat
    ) {
        LightGl.blend(false);
        LightGl.colorMask(true, true, true, true);
        target.ensure(targetW, targetH);
        target.bindAndClear(targetW, targetH);
        LightGl.bindTexture(4, 0);
        LightGl.useProgram(gbufferShader.program);
        LightGl.bindTexture(1, WORLD_DEPTH.depth);
        LightGl.bindTexture(2, SCENE_COPY.depth);
        sceneUniforms(gbufferShader, screenW, screenH, timeFloat);
        gbufferShader.set2f("TargetSize", targetW, targetH);
        gbufferShader.set1i("Divisor", divisor);
        gbufferShader.set1i("WorldDepth", 1);
        gbufferShader.set1i("HandDepth", 2);
        gbufferShader.set1i("HasHand", handDrawn ? 1 : 0);
        GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
    }

    private static boolean ensureShaders() {
        if (shaderFailed) {
            return false;
        }
        if (surfaceShader == null) {
            gbufferShader = LightShader.create("gbuffer.fsh");
            surfaceShader = LightShader.create("surface.fsh");
            atmosphereShader = LightShader.create("atmosphere.fsh");
            compositeShader = LightShader.create("composite.fsh");
            if (gbufferShader == null || surfaceShader == null || atmosphereShader == null || compositeShader == null) {
                deleteShaders();
                shaderFailed = true;
                return false;
            }
            vertexArray = LightGl.genVertexArray();
        }
        return true;
    }

    private static void sceneUniforms(final LightShader shader, final int width, final int height, final float timeFloat) {
        shader.set1i("GBuffer", 4);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            final FloatBuffer mat4 = stack.mallocFloat(16);
            WORLD_PROJECTION.get(mat4);
            shader.setMatrix("WorldProjection", mat4, true);
            WORLD_PROJECTION.invert(INVERSE).get(mat4);
            shader.setMatrix("InvWorldProjection", mat4, true);
            HAND_PROJECTION.invert(INVERSE).get(mat4);
            shader.setMatrix("InvHandProjection", mat4, true);
            extractEye(WORLD_PROJECTION, EYE);
            shader.set3f("WorldEye", EYE.x, EYE.y, EYE.z);
            extractEye(HAND_PROJECTION, EYE);
            shader.set3f("HandEye", EYE.x, EYE.y, EYE.z);

            final FloatBuffer mat3 = stack.mallocFloat(9);
            VIEW_ROTATION.get3x3(VIEW_TO_WORLD).transpose();
            VIEW_TO_WORLD.get(mat3);
            shader.setMatrix("ViewToWorld", mat3, false);
        }
        shader.set2f("ScreenSize", width, height);
        shader.set1f("Time", timeFloat);
        shader.set1i("Occupancy", 7);
        shader.set1i("OccupancyFine", 8);
        if (camera != null) {
            final Vec3 cp = camera.getPosition();
            shader.set3f("CameraFrac",
                    (float) (cp.x - Math.floor(cp.x)),
                    (float) (cp.y - Math.floor(cp.y)),
                    (float) (cp.z - Math.floor(cp.z)));
        } else {
            shader.set3f("CameraFrac", 0.0f, 0.0f, 0.0f);
        }
    }

    private static boolean castsShadows(final RenderLight light) {
        return !light.seeThrough && !light.hasExtent();
    }

    private static boolean isDetailed(final RenderLight light, final LightQuality q) {
        // Only promote compact shadowed lights to full-res on HIGH; large lights (>30% screen),
        // cameras flying inside a light, half-res opted-in lights (chemlights), and distant
        // unloaded beacons stay on half-res + 4x4 bilateral upsample.
        if (light.preferHalfRes || (light.retainDistant && light.sortDistance > frameVanillaRd)) {
            return false;
        }
        return q == LightQuality.HIGH && castsShadows(light) && light.screenCoverage < 0.30f;
    }

    private static void occlusionUniforms(final LightShader shader, final RenderLight light) {
        OcclusionGrids.Grid grid = null;
        final Vec3 camPos = camera.getPosition();
        final boolean shipMode = light.isShipAnchored && castsShadows(light);
        final boolean isFlashlight = light.shaderId == LightShapeGeometry.FLASHLIGHT;
        final boolean isHeroDirectional = (light.shaderId == LightShapeGeometry.SPOTLIGHT
                || light.shaderId == LightShapeGeometry.CONE
                || light.shaderId == LightShapeGeometry.BEAM
                || light.shaderId == LightShapeGeometry.SIREN)
                && light.boundRadius > 24.0f
                && light.sortDistance <= 32.0f;
        if (shipMode) {
            final float occReach;
            if (isFlashlight) {
                occReach = Math.min(24.0f, Math.max(12.0f, light.radius * 8.0f));
            } else if (isHeroDirectional) {
                occReach = 24.0f;
            } else {
                final float cdx = light.boundCenterX - light.x;
                final float cdy = light.boundCenterY - light.y;
                final float cdz = light.boundCenterZ - light.z;
                occReach = light.boundRadius
                        + (float) Math.sqrt((double) cdx * cdx + (double) cdy * cdy + (double) cdz * cdz);
            }
            final double invScale = Math.hypot(light.worldToShip.m00(),
                    Math.hypot(light.worldToShip.m01(), light.worldToShip.m02()));
            final float localReach = (invScale > 1.0e-4d && Double.isFinite(invScale))
                    ? (float) (occReach * invScale) : occReach;
            grid = OcclusionGrids.gridForShip(light.shipId, light.shipLocalX, light.shipLocalY, light.shipLocalZ, localReach);
        } else if (castsShadows(light) && (!light.retainDistant || light.sortDistance <= frameVanillaRd)) {
            if (isFlashlight) {
                // Center the blockStep=1 (1/16-block Dual-AABB) grid downrange along the beam so
                // flashlights NEVER degrade to blockStep=2/4 due to their wide spill boundRadius.
                final float signY = light.stretchY < 0.0f ? -1.0f : 1.0f;
                final float forwardOffset = Math.min(7.5f, light.radius * 3.5f) * signY;
                final double occX = camPos.x + light.x + light.basis[3] * forwardOffset;
                final double occY = camPos.y + light.y + light.basis[4] * forwardOffset;
                final double occZ = camPos.z + light.z + light.basis[5] * forwardOffset;
                final float occReach = Math.min(24.0f, Math.max(12.0f, light.radius * 8.0f));
                grid = OcclusionGrids.gridForWorld(occX, occY, occZ, occReach);
            } else if (isHeroDirectional) {
                if (light.shaderId == LightShapeGeometry.SIREN) {
                    grid = OcclusionGrids.gridForWorld(
                            camPos.x + light.x,
                            camPos.y + light.y,
                            camPos.z + light.z,
                            24.0f);
                } else {
                    final float coneLen = light.radius * LightShapeGeometry.lengthFactor(light.shaderId)
                            * Math.abs(light.stretchY);
                    final float signY = light.stretchY < 0.0f ? -1.0f : 1.0f;
                    final float forwardOffset = Math.min(14.0f, coneLen * 0.45f) * signY;
                    final double occX = camPos.x + light.x + light.basis[3] * forwardOffset;
                    final double occY = camPos.y + light.y + light.basis[4] * forwardOffset;
                    final double occZ = camPos.z + light.z + light.basis[5] * forwardOffset;
                    final float occReach = Math.min(24.0f, Math.max(12.0f, coneLen * 0.55f));
                    grid = OcclusionGrids.gridForWorld(occX, occY, occZ, occReach);
                }
            } else {
                // For spherical lights (chemlights, point lights), true occlusion reach is (distance+radius)*maxStretch,
                // NOT the cube-corner diagonal sqrt(3)*(distance+radius) which prematurely pushed 10+ block
                // spheres from crisp 1/16-block Dual-AABB (blockStep=1) into coarse 1-block cells (blockStep=2)!
                final float maxStretch = Math.max(Math.abs(light.stretchX),
                        Math.max(Math.abs(light.stretchY), Math.abs(light.stretchZ)));
                final float occReach = light.shaderId == LightShapeGeometry.SPHERE
                        ? Math.min(light.boundRadius + 2.0f, (light.distance + light.radius) * Math.max(1.0f, maxStretch) + 1.5f)
                        : (light.boundRadius + 2.0f);
                grid = OcclusionGrids.gridForWorld(
                        camPos.x + light.boundCenterX,
                        camPos.y + light.boundCenterY,
                        camPos.z + light.boundCenterZ,
                        occReach);
            }
        }

        // Compat programs have no fine-occupancy path: force the coarse normal bias even if a
        // blockStep==1 fine grid exists, else the tight bias leaks light near partial blocks.
        final boolean hasFine = grid != null && grid.blockStep == 1 && grid.fineTexture != 0 && !shader.isCompat();
        LightGl.activeTexture(7);
        GL11.glBindTexture(GL12.GL_TEXTURE_3D, grid == null ? OcclusionGrids.emptyTexture() : grid.texture);
        LightGl.activeTexture(8);
        GL11.glBindTexture(GL12.GL_TEXTURE_3D, hasFine ? grid.fineTexture : OcclusionGrids.emptyFineTexture());
        LightGl.activeTexture(0);

        shader.set1i("Occluded", grid == null ? 0 : 1);
        shader.set1i("HasFineOccupancy", hasFine ? 1 : 0);
        shader.set1i("uSkipContactShadow", light.skipContactShadow ? 1 : 0);
        shader.set1i("uOccStepBudget", grid == null ? 64 : Math.min(192, Math.max(48, grid.size * 3)));
        if (grid == null) {
            shader.set1i("uOccIsShip", 0);
            shader.set1f("uOccVoxelScale", 1.0f);
            return;
        }
        shader.set1f("uOccVoxelScale", (float) grid.blockStep);
        if (shipMode) {
            // Double-precision composition: T(-gridMin) * worldToShip * T(cameraPos)
            // Cancels huge shipyard/world offsets in 64-bit before casting to float32 for GPU DDA.
            SCRATCH_SHIP_MAT_D.translation(-grid.minX, -grid.minY, -grid.minZ)
                    .mul(light.worldToShip)
                    .translate(camPos.x, camPos.y, camPos.z);
            SCRATCH_SHIP_MAT_F.set(SCRATCH_SHIP_MAT_D);
            try (MemoryStack stack = MemoryStack.stackPush()) {
                final FloatBuffer mat4 = stack.mallocFloat(16);
                SCRATCH_SHIP_MAT_F.get(mat4);
                shader.setMatrix("uOccWorldToShip", mat4, true);
            }
            shader.set1i("uOccIsShip", 1);
            shader.set3f("OccupancyOrigin", 0.0f, 0.0f, 0.0f);
            shader.set3f("OccupancySize", grid.size, grid.size, grid.size);
        } else {
            shader.set1i("uOccIsShip", 0);
            shader.set3f("OccupancyOrigin",
                    (float) (grid.minX - camPos.x),
                    (float) (grid.minY - camPos.y),
                    (float) (grid.minZ - camPos.z));
            shader.set3f("OccupancySize", grid.size, grid.size, grid.size);
        }
    }

    private static void lightUniforms(final LightShader shader, final RenderLight light) {
        shader.set4f("LightPos", light.x, light.y, light.z, Math.max(0.0f, light.radius));
        shader.set4f("LightColor", light.red, light.green, light.blue, light.intensity);
        shader.set4f("LightParams",
                Math.max(0.0f, light.distance),
                Math.max(0.0f, Math.min(1.0f, light.atmosphere / 10.0f)),
                light.shaderId,
                LightShapeGeometry.spread(light.shaderId, light.angle));
        shader.setMatrix3("LightBasis", light.basis);
        shader.set3f("LightStretch", light.stretchX, light.stretchY, light.stretchZ);
        shader.set3f("LightPivot", light.pivotX, light.pivotY, light.pivotZ);
        shader.set1f("LightPhase", light.phase);
        shader.set3f("LightExtent", light.extentX, light.extentY, light.extentZ);
        shader.set4f("LightBound", light.boundCenterX, light.boundCenterY, light.boundCenterZ, light.boundRadius);
        shader.set1f("Luminosity", Math.max(0.0f, light.luminosity));
        shader.set1i("VanillaGrid", light.vanillaGrid ? 1 : 0);
    }

    private static int prepareLights(final int width, final int height, final LightQuality q) {
        final float pixelScale = WORLD_PROJECTION.m11() * height * 0.5f / q.lightDivisor;
        final boolean globalRetain = PhysModServerConfig.isLightsRetainDistantLights()
                && PhysModClientConfig.isLightsRetainDistant();
        final float vanillaRd = Math.max(32.0f, Minecraft.getInstance().gameRenderer.getRenderDistance());
        final float serverMaxDist = PhysModServerConfig.getLightsMaxDistantLightDistance();
        final boolean extendFog = PhysModServerConfig.isLightsExtendFogForDistantLights();
        boolean dhProbed = false;
        DhFogBridge.FogWindow dhWindow = null;
        float effectiveMaxDist = serverMaxDist;
        frameVanillaRd = vanillaRd;
        frameEffectiveMaxDist = effectiveMaxDist;

        for (int i = FRAME.size() - 1; i >= 0; i--) {
            final RenderLight light = FRAME.get(i);
            if (!light.isVisible()) {
                FRAME.removeAt(i);
                continue;
            }
            light.computeBounds();
            light.retainDistant = globalRetain && !light.unloadWithChunk && !light.isShipAnchored;
            light.distantFogFactor = 1.0f;
            if (light.retainDistant && !dhProbed) {
                dhProbed = true;
                dhWindow = DhFogBridge.fogWindow();
                if (dhWindow != null) {
                    effectiveMaxDist = Math.min(4096.0f, Math.max(serverMaxDist, dhWindow.lodRadiusBlocks()));
                    frameEffectiveMaxDist = effectiveMaxDist;
                }
            }

            if (light.retainDistant) {
                final float r = light.boundRadius;
                final int frustumRes = FRUSTUM.intersectAab(
                        light.boundCenterX - r, light.boundCenterY - r, light.boundCenterZ - r,
                        light.boundCenterX + r, light.boundCenterY + r, light.boundCenterZ + r,
                        DISTANT_FRUSTUM_MASK);
                if (frustumRes != FrustumIntersection.INSIDE && frustumRes != FrustumIntersection.INTERSECT) {
                    FRAME.removeAt(i);
                    continue;
                }
            } else if (!FRUSTUM.testSphere(light.boundCenterX, light.boundCenterY, light.boundCenterZ, light.boundRadius)) {
                FRAME.removeAt(i);
                continue;
            }

            final double centerDist = Math.sqrt(
                    (double) light.boundCenterX * light.boundCenterX
                            + (double) light.boundCenterY * light.boundCenterY
                            + (double) light.boundCenterZ * light.boundCenterZ);
            light.sortDistance = Math.max(0.0d, centerDist - light.boundRadius);
            light.importance = centerDist <= light.boundRadius
                    ? Float.MAX_VALUE
                    : (float) (light.boundRadius * pixelScale / centerDist);

            if (light.retainDistant) {
                light.distantFogFactor = DhFogBridge.distantVisibilityFactor(
                        (float) light.sortDistance, effectiveMaxDist, light.ignoreFog, extendFog, dhWindow, vanillaRd);
                if (light.distantFogFactor <= 0.002f) {
                    FRAME.removeAt(i);
                    continue;
                }
            }

            final float minPx = light.retainDistant ? MIN_DISTANT_PIXELS : MIN_PIXELS;
            final float fadePx = light.retainDistant ? FADE_DISTANT_PIXELS : FADE_PIXELS;
            if (light.importance < minPx || !inVisibleSections(light)) {
                FRAME.removeAt(i);
                continue;
            }
            // Smooth fade-out for tiny distant lights so they never pop out abruptly
            if (light.importance < fadePx) {
                final float t = (light.importance - minPx) / (fadePx - minPx);
                final float fade = t * t * (3.0f - 2.0f * t);
                light.intensity *= fade;
                light.atmosphere *= fade;
                light.luminosity *= fade;
            }
            if (light.retainDistant && light.distantFogFactor < 0.9999f) {
                light.intensity *= light.distantFogFactor;
                light.luminosity *= light.distantFogFactor;
                if (Math.abs(light.intensity) <= 0.001f) {
                    FRAME.removeAt(i);
                    continue;
                }
            }
        }

        FRAME.sortByDistance();
        final int limit = Math.min(MAX_LIGHTS, q.maxLights);
        if (FRAME.size() > limit) {
            // Preserve up to min(24, limit/4) retained distant lights so nearby indoor bulbs cannot
            // blindly evict distant landmarks/beacons (in-place, zero allocation).
            final int reservedDistant = Math.min(24, limit / 4);
            int distantInKeep = 0;
            for (int i = 0; i < limit; i++) {
                if (FRAME.get(i).retainDistant) {
                    distantInKeep++;
                }
            }
            boolean swapped = false;
            if (distantInKeep < reservedDistant) {
                int replaceIdx = limit - 1;
                for (int i = limit; i < FRAME.size() && distantInKeep < reservedDistant; i++) {
                    if (!FRAME.get(i).retainDistant) {
                        continue;
                    }
                    while (replaceIdx >= 0 && FRAME.get(replaceIdx).retainDistant) {
                        replaceIdx--;
                    }
                    if (replaceIdx < 0) {
                        break;
                    }
                    FRAME.swap(replaceIdx, i);
                    replaceIdx--;
                    distantInKeep++;
                    swapped = true;
                }
            }
            FRAME.truncate(limit);
            if (swapped) {
                FRAME.sortByDistance();
            }
        }

        vanillaLights();

        final double screenArea = (double) divide(width, q.lightDivisor) * divide(height, q.lightDivisor);
        double covered = 0.0d;
        for (int i = 0; i < FRAME.size(); i++) {
            final RenderLight light = FRAME.get(i);
            final double cov = light.importance == Float.MAX_VALUE
                    ? 1.0d
                    : Math.min(1.0d, Math.PI * light.importance * light.importance / Math.max(1.0d, screenArea));
            light.screenCoverage = (float) cov;
            covered += cov;
        }

        int distantHazyAvailable = 0;
        for (int i = 0; i < FRAME.size(); i++) {
            final RenderLight light = FRAME.get(i);
            if (light.retainDistant && light.atmosphere > 0.0f && light.importance >= MIN_DISTANT_HAZE_PIXELS) {
                distantHazyAvailable++;
            }
        }
        final int distantHazyReserve = Math.min(distantHazyAvailable, Math.min(8, q.maxHazyLights / 3));
        final int nonDistantHazyCap = Math.max(0, q.maxHazyLights - distantHazyReserve);
        int nonDistantHazy = 0;
        int hazy = 0;
        for (int i = 0; i < FRAME.size(); i++) {
            final RenderLight light = FRAME.get(i);
            light.hazeSteps = 0;
            final boolean glows = light.atmosphere > 0.0f;
            final float minHazePx = light.retainDistant ? MIN_DISTANT_HAZE_PIXELS : MIN_HAZE_PIXELS;
            final float fadeHazePx = light.retainDistant ? FADE_DISTANT_HAZE_PIXELS : FADE_HAZE_PIXELS;
            if (glows && light.importance >= minHazePx && hazy < q.maxHazyLights) {
                if (!light.retainDistant && nonDistantHazy >= nonDistantHazyCap) {
                    continue;
                }
                if (light.importance < fadeHazePx) {
                    final float t = (light.importance - minHazePx) / (fadeHazePx - minHazePx);
                    light.atmosphere *= t * t * (3.0f - 2.0f * t);
                }
                if (!light.retainDistant) {
                    nonDistantHazy++;
                }
                hazy++;
                light.hazeSteps = -1;
            }
        }
        if (hazy == 0) {
            return 0;
        }

        float share = hazy > HAZE_SHARE ? (float) Math.sqrt(HAZE_SHARE / (double) hazy) : 1.0f;
        if (covered > q.screenCoverageBudget) {
            share *= (float) Math.sqrt(q.screenCoverageBudget / covered);
        }
        for (int i = 0; i < FRAME.size(); i++) {
            final RenderLight light = FRAME.get(i);
            if (light.hazeSteps == 0) {
                continue;
            }
            final float sizeFactor = Math.min(1.0f, 0.35f + light.importance / 100.0f);
            // Large screen-filling lights (or flying inside a light) dynamically lower raymarch step
            // count so fill-rate cost remains bounded while interleaved dithering + bilateral blur keeps it smooth.
            final float coverageThrottle = light.screenCoverage > 0.35f
                    ? (float) Math.sqrt(0.35f / Math.min(1.0f, light.screenCoverage))
                    : 1.0f;
            final float animMul = light.animated ? 1.2f : 1.0f;
            int steps = Math.max(6, Math.round(q.steps * sizeFactor * share * coverageThrottle * animMul));
            if (castsShadows(light)) {
                steps = Math.min(steps, q == LightQuality.ULTRA ? 14 : 10);
            } else {
                steps = Math.min(steps, 32);
            }
            light.hazeSteps = steps;
        }
        return hazy;
    }

    private static void captureSections() {
        VISIBLE_SECTIONS.clear();
        if (LightShaderCompat.hasSodiumRenderer()) {
            sodiumRenderer = LightShaderCompat.captureSodiumRenderer();
            sectionsKnown = sodiumRenderer != null;
            return;
        }
        sodiumRenderer = null;
        sectionsKnown = LightShaderCompat.fillVanillaVisibleSections(VISIBLE_SECTIONS);
    }

    private static boolean inVisibleSections(final RenderLight light) {
        // VS2 ship lights reside on ships whose blocks live in the shipyard, and distant retained lights
        // (unloadWithChunk=false) deliberately persist beyond unloaded chunks: skip world section culling.
        if (light.isShipAnchored || light.retainDistant || !sectionsKnown || camera == null || light.importance == Float.MAX_VALUE || light.boundRadius > 40.0f) {
            return true;
        }
        final Vec3 eye = camera.getPosition();
        final double x = eye.x + light.boundCenterX;
        final double y = eye.y + light.boundCenterY;
        final double z = eye.z + light.boundCenterZ;
        final double r = light.boundRadius;
        if (sodiumRenderer != null) {
            return LightShaderCompat.isBoxVisible(sodiumRenderer, x - r, y - r, z - r, x + r, y + r, z + r);
        }
        final int minX = (int) Math.floor(x - r) >> 4;
        final int maxX = (int) Math.floor(x + r) >> 4;
        final int minY = (int) Math.floor(y - r) >> 4;
        final int maxY = (int) Math.floor(y + r) >> 4;
        final int minZ = (int) Math.floor(z - r) >> 4;
        final int maxZ = (int) Math.floor(z + r) >> 4;
        for (int sx = minX; sx <= maxX; sx++) {
            for (int sy = minY; sy <= maxY; sy++) {
                for (int sz = minZ; sz <= maxZ; sz++) {
                    if (VISIBLE_SECTIONS.contains(SectionPos.asLong(sx, sy, sz))) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean scissor(final RenderLight light, final int width, final int height, final int margin) {
        float minX = 1.0f;
        float minY = 1.0f;
        float maxX = -1.0f;
        float maxY = -1.0f;
        for (int corner = 0; corner < 8; corner++) {
            light.boxCorner(corner, POINT);
            CORNER.set(POINT[0], POINT[1], POINT[2], 1.0f);
            VIEW_PROJECTION.transform(CORNER);
            if (CORNER.w < 0.05f) {
                SCISSOR[0] = 0;
                SCISSOR[1] = 0;
                SCISSOR[2] = width;
                SCISSOR[3] = height;
                return true;
            }
            final float nx = CORNER.x / CORNER.w;
            final float ny = CORNER.y / CORNER.w;
            minX = Math.min(minX, nx);
            maxX = Math.max(maxX, nx);
            minY = Math.min(minY, ny);
            maxY = Math.max(maxY, ny);
        }
        final int x1 = Math.max(0, (int) Math.floor((Math.max(-1.0f, minX) * 0.5f + 0.5f) * width) - margin);
        final int y1 = Math.max(0, (int) Math.floor((Math.max(-1.0f, minY) * 0.5f + 0.5f) * height) - margin);
        final int x2 = Math.min(width, (int) Math.ceil((Math.min(1.0f, maxX) * 0.5f + 0.5f) * width) + margin);
        final int y2 = Math.min(height, (int) Math.ceil((Math.min(1.0f, maxY) * 0.5f + 0.5f) * height) + margin);
        if (x2 <= x1 || y2 <= y1) {
            return false;
        }
        SCISSOR[0] = x1;
        SCISSOR[1] = y1;
        SCISSOR[2] = x2 - x1;
        SCISSOR[3] = y2 - y1;
        return true;
    }

    private static void extractEye(final Matrix4f projection, final Vector4f out) {
        projection.invert(EYE_INVERSE);
        out.set(0.0f, 0.0f, 1.0f, 0.0f);
        EYE_INVERSE.transform(out);
        if (Math.abs(out.w) < 1.0e-6f) {
            out.set(0.0f, 0.0f, 0.0f, 1.0f);
        }
        out.div(out.w);
    }

    private static void vanillaLights() {
        final ClientLevel level = Minecraft.getInstance().level;
        if (level == null || !LightShaderCompat.isLightmapReady() || camera == null || LightShaderCompat.isShaderPackInUse()) {
            cameraLight = 1.0f;
            for (int i = 0; i < FRAME.size(); i++) {
                FRAME.get(i).surfaceGain = 1.0f;
            }
            return;
        }
        if (level.getGameTime() != vanillaLightTime) {
            vanillaLightTime = level.getGameTime();
            VANILLA_LIGHT.clear();
        }
        final long now = System.nanoTime();
        final float dtSec = lastAdaptNanos == 0L
                ? 0.0f
                : Mth.clamp((now - lastAdaptNanos) * 1.0e-9f, 0.0f, 0.25f);
        lastAdaptNanos = now;

        final Vec3 origin = camera.getPosition();
        final float rawCam = vanillaLight(level, origin.x, origin.y, origin.z);
        final float camB = activeDarknessFloor > 0.0f
                ? Mth.clamp((rawCam - activeDarknessFloor) / Math.max(1.0f - activeDarknessFloor, 1.0e-3f), 0.0f, 1.0f)
                : rawCam;

        // Smooth temporal human-eye pupil adaptation (~0.5-0.8s) eliminates abrupt snaps when moving
        // between pitch-black caves and torchlit rooms.
        final float camTargetGain = activeDarknessFloor > 0.0f
                ? Mth.lerp(camB, 1.28f, 1.0f)
                : Mth.clamp(1.0f / Math.max(0.45f, camB), 1.0f, MAX_SURFACE_GAIN);
        if (dtSec > 0.0f) {
            final float alpha = 1.0f - (float) Math.exp(-dtSec * 2.2f);
            eyeAdaptationGain = Mth.lerp(alpha, eyeAdaptationGain, camTargetGain);
            cameraLight = Mth.lerp(alpha, cameraLight, camB);
        } else {
            eyeAdaptationGain = camTargetGain;
            cameraLight = camB;
        }

        for (int i = 0; i < FRAME.size(); i++) {
            final RenderLight light = FRAME.get(i);
            final float rawB = vanillaLight(level, origin.x + light.x, origin.y + light.y, origin.z + light.z);
            if (activeDarknessFloor > 0.0f) {
                // composite.fsh already recovers true full albedo from DarknessFloor; keep surfaceGain
                // strictly bounded in [1.0, 1.35] so lights never stack 6x into neon white/pink blowout.
                final float trueB = Mth.clamp((rawB - activeDarknessFloor) / Math.max(1.0f - activeDarknessFloor, 1.0e-3f), 0.0f, 1.0f);
                final float localGain = Mth.lerp(trueB, 1.32f, 1.0f);
                light.surfaceGain = Mth.clamp(Mth.lerp(0.75f, localGain, eyeAdaptationGain), 1.0f, MAX_DARKNESS_SURFACE_GAIN);
            } else {
                final float targetGain = Mth.clamp(1.0f / Math.max(0.45f, rawB), 1.0f, MAX_SURFACE_GAIN);
                light.surfaceGain = Mth.clamp(Mth.lerp(0.75f, targetGain, eyeAdaptationGain), 1.0f, MAX_SURFACE_GAIN);
            }
        }
    }

    private static float vanillaLight(final ClientLevel level, final double x, final double y, final double z) {
        final long key = BlockPos.asLong(Mth.floor(x), Mth.floor(y), Mth.floor(z));
        int packed = VANILLA_LIGHT.getOrDefault(key, -1);
        if (packed < 0) {
            final int bx = BlockPos.getX(key);
            final int by = BlockPos.getY(key);
            final int bz = BlockPos.getZ(key);
            int block = 0;
            int sky = 0;
            for (final Direction dir : NEIGHBOURS) {
                SCRATCH_POS.set(bx, by, bz);
                if (dir != null) {
                    SCRATCH_POS.move(dir);
                }
                block = Math.max(block, level.getBrightness(LightLayer.BLOCK, SCRATCH_POS));
                sky = Math.max(sky, level.getBrightness(LightLayer.SKY, SCRATCH_POS));
            }
            packed = (block << 4) | sky;
            VANILLA_LIGHT.put(key, packed);
        }
        return LightShaderCompat.lightmapBrightness((packed >> 4) & 15, packed & 15);
    }

    private static int divide(final int size, final int divisor) {
        return Math.max(1, (size + divisor - 1) / divisor);
    }

    private static final class FloatTarget {
        final int format;
        final int filter;
        int framebuffer;
        int texture;
        int width;
        int height;

        FloatTarget(final int format, final int filter) {
            this.format = format;
            this.filter = filter;
        }

        void ensure(final int newWidth, final int newHeight) {
            if (framebuffer != 0 && width == newWidth && height == newHeight) {
                return;
            }
            if (framebuffer == 0) {
                framebuffer = LightGl.genFramebuffer();
                texture = LightGl.genTexture();
            }
            width = newWidth;
            height = newHeight;
            LightGl.activeTexture(0);
            LightGl.bindTexture(0, texture);
            LightGl.texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, filter);
            LightGl.texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, filter);
            LightGl.texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
            LightGl.texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
            GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, format, width, height, 0, GL11.GL_RGBA, GL11.GL_FLOAT, (FloatBuffer) null);
            LightGl.bindTexture(0, 0);
            LightGl.bindFramebuffer(GL30.GL_FRAMEBUFFER, framebuffer);
            LightGl.attachTexture(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, texture);
        }

        void bindAndClear(final int viewWidth, final int viewHeight) {
            LightGl.bindFramebuffer(GL30.GL_FRAMEBUFFER, framebuffer);
            LightGl.viewport(0, 0, viewWidth, viewHeight);
            LightGl.clearColor(0.0f, 0.0f, 0.0f, 0.0f);
            GL11.glClear(GL11.GL_COLOR_BUFFER_BIT);
        }

        void free() {
            LightGl.deleteFramebuffer(framebuffer);
            LightGl.deleteTexture(texture);
            framebuffer = 0;
            texture = 0;
            width = 0;
            height = 0;
        }
    }
}
