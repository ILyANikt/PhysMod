package com.physmod.postfx.client;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.shaders.FogShape;
import com.mojang.blaze3d.systems.RenderSystem;
import com.physmod.PhysMod;
import com.physmod.lights.client.LightGl;
import com.physmod.postfx.model.WorldAtmosphereConfig;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.FogRenderer;
import net.minecraft.core.particles.ParticleType;
import net.minecraft.core.particles.SimpleParticleType;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.ResourceManagerReloadListener;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.material.FogType;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.client.event.RegisterClientReloadListenersEvent;
import net.minecraftforge.event.GameShuttingDownEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.registries.ForgeRegistries;
import org.jetbrains.annotations.Nullable;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.system.MemoryUtil;

import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Client-only Phase 9 World Atmosphere controller:
 * <ul>
 *   <li>Fog color, terrain fog distances/shape, sky-tint horizon matching, and {@code FOG_SKY}
 *       push-out invoked from {@code FogRendererMixin} at the tail of {@link FogRenderer#setupColor}
 *       and {@link FogRenderer#setupFog}.</li>
 *   <li>Server-delivered custom equirectangular PNG skybox texture loader/cache consumed by
 *       {@link SkyDomeRenderer} (which renders all 3 skybox types + sky color gradient dome
 *       natively inside {@code LevelRenderer.renderSky} / {@code renderEndSky}).</li>
 *   <li>3D ambient world particles around the player with configurable count, radius, velocity
 *       vector, and spread via {@link TickEvent.ClientTickEvent}.</li>
 * </ul>
 *
 * <p>Strictly OpenGL 3.2 Core / concrete JOML only; automatically pauses inside Axiom, DecorMod,
 * and FrontMine editors via {@link PostFxEditorBypass}.</p>
 */
@Mod.EventBusSubscriber(modid = PhysMod.MOD_ID, value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.FORGE)
public final class ClientAtmosphereRenderer {

    private static final String BUILTIN_PREFIX = "builtin:";
    private static final String PROCEDURAL_PREFIX = "procedural:";
    private static final int MAX_SKYBOX_DIM = 8192;
    private static final int MAX_PARTICLES_PER_TICK = 40;

    private static final Map<String, Integer> SKYBOX_TEXTURES = new HashMap<>();
    private static final float[] FOG_COLOR_OUT = new float[3];

    // Cached particle lookup (zero per-tick allocation)
    private static String cachedParticleId = "";
    @Nullable
    private static SimpleParticleType cachedParticleType = null;

    private ClientAtmosphereRenderer() {
    }

    // ------------------------------------------------------------------
    // Fog Mixin Hooks (called from FogRendererMixin at TAIL)
    // ------------------------------------------------------------------

    /**
     * Computes overridden fog/clear RGB for {@link FogRenderer#setupColor} ({@code @At("TAIL")}).
     * Returns a reusable 3-float array when active, or {@code null} to leave vanilla unchanged.
     */
    @Nullable
    public static float[] applyFogColorMixin(
            @Nullable final Camera camera,
            final float partialTick,
            final float curRed,
            final float curGreen,
            final float curBlue
    ) {
        final Minecraft mc = Minecraft.getInstance();
        if (mc == null || PostFxEditorBypass.shouldBypassPostFx(mc)) {
            return null;
        }
        if (camera == null || camera.getFluidInCamera() != FogType.NONE) {
            return null;
        }
        final ClientPostFxManager.BlendedAtmosphere atmo = ClientPostFxManager.getBlendedAtmosphere();
        if (atmo == null || atmo.weight() <= 0.002f) {
            return null;
        }
        final WorldAtmosphereConfig cfg = atmo.config();
        final float fogT = cfg.fogEnabled() ? Mth.clamp(atmo.weight() * cfg.fogDensity(), 0.0f, 1.0f) : 0.0f;
        final boolean doFog = fogT > 0.001f;
        final boolean doSkyTint = cfg.skyTintEnabled();
        if (!doFog && !doSkyTint) {
            return null;
        }

        float r = curRed;
        float g = curGreen;
        float b = curBlue;
        if (doSkyTint) {
            final int hRgb = cfg.skyHorizonColor();
            final float hr = ((hRgb >> 16) & 0xFF) / 255.0f;
            final float hg = ((hRgb >> 8) & 0xFF) / 255.0f;
            final float hb = (hRgb & 0xFF) / 255.0f;
            final float st = Mth.clamp(atmo.weight(), 0.0f, 1.0f);
            r = Mth.lerp(st, r, hr);
            g = Mth.lerp(st, g, hg);
            b = Mth.lerp(st, b, hb);
        }
        if (doFog) {
            final int fRgb = cfg.fogColor();
            final float fr = ((fRgb >> 16) & 0xFF) / 255.0f;
            final float fg = ((fRgb >> 8) & 0xFF) / 255.0f;
            final float fb = (fRgb & 0xFF) / 255.0f;
            r = Mth.lerp(fogT, r, fr);
            g = Mth.lerp(fogT, g, fg);
            b = Mth.lerp(fogT, b, fb);
        }

        FOG_COLOR_OUT[0] = r;
        FOG_COLOR_OUT[1] = g;
        FOG_COLOR_OUT[2] = b;
        return FOG_COLOR_OUT;
    }

    /**
     * Enforces terrain fog distances/shape and pushes {@code FOG_SKY} out when a custom skybox or
     * sky tint is active so vanilla sky fog never washes out {@link SkyDomeRenderer}.
     */
    public static void applyFogDistancesMixin(
            @Nullable final Camera camera,
            @Nullable final FogRenderer.FogMode fogMode
    ) {
        final Minecraft mc = Minecraft.getInstance();
        if (mc == null || PostFxEditorBypass.shouldBypassPostFx(mc)) {
            return;
        }
        if (camera == null || fogMode == null || camera.getFluidInCamera() != FogType.NONE) {
            return;
        }
        final ClientPostFxManager.BlendedAtmosphere atmo = ClientPostFxManager.getBlendedAtmosphere();
        if (atmo == null || atmo.weight() <= 0.002f) {
            return;
        }
        final WorldAtmosphereConfig cfg = atmo.config();

        if (fogMode == FogRenderer.FogMode.FOG_SKY) {
            if (hasCustomSky(cfg)) {
                RenderSystem.setShaderFogStart(1_000_000.0f);
                RenderSystem.setShaderFogEnd(2_000_000.0f);
            }
            return;
        }

        if (fogMode == FogRenderer.FogMode.FOG_TERRAIN && cfg.fogEnabled()) {
            final float t = Mth.clamp(atmo.weight() * cfg.fogDensity(), 0.0f, 1.0f);
            if (t <= 0.001f) {
                return;
            }
            float curNear = RenderSystem.getShaderFogStart();
            float curFar = RenderSystem.getShaderFogEnd();
            if (!Float.isFinite(curNear) || curNear > 16384.0f) {
                curNear = 0.0f;
            }
            if (!Float.isFinite(curFar) || curFar > 16384.0f) {
                curFar = 512.0f;
            }
            final float targetNear = cfg.fogNear();
            final float targetFar = Math.max(targetNear + 1.0f, cfg.fogFar());
            final float outNear = Mth.lerp(t, curNear, targetNear);
            final float outFar = Math.max(outNear + 1.0f, Mth.lerp(t, curFar, targetFar));
            RenderSystem.setShaderFogStart(outNear);
            RenderSystem.setShaderFogEnd(outFar);
            RenderSystem.setShaderFogShape(
                    cfg.fogShape() == WorldAtmosphereConfig.FOG_SHAPE_CYLINDER
                            ? FogShape.CYLINDER
                            : FogShape.SPHERE
            );
        }
    }

    // ------------------------------------------------------------------
    // Atmosphere Pass Queries (Screen-Space Fog & Custom Sky State)
    // ------------------------------------------------------------------

    /**
     * Always {@code false}: {@link SkyDomeRenderer} draws inside {@code LevelRenderer.renderSky}
     * via vanilla {@code GameRenderer::getPositionTexColorShader} / {@code getPositionColorShader},
     * which Oculus/Iris 1.8.0 renders natively inside {@code gbuffers_skytextured} /
     * {@code gbuffers_skybasic} without any post-level composite.
     */
    public static boolean needsOculusSkybox() {
        return false;
    }

    /**
     * Returns {@code true} when a custom skybox (built-in, procedural, or loaded server PNG) or
     * custom sky color tint is active in the given atmosphere config.
     */
    public static boolean hasCustomSky(@Nullable final WorldAtmosphereConfig cfg) {
        if (cfg == null) {
            return false;
        }
        if (cfg.skyTintEnabled()) {
            return true;
        }
        final String skyId = cfg.skyboxId();
        if (skyId.isEmpty() || cfg.skyboxOpacity() <= 0.002f) {
            return false;
        }
        if (proceduralModeId(skyId) != 0) {
            return true;
        }
        if (skyId.startsWith(BUILTIN_PREFIX)) {
            final Minecraft mc = Minecraft.getInstance();
            return mc != null && SkyDomeRenderer.isBuiltInAvailable(mc, skyId);
        }
        return getCustomSkyboxTextureId(skyId) != 0;
    }

    /**
     * Returns {@code true} when world-distance screen-space fog ({@code env_fog.fsh}) should run
     * inside {@link PostFxRenderer#renderBelowUi()} across Vanilla, Embeddium, Distant Horizons,
     * and Oculus.
     */
    public static boolean needsScreenSpaceFog() {
        final Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.level == null || mc.gameRenderer == null
                || PostFxEditorBypass.shouldBypassPostFx(mc)) {
            return false;
        }
        final Camera camera = mc.gameRenderer.getMainCamera();
        if (camera == null || camera.getFluidInCamera() != FogType.NONE) {
            return false;
        }
        final ClientPostFxManager.BlendedAtmosphere atmo = ClientPostFxManager.getBlendedAtmosphere();
        if (atmo == null || atmo.weight() <= 0.002f) {
            return false;
        }
        final WorldAtmosphereConfig cfg = atmo.config();
        return cfg.fogEnabled() && (atmo.weight() * cfg.fogDensity()) > 0.002f;
    }

    /**
     * Returns {@code true} when zone-scoped volumetric local fog, light shafts, floating 3D dust
     * motes, and real vanilla/custom light scattering ({@code volumetric.fsh}) should run inside
     * {@link PostFxRenderer#renderBelowUi()} across Vanilla, Embeddium, Distant Horizons, and Oculus.
     */
    public static boolean needsVolumetric() {
        final Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.level == null || mc.gameRenderer == null
                || PostFxEditorBypass.shouldBypassPostFx(mc)) {
            return false;
        }
        final Camera camera = mc.gameRenderer.getMainCamera();
        if (camera == null || camera.getFluidInCamera() != FogType.NONE) {
            return false;
        }
        final ClientPostFxManager.BlendedAtmosphere atmo = ClientPostFxManager.getBlendedAtmosphere();
        if (atmo == null || atmo.weight() <= 0.002f) {
            return false;
        }
        return atmo.config().isVolumetricActive();
    }

    // ------------------------------------------------------------------
    // 3D Ambient World Particles (ClientTickEvent.END)
    // ------------------------------------------------------------------

    @SubscribeEvent
    public static void onClientTick(final TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        final Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.player == null || mc.isPaused()
                || PostFxEditorBypass.shouldBypassPostFx(mc)) {
            return;
        }
        final ClientPostFxManager.BlendedAtmosphere atmo = ClientPostFxManager.getBlendedAtmosphere();
        if (atmo == null || atmo.weight() <= 0.05f) {
            return;
        }
        final WorldAtmosphereConfig cfg = atmo.config();
        if (!cfg.particlesEnabled() || cfg.particleId().isEmpty()) {
            return;
        }
        final SimpleParticleType particle = resolveParticle(cfg.particleId());
        if (particle == null) {
            return;
        }
        final int count = Mth.clamp(Math.round(cfg.particleCount() * atmo.weight()), 1, MAX_PARTICLES_PER_TICK);
        final float radius = cfg.particleRadius();
        final float spread = cfg.particleSpread();
        final double px = mc.player.getX();
        final double py = mc.player.getY() + 1.2d;
        final double pz = mc.player.getZ();
        final RandomSource rng = mc.level.getRandom();

        for (int i = 0; i < count; i++) {
            final double ox = (rng.nextDouble() * 2.0d - 1.0d) * radius;
            final double oy = (rng.nextDouble() * 1.4d - 0.35d) * radius;
            final double oz = (rng.nextDouble() * 2.0d - 1.0d) * radius;
            final double vx = cfg.particleVx() + (rng.nextDouble() - 0.5d) * spread;
            final double vy = cfg.particleVy() + (rng.nextDouble() - 0.5d) * spread;
            final double vz = cfg.particleVz() + (rng.nextDouble() - 0.5d) * spread;
            mc.level.addParticle(particle, px + ox, py + oy, pz + oz, vx, vy, vz);
        }
    }

    @Nullable
    private static SimpleParticleType resolveParticle(final String rawId) {
        if (rawId.equals(cachedParticleId)) {
            return cachedParticleType;
        }
        cachedParticleId = rawId;
        cachedParticleType = null;
        final ResourceLocation rl = ResourceLocation.tryParse(rawId);
        if (rl != null) {
            final ParticleType<?> type = ForgeRegistries.PARTICLE_TYPES.getValue(rl);
            if (type instanceof SimpleParticleType simple) {
                cachedParticleType = simple;
            }
        }
        return cachedParticleType;
    }

    // ------------------------------------------------------------------
    // Procedural Mode Lookup & Server-Delivered Custom Skybox Textures
    // ------------------------------------------------------------------

    public static int proceduralModeId(@Nullable final String skyId) {
        if (skyId == null || !skyId.startsWith(PROCEDURAL_PREFIX)) {
            return 0;
        }
        return switch (skyId.substring(PROCEDURAL_PREFIX.length()).toLowerCase(Locale.ROOT)) {
            case "city_night" -> 1;
            case "city_postapoc" -> 2;
            case "city_day_smog" -> 3;
            case "underground_complex" -> 4;
            case "deep_cave" -> 5;
            case "dynamic_sky" -> 6;
            default -> 0;
        };
    }

    /**
     * Returns the OpenGL 2D texture ID for a loaded server-delivered custom PNG skybox, or
     * {@code 0} if not loaded (or if {@code skyId} is built-in / procedural).
     */
    public static int getCustomSkyboxTextureId(@Nullable final String rawId) {
        if (rawId == null || rawId.isBlank()
                || rawId.startsWith(BUILTIN_PREFIX)
                || rawId.startsWith(PROCEDURAL_PREFIX)) {
            return 0;
        }
        final Integer tex = SKYBOX_TEXTURES.get(rawId.trim().toLowerCase(Locale.ROOT));
        return tex != null ? tex : 0;
    }

    /** Loads a server-delivered equirectangular PNG skybox on the render thread. */
    public static boolean loadSkyboxFromFile(final String rawId, final Path pngPath) {
        if (rawId == null || rawId.isBlank() || pngPath == null || !Files.isRegularFile(pngPath)) {
            return false;
        }
        final String id = rawId.trim().toLowerCase(Locale.ROOT);
        try (InputStream in = Files.newInputStream(pngPath); NativeImage img = NativeImage.read(in)) {
            final int tex = uploadSkyboxImage(img);
            if (tex == 0) {
                return false;
            }
            final Integer prev = SKYBOX_TEXTURES.put(id, tex);
            if (prev != null && prev != 0) {
                LightGl.deleteTexture(prev);
            }
            return true;
        } catch (final Exception ex) {
            PhysMod.LOGGER.warn("[PostFX] Failed to load custom skybox '{}' from {}: {}", id, pngPath, ex.toString());
            return false;
        }
    }

    /** Unloads a removed custom skybox texture on the render thread. */
    public static void unloadSkybox(final String rawId) {
        if (rawId == null || rawId.isBlank()) {
            return;
        }
        final String id = rawId.trim().toLowerCase(Locale.ROOT);
        final Integer prev = SKYBOX_TEXTURES.remove(id);
        if (prev != null && prev != 0) {
            LightGl.deleteTexture(prev);
        }
    }

    private static int uploadSkyboxImage(final NativeImage img) {
        final int w = img.getWidth();
        final int h = img.getHeight();
        if (w <= 0 || h <= 0 || w > MAX_SKYBOX_DIM || h > MAX_SKYBOX_DIM) {
            return 0;
        }
        final ByteBuffer rgba = MemoryUtil.memAlloc(w * h * 4);
        try {
            // Flip vertically so top of PNG = zenith (v = 1.0 in OpenGL)
            for (int dstY = 0; dstY < h; dstY++) {
                final int srcY = h - 1 - dstY;
                for (int x = 0; x < w; x++) {
                    final int abgr = img.getPixelRGBA(x, srcY);
                    rgba.put((byte) (abgr & 0xFF));
                    rgba.put((byte) ((abgr >> 8) & 0xFF));
                    rgba.put((byte) ((abgr >> 16) & 0xFF));
                    rgba.put((byte) ((abgr >> 24) & 0xFF));
                }
            }
            rgba.flip();
            final int prevActive = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
            LightGl.activeTexture(0);
            final int prevTex0 = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
            final int tex = LightGl.genTexture();
            try {
                LightGl.bindTexture(0, tex);
                LightGl.texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
                LightGl.texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
                // Seamless 360-deg wrap horizontally; clamp poles vertically
                LightGl.texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL11.GL_REPEAT);
                LightGl.texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
                GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, 0);
                GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, 0);
                GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, 0);
                GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 1);
                GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, w, h, 0,
                        GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, rgba);
                GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);
            } finally {
                LightGl.bindTexture(0, prevTex0);
                if (prevActive >= GL13.GL_TEXTURE0) {
                    LightGl.activeTexture(prevActive - GL13.GL_TEXTURE0);
                } else {
                    LightGl.activeTexture(0);
                }
            }
            return tex;
        } finally {
            MemoryUtil.memFree(rgba);
        }
    }

    static boolean isSafeName(final String s) {
        if (s.isEmpty() || s.length() > 64) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            final char c = s.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '-')) {
                return false;
            }
        }
        return true;
    }

    // ------------------------------------------------------------------
    // Lifecycle (Reload, Logout, Shutdown)
    // ------------------------------------------------------------------

    public static void requestReload() {
        SkyDomeRenderer.requestReload();
    }

    @SubscribeEvent
    public static void onClientLogout(final ClientPlayerNetworkEvent.LoggingOut event) {
        onLogout();
    }

    @SubscribeEvent
    public static void onGameShutdown(final GameShuttingDownEvent event) {
        shutdown();
    }

    public static void onLogout() {
        cachedParticleId = "";
        cachedParticleType = null;
        SkyDomeRenderer.onLogout();
    }

    public static void shutdown() {
        onLogout();
        SkyDomeRenderer.shutdown();
        for (final Integer tex : SKYBOX_TEXTURES.values()) {
            if (tex != null && tex != 0) {
                LightGl.deleteTexture(tex);
            }
        }
        SKYBOX_TEXTURES.clear();
    }

    @Mod.EventBusSubscriber(modid = PhysMod.MOD_ID, value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.MOD)
    public static final class ModEvents {
        private ModEvents() {
        }

        @SubscribeEvent
        public static void onRegisterReloadListeners(final RegisterClientReloadListenersEvent event) {
            event.registerReloadListener((ResourceManagerReloadListener) rm -> requestReload());
        }
    }
}
