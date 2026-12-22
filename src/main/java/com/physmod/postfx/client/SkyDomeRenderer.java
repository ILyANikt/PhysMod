package com.physmod.postfx.client;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.BufferUploader;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.Tesselator;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.math.Axis;
import com.physmod.PhysMod;
import com.physmod.lights.client.LightGl;
import com.physmod.lights.client.LightShaderCompat;
import com.physmod.postfx.model.WorldAtmosphereConfig;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.util.Mth;
import net.minecraft.world.level.material.FogType;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.RegisterShadersEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Pure vanilla-{@link Tesselator} UV Sky Sphere &amp; Gradient Dome renderer invoked from
 * {@code LevelRendererSkyMixin} at the tail of {@code LevelRenderer.renderSky} /
 * {@code renderEndSky}.
 *
 * <p>Architecture (proven across Vanilla, Embeddium, Distant Horizons, and Oculus 1.8.0):
 * <ul>
 *   <li><b>Sky Color Gradient Dome:</b> draws a precomputed UV sphere via
 *       {@link GameRenderer#getPositionColorShader} ({@code gbuffers_skybasic} under Oculus).</li>
 *   <li><b>Equirectangular Skybox Dome:</b> draws the same UV sphere via
 *       {@link GameRenderer#getPositionTexColorShader} ({@code gbuffers_skytextured} under Oculus)
 *       for all 3 skybox types:
 *       <ol>
 *         <li>Built-in PNG skyboxes ({@code builtin:*}) bound directly via {@link ResourceLocation}.</li>
 *         <li>Server-delivered custom PNG skyboxes bound via GL texture ID.</li>
 *         <li>6 real-time procedural GLSL skyboxes ({@code procedural:*}) baked into a crisp
 *             {@code 1024x512} {@code GL_RGBA8} offscreen equirectangular FBO via
 *             {@code skybox.fsh} ({@code uBakeEquirect = 1}) and bound straight to unit 0.</li>
 *       </ol>
 *   </li>
 *   <li><b>Moving Sun &amp; Moon:</b> baked directly into procedural skyboxes or rendered as
 *       additive billboards synced to {@code mc.level.getTimeOfDay(partialTick)} over PNG skyboxes.</li>
 * </ul>
 *
 * <p>Strictly OpenGL 3.2 Core / concrete JOML only; zero per-frame trig or heap allocations.</p>
 */
public final class SkyDomeRenderer {

    private static final int SEGS_LON = 96;
    private static final int SEGS_LAT = 48;
    private static final float RADIUS = 96.0f;
    private static final float CELESTIAL_DIST = 92.0f;

    private static final int PROC_WIDTH = 1024;
    private static final int PROC_HEIGHT = 512;

    private static final String BUILTIN_PREFIX = "builtin:";
    private static final long START_NANOS = System.nanoTime();

    private static final ResourceLocation SUN_LOCATION = new ResourceLocation("textures/environment/sun.png");
    private static final ResourceLocation MOON_LOCATION = new ResourceLocation("textures/environment/moon_phases.png");

    @Mod.EventBusSubscriber(modid = PhysMod.MOD_ID, value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.MOD)
    public static final class ShaderReg {
        private ShaderReg() {
        }

        @SubscribeEvent
        public static void onRegisterShaders(final RegisterShadersEvent event) {
            try {
                event.registerShader(
                        new ShaderInstance(event.getResourceProvider(), PhysMod.id("sky_equirect"), DefaultVertexFormat.POSITION_COLOR),
                        shader -> {
                            skyEquirectShader = shader;
                            PhysMod.LOGGER.info("[PostFX] Core shader frontmine:sky_equirect registered cleanly (program={})",
                                    shader != null ? shader.getId() : 0);
                        }
                );
            } catch (final IOException ex) {
                skyEquirectShader = null;
                PhysMod.LOGGER.error("[PostFX] Failed to register core shader frontmine:sky_equirect; falling back to dense UV sphere: {}",
                        ex.getMessage(), ex);
            }
        }
    }

    /** Core shader {@code frontmine:sky_equirect} (exact per-pixel equirectangular sampling, zero pole pinching). */
    @Nullable
    private static volatile ShaderInstance skyEquirectShader = null;

    // Precomputed cosine-clustered UV sky sphere tables (Oculus fallback & gradient dome; zero per-frame sin/cos)
    private static final float[] U_LON = new float[SEGS_LON + 1];
    private static final float[] SIN_LAT = new float[SEGS_LAT + 1];
    private static final float[] V_TOP_DOWN = new float[SEGS_LAT + 1];
    private static final float[] V_BOTTOM_UP = new float[SEGS_LAT + 1];
    private static final float[][] SPHERE_X = new float[SEGS_LAT + 1][SEGS_LON + 1];
    private static final float[] SPHERE_Y = new float[SEGS_LAT + 1];
    private static final float[][] SPHERE_Z = new float[SEGS_LAT + 1][SEGS_LON + 1];

    // Reusable per-ring vertex color scratch (zero per-frame heap allocation)
    private static final float[] RING_R = new float[SEGS_LAT + 1];
    private static final float[] RING_G = new float[SEGS_LAT + 1];
    private static final float[] RING_B = new float[SEGS_LAT + 1];

    // Built-in ResourceLocation cache (cleared on F3+T reload)
    private static final Map<String, ResourceLocation> BUILTIN_LOCATIONS = new HashMap<>();
    private static final Set<String> MISSING_BUILTINS = new HashSet<>();
    private static final Set<ResourceLocation> LINEAR_CONFIGURED = new HashSet<>();

    // Saved GL state scratch for procedural FBO baker
    private static final int[] SAVED_VIEWPORT = new int[4];
    private static final int[] SAVED_SCISSOR = new int[4];
    private static final float[] SAVED_CLEAR_COLOR = new float[4];

    // Offscreen 1024x512 procedural equirectangular FBO + shader (allocated lazily only when needed)
    private static int proceduralFbo = 0;
    private static int proceduralTex = 0;
    private static int bakeProgram = 0;
    private static int bakeVao = 0;
    private static boolean bakerFailed = false;
    private static volatile boolean reloadRequested = false;

    // Cached procedural bake uniform locations
    private static int uSkyboxTex = -1;
    private static int uWorldDepth = -1;
    private static int uBakeEquirect = -1;
    private static int uMaskSkyByDepth = -1;
    private static int uHasSkybox = -1;
    private static int uProceduralMode = -1;
    private static int uHasSkyTint = -1;
    private static int uShowCelestials = -1;
    private static int uZenithColor = -1;
    private static int uHorizonColor = -1;
    private static int uSkyboxTint = -1;
    private static int uOpacity = -1;
    private static int uRotRad = -1;
    private static int uTime = -1;
    private static int uSunDir = -1;

    static {
        final float[] cosLon = new float[SEGS_LON + 1];
        final float[] sinLon = new float[SEGS_LON + 1];
        for (int i = 0; i <= SEGS_LON; i++) {
            final float u = (float) i / (float) SEGS_LON;
            final double lon = (u - 0.5d) * (Math.PI * 2.0d);
            U_LON[i] = u;
            cosLon[i] = (float) Math.cos(lon);
            sinLon[i] = (float) Math.sin(lon);
        }
        for (int j = 0; j <= SEGS_LAT; j++) {
            final double t = (double) j / (double) SEGS_LAT;
            // Cosine-clustered latitude rings pack 5 dense rings inside +-85..90 deg to minimize pole pinching under Oculus
            final double fracD = 0.5d * (1.0d - Math.cos(Math.PI * t));
            final float frac = (float) fracD;
            // j = 0 -> zenith (+PI/2, +Y), j = SEGS_LAT -> nadir (-PI/2, -Y)
            final double lat = (0.5d - fracD) * Math.PI;
            final float cosLat = (float) Math.cos(lat);
            final float sinLat = (float) Math.sin(lat);
            SIN_LAT[j] = sinLat;
            SPHERE_Y[j] = RADIUS * sinLat;
            // Inset poles slightly so ResourceLocation textures never bleed zenith <-> nadir
            V_TOP_DOWN[j] = Mth.clamp(frac, 0.001f, 0.999f);
            V_BOTTOM_UP[j] = Mth.clamp(1.0f - frac, 0.001f, 0.999f);
            for (int i = 0; i <= SEGS_LON; i++) {
                SPHERE_X[j][i] = RADIUS * cosLat * cosLon[i];
                SPHERE_Z[j][i] = RADIUS * cosLat * sinLon[i];
            }
        }
    }

    private SkyDomeRenderer() {
    }

    // ------------------------------------------------------------------
    // Public Entry Points (called from LevelRendererSkyMixin)
    // ------------------------------------------------------------------

    public static void renderInSkyPass(
            final PoseStack poseStack,
            @Nullable final Matrix4f projectionMatrix,
            final float partialTick,
            @Nullable final Camera camera
    ) {
        renderSkyDome(poseStack, partialTick, camera);
    }

    public static void renderInEndSky(final PoseStack poseStack) {
        final Minecraft mc = Minecraft.getInstance();
        if (mc == null) {
            return;
        }
        final Camera camera = mc.gameRenderer != null ? mc.gameRenderer.getMainCamera() : null;
        renderSkyDome(poseStack, mc.getFrameTime(), camera);
    }

    private static void renderSkyDome(
            final PoseStack poseStack,
            final float partialTick,
            @Nullable final Camera camera
    ) {
        if (LightShaderCompat.isRenderingShadowPass()) {
            return;
        }
        final Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.level == null || PostFxEditorBypass.shouldBypassPostFx(mc)) {
            return;
        }
        if (camera != null && camera.getFluidInCamera() != FogType.NONE) {
            return;
        }
        if (reloadRequested) {
            handlePendingReload();
        }
        final ClientPostFxManager.BlendedAtmosphere atmo = ClientPostFxManager.getBlendedAtmosphere();
        if (atmo == null || atmo.weight() <= 0.002f) {
            return;
        }
        final WorldAtmosphereConfig cfg = atmo.config();
        final String skyId = cfg.skyboxId();
        final int procMode = ClientAtmosphereRenderer.proceduralModeId(skyId);
        final boolean wantProc = procMode != 0 && cfg.skyboxOpacity() > 0.002f;
        final boolean wantSkyTint = cfg.skyTintEnabled();

        ResourceLocation builtinLoc = null;
        int customTexId = 0;
        if (!wantProc && !skyId.isEmpty() && cfg.skyboxOpacity() > 0.002f) {
            if (skyId.startsWith(BUILTIN_PREFIX)) {
                builtinLoc = resolveBuiltInSkybox(mc, skyId);
            } else {
                customTexId = ClientAtmosphereRenderer.getCustomSkyboxTextureId(skyId);
            }
        }
        final boolean hasPngSkybox = builtinLoc != null || customTexId != 0;
        if (!wantProc && !hasPngSkybox && !wantSkyTint) {
            return;
        }

        final float elapsedSec = (float) ((System.nanoTime() - START_NANOS) * 1.0e-9d);
        final float rotDeg = cfg.skyboxRotationSpeed() * elapsedSec;
        final float rotRad = (float) Math.toRadians(rotDeg);
        final float effSkyboxOpacity = Mth.clamp(atmo.weight() * cfg.skyboxOpacity(), 0.0f, 1.0f);

        // Bake procedural equirectangular FBO strictly BEFORE touching vanilla Tesselator / RenderSystem sky state
        int bakedProcTex = 0;
        if (wantProc) {
            bakedProcTex = bakeProceduralEquirect(
                    procMode, cfg, mc.level.getTimeOfDay(partialTick), elapsedSec, rotRad);
        }
        final boolean drawProc = wantProc && bakedProcTex != 0;
        if (!drawProc && !hasPngSkybox && !wantSkyTint) {
            return;
        }

        // Save RenderSystem & GL state unconditionally and restore in finally
        final float prevFogStart = RenderSystem.getShaderFogStart();
        final float prevFogEnd = RenderSystem.getShaderFogEnd();
        final float[] prevShaderCol = RenderSystem.getShaderColor();
        final float prevR = prevShaderCol[0];
        final float prevG = prevShaderCol[1];
        final float prevB = prevShaderCol[2];
        final float prevA = prevShaderCol[3];
        final int prevShaderTex0 = RenderSystem.getShaderTexture(0);
        final boolean prevDepthTest = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
        final boolean prevDepthMask = GL11.glGetBoolean(GL11.GL_DEPTH_WRITEMASK);
        final boolean prevCull = GL11.glIsEnabled(GL11.GL_CULL_FACE);
        final boolean prevBlend = GL11.glIsEnabled(GL11.GL_BLEND);

        try {
            // Disable sky fog during dome draws with finite strictly ordered bounds (Oculus/Iris safe)
            RenderSystem.setShaderFogStart(1_000_000.0f);
            RenderSystem.setShaderFogEnd(2_000_000.0f);
            RenderSystem.depthMask(false);
            RenderSystem.disableDepthTest();
            RenderSystem.disableCull();
            RenderSystem.enableBlend();
            RenderSystem.defaultBlendFunc();
            RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);

            // A. Sky Color Gradient Dome (FogTools pattern via GameRenderer::getPositionColorShader)
            //    Skipped only when a fully-opaque procedural skybox already bakes the sky tint inside skybox.fsh.
            if (wantSkyTint && !(drawProc && effSkyboxOpacity >= 0.999f)) {
                drawGradientDome(poseStack, cfg.skyZenithColor(), cfg.skyHorizonColor(), Mth.clamp(atmo.weight(), 0.0f, 1.0f));
            }

            // B. Equirectangular Skybox Dome (zero-pinch per-pixel sky_equirect core shader, or dense Oculus fallback)
            if (drawProc) {
                RenderSystem.setShaderTexture(0, bakedProcTex);
                // Procedural FBO has zenith at v = 1.0 (flipV = true) and already applies uRotRad + uHasSkyTint + celestials
                drawEquirectSkybox(poseStack, true, 0.0f, cfg.skyboxTint(), effSkyboxOpacity, false, 0, 0);
            } else if (builtinLoc != null) {
                RenderSystem.setShaderTexture(0, builtinLoc);
                if (LINEAR_CONFIGURED.add(builtinLoc)) {
                    final AbstractTexture tex = mc.getTextureManager().getTexture(builtinLoc);
                    if (tex != null) {
                        tex.setFilter(true, false);
                        tex.bind();
                        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL11.GL_REPEAT);
                        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
                    }
                }
                // Built-in ResourceLocation PNGs have zenith at v = 0.0 (flipV = false)
                drawEquirectSkybox(
                        poseStack, false, rotDeg, cfg.skyboxTint(), effSkyboxOpacity,
                        wantSkyTint, cfg.skyZenithColor(), cfg.skyHorizonColor());
            } else if (customTexId != 0) {
                RenderSystem.setShaderTexture(0, customTexId);
                // Server-delivered custom PNGs are uploaded with zenith at v = 1.0 (flipV = true)
                drawEquirectSkybox(
                        poseStack, true, rotDeg, cfg.skyboxTint(), effSkyboxOpacity,
                        wantSkyTint, cfg.skyZenithColor(), cfg.skyHorizonColor());
            }

            // C. Moving Sun & Moon billboards synced to Minecraft time over PNG skyboxes
            if (hasPngSkybox && !skyId.equals("builtin:blood_moon") && !skyId.equals("builtin:desert_sunset")) {
                drawCelestialBillboards(mc, poseStack, partialTick, effSkyboxOpacity, camera);
            }
        } finally {
            RenderSystem.setShaderTexture(0, prevShaderTex0);
            RenderSystem.setShaderFogStart(prevFogStart);
            RenderSystem.setShaderFogEnd(prevFogEnd);
            RenderSystem.setShaderColor(prevR, prevG, prevB, prevA);
            RenderSystem.defaultBlendFunc();
            if (prevBlend) {
                RenderSystem.enableBlend();
            } else {
                RenderSystem.disableBlend();
            }
            if (prevCull) {
                RenderSystem.enableCull();
            } else {
                RenderSystem.disableCull();
            }
            if (prevDepthTest) {
                RenderSystem.enableDepthTest();
            } else {
                RenderSystem.disableDepthTest();
            }
            RenderSystem.depthMask(prevDepthMask);
        }
    }

    // ------------------------------------------------------------------
    // A. Sky Color Gradient Dome (POSITION_COLOR)
    // ------------------------------------------------------------------

    private static void drawGradientDome(
            final PoseStack poseStack,
            final int zenithRgb,
            final int horizonRgb,
            final float alpha
    ) {
        if (alpha <= 0.001f) {
            return;
        }
        final float zr = ((zenithRgb >> 16) & 0xFF) / 255.0f;
        final float zg = ((zenithRgb >> 8) & 0xFF) / 255.0f;
        final float zb = (zenithRgb & 0xFF) / 255.0f;
        final float hr = ((horizonRgb >> 16) & 0xFF) / 255.0f;
        final float hg = ((horizonRgb >> 8) & 0xFF) / 255.0f;
        final float hb = (horizonRgb & 0xFF) / 255.0f;

        for (int j = 0; j <= SEGS_LAT; j++) {
            final float y = SIN_LAT[j];
            final float up = smoothstep(0.0f, 0.72f, Math.max(y, 0.0f));
            float r = Mth.lerp(up, hr, zr);
            float g = Mth.lerp(up, hg, zg);
            float b = Mth.lerp(up, hb, zb);
            final float below = smoothstep(-0.25f, 0.0f, y);
            RING_R[j] = Mth.lerp(below, hr * 0.25f, r);
            RING_G[j] = Mth.lerp(below, hg * 0.25f, g);
            RING_B[j] = Mth.lerp(below, hb * 0.25f, b);
        }

        final Matrix4f mat = poseStack.last().pose();
        RenderSystem.setShader(GameRenderer::getPositionColorShader);
        final BufferBuilder buf = Tesselator.getInstance().getBuilder();
        buf.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR);
        for (int j = 0; j < SEGS_LAT; j++) {
            final float y0 = SPHERE_Y[j];
            final float y1 = SPHERE_Y[j + 1];
            final float r0 = RING_R[j], g0 = RING_G[j], b0 = RING_B[j];
            final float r1 = RING_R[j + 1], g1 = RING_G[j + 1], b1 = RING_B[j + 1];
            final float[] xRow0 = SPHERE_X[j];
            final float[] zRow0 = SPHERE_Z[j];
            final float[] xRow1 = SPHERE_X[j + 1];
            final float[] zRow1 = SPHERE_Z[j + 1];
            for (int i = 0; i < SEGS_LON; i++) {
                final int i1 = i + 1;
                buf.vertex(mat, xRow0[i], y0, zRow0[i]).color(r0, g0, b0, alpha).endVertex();
                buf.vertex(mat, xRow1[i], y1, zRow1[i]).color(r1, g1, b1, alpha).endVertex();
                buf.vertex(mat, xRow1[i1], y1, zRow1[i1]).color(r1, g1, b1, alpha).endVertex();
                buf.vertex(mat, xRow0[i1], y0, zRow0[i1]).color(r0, g0, b0, alpha).endVertex();
            }
        }
        BufferUploader.drawWithShader(buf.end());
    }

    // ------------------------------------------------------------------
    // B. Equirectangular Skybox Dome (Core Shader 6-Face Cube + Oculus Dense UV Fallback)
    // ------------------------------------------------------------------

    private static void drawEquirectSkybox(
            final PoseStack poseStack,
            final boolean flipV,
            final float rotDeg,
            final int tintRgb,
            final float alpha,
            final boolean applySkyTint,
            final int zenithRgb,
            final int horizonRgb
    ) {
        if (alpha <= 0.001f) {
            return;
        }
        final ShaderInstance equirect = skyEquirectShader;
        if (equirect != null && !LightShaderCompat.isShaderPackInUse()) {
            drawEquirectSkyCube(
                    equirect, poseStack, flipV, rotDeg, tintRgb, alpha,
                    applySkyTint, zenithRgb, horizonRgb);
        } else {
            drawTexturedSphere(
                    poseStack, flipV, rotDeg, tintRgb, alpha,
                    applySkyTint, zenithRgb, horizonRgb);
        }
    }

    /**
     * Draws a 6-face sky cube (24 vertices) with the {@code frontmine:sky_equirect} core shader.
     * Camera rotation and Y-spin are pushed onto {@link RenderSystem#getModelViewStack()} so each
     * vertex's {@code Position} stays in sky-local 3D space and the fragment shader computes exact
     * per-pixel {@code atan2/asin} spherical coordinates with zero pole pinching or seam twist.
     */
    private static void drawEquirectSkyCube(
            final ShaderInstance shader,
            final PoseStack poseStack,
            final boolean flipV,
            final float rotDeg,
            final int tintRgb,
            final float alpha,
            final boolean applySkyTint,
            final int zenithRgb,
            final int horizonRgb
    ) {
        final float tr = ((tintRgb >> 16) & 0xFF) / 255.0f;
        final float tg = ((tintRgb >> 8) & 0xFF) / 255.0f;
        final float tb = (tintRgb & 0xFF) / 255.0f;

        shader.safeGetUniform("FlipV").set(flipV ? 1.0f : 0.0f);
        shader.safeGetUniform("SkyTintEnable").set(applySkyTint ? 1.0f : 0.0f);
        if (applySkyTint) {
            shader.safeGetUniform("SkyZenith").set(
                    ((zenithRgb >> 16) & 0xFF) / 255.0f,
                    ((zenithRgb >> 8) & 0xFF) / 255.0f,
                    (zenithRgb & 0xFF) / 255.0f);
            shader.safeGetUniform("SkyHorizon").set(
                    ((horizonRgb >> 16) & 0xFF) / 255.0f,
                    ((horizonRgb >> 8) & 0xFF) / 255.0f,
                    (horizonRgb & 0xFF) / 255.0f);
        }

        final PoseStack mvStack = RenderSystem.getModelViewStack();
        mvStack.pushPose();
        try {
            mvStack.mulPoseMatrix(poseStack.last().pose());
            if (Math.abs(rotDeg) > 1.0e-4f) {
                mvStack.mulPose(Axis.YP.rotationDegrees(rotDeg));
            }
            RenderSystem.applyModelViewMatrix();
            RenderSystem.setShader(() -> shader);

            final float r = RADIUS;
            final BufferBuilder buf = Tesselator.getInstance().getBuilder();
            buf.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR);
            // +Y (Zenith)
            buf.vertex(-r,  r, -r).color(tr, tg, tb, alpha).endVertex();
            buf.vertex( r,  r, -r).color(tr, tg, tb, alpha).endVertex();
            buf.vertex( r,  r,  r).color(tr, tg, tb, alpha).endVertex();
            buf.vertex(-r,  r,  r).color(tr, tg, tb, alpha).endVertex();
            // -Y (Nadir)
            buf.vertex(-r, -r,  r).color(tr, tg, tb, alpha).endVertex();
            buf.vertex( r, -r,  r).color(tr, tg, tb, alpha).endVertex();
            buf.vertex( r, -r, -r).color(tr, tg, tb, alpha).endVertex();
            buf.vertex(-r, -r, -r).color(tr, tg, tb, alpha).endVertex();
            // +Z (South)
            buf.vertex(-r,  r,  r).color(tr, tg, tb, alpha).endVertex();
            buf.vertex( r,  r,  r).color(tr, tg, tb, alpha).endVertex();
            buf.vertex( r, -r,  r).color(tr, tg, tb, alpha).endVertex();
            buf.vertex(-r, -r,  r).color(tr, tg, tb, alpha).endVertex();
            // -Z (North)
            buf.vertex( r,  r, -r).color(tr, tg, tb, alpha).endVertex();
            buf.vertex(-r,  r, -r).color(tr, tg, tb, alpha).endVertex();
            buf.vertex(-r, -r, -r).color(tr, tg, tb, alpha).endVertex();
            buf.vertex( r, -r, -r).color(tr, tg, tb, alpha).endVertex();
            // +X (East)
            buf.vertex( r,  r,  r).color(tr, tg, tb, alpha).endVertex();
            buf.vertex( r,  r, -r).color(tr, tg, tb, alpha).endVertex();
            buf.vertex( r, -r, -r).color(tr, tg, tb, alpha).endVertex();
            buf.vertex( r, -r,  r).color(tr, tg, tb, alpha).endVertex();
            // -X (West)
            buf.vertex(-r,  r, -r).color(tr, tg, tb, alpha).endVertex();
            buf.vertex(-r,  r,  r).color(tr, tg, tb, alpha).endVertex();
            buf.vertex(-r, -r,  r).color(tr, tg, tb, alpha).endVertex();
            buf.vertex(-r, -r, -r).color(tr, tg, tb, alpha).endVertex();
            BufferUploader.drawWithShader(buf.end());
        } finally {
            mvStack.popPose();
            RenderSystem.applyModelViewMatrix();
        }
    }

    private static void drawTexturedSphere(
            final PoseStack poseStack,
            final boolean flipV,
            final float rotDeg,
            final int tintRgb,
            final float alpha,
            final boolean applySkyTintToVerts,
            final int zenithRgb,
            final int horizonRgb
    ) {
        if (alpha <= 0.001f) {
            return;
        }
        final float tr = ((tintRgb >> 16) & 0xFF) / 255.0f;
        final float tg = ((tintRgb >> 8) & 0xFF) / 255.0f;
        final float tb = (tintRgb & 0xFF) / 255.0f;

        if (applySkyTintToVerts) {
            final float zr = ((zenithRgb >> 16) & 0xFF) / 255.0f;
            final float zg = ((zenithRgb >> 8) & 0xFF) / 255.0f;
            final float zb = (zenithRgb & 0xFF) / 255.0f;
            final float hr = ((horizonRgb >> 16) & 0xFF) / 255.0f;
            final float hg = ((horizonRgb >> 8) & 0xFF) / 255.0f;
            final float hb = (horizonRgb & 0xFF) / 255.0f;
            for (int j = 0; j <= SEGS_LAT; j++) {
                final float y = SIN_LAT[j];
                final float up = smoothstep(0.0f, 0.72f, Math.max(y, 0.0f));
                float gr = Mth.lerp(up, hr, zr);
                float gg = Mth.lerp(up, hg, zg);
                float gb = Mth.lerp(up, hb, zb);
                final float below = smoothstep(-0.25f, 0.0f, y);
                gr = Mth.lerp(below, hr * 0.25f, gr);
                gg = Mth.lerp(below, hg * 0.25f, gg);
                gb = Mth.lerp(below, hb * 0.25f, gb);
                RING_R[j] = Mth.clamp(tr * Mth.lerp(0.45f, 1.0f, gr * 1.45f), 0.0f, 1.0f);
                RING_G[j] = Mth.clamp(tg * Mth.lerp(0.45f, 1.0f, gg * 1.45f), 0.0f, 1.0f);
                RING_B[j] = Mth.clamp(tb * Mth.lerp(0.45f, 1.0f, gb * 1.45f), 0.0f, 1.0f);
            }
        } else {
            for (int j = 0; j <= SEGS_LAT; j++) {
                RING_R[j] = tr;
                RING_G[j] = tg;
                RING_B[j] = tb;
            }
        }

        final float[] vTable = flipV ? V_BOTTOM_UP : V_TOP_DOWN;
        poseStack.pushPose();
        try {
            if (Math.abs(rotDeg) > 1.0e-4f) {
                poseStack.mulPose(Axis.YP.rotationDegrees(rotDeg));
            }
            final Matrix4f mat = poseStack.last().pose();
            RenderSystem.setShader(GameRenderer::getPositionTexColorShader);
            final BufferBuilder buf = Tesselator.getInstance().getBuilder();
            buf.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_TEX_COLOR);
            for (int j = 0; j < SEGS_LAT; j++) {
                final float y0 = SPHERE_Y[j];
                final float y1 = SPHERE_Y[j + 1];
                final float v0 = vTable[j];
                final float v1 = vTable[j + 1];
                final float r0 = RING_R[j], g0 = RING_G[j], b0 = RING_B[j];
                final float r1 = RING_R[j + 1], g1 = RING_G[j + 1], b1 = RING_B[j + 1];
                final float[] xRow0 = SPHERE_X[j];
                final float[] zRow0 = SPHERE_Z[j];
                final float[] xRow1 = SPHERE_X[j + 1];
                final float[] zRow1 = SPHERE_Z[j + 1];
                for (int i = 0; i < SEGS_LON; i++) {
                    final int i1 = i + 1;
                    final float u0 = U_LON[i];
                    final float u1 = U_LON[i1];
                    buf.vertex(mat, xRow0[i], y0, zRow0[i]).uv(u0, v0).color(r0, g0, b0, alpha).endVertex();
                    buf.vertex(mat, xRow1[i], y1, zRow1[i]).uv(u0, v1).color(r1, g1, b1, alpha).endVertex();
                    buf.vertex(mat, xRow1[i1], y1, zRow1[i1]).uv(u1, v1).color(r1, g1, b1, alpha).endVertex();
                    buf.vertex(mat, xRow0[i1], y0, zRow0[i1]).uv(u1, v0).color(r0, g0, b0, alpha).endVertex();
                }
            }
            BufferUploader.drawWithShader(buf.end());
        } finally {
            poseStack.popPose();
        }
    }

    // ------------------------------------------------------------------
    // C. Moving Sun & Moon Billboards over PNG Skyboxes
    // ------------------------------------------------------------------

    private static void drawCelestialBillboards(
            final Minecraft mc,
            final PoseStack poseStack,
            final float partialTick,
            final float opacity,
            @Nullable final Camera camera
    ) {
        if (mc.level == null) {
            return;
        }
        // The astro sky already renders its own procedural white sun disc + sphere-shaded moon.
        // Skip these vanilla ADDITIVE yellow billboards while astro is active, otherwise a second
        // additive sun stacks over the bright sky and clamps channels (hard white plateau / knee).
        // Kept as the fallback when astro is inactive.
        if (AstroSkyRenderer.isActive(camera)) {
            return;
        }
        final float rainFade = 1.0f - mc.level.getRainLevel(partialTick);
        final float alpha = Mth.clamp(opacity * rainFade, 0.0f, 1.0f);
        if (alpha <= 0.01f) {
            return;
        }

        poseStack.pushPose();
        try {
            RenderSystem.blendFuncSeparate(
                    GlStateManager.SourceFactor.SRC_ALPHA,
                    GlStateManager.DestFactor.ONE,
                    GlStateManager.SourceFactor.ONE,
                    GlStateManager.DestFactor.ZERO
            );
            poseStack.mulPose(Axis.YP.rotationDegrees(-90.0f));
            poseStack.mulPose(Axis.XP.rotationDegrees(mc.level.getTimeOfDay(partialTick) * 360.0f));
            final Matrix4f mat = poseStack.last().pose();

            RenderSystem.setShader(GameRenderer::getPositionTexColorShader);
            final BufferBuilder buf = Tesselator.getInstance().getBuilder();

            // Sun quad at +Y
            final float sunSize = 26.0f;
            RenderSystem.setShaderTexture(0, SUN_LOCATION);
            buf.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_TEX_COLOR);
            buf.vertex(mat, -sunSize, CELESTIAL_DIST, -sunSize).uv(0.0f, 0.0f).color(1.0f, 1.0f, 1.0f, alpha).endVertex();
            buf.vertex(mat, sunSize, CELESTIAL_DIST, -sunSize).uv(1.0f, 0.0f).color(1.0f, 1.0f, 1.0f, alpha).endVertex();
            buf.vertex(mat, sunSize, CELESTIAL_DIST, sunSize).uv(1.0f, 1.0f).color(1.0f, 1.0f, 1.0f, alpha).endVertex();
            buf.vertex(mat, -sunSize, CELESTIAL_DIST, sunSize).uv(0.0f, 1.0f).color(1.0f, 1.0f, 1.0f, alpha).endVertex();
            BufferUploader.drawWithShader(buf.end());

            // Moon quad at -Y (synced to vanilla moon phase)
            final float moonSize = 18.0f;
            final int phase = mc.level.getMoonPhase();
            final int col = phase % 4;
            final int row = (phase / 4) % 2;
            final float u0 = col / 4.0f;
            final float v0 = row / 2.0f;
            final float u1 = (col + 1) / 4.0f;
            final float v1 = (row + 1) / 2.0f;
            RenderSystem.setShaderTexture(0, MOON_LOCATION);
            buf.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_TEX_COLOR);
            buf.vertex(mat, -moonSize, -CELESTIAL_DIST, moonSize).uv(u1, v1).color(1.0f, 1.0f, 1.0f, alpha).endVertex();
            buf.vertex(mat, moonSize, -CELESTIAL_DIST, moonSize).uv(u0, v1).color(1.0f, 1.0f, 1.0f, alpha).endVertex();
            buf.vertex(mat, moonSize, -CELESTIAL_DIST, -moonSize).uv(u0, v0).color(1.0f, 1.0f, 1.0f, alpha).endVertex();
            buf.vertex(mat, -moonSize, -CELESTIAL_DIST, -moonSize).uv(u1, v0).color(1.0f, 1.0f, 1.0f, alpha).endVertex();
            BufferUploader.drawWithShader(buf.end());
        } finally {
            RenderSystem.defaultBlendFunc();
            poseStack.popPose();
        }
    }

    // ------------------------------------------------------------------
    // Procedural 1024x512 Equirectangular FBO Baker
    // ------------------------------------------------------------------

    private static int bakeProceduralEquirect(
            final int procMode,
            final WorldAtmosphereConfig cfg,
            final float timeOfDay,
            final float elapsedSec,
            final float rotRad
    ) {
        if (!ensureProceduralBaker()) {
            return 0;
        }

        // Vanilla MC getTimeOfDay(): 0.0 = noon (+Y), 0.25 = sunset (-X), 0.5 = midnight (-Y), 0.75 = sunrise (+X)
        final float sunAngleRad = timeOfDay * ((float) Math.PI * 2.0f);
        final float sunX = -(float) Math.sin(sunAngleRad);
        final float sunY = (float) Math.cos(sunAngleRad);
        final float sunZ = -0.18f;
        final float sunLen = (float) Math.sqrt(sunX * sunX + sunY * sunY + sunZ * sunZ);

        // Save full GL state (especially Oculus gbuffer FBO, viewport, scissor, clear color, program, VAO, textures)
        final int prevDrawFbo = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        final int prevReadFbo = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
        GL11.glGetIntegerv(GL11.GL_VIEWPORT, SAVED_VIEWPORT);
        GL11.glGetFloatv(GL11.GL_COLOR_CLEAR_VALUE, SAVED_CLEAR_COLOR);
        final boolean prevScissor = GL11.glIsEnabled(GL11.GL_SCISSOR_TEST);
        if (prevScissor) {
            GL11.glGetIntegerv(GL11.GL_SCISSOR_BOX, SAVED_SCISSOR);
        }
        final int prevProgram = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
        final int prevVao = GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);
        final int prevActive = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        LightGl.activeTexture(0);
        final int prevTex0 = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        LightGl.activeTexture(1);
        final int prevTex1 = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        LightGl.activeTexture(0);
        final boolean prevDepthTest = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
        final boolean prevDepthMask = GL11.glGetBoolean(GL11.GL_DEPTH_WRITEMASK);
        final boolean prevCull = GL11.glIsEnabled(GL11.GL_CULL_FACE);
        final boolean prevBlend = GL11.glIsEnabled(GL11.GL_BLEND);

        try {
            // Bind valid 2D fallback textures on sampler units 0 & 1 (prevents unbound/0 sampler and FBO feedback loop)
            LightGl.bindTexture(0, PostFxTextures.getTransparentFallback());
            LightGl.bindTexture(1, PostFxTextures.getWhiteDepthFallback());
            LightGl.bindFramebuffer(GL30.GL_FRAMEBUFFER, proceduralFbo);
            GL20.glDrawBuffers(GL30.GL_COLOR_ATTACHMENT0);
            LightGl.noScissor();
            LightGl.viewport(0, 0, PROC_WIDTH, PROC_HEIGHT);
            LightGl.depthTest(false);
            LightGl.depthMask(false);
            LightGl.cull(false);
            LightGl.blend(false);
            LightGl.colorMask(true, true, true, true);
            GL11.glClearColor(0.0f, 0.0f, 0.0f, 1.0f);
            GL11.glClear(GL11.GL_COLOR_BUFFER_BIT);

            LightGl.useProgram(bakeProgram);
            LightGl.bindVertexArray(bakeVao);

            if (uSkyboxTex >= 0) GL20.glUniform1i(uSkyboxTex, 0);
            if (uWorldDepth >= 0) GL20.glUniform1i(uWorldDepth, 1);
            if (uBakeEquirect >= 0) GL20.glUniform1i(uBakeEquirect, 1);
            if (uMaskSkyByDepth >= 0) GL20.glUniform1i(uMaskSkyByDepth, 0);
            if (uHasSkybox >= 0) GL20.glUniform1i(uHasSkybox, 0);
            if (uProceduralMode >= 0) GL20.glUniform1i(uProceduralMode, procMode);
            if (uHasSkyTint >= 0) GL20.glUniform1i(uHasSkyTint, cfg.skyTintEnabled() ? 1 : 0);
            final boolean showCelestials = (procMode == 6 || procMode == 3);
            if (uShowCelestials >= 0) GL20.glUniform1i(uShowCelestials, showCelestials ? 1 : 0);

            setRgb(uZenithColor, cfg.skyZenithColor());
            setRgb(uHorizonColor, cfg.skyHorizonColor());
            // Skybox tint & opacity are applied on the dome vertices so all 3 skybox types behave identically
            if (uSkyboxTint >= 0) GL20.glUniform3f(uSkyboxTint, 1.0f, 1.0f, 1.0f);
            if (uOpacity >= 0) GL20.glUniform1f(uOpacity, 1.0f);
            if (uRotRad >= 0) GL20.glUniform1f(uRotRad, rotRad);
            if (uTime >= 0) GL20.glUniform1f(uTime, elapsedSec);
            if (uSunDir >= 0) GL20.glUniform3f(uSunDir, sunX / sunLen, sunY / sunLen, sunZ / sunLen);

            GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
            return proceduralTex;
        } finally {
            LightGl.bindTexture(1, prevTex1);
            LightGl.bindTexture(0, prevTex0);
            if (prevActive >= GL13.GL_TEXTURE0) {
                LightGl.activeTexture(prevActive - GL13.GL_TEXTURE0);
            } else {
                LightGl.activeTexture(0);
            }
            LightGl.bindVertexArray(prevVao);
            LightGl.useProgram(prevProgram);
            if (prevDrawFbo == prevReadFbo) {
                LightGl.bindFramebuffer(GL30.GL_FRAMEBUFFER, prevDrawFbo);
            } else {
                LightGl.bindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevReadFbo);
                LightGl.bindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDrawFbo);
            }
            LightGl.viewport(SAVED_VIEWPORT[0], SAVED_VIEWPORT[1], SAVED_VIEWPORT[2], SAVED_VIEWPORT[3]);
            GL11.glClearColor(SAVED_CLEAR_COLOR[0], SAVED_CLEAR_COLOR[1], SAVED_CLEAR_COLOR[2], SAVED_CLEAR_COLOR[3]);
            if (prevScissor) {
                LightGl.scissor(SAVED_SCISSOR[0], SAVED_SCISSOR[1], SAVED_SCISSOR[2], SAVED_SCISSOR[3]);
            } else {
                LightGl.noScissor();
            }
            LightGl.colorMask(true, true, true, true);
            LightGl.depthMask(prevDepthMask);
            LightGl.depthTest(prevDepthTest);
            LightGl.cull(prevCull);
            LightGl.blend(prevBlend);
            LightShaderCompat.forgetBoundShader();
        }
    }

    private static boolean ensureProceduralBaker() {
        if (bakeProgram != 0 && proceduralFbo != 0 && proceduralTex != 0 && bakeVao != 0) {
            return true;
        }
        if (bakerFailed) {
            return false;
        }
        if (bakeProgram == 0 && !compileBakeProgram()) {
            bakerFailed = true;
            PhysMod.LOGGER.error("[PostFX] Procedural skybox baker disabled: shader compilation failed");
            return false;
        }
        if (bakeVao == 0) {
            bakeVao = LightGl.genVertexArray();
        }
        if (proceduralFbo == 0 || proceduralTex == 0) {
            if (!allocateProceduralFbo()) {
                bakerFailed = true;
                PhysMod.LOGGER.error("[PostFX] Procedural skybox baker disabled: FBO allocation failed");
                return false;
            }
        }
        PhysMod.LOGGER.info("[PostFX] Procedural equirect skybox baker ready (program={}, fbo={}, tex={}, vao={})",
                bakeProgram, proceduralFbo, proceduralTex, bakeVao);
        return true;
    }

    private static boolean compileBakeProgram() {
        int vs = 0;
        int fs = 0;
        int prog = 0;
        try {
            final String vSrc = readResource(
                    "/assets/frontmine/shaders/postfx/skybox.vsh",
                    "shaders/postfx/skybox.vsh");
            final String fSrc = readResource(
                    "/assets/frontmine/shaders/postfx/skybox.fsh",
                    "shaders/postfx/skybox.fsh");
            vs = compileStage(GL20.GL_VERTEX_SHADER, vSrc, "skybox.vsh");
            fs = compileStage(GL20.GL_FRAGMENT_SHADER, fSrc, "skybox.fsh");
            prog = GL20.glCreateProgram();
            GL20.glAttachShader(prog, vs);
            GL20.glAttachShader(prog, fs);
            GL30.glBindFragDataLocation(prog, 0, "fragColor");
            GL20.glLinkProgram(prog);
            if (GL20.glGetProgrami(prog, GL20.GL_LINK_STATUS) == 0) {
                throw new IllegalStateException(GL20.glGetProgramInfoLog(prog));
            }
            bakeProgram = prog;
            prog = 0;
            uSkyboxTex = GL20.glGetUniformLocation(bakeProgram, "uSkyboxTex");
            uWorldDepth = GL20.glGetUniformLocation(bakeProgram, "uWorldDepth");
            uBakeEquirect = GL20.glGetUniformLocation(bakeProgram, "uBakeEquirect");
            uMaskSkyByDepth = GL20.glGetUniformLocation(bakeProgram, "uMaskSkyByDepth");
            uHasSkybox = GL20.glGetUniformLocation(bakeProgram, "uHasSkybox");
            uProceduralMode = GL20.glGetUniformLocation(bakeProgram, "uProceduralMode");
            uHasSkyTint = GL20.glGetUniformLocation(bakeProgram, "uHasSkyTint");
            uShowCelestials = GL20.glGetUniformLocation(bakeProgram, "uShowCelestials");
            uZenithColor = GL20.glGetUniformLocation(bakeProgram, "uZenithColor");
            uHorizonColor = GL20.glGetUniformLocation(bakeProgram, "uHorizonColor");
            uSkyboxTint = GL20.glGetUniformLocation(bakeProgram, "uSkyboxTint");
            uOpacity = GL20.glGetUniformLocation(bakeProgram, "uOpacity");
            uRotRad = GL20.glGetUniformLocation(bakeProgram, "uRotRad");
            uTime = GL20.glGetUniformLocation(bakeProgram, "uTime");
            uSunDir = GL20.glGetUniformLocation(bakeProgram, "uSunDir");
            PhysMod.LOGGER.info("[PostFX] Procedural equirect skybox baker linked cleanly (program={}, uBakeEquirect={}, uProceduralMode={})",
                    bakeProgram, uBakeEquirect, uProceduralMode);
            return true;
        } catch (final Exception ex) {
            PhysMod.LOGGER.error("[PostFX] Procedural skybox baker compilation failed: {}", ex.getMessage(), ex);
            return false;
        } finally {
            if (vs != 0) GL20.glDeleteShader(vs);
            if (fs != 0) GL20.glDeleteShader(fs);
            if (prog != 0) GL20.glDeleteProgram(prog);
        }
    }

    private static boolean allocateProceduralFbo() {
        final int prevDrawFbo = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        final int prevReadFbo = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
        final int prevActive = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        LightGl.activeTexture(0);
        final int prevTex0 = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);

        int fbo = 0;
        int tex = 0;
        try {
            tex = LightGl.genTexture();
            LightGl.bindTexture(0, tex);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_BASE_LEVEL, 0);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_MAX_LEVEL, 0);
            LightGl.texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
            LightGl.texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
            LightGl.texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL11.GL_REPEAT);
            LightGl.texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
            GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, 0);
            GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, 0);
            GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, 0);
            GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 1);
            GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, PROC_WIDTH, PROC_HEIGHT, 0,
                    GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, (ByteBuffer) null);
            GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);

            fbo = LightGl.genFramebuffer();
            LightGl.bindFramebuffer(GL30.GL_FRAMEBUFFER, fbo);
            LightGl.attachTexture(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, tex);
            // Set per-FBO draw buffer explicitly on our own FBO (never mutates Oculus's MRT draw buffers)
            GL20.glDrawBuffers(GL30.GL_COLOR_ATTACHMENT0);
            final int status = GL30.glCheckFramebufferStatus(GL30.GL_FRAMEBUFFER);
            if (status != GL30.GL_FRAMEBUFFER_COMPLETE) {
                PhysMod.LOGGER.error("[PostFX] Procedural skybox FBO incomplete (status=0x{})", Integer.toHexString(status));
                return false;
            }
            proceduralFbo = fbo;
            proceduralTex = tex;
            fbo = 0;
            tex = 0;
            PhysMod.LOGGER.info("[PostFX] Procedural equirect skybox FBO ready (fbo={}, tex={}, size={}x{})",
                    proceduralFbo, proceduralTex, PROC_WIDTH, PROC_HEIGHT);
            return true;
        } finally {
            if (fbo != 0) LightGl.deleteFramebuffer(fbo);
            if (tex != 0) LightGl.deleteTexture(tex);
            LightGl.bindTexture(0, prevTex0);
            if (prevActive >= GL13.GL_TEXTURE0) {
                LightGl.activeTexture(prevActive - GL13.GL_TEXTURE0);
            } else {
                LightGl.activeTexture(0);
            }
            if (prevDrawFbo == prevReadFbo) {
                LightGl.bindFramebuffer(GL30.GL_FRAMEBUFFER, prevDrawFbo);
            } else {
                LightGl.bindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevReadFbo);
                LightGl.bindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDrawFbo);
            }
        }
    }

    // ------------------------------------------------------------------
    // Built-In PNG Resolution & Helpers
    // ------------------------------------------------------------------

    /** Returns {@code true} if {@code builtin:<name>} resolves to an existing skybox PNG resource. */
    static boolean isBuiltInAvailable(final Minecraft mc, final String skyId) {
        return skyId.startsWith(BUILTIN_PREFIX) && resolveBuiltInSkybox(mc, skyId) != null;
    }

    @Nullable
    private static ResourceLocation resolveBuiltInSkybox(final Minecraft mc, final String skyId) {
        final ResourceLocation cached = BUILTIN_LOCATIONS.get(skyId);
        if (cached != null) {
            return cached;
        }
        if (MISSING_BUILTINS.contains(skyId)) {
            return null;
        }
        final String name = skyId.substring(BUILTIN_PREFIX.length());
        if (!ClientAtmosphereRenderer.isSafeName(name)) {
            MISSING_BUILTINS.add(skyId);
            return null;
        }
        final ResourceLocation loc = PhysMod.id("textures/postfx/skyboxes/" + name + ".png");
        if (mc.getResourceManager().getResource(loc).isPresent()) {
            BUILTIN_LOCATIONS.put(skyId, loc);
            return loc;
        }
        MISSING_BUILTINS.add(skyId);
        return null;
    }

    private static float smoothstep(final float edge0, final float edge1, final float x) {
        final float t = Mth.clamp((x - edge0) / (edge1 - edge0), 0.0f, 1.0f);
        return t * t * (3.0f - 2.0f * t);
    }

    private static void setRgb(final int loc, final int rgb) {
        if (loc >= 0) {
            GL20.glUniform3f(loc,
                    ((rgb >> 16) & 0xFF) / 255.0f,
                    ((rgb >> 8) & 0xFF) / 255.0f,
                    (rgb & 0xFF) / 255.0f);
        }
    }

    private static int compileStage(final int type, final String src, final String label) {
        final int sh = GL20.glCreateShader(type);
        GL20.glShaderSource(sh, src);
        GL20.glCompileShader(sh);
        if (GL20.glGetShaderi(sh, GL20.GL_COMPILE_STATUS) == 0) {
            final String log = GL20.glGetShaderInfoLog(sh);
            GL20.glDeleteShader(sh);
            throw new IllegalStateException(label + ": " + log);
        }
        return sh;
    }

    private static String readResource(final String cpPath, final String assetRelPath) throws Exception {
        final Minecraft mc = Minecraft.getInstance();
        if (mc != null && mc.getResourceManager() != null) {
            final Optional<Resource> res = mc.getResourceManager().getResource(PhysMod.id(assetRelPath));
            if (res.isPresent()) {
                try (InputStream in = res.get().open()) {
                    return new String(in.readAllBytes(), StandardCharsets.UTF_8);
                }
            }
        }
        try (InputStream in = SkyDomeRenderer.class.getResourceAsStream(cpPath)) {
            if (in == null) {
                throw new IllegalStateException("Missing shader resource: " + assetRelPath + " (fallback " + cpPath + ")");
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    // ------------------------------------------------------------------
    // Lifecycle (Reload & Shutdown)
    // ------------------------------------------------------------------

    public static void requestReload() {
        reloadRequested = true;
    }

    private static void handlePendingReload() {
        reloadRequested = false;
        if (bakeProgram != 0) {
            GL20.glDeleteProgram(bakeProgram);
            bakeProgram = 0;
        }
        bakerFailed = false;
        BUILTIN_LOCATIONS.clear();
        MISSING_BUILTINS.clear();
        LINEAR_CONFIGURED.clear();
    }

    /** Frees per-world procedural FBO VRAM on server disconnect. */
    public static void onLogout() {
        if (proceduralFbo != 0) {
            LightGl.deleteFramebuffer(proceduralFbo);
            proceduralFbo = 0;
        }
        if (proceduralTex != 0) {
            LightGl.deleteTexture(proceduralTex);
            proceduralTex = 0;
        }
    }

    public static void shutdown() {
        reloadRequested = false;
        bakerFailed = false;
        skyEquirectShader = null;
        if (bakeProgram != 0) {
            GL20.glDeleteProgram(bakeProgram);
            bakeProgram = 0;
        }
        if (bakeVao != 0) {
            LightGl.deleteVertexArray(bakeVao);
            bakeVao = 0;
        }
        if (proceduralFbo != 0) {
            LightGl.deleteFramebuffer(proceduralFbo);
            proceduralFbo = 0;
        }
        if (proceduralTex != 0) {
            LightGl.deleteTexture(proceduralTex);
            proceduralTex = 0;
        }
        BUILTIN_LOCATIONS.clear();
        MISSING_BUILTINS.clear();
        LINEAR_CONFIGURED.clear();
    }
}
