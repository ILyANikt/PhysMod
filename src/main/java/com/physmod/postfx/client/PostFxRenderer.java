package com.physmod.postfx.client;

import com.mojang.blaze3d.platform.GlStateManager;
import com.physmod.PhysMod;
import com.physmod.lights.client.LightGl;
import com.physmod.lights.client.LightRenderer;
import com.physmod.lights.client.LightShaderCompat;
import com.physmod.postfx.model.PlayerEffectLayer;
import com.physmod.postfx.model.PostFxBlendMode;
import com.physmod.postfx.model.PostFxModulator;
import com.physmod.postfx.model.PostFxOverlayLayer;
import com.physmod.postfx.model.PostFxPreset;
import com.physmod.postfx.model.PostFxRenderLayer;
import com.physmod.postfx.model.WorldAtmosphereConfig;
import com.physmod.util.EditorPermissions;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * OpenGL 3.2 Core ({@code #version 150}) ping-pong PostFX renderer for FrontMine.
 *
 * <p>Features:
 * <ul>
 *   <li>Zero idle overhead: FBOs, VAO, shaders, and textures are allocated lazily only when at
 *       least one active layer renders.</li>
 *   <li>Two injection layers: {@link PostFxRenderLayer#BELOW_UI} (after 3D world + hand + Custom
 *       Lights, before HUD) and {@link PostFxRenderLayer#ABOVE_HUD} (after HUD, before Screens &amp;
 *       ImGui).</li>
 *   <li>Driver-safe {@code GL_R32F} depth snapshot captured before first-person hand depth clear
 *       (and before Fabulous transparencyChain overwrite), with Oculus/Iris &amp; Distant Horizons
 *       guards.</li>
 *   <li>Strict GL state save/restore inside {@code try / finally} so vanilla HUD, Screens,
 *       DecorMod ImGui, and Axiom ImGui always render cleanly.</li>
 * </ul>
 */
public final class PostFxRenderer {

    private static final float WEIGHT_EPSILON = 0.0005f;
    private static final long START_NANOS = System.nanoTime();

    private static final Comparator<ResolvedLayer> LAYER_ORDER =
            Comparator.comparingInt((ResolvedLayer l) -> l.priority)
                    .thenComparingInt(l -> l.sourceOrder);

    // Ping-pong color FBOs (GL_RGBA8, GL_LINEAR), half-res HDR volumetric target (GL_RGBA16F),
    // and safe GL_R32F world + 1st-person hand depth snapshots
    private static final ColorTarget PING = new ColorTarget(GL11.GL_RGBA8, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, GL11.GL_LINEAR);
    private static final ColorTarget PONG = new ColorTarget(GL11.GL_RGBA8, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, GL11.GL_LINEAR);
    private static final ColorTarget VOL_TARGET = new ColorTarget(GL30.GL_RGBA16F, GL11.GL_RGBA, GL11.GL_FLOAT, GL11.GL_LINEAR);
    private static final ColorTarget DEPTH_TARGET = new ColorTarget(GL30.GL_R32F, GL11.GL_RED, GL11.GL_FLOAT, GL11.GL_NEAREST);
    private static final ColorTarget HAND_DEPTH_TARGET = new ColorTarget(GL30.GL_R32F, GL11.GL_RED, GL11.GL_FLOAT, GL11.GL_NEAREST);

    @Nullable
    private static PostFxShader depthCopyShader;
    @Nullable
    private static PostFxShader volumetricShader;
    @Nullable
    private static PostFxShader envFogShader;
    @Nullable
    private static PostFxShader uberShader;
    @Nullable
    private static PostFxShader spatialShader;
    private static int fullscreenVao = 0;
    private static boolean shaderFailed = false;
    private static volatile boolean reloadRequested = false;

    /** Diagnostic: true when the PostFx GLSL programs failed to compile on this client. */
    public static boolean shaderFailed() {
        return shaderFailed;
    }

    // Phase 8.3 custom .fsh shader registry + lazy built-in optical preset shaders
    private static final Map<String, PostFxShader> CUSTOM_SHADERS = new HashMap<>();
    private static final Map<String, PostFxShader> BUILTIN_CUSTOM_SHADERS = new HashMap<>();
    private static final Set<String> FAILED_BUILTIN_SHADERS = new HashSet<>();
    private static final Set<String> FAILED_CUSTOM_SHADERS = new HashSet<>();
    private static final Map<String, String> CUSTOM_SHADER_ERRORS = new HashMap<>();
    private static final Map<String, String> LAST_CHAT_REPORTED_ERRORS = new HashMap<>();

    // Reusable per-frame scratch state (zero per-frame heap allocations on hot path)
    private static final List<ResolvedLayer> ACTIVE_LAYERS = new ArrayList<>(16);
    private static final EvaluatedParams EVAL = new EvaluatedParams();
    private static final Matrix4f WORLD_PROJECTION = new Matrix4f();
    private static final Matrix4f INV_PROJECTION = new Matrix4f();
    private static final Matrix4f VIEW_TO_WORLD = new Matrix4f();
    private static boolean hasCapturedViewPose;
    private static final int[] SAVED_VIEWPORT = new int[4];
    private static final int[] SAVED_SCISSOR = new int[4];

    private static float nearPlane = 0.05f;
    private static float farPlane = 256.0f;
    private static float camPosX = 0.0f;
    private static float camPosY = 0.0f;
    private static float camPosZ = 0.0f;
    private static boolean worldDepthCaptured = false;
    private static boolean handDepthCleared = false;
    private static long lastFrameNanos = 0L;

    /** Called from {@code GameRendererMixin.frontmine$beforeHand} right when MC renders the 1st-person hand. */
    public static void beforeHand() {
        if (LightShaderCompat.isRenderingShadowPass()) {
            return;
        }
        final Minecraft mc = Minecraft.getInstance();
        handDepthCleared = !LightShaderCompat.isShaderPackInUse()
                && mc != null && mc.options != null
                && mc.options.getCameraType().isFirstPerson()
                && !com.physmod.compat.PointBlankCompat.shouldSkipHandDepth();
    }

    private PostFxRenderer() {
    }

    // ------------------------------------------------------------------
    // Public Render Entry Points
    // ------------------------------------------------------------------

    /**
     * Captures the true 3D world depth into a driver-safe {@code GL_R32F} color texture before
     * first-person hand rendering clears depth (or Fabulous transparencyChain overwrites it).
     *
     * <p>Runs whenever a {@code BELOW_UI} PostFX layer needs depth OR when world atmosphere
     * screen-space fog / Oculus post-level skybox compositing is active (including under Oculus
     * 1.8.0, which retains live world depth in {@code mainRenderTarget.getDepthTextureId()} at
     * {@code AFTER_LEVEL}). Zero GL calls when idle, bypassed, or rendering shadow passes.
     */
    public static void captureWorldDepth(@Nullable final Camera camera, @Nullable final Matrix4f projection) {
        worldDepthCaptured = false;
        if (LightShaderCompat.isRenderingShadowPass()) {
            return;
        }
        final Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.level == null || mc.player == null) {
            return;
        }
        captureCameraMatrices(camera, projection, mc);

        if (PostFxEditorBypass.shouldBypassPostFx(mc)) {
            return;
        }
        final Camera activeCam = camera != null
                ? camera
                : (mc.gameRenderer != null ? mc.gameRenderer.getMainCamera() : null);
        final boolean needAtmoDepth = ClientAtmosphereRenderer.needsScreenSpaceFog()
                || ClientAtmosphereRenderer.needsOculusSkybox()
                || ClientAtmosphereRenderer.needsVolumetric()
                || ClientFogEmitterManager.needsVolumetricPass(activeCam);
        final boolean needPostFxDepth = ClientPostFxManager.hasAnyActiveEffect()
                && anyBelowUiLayerNeedsDepth();
        if (!needAtmoDepth && !needPostFxDepth) {
            return;
        }

        handlePendingReload();
        if (!ensureCoreResources()) {
            return;
        }

        final int mainW = LightGl.mainWidth();
        final int mainH = LightGl.mainHeight();
        final int mainDepthTex = LightGl.mainDepthTexture();
        if (mainW <= 0 || mainH <= 0 || mainDepthTex <= 0) {
            return;
        }

        final int prevDrawFbo = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        final int prevReadFbo = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
        GL11.glGetIntegerv(GL11.GL_VIEWPORT, SAVED_VIEWPORT);
        final int prevActive = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        LightGl.activeTexture(0);
        final int prevTex0 = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        final boolean prevBlend = GL11.glIsEnabled(GL11.GL_BLEND);
        final boolean prevDepth = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
        final boolean prevCull = GL11.glIsEnabled(GL11.GL_CULL_FACE);
        final boolean prevScissor = GL11.glIsEnabled(GL11.GL_SCISSOR_TEST);
        if (prevScissor) {
            GL11.glGetIntegerv(GL11.GL_SCISSOR_BOX, SAVED_SCISSOR);
        }
        final boolean prevDepthMask = GL11.glGetBoolean(GL11.GL_DEPTH_WRITEMASK);

        try {
            if (!DEPTH_TARGET.ensure(mainW, mainH)) {
                return;
            }
            LightGl.noScissor();
            LightGl.blend(false);
            LightGl.depthTest(false);
            LightGl.depthMask(false);
            LightGl.cull(false);
            LightGl.colorMask(true, true, true, true);

            LightGl.bindFramebuffer(GL30.GL_FRAMEBUFFER, DEPTH_TARGET.framebuffer);
            LightGl.viewport(0, 0, mainW, mainH);
            LightGl.bindVertexArray(fullscreenVao);
            depthCopyShader.use();
            LightGl.bindTexture(0, mainDepthTex);
            depthCopyShader.set1i("uMainDepth", 0);
            GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
            worldDepthCaptured = true;
        } finally {
            LightGl.unbindVertexArray();
            LightGl.bindTexture(0, prevTex0);
            if (prevActive >= GL13.GL_TEXTURE0) {
                LightGl.activeTexture(prevActive - GL13.GL_TEXTURE0);
            } else {
                LightGl.activeTexture(0);
            }
            LightGl.useProgram(0);
            LightShaderCompat.forgetBoundShader();
            if (prevDrawFbo == prevReadFbo) {
                LightGl.bindFramebuffer(GL30.GL_FRAMEBUFFER, prevDrawFbo);
            } else {
                LightGl.bindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevReadFbo);
                LightGl.bindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDrawFbo);
            }
            LightGl.viewport(SAVED_VIEWPORT[0], SAVED_VIEWPORT[1], SAVED_VIEWPORT[2], SAVED_VIEWPORT[3]);
            if (prevScissor) {
                LightGl.scissor(SAVED_SCISSOR[0], SAVED_SCISSOR[1], SAVED_SCISSOR[2], SAVED_SCISSOR[3]);
            } else {
                LightGl.noScissor();
            }
            LightGl.colorMask(true, true, true, true);
            LightGl.blend(prevBlend);
            LightGl.depthMask(prevDepthMask);
            LightGl.depthTest(prevDepth);
            LightGl.cull(prevCull);
        }
    }

    /**
     * Executes Oculus post-level skybox compositing, screen-space world-distance fog, and all
     * active {@link PostFxRenderLayer#BELOW_UI} passes immediately after
     * {@code LightRenderer.afterHand(...)} inside {@code GameRendererMixin.frontmine$afterHand}.
     */
    public static void renderBelowUi() {
        if (LightShaderCompat.isRenderingShadowPass()) {
            return;
        }
        final long now = System.nanoTime();
        final float dtSec = lastFrameNanos == 0L
                ? 0.0f
                : Math.min(0.25f, Math.max(0.0f, (now - lastFrameNanos) * 1.0e-9f));
        lastFrameNanos = now;
        ClientPostFxManager.updateWeights(dtSec);

        try {
            // 1. Screen-space environment fog (env_fog.fsh) + BELOW_UI PostFX layers in one
            //    combined ping-pong chain (zero extra blits). Custom skyboxes & sky gradients are
            //    rendered natively inside LevelRenderer.renderSky via SkyDomeRenderer (including
            //    under Oculus 1.8.0 gbuffers_skytextured / gbuffers_skybasic).
            renderLayer(PostFxRenderLayer.BELOW_UI);

            // W1: when F1 (hideGui) is active and no Screen is open, vanilla skips Gui.render() and
            // RenderGuiEvent.Post — run ABOVE_HUD here so blackout/flashbang/role overlays cannot be
            // bypassed by pressing F1.
            final Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.options.hideGui && mc.screen == null) {
                renderLayer(PostFxRenderLayer.ABOVE_HUD);
            }
        } finally {
            worldDepthCaptured = false;
            handDepthCleared = false;
        }
    }

    /**
     * Executes all active {@link PostFxRenderLayer#ABOVE_HUD} passes from {@code RenderGuiEvent.Post}
     * (after vanilla HUD/hotbar/crosshair, strictly before Screens and ImGui).
     */
    public static void renderAboveHud() {
        if (LightShaderCompat.isRenderingShadowPass()) {
            return;
        }
        renderLayer(PostFxRenderLayer.ABOVE_HUD);
    }

    // ------------------------------------------------------------------
    // Core Ping-Pong Pipeline
    // ------------------------------------------------------------------

    public static void renderLayer(final PostFxRenderLayer requestedLayer) {
        if (LightShaderCompat.isRenderingShadowPass()) {
            return;
        }
        final Minecraft mc = Minecraft.getInstance();
        if (PostFxEditorBypass.shouldBypassPostFx(mc)) {
            return;
        }

        final Camera mainCam = (mc != null && mc.gameRenderer != null) ? mc.gameRenderer.getMainCamera() : null;
        final boolean runZoneVol = requestedLayer == PostFxRenderLayer.BELOW_UI
                && worldDepthCaptured
                && DEPTH_TARGET.texture != 0
                && ClientAtmosphereRenderer.needsVolumetric();
        final boolean runEmitterVol = requestedLayer == PostFxRenderLayer.BELOW_UI
                && worldDepthCaptured
                && DEPTH_TARGET.texture != 0
                && ClientFogEmitterManager.needsVolumetricPass(mainCam);
        final boolean runVolumetric = runZoneVol || runEmitterVol;
        final boolean runEnvFog = requestedLayer == PostFxRenderLayer.BELOW_UI
                && worldDepthCaptured
                && DEPTH_TARGET.texture != 0
                && ClientAtmosphereRenderer.needsScreenSpaceFog();
        final ClientPostFxManager.BlendedAtmosphere atmo =
                (runZoneVol || runEnvFog) ? ClientPostFxManager.getBlendedAtmosphere() : null;
        final ClientPostFxManager.BlendedAtmosphere volAtmo = runZoneVol ? atmo : null;
        final ClientPostFxManager.BlendedAtmosphere fogAtmo = runEnvFog ? atmo : null;

        if (ClientPostFxManager.hasAnyActiveEffect()) {
            collectActiveLayers(requestedLayer, ACTIVE_LAYERS);
        } else {
            ACTIVE_LAYERS.clear();
        }
        if (!runVolumetric && fogAtmo == null && ACTIVE_LAYERS.isEmpty()) {
            return;
        }

        final int width = LightGl.mainWidth();
        final int height = LightGl.mainHeight();
        if (width <= 0 || height <= 0) {
            return;
        }

        handlePendingReload();
        if (!ensureCoreResources()) {
            return;
        }

        final double timeSec = monotonicSeconds();
        final float timeFloat = (float) timeSec;

        // Collect visible 3D FogEmitter volumes + Vanilla/Custom Lights/Chemlights BEFORE modifying GL state
        if (runVolumetric) {
            if (runEmitterVol && mainCam != null) {
                ClientFogEmitterManager.collectVisibleVolumes(mainCam);
            } else {
                ClientFogEmitterManager.clearActiveVolumes();
            }
            final boolean needLights = (volAtmo != null && volAtmo.config().volLightScatter() > 0.002f)
                    || ClientFogEmitterManager.anyActiveVolumeScattersLight();
            if (needLights && mc != null && mc.level != null && mainCam != null) {
                ClientVolumetricLightCollector.collect(mc.level, mainCam, mc.getFrameTime(), timeSec);
            } else {
                ClientVolumetricLightCollector.clearActive();
            }
        } else {
            ClientVolumetricLightCollector.clearActive();
        }

        final int prevDrawFbo = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        final int prevReadFbo = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
        GL11.glGetIntegerv(GL11.GL_VIEWPORT, SAVED_VIEWPORT);
        final boolean prevBlend = GL11.glIsEnabled(GL11.GL_BLEND);
        final boolean prevDepth = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
        final boolean prevCull = GL11.glIsEnabled(GL11.GL_CULL_FACE);
        final boolean prevScissor = GL11.glIsEnabled(GL11.GL_SCISSOR_TEST);
        if (prevScissor) {
            GL11.glGetIntegerv(GL11.GL_SCISSOR_BOX, SAVED_SCISSOR);
        }
        final boolean prevDepthMask = GL11.glGetBoolean(GL11.GL_DEPTH_WRITEMASK);

        final boolean depthAvailable = requestedLayer == PostFxRenderLayer.BELOW_UI
                && worldDepthCaptured
                && DEPTH_TARGET.texture != 0
                && !LightShaderCompat.isShaderPackInUse();
        final int whiteDepthTex = PostFxTextures.getWhiteDepthFallback();
        final int depthTex = depthAvailable ? DEPTH_TARGET.texture : whiteDepthTex;
        final int dummyLutTex = PostFxTextures.getDummyLut3D();
        final int transparentTex = PostFxTextures.getTransparentFallback();

        try {
            if (!PING.ensure(width, height) || !PONG.ensure(width, height)) {
                return;
            }

            LightGl.noScissor();
            LightGl.blend(false);
            LightGl.depthTest(false);
            LightGl.depthMask(false);
            LightGl.cull(false);
            LightGl.colorMask(true, true, true, true);

            // Copy current mainRenderTarget color into PING
            LightGl.bindFramebuffer(GL30.GL_READ_FRAMEBUFFER, LightGl.mainFramebuffer());
            LightGl.bindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, PING.framebuffer);
            LightGl.blit(width, height, GL11.GL_COLOR_BUFFER_BIT);

            LightGl.viewport(0, 0, width, height);
            LightGl.bindVertexArray(fullscreenVao);

            // Capture 1st-person hand/held-item depth right after renderItemInHand (MC cleared
            // depth before renderItemInHand, so mainDepthTexture now holds ONLY hand pixels < 1.0).
            boolean handDepthCaptured = false;
            if (handDepthCleared
                    && (runVolumetric || fogAtmo != null)
                    && mc != null
                    && mc.options != null
                    && mc.options.getCameraType().isFirstPerson()
                    && !LightShaderCompat.isShaderPackInUse()) {
                final int mainDepthTex = LightGl.mainDepthTexture();
                if (mainDepthTex > 0 && HAND_DEPTH_TARGET.ensure(width, height)) {
                    LightGl.bindFramebuffer(GL30.GL_FRAMEBUFFER, HAND_DEPTH_TARGET.framebuffer);
                    LightGl.viewport(0, 0, width, height);
                    depthCopyShader.use();
                    LightGl.bindTexture(0, mainDepthTex);
                    depthCopyShader.set1i("uMainDepth", 0);
                    GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
                    handDepthCaptured = true;
                }
            }
            final int handDepthTex = handDepthCaptured ? HAND_DEPTH_TARGET.texture : whiteDepthTex;

            ColorTarget src = PING;
            ColorTarget dst = PONG;
            boolean drewAnyPass = false;

            // 0a. Fast HALF-RESOLUTION volumetric pass (3D world-space FogEmitter volumes +
            //     zone volumetric fog/shafts + Vanilla/Custom light scattering) rendered into
            //     VOL_TARGET (4x fewer pixels!) and bilinearly composited into dst before env_fog.
            if (runVolumetric) {
                final int halfW = Math.max(1, width / 2);
                final int halfH = Math.max(1, height / 2);
                if (VOL_TARGET.ensure(halfW, halfH)) {
                    LightGl.bindFramebuffer(GL30.GL_FRAMEBUFFER, VOL_TARGET.framebuffer);
                    LightGl.viewport(0, 0, halfW, halfH);
                    drawVolumetricHalfResPass(DEPTH_TARGET.texture, timeFloat, volAtmo, mc);

                    LightGl.bindFramebuffer(GL30.GL_FRAMEBUFFER, dst.framebuffer);
                    LightGl.viewport(0, 0, width, height);
                    drawVolumetricCompositePass(src.texture, VOL_TARGET.texture, handDepthTex, handDepthCaptured);
                    final ColorTarget tmp = src;
                    src = dst;
                    dst = tmp;
                    drewAnyPass = true;
                } else {
                    LightGl.viewport(0, 0, width, height);
                }
            }

            // 0b. True screen-space world-distance environment fog (runs right after volumetric
            //     pass so Distant Horizons LODs, Oculus terrain, entities, and skyboxes all get
            //     consistent visibility-limiting fog with zero extra blits before BELOW_UI PostFX).
            if (fogAtmo != null) {
                LightGl.bindFramebuffer(GL30.GL_FRAMEBUFFER, dst.framebuffer);
                drawEnvFogPass(src.texture, DEPTH_TARGET.texture, handDepthTex, handDepthCaptured, fogAtmo);
                final ColorTarget tmp = src;
                src = dst;
                dst = tmp;
                drewAnyPass = true;
            }

            for (int i = 0; i < ACTIVE_LAYERS.size(); i++) {
                final ResolvedLayer layer = ACTIVE_LAYERS.get(i);
                EVAL.populate(layer.preset, layer.baseWeight, layer.blendMode, timeSec);
                if (EVAL.layerWeight <= WEIGHT_EPSILON) {
                    continue;
                }

                // 1. Optional spatial pass (barrel, wave, pixelation, Vogel blur / DoF)
                if (EVAL.needsSpatialPass()) {
                    LightGl.bindFramebuffer(GL30.GL_FRAMEBUFFER, dst.framebuffer);
                    drawSpatialPass(src.texture, depthTex, depthAvailable, width, height, timeFloat, EVAL);
                    final ColorTarget tmp = src;
                    src = dst;
                    dst = tmp;
                    drewAnyPass = true;
                }

                // 2. Optional custom .fsh shader pass (Phase 8.3: lazy builtin:<name> or disk-synced custom shader)
                final String customId = layer.preset.customShaderId();
                if (!customId.isEmpty()) {
                    final PostFxShader custom = resolveCustomShader(customId);
                    if (custom != null) {
                        LightGl.bindFramebuffer(GL30.GL_FRAMEBUFFER, dst.framebuffer);
                        drawCustomShaderPass(custom, src.texture, depthTex, transparentTex, width, height, timeFloat, layer.preset, EVAL);
                        final ColorTarget tmp = src;
                        src = dst;
                        dst = tmp;
                        drewAnyPass = true;
                    }
                }

                // 3. Single-pass Uber Point Pass (grading, 3D LUT, depth FX, retro, vignette, overlays, tint, composite)
                LightGl.bindFramebuffer(GL30.GL_FRAMEBUFFER, dst.framebuffer);
                drawUberPass(src.texture, depthTex, depthAvailable, dummyLutTex, transparentTex,
                        width, height, timeFloat, layer.preset, EVAL);
                final ColorTarget tmp = src;
                src = dst;
                dst = tmp;
                drewAnyPass = true;
            }

            if (drewAnyPass) {
                LightGl.bindFramebuffer(GL30.GL_READ_FRAMEBUFFER, src.framebuffer);
                LightGl.bindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, LightGl.mainFramebuffer());
                LightGl.blit(width, height, GL11.GL_COLOR_BUFFER_BIT);
            }
        } finally {
            LightGl.unbindVertexArray();
            LightGl.activeTexture(2);
            GL11.glBindTexture(GL12.GL_TEXTURE_3D, 0);
            for (int unit = 4; unit >= 0; unit--) {
                LightGl.bindTexture(unit, 0);
            }
            LightGl.activeTexture(0);
            LightGl.useProgram(0);
            LightShaderCompat.forgetBoundShader();

            LightGl.bindMainWrite(true);
            if (prevDrawFbo != LightGl.mainFramebuffer() || prevReadFbo != LightGl.mainFramebuffer()) {
                if (prevDrawFbo == prevReadFbo) {
                    LightGl.bindFramebuffer(GL30.GL_FRAMEBUFFER, prevDrawFbo);
                } else {
                    LightGl.bindFramebuffer(GL30.GL_READ_FRAMEBUFFER, prevReadFbo);
                    LightGl.bindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, prevDrawFbo);
                }
            }
            LightGl.viewport(SAVED_VIEWPORT[0], SAVED_VIEWPORT[1], SAVED_VIEWPORT[2], SAVED_VIEWPORT[3]);
            if (prevScissor) {
                LightGl.scissor(SAVED_SCISSOR[0], SAVED_SCISSOR[1], SAVED_SCISSOR[2], SAVED_SCISSOR[3]);
            } else {
                LightGl.noScissor();
            }
            LightGl.colorMask(true, true, true, true);
            LightGl.defaultBlend();
            LightGl.blend(prevBlend);
            LightGl.depthMask(prevDepthMask);
            LightGl.depthTest(prevDepth);
            LightGl.cull(prevCull);
        }
    }

    // ------------------------------------------------------------------
    // Pass Draw Helpers
    // ------------------------------------------------------------------

    private static void drawVolumetricHalfResPass(
            final int depthTex,
            final float timeFloat,
            @Nullable final ClientPostFxManager.BlendedAtmosphere atmo,
            @Nullable final Minecraft mc
    ) {
        float sunX = 0.0f;
        float sunY = 0.98f;
        float sunZ = -0.18f;
        if (mc != null && mc.level != null) {
            final float timeOfDay = mc.level.getTimeOfDay(mc.getFrameTime());
            final float sunAngleRad = timeOfDay * ((float) Math.PI * 2.0f);
            sunX = -(float) Math.sin(sunAngleRad);
            sunY = (float) Math.cos(sunAngleRad);
            sunZ = -0.18f;
            final float sunLen = (float) Math.sqrt(sunX * sunX + sunY * sunY + sunZ * sunZ);
            if (sunLen > 1.0e-5f) {
                sunX /= sunLen;
                sunY /= sunLen;
                sunZ /= sunLen;
            }
        }

        final int volCount = ClientFogEmitterManager.activeVolumeCount();
        final int lightCount = ClientVolumetricLightCollector.count();

        volumetricShader.use();
        LightGl.bindTexture(1, depthTex);

        volumetricShader.set1i("uCompositeMode", 0);
        volumetricShader.set1i("uWorldDepth", 1);
        volumetricShader.setMatrix4f("uInvProj", INV_PROJECTION);
        volumetricShader.setMatrix4f("uViewToWorld", VIEW_TO_WORLD);
        volumetricShader.set3f("uCamPos", camPosX, camPosY, camPosZ);
        volumetricShader.set3f("uSunDir", sunX, sunY, sunZ);
        volumetricShader.set1f("uTime", timeFloat);

        if (atmo != null) {
            final WorldAtmosphereConfig cfg = atmo.config();
            volumetricShader.set3fRgb("uVolColor", cfg.volColor());
            volumetricShader.set1f("uVolDensity", cfg.volDensity());
            volumetricShader.set1f("uVolHeightFalloff", cfg.volHeightFalloff());
            volumetricShader.set1f("uVolShaftStrength", cfg.volShaftStrength());
            volumetricShader.set1f("uVolLightScatter", cfg.volLightScatter());
            volumetricShader.set1f("uWeight", clamp(atmo.weight(), 0.0f, 1.0f));
        } else {
            volumetricShader.set1f("uWeight", 0.0f);
        }

        volumetricShader.set1i("uVolCount", volCount);
        if (volCount > 0) {
            setVec4Array(volumetricShader, "uVolCenterShape", ClientFogEmitterManager.volCenterShape());
            setVec4Array(volumetricShader, "uVolHalfSizeDens", ClientFogEmitterManager.volHalfSizeDens());
            setVec4Array(volumetricShader, "uVolColorScatter", ClientFogEmitterManager.volColorScatter());
            setVec4Array(volumetricShader, "uVolParams", ClientFogEmitterManager.volParams());
            setVec4Array(volumetricShader, "uVolNoiseDust", ClientFogEmitterManager.volNoiseDust());
        }

        volumetricShader.set1i("uLightCount", lightCount);
        if (lightCount > 0) {
            setVec4Array(volumetricShader, "uLightsPosRad", ClientVolumetricLightCollector.posRad());
            setVec4Array(volumetricShader, "uLightsColInt", ClientVolumetricLightCollector.colInt());
        }

        GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
    }

    private static void drawVolumetricCompositePass(
            final int sceneTex,
            final int volTex,
            final int handDepthTex,
            final boolean hasHandDepth
    ) {
        volumetricShader.use();
        LightGl.bindTexture(0, sceneTex);
        LightGl.bindTexture(2, volTex);
        LightGl.bindTexture(3, handDepthTex);
        volumetricShader.set1i("uCompositeMode", 1);
        volumetricShader.set1i("uSceneColor", 0);
        volumetricShader.set1i("uVolTex", 2);
        volumetricShader.set1i("uHandDepth", 3);
        volumetricShader.set1i("uHasHandDepth", hasHandDepth ? 1 : 0);
        GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
    }

    private static void setVec4Array(final PostFxShader shader, final String name, final float[] data) {
        int loc = shader.location(name);
        if (loc < 0) {
            loc = shader.location(name + "[0]");
        }
        if (loc >= 0) {
            GL20.glUniform4fv(loc, data);
        }
    }

    private static void drawEnvFogPass(
            final int sceneTex,
            final int depthTex,
            final int handDepthTex,
            final boolean hasHandDepth,
            final ClientPostFxManager.BlendedAtmosphere atmo
    ) {
        final WorldAtmosphereConfig cfg = atmo.config();
        final float fogNear = cfg.fogNear();
        final float fogFar = Math.max(fogNear + 1.0f, cfg.fogFar());
        final float fogDensity = clamp(atmo.weight() * cfg.fogDensity(), 0.0f, 1.0f);

        envFogShader.use();
        LightGl.bindTexture(0, sceneTex);
        LightGl.bindTexture(1, depthTex);
        LightGl.bindTexture(3, handDepthTex);

        envFogShader.set1i("uSceneColor", 0);
        envFogShader.set1i("uWorldDepth", 1);
        envFogShader.set1i("uHandDepth", 3);
        envFogShader.set1i("uHasHandDepth", hasHandDepth ? 1 : 0);
        envFogShader.set3fRgb("uFogColor", cfg.fogColor());
        envFogShader.set1f("uFogNear", fogNear);
        envFogShader.set1f("uFogFar", fogFar);
        envFogShader.set1f("uFogDensity", fogDensity);
        envFogShader.set1i("uFogShape", cfg.fogShape() == WorldAtmosphereConfig.FOG_SHAPE_CYLINDER ? 1 : 0);
        envFogShader.set1i("uHasCustomSky", ClientAtmosphereRenderer.hasCustomSky(cfg) ? 1 : 0);
        envFogShader.setMatrix4f("uInvProj", INV_PROJECTION);
        envFogShader.setMatrix4f("uViewToWorld", VIEW_TO_WORLD);

        GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
    }

    private static void drawSpatialPass(
            final int sceneTex,
            final int depthTex,
            final boolean hasDepth,
            final int width,
            final int height,
            final float timeFloat,
            final EvaluatedParams p
    ) {
        spatialShader.use();
        LightGl.bindTexture(0, sceneTex);
        LightGl.bindTexture(1, depthTex);

        spatialShader.set1i("uSceneColor", 0);
        spatialShader.set1i("uWorldDepth", 1);
        spatialShader.set2f("uScreenSize", width, height);
        spatialShader.set1f("uTime", timeFloat);
        spatialShader.set1f("uNear", nearPlane);
        spatialShader.set1f("uFar", farPlane);
        spatialShader.set1i("uHasDepth", hasDepth ? 1 : 0);
        spatialShader.set1f("uLayerWeight", p.layerWeight);

        spatialShader.set1f("uBarrelDistortion", p.barrelDistortion);
        spatialShader.set1f("uWaveStrength", p.waveDistortionStrength);
        spatialShader.set1f("uWaveSpeed", p.waveDistortionSpeed);
        spatialShader.set1f("uPixelSize", p.pixelSize);
        spatialShader.set1f("uBlurStrength", p.blurStrength);
        spatialShader.set1i("uDofEnabled", p.dofEnabled ? 1 : 0);
        spatialShader.set1f("uDofFocusDist", p.dofFocusDist);
        spatialShader.set1f("uDofFocusRange", p.dofFocusRange);

        GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
    }

    private static void drawCustomShaderPass(
            final PostFxShader custom,
            final int sceneTex,
            final int depthTex,
            final int transparentTex,
            final int width,
            final int height,
            final float timeFloat,
            final PostFxPreset preset,
            final EvaluatedParams p
    ) {
        int overlayTex = transparentTex;
        final List<PostFxOverlayLayer> overlays = preset.overlays();
        if (!overlays.isEmpty()) {
            overlayTex = PostFxTextures.getOverlayTexture(overlays.get(0).overlayId());
        }

        custom.use();
        LightGl.bindTexture(0, sceneTex);
        LightGl.bindTexture(1, depthTex);
        LightGl.bindTexture(3, overlayTex);

        custom.set1i("uSceneColor", 0);
        custom.set1i("uWorldDepth", 1);
        custom.set1i("uOverlayTex", 3);
        custom.set2f("uScreenSize", width, height);
        custom.set1f("uTime", timeFloat);
        custom.set1f("uStrength", p.layerWeight);
        final int rgb = preset.customColor();
        custom.set4f("uColor",
                ((rgb >> 16) & 0xFF) / 255.0f,
                ((rgb >> 8) & 0xFF) / 255.0f,
                (rgb & 0xFF) / 255.0f,
                1.0f);
        custom.set4f("uParams", p.customParam1, p.customParam2, p.customParam3, p.customParam4);
        custom.set1f("uNear", nearPlane);
        custom.set1f("uFar", farPlane);
        custom.setMatrix4f("uInvProj", INV_PROJECTION);
        custom.setMatrix4f("uViewToWorld", VIEW_TO_WORLD);

        GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
    }

    private static void drawUberPass(
            final int sceneTex,
            final int depthTex,
            final boolean hasDepth,
            final int dummyLutTex,
            final int transparentTex,
            final int width,
            final int height,
            final float timeFloat,
            final PostFxPreset preset,
            final EvaluatedParams p
    ) {
        // B3: resolve lazy textures BEFORE binding sceneTex to unit 0 so first-frame uploads
        // (which touch unit 0) cannot unbind uSceneColor and flash black.
        final PostFxTextures.LutEntry lut = preset.lutId().isEmpty() ? null : PostFxTextures.getLut(preset.lutId());
        final List<PostFxOverlayLayer> overlays = preset.overlays();
        final PostFxOverlayLayer ov0 = overlays.size() >= 1 ? overlays.get(0) : null;
        final PostFxOverlayLayer ov1 = overlays.size() >= 2 ? overlays.get(1) : null;
        final boolean ov0Active = ov0 != null && !ov0.overlayId().isEmpty() && p.overlay0Opacity > 0.001f;
        final boolean ov1Active = ov1 != null && !ov1.overlayId().isEmpty() && p.overlay1Opacity > 0.001f;
        final int ov0Tex = ov0Active ? PostFxTextures.getOverlayTexture(ov0.overlayId()) : transparentTex;
        final int ov1Tex = ov1Active ? PostFxTextures.getOverlayTexture(ov1.overlayId()) : transparentTex;

        uberShader.use();

        // Bind textures on distinct units (0=scene2D, 1=depth2D, 2=lut3D, 3=ov0, 4=ov1)
        LightGl.bindTexture(0, sceneTex);
        LightGl.bindTexture(1, depthTex);

        LightGl.activeTexture(2);
        GL11.glBindTexture(GL12.GL_TEXTURE_3D, lut != null ? lut.textureId() : dummyLutTex);
        LightGl.activeTexture(0);

        if (ov0Active) {
            bindOverlayTexture(3, ov0Tex, ov0.repeatTile());
        } else {
            LightGl.bindTexture(3, transparentTex);
        }
        if (ov1Active) {
            bindOverlayTexture(4, ov1Tex, ov1.repeatTile());
        } else {
            LightGl.bindTexture(4, transparentTex);
        }

        uberShader.set1i("uSceneColor", 0);
        uberShader.set1i("uWorldDepth", 1);
        uberShader.set1i("uLut3D", 2);
        uberShader.set1i("uOverlay0", 3);
        uberShader.set1i("uOverlay1", 4);

        uberShader.set2f("uScreenSize", width, height);
        uberShader.set1f("uTime", timeFloat);
        uberShader.set1f("uNear", nearPlane);
        uberShader.set1f("uFar", farPlane);
        uberShader.set1i("uHasDepth", hasDepth ? 1 : 0);

        uberShader.set1f("uLayerWeight", p.layerWeight);
        uberShader.set1i("uLayerBlendMode", p.blendMode.id());

        // Block 1: Tint fill
        uberShader.set1i("uTintEnabled", preset.tintEnabled() ? 1 : 0);
        uberShader.set3fRgb("uTintColor", preset.tintColor());
        uberShader.set1f("uTintOpacity", p.tintOpacity);
        uberShader.set1i("uTintBlendMode", preset.tintBlendMode().id());

        // Block 2: Color grading & 3D LUT
        uberShader.set1f("uExposure", p.exposure);
        uberShader.set1f("uContrast", preset.contrast());
        uberShader.set1f("uSaturation", p.saturation);
        uberShader.set1f("uTemperature", preset.temperature());
        uberShader.set1f("uTintShift", preset.tintShift());
        uberShader.set3f("uLift", preset.liftR(), preset.liftG(), preset.liftB());
        uberShader.set3f("uGamma", preset.gammaR(), preset.gammaG(), preset.gammaB());
        uberShader.set3f("uGain", preset.gainR(), preset.gainG(), preset.gainB());
        uberShader.set1f("uInvertAmount", p.invertAmount);
        uberShader.set1i("uHasLut", lut != null ? 1 : 0);
        uberShader.set1f("uLutStrength", preset.lutStrength());
        uberShader.set1f("uLutSize", lut != null ? (float) lut.size() : 1.0f);

        // Block 3: Vignette
        uberShader.set1i("uVignetteEnabled", preset.vignetteEnabled() ? 1 : 0);
        uberShader.set3fRgb("uVignetteColor", preset.vignetteColor());
        uberShader.set1f("uVignetteRadius", preset.vignetteRadius());
        uberShader.set1f("uVignetteSoftness", preset.vignetteSoftness());
        uberShader.set1f("uVignetteIntensity", p.vignetteIntensity);
        uberShader.set1i("uVignetteBlendMode", preset.vignetteBlendMode().id());

        // Block 4: Overlays 0 & 1
        uberShader.set1i("uOverlay0Enabled", ov0Active ? 1 : 0);
        if (ov0Active) {
            uberShader.set1f("uOverlay0Opacity", p.overlay0Opacity);
            uberShader.set1i("uOverlay0BlendMode", ov0.blendMode().id());
            uberShader.set1f("uOverlay0Scale", ov0.scale());
            uberShader.set2f("uOverlay0Scroll", ov0.scrollX(), ov0.scrollY());
            uberShader.set1f("uOverlay0Pulse", ov0.pulseScale());
            uberShader.set1i("uOverlay0Repeat", ov0.repeatTile() ? 1 : 0);
            uberShader.set3fRgb("uOverlay0Tint", ov0.tintRgb());
        }
        uberShader.set1i("uOverlay1Enabled", ov1Active ? 1 : 0);
        if (ov1Active) {
            uberShader.set1f("uOverlay1Opacity", p.overlay1Opacity);
            uberShader.set1i("uOverlay1BlendMode", ov1.blendMode().id());
            uberShader.set1f("uOverlay1Scale", ov1.scale());
            uberShader.set2f("uOverlay1Scroll", ov1.scrollX(), ov1.scrollY());
            uberShader.set1f("uOverlay1Pulse", ov1.pulseScale());
            uberShader.set1i("uOverlay1Repeat", ov1.repeatTile() ? 1 : 0);
            uberShader.set3fRgb("uOverlay1Tint", ov1.tintRgb());
        }

        // Block 5: Retro / Camera / Depth-aware FX
        uberShader.set1f("uScanlineStrength", preset.scanlineStrength());
        uberShader.set1f("uScanlineDensity", preset.scanlineDensity());
        uberShader.set1f("uGrainStrength", preset.grainStrength());
        uberShader.set1f("uChromaticAberration", p.chromaticAberration);
        uberShader.set1f("uGlitchStrength", p.glitchStrength);
        uberShader.set1f("uGlitchSpeed", preset.glitchSpeed());
        uberShader.set1f("uSepiaAmount", preset.sepiaAmount());

        uberShader.set1i("uDepthFogEnabled", preset.depthFogEnabled() ? 1 : 0);
        uberShader.set3fRgb("uDepthFogColor", preset.depthFogColor());
        uberShader.set1f("uDepthFogStart", preset.depthFogStart());
        uberShader.set1f("uDepthFogDensity", preset.depthFogDensity());

        uberShader.set1f("uNvgStrength", preset.nightVisionStrength());
        uberShader.set3fRgb("uNvgColor", preset.nightVisionColor());
        uberShader.set1f("uDarknessFloor", LightRenderer.getActiveDarknessFloor());

        uberShader.set1f("uThermalStrength", preset.thermalStrength());
        uberShader.set1f("uThermalRange", preset.thermalRange());

        uberShader.set1i("uSonarEnabled", preset.sonarEnabled() ? 1 : 0);
        uberShader.set3fRgb("uSonarColor", preset.sonarColor());
        uberShader.set1f("uSonarSpeed", preset.sonarSpeed());
        uberShader.set1f("uSonarRange", preset.sonarRange());
        uberShader.set1f("uSonarWidth", preset.sonarWidth());

        uberShader.set1f("uEdgeStrength", preset.edgeOutlineStrength());
        uberShader.set3fRgb("uEdgeColor", preset.edgeColor());
        uberShader.set1f("uEdgeThreshold", preset.edgeThreshold());

        // Sun-blind glare for amplified sensors (NVG / IR optics / Thermal): blow out to white around
        // the solar disc. Strengths mirror the uNvgStrength/uThermalStrength uploads above; layerWeight
        // scales partial-strength layers. Gated on hasDepth so ray reconstruction only runs when this
        // frame's camera matrices were captured (captureWorldDepth -> captureCameraMatrices).
        float sunX = 0.0f;
        float sunY = 1.0f;
        float sunZ = 0.0f;
        float sunGlare = 0.0f;
        final float sensorStrength = Math.max(preset.nightVisionStrength(), preset.thermalStrength() * 0.85f);
        if (hasDepth && sensorStrength > 0.001f) {
            final Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.level != null) {
                final float timeOfDay = mc.level.getTimeOfDay(mc.getFrameTime());
                final float sunAngleRad = timeOfDay * ((float) Math.PI * 2.0f);
                sunX = -(float) Math.sin(sunAngleRad);
                sunY = (float) Math.cos(sunAngleRad);
                // Match the VISIBLE disc: the realistic astro sun sits at (-sin,cos,0); only the
                // procedural-skybox celestials use the tilted (-sin,cos,-0.18) convention.
                final ClientPostFxManager.BlendedAtmosphere glareAtmo = ClientPostFxManager.getBlendedAtmosphere();
                final boolean astroSunVisible = glareAtmo != null
                        && glareAtmo.weight() > 0.002f
                        && glareAtmo.config().astroEnabled();
                sunZ = astroSunVisible ? 0.0f : -0.18f;
                final float sunLen = (float) Math.sqrt(sunX * sunX + sunY * sunY + sunZ * sunZ);
                if (sunLen > 1.0e-5f) {
                    sunX /= sunLen;
                    sunY /= sunLen;
                    sunZ /= sunLen;
                }
            }
            // smoothstep(-0.06, 0.06, sunY): fade glare in as the sun crosses the horizon (no helper in class)
            final float sunT = clamp((sunY + 0.06f) / 0.12f, 0.0f, 1.0f);
            final float sunAbove = sunT * sunT * (3.0f - 2.0f * sunT);
            sunGlare = sensorStrength * sunAbove * p.layerWeight;
        }
        uberShader.setMatrix4f("uInvProj", INV_PROJECTION);
        uberShader.setMatrix4f("uViewToWorld", VIEW_TO_WORLD);
        uberShader.set3f("uSunDirWorld", sunX, sunY, sunZ);
        uberShader.set1f("uSunGlare", sunGlare);

        GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
    }

    private static void bindOverlayTexture(final int unit, final int tex, final boolean repeat) {
        LightGl.activeTexture(unit);
        GlStateManager._bindTexture(tex);
        final int wrap = repeat ? GL11.GL_REPEAT : GL12.GL_CLAMP_TO_EDGE;
        LightGl.texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, wrap);
        LightGl.texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, wrap);
        LightGl.activeTexture(0);
    }

    // ------------------------------------------------------------------
    // Layer Collection & Depth Need Inspection
    // ------------------------------------------------------------------

    private static void collectActiveLayers(final PostFxRenderLayer requestedLayer, final List<ResolvedLayer> out) {
        out.clear();
        final PostFxPreset preview = ClientPostFxManager.getPreviewOverride();
        if (preview != null) {
            if (preview.renderLayer() == requestedLayer) {
                out.add(new ResolvedLayer(preview, 0, 0, 1.0f, preview.blendMode()));
            }
            return;
        }

        final List<ClientPostFxManager.ZoneRuntimeState> zones = ClientPostFxManager.activeZonesSorted();
        for (int i = 0; i < zones.size(); i++) {
            final ClientPostFxManager.ZoneRuntimeState z = zones.get(i);
            if (z.effectiveRenderLayer() != requestedLayer) {
                continue;
            }
            final float weight = z.currentWeight();
            if (weight <= WEIGHT_EPSILON) {
                continue;
            }
            out.add(new ResolvedLayer(
                    z.snapshot().resolvedPreset(),
                    z.snapshot().priority(),
                    0,
                    weight,
                    z.effectiveBlendMode()
            ));
        }

        final List<PlayerEffectLayer> playerLayers = ClientPostFxManager.activePlayerLayers();
        if (!playerLayers.isEmpty()) {
            final double gameTimeTicks = ClientPostFxManager.estimatedServerGameTimeTicks();
            for (int i = 0; i < playerLayers.size(); i++) {
                final PlayerEffectLayer pl = playerLayers.get(i);
                if (pl.preset().renderLayer() != requestedLayer) {
                    continue;
                }
                final float env = pl.evaluateEnvelope(gameTimeTicks);
                if (env <= 0.001f) {
                    continue;
                }
                out.add(new ResolvedLayer(
                        pl.preset(),
                        pl.priority(),
                        1,
                        env,
                        pl.preset().blendMode()
                ));
            }
        }

        // Run worn NVG / armored IR/Thermal Optics FIRST on the raw untouched scene so True Darkness
        // floor recovery (14/255) is never corrupted by zone/player VFX (radiation, blood, blur, rain),
        // and all player/zone VFX stack naturally ON TOP of the amplified NVG/Thermal feed!
        final PostFxPreset nvgPreset = com.physmod.nvg.client.ClientNvgManager.getNvgPreset();
        if (nvgPreset != null && nvgPreset.renderLayer() == requestedLayer) {
            out.add(new ResolvedLayer(nvgPreset, -100000, -1, 1.0f, nvgPreset.blendMode()));
        }

        if (out.size() > 1) {
            out.sort(LAYER_ORDER);
        }
    }

    private static boolean anyBelowUiLayerNeedsDepth() {
        final PostFxPreset preview = ClientPostFxManager.getPreviewOverride();
        if (preview != null) {
            return preview.renderLayer() == PostFxRenderLayer.BELOW_UI && presetNeedsDepth(preview);
        }
        final PostFxPreset nvgPreset = com.physmod.nvg.client.ClientNvgManager.getNvgPreset();
        if (nvgPreset != null && nvgPreset.renderLayer() == PostFxRenderLayer.BELOW_UI && presetNeedsDepth(nvgPreset)) {
            return true;
        }
        final List<ClientPostFxManager.ZoneRuntimeState> zones = ClientPostFxManager.activeZonesSorted();
        for (int i = 0; i < zones.size(); i++) {
            final ClientPostFxManager.ZoneRuntimeState z = zones.get(i);
            if (z.effectiveRenderLayer() == PostFxRenderLayer.BELOW_UI
                    && z.currentWeight() > WEIGHT_EPSILON
                    && presetNeedsDepth(z.snapshot().resolvedPreset())) {
                return true;
            }
        }
        final List<PlayerEffectLayer> playerLayers = ClientPostFxManager.activePlayerLayers();
        if (!playerLayers.isEmpty()) {
            final double gameTimeTicks = ClientPostFxManager.estimatedServerGameTimeTicks();
            for (int i = 0; i < playerLayers.size(); i++) {
                final PlayerEffectLayer pl = playerLayers.get(i);
                if (pl.preset().renderLayer() == PostFxRenderLayer.BELOW_UI
                        && pl.evaluateEnvelope(gameTimeTicks) > 0.001f
                        && presetNeedsDepth(pl.preset())) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean presetNeedsDepth(final PostFxPreset p) {
        return p.depthFogEnabled()
                || p.dofEnabled()
                || p.nightVisionStrength() > 0.001f
                || p.thermalStrength() > 0.001f
                || p.sonarEnabled()
                || p.edgeOutlineStrength() > 0.001f
                || !p.customShaderId().isEmpty();
    }

    // ------------------------------------------------------------------
    // Camera Matrix Capture (Concrete JOML Only — Zero invokeinterface)
    // ------------------------------------------------------------------

    private static final float[] PROJ_SCRATCH = new float[16];

    /**
     * Captures the exact world-to-view pose rotation from {@code GameRenderer.renderLevel}
     * ({@code poseStack.last().pose()}) and stores its orthonormal 3x3 transpose in
     * {@link #VIEW_TO_WORLD} (matching {@code LightRenderer.VIEW_TO_WORLD} exactly, avoiding the
     * 180-degree yaw offset / inverted pitch trap of {@code Camera.rotation()}).
     */
    public static void captureViewRotation(@Nullable final Matrix4f viewPose) {
        if (viewPose == null || LightShaderCompat.isRenderingShadowPass()) {
            return;
        }
        // JOML Matrix4f.set is column-major (m<col><row>): transpose of 3x3 swaps col/row indices.
        VIEW_TO_WORLD.set(
                viewPose.m00(), viewPose.m10(), viewPose.m20(), 0.0f,
                viewPose.m01(), viewPose.m11(), viewPose.m21(), 0.0f,
                viewPose.m02(), viewPose.m12(), viewPose.m22(), 0.0f,
                0.0f,           0.0f,           0.0f,           1.0f
        );
        hasCapturedViewPose = true;
    }

    private static void captureCameraMatrices(
            @Nullable final Camera camera,
            @Nullable final Matrix4f projection,
            final Minecraft mc
    ) {
        if (projection != null) {
            projection.get(PROJ_SCRATCH);
            WORLD_PROJECTION.set(PROJ_SCRATCH);
            WORLD_PROJECTION.invert(INV_PROJECTION);
            final float m22 = projection.m22();
            final float m32 = projection.m32();
            final float dNear = m22 - 1.0f;
            final float dFar = m22 + 1.0f;
            final float computedNear = Math.abs(dNear) > 1.0e-6f ? (m32 / dNear) : 0.05f;
            final float computedFar = Math.abs(dFar) > 1.0e-6f ? (m32 / dFar) : 256.0f;
            if (Float.isFinite(computedNear) && computedNear > 0.001f && computedNear < 16.0f) {
                nearPlane = computedNear;
            } else {
                nearPlane = 0.05f;
            }
            if (Float.isFinite(computedFar) && computedFar > nearPlane + 1.0f && computedFar < 65536.0f) {
                farPlane = computedFar;
            } else {
                farPlane = Math.max(64.0f, mc.options.getEffectiveRenderDistance() * 16.0f * 4.0f);
            }
        }
        if (camera != null) {
            final Vec3 pos = camera.getPosition();
            camPosX = (float) pos.x;
            camPosY = (float) pos.y;
            camPosZ = (float) pos.z;
        }
        if (camera != null && !hasCapturedViewPose) {
            // Fallback before first GameRendererMixin.afterWorld call: exact inverse of MC's
            // Rx(pitch) * Ry(yaw + 180) view pose = Ry(-(yaw + 180)) * Rx(-pitch).
            final float yawRad = (float) Math.toRadians(camera.getYRot() + 180.0f);
            final float pitchRad = (float) Math.toRadians(camera.getXRot());
            final float cy = (float) Math.cos(yawRad);
            final float sy = (float) Math.sin(yawRad);
            final float cx = (float) Math.cos(pitchRad);
            final float sx = (float) Math.sin(pitchRad);
            // View = Rx(pitch) * Ry(yaw+180) => rows of View are columns of ViewToWorld:
            // row0 = (cy, 0, sy), row1 = (sx*sy, cx, -sx*cy), row2 = (-cx*sy, sx, cx*cy)
            VIEW_TO_WORLD.set(
                    cy,        0.0f,  sy,        0.0f,
                    sx * sy,   cx,   -sx * cy,   0.0f,
                   -cx * sy,   sx,    cx * cy,   0.0f,
                    0.0f,      0.0f,  0.0f,      1.0f
            );
        }
    }

    // ------------------------------------------------------------------
    // Custom Shader Registry (Phase 8.3 Hook)
    // ------------------------------------------------------------------

    @Nullable
    private static PostFxShader resolveCustomShader(final String rawId) {
        final String id = PostFxPreset.sanitizeAssetId(rawId);
        if (id.isEmpty()) {
            return null;
        }
        if (id.startsWith("builtin:")) {
            final String name = id.substring("builtin:".length());
            if (name.isEmpty()) {
                return null;
            }
            final PostFxShader cached = BUILTIN_CUSTOM_SHADERS.get(name);
            if (cached != null) {
                return cached;
            }
            if (FAILED_BUILTIN_SHADERS.contains(name)) {
                return null;
            }
            final PostFxShader loaded = PostFxShader.loadBuiltInPresetShader(name);
            if (loaded == null) {
                FAILED_BUILTIN_SHADERS.add(name);
                final String err = PostFxShader.getLastCompileError();
                CUSTOM_SHADER_ERRORS.put(id, err);
                notifyCreativeShaderError(id, err);
                return null;
            }
            BUILTIN_CUSTOM_SHADERS.put(name, loaded);
            CUSTOM_SHADER_ERRORS.remove(id);
            LAST_CHAT_REPORTED_ERRORS.remove(id);
            return loaded;
        }
        return CUSTOM_SHADERS.get(id);
    }

    public static boolean registerCustomShader(final String rawId, final String fragmentSource) {
        final String id = PostFxPreset.sanitizeAssetId(rawId);
        if (id.isEmpty()) {
            return false;
        }
        final PostFxShader compiled = PostFxShader.compileCustom(id, fragmentSource);
        if (compiled == null) {
            final String err = PostFxShader.getLastCompileError();
            FAILED_CUSTOM_SHADERS.add(id);
            CUSTOM_SHADER_ERRORS.put(id, err);
            PhysMod.LOGGER.warn("FrontMine PostFX: custom shader '{}' failed to compile ({})", id, firstErrorLine(err));
            notifyCreativeShaderError(id, err);
            return false;
        }
        final PostFxShader prev = CUSTOM_SHADERS.put(id, compiled);
        if (prev != null) {
            prev.delete();
        }
        FAILED_CUSTOM_SHADERS.remove(id);
        CUSTOM_SHADER_ERRORS.remove(id);
        LAST_CHAT_REPORTED_ERRORS.remove(id);
        return true;
    }

    public static void unregisterCustomShader(final String rawId) {
        final String id = PostFxPreset.sanitizeAssetId(rawId);
        if (id.isEmpty()) {
            return;
        }
        final PostFxShader prev = CUSTOM_SHADERS.remove(id);
        if (prev != null) {
            prev.delete();
        }
        FAILED_CUSTOM_SHADERS.remove(id);
        CUSTOM_SHADER_ERRORS.remove(id);
        LAST_CHAT_REPORTED_ERRORS.remove(id);
    }

    public static boolean hasCustomShader(final String rawId) {
        final String id = PostFxPreset.sanitizeAssetId(rawId);
        if (id.isEmpty()) {
            return false;
        }
        if (id.startsWith("builtin:")) {
            return BUILTIN_CUSTOM_SHADERS.containsKey(id.substring("builtin:".length()));
        }
        return CUSTOM_SHADERS.containsKey(id);
    }

    public static int loadedCustomShaderCount() {
        return CUSTOM_SHADERS.size() + BUILTIN_CUSTOM_SHADERS.size();
    }

    @Nullable
    public static String getCustomShaderError(final String rawId) {
        final String id = PostFxPreset.sanitizeAssetId(rawId);
        return id.isEmpty() ? null : CUSTOM_SHADER_ERRORS.get(id);
    }

    public static Map<String, String> customShaderErrors() {
        return Map.copyOf(CUSTOM_SHADER_ERRORS);
    }

    public static Map<String, String> getCustomShaderErrors() {
        return Collections.unmodifiableMap(CUSTOM_SHADER_ERRORS);
    }

    private static void notifyCreativeShaderError(final String id, @Nullable final String rawError) {
        final Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.player == null || !EditorPermissions.canUseEditor(mc.player)) {
            return;
        }
        final String firstLine = firstErrorLine(rawError);
        if (firstLine.equals(LAST_CHAT_REPORTED_ERRORS.get(id))) {
            return;
        }
        LAST_CHAT_REPORTED_ERRORS.put(id, firstLine);
        mc.player.displayClientMessage(
                Component.literal("[FrontMine PostFX] ")
                        .withStyle(ChatFormatting.LIGHT_PURPLE)
                        .append(Component.literal("Shader '" + id + "' compile error: " + firstLine)
                                .withStyle(ChatFormatting.RED)),
                false
        );
    }

    private static String firstErrorLine(@Nullable final String rawError) {
        if (rawError == null || rawError.isBlank()) {
            return "unknown GLSL error";
        }
        final String[] lines = rawError.split("\\r?\\n");
        for (final String line : lines) {
            final String trimmed = line.trim();
            if (!trimmed.isEmpty()) {
                return trimmed.length() > 180 ? trimmed.substring(0, 177) + "..." : trimmed;
            }
        }
        return "unknown GLSL error";
    }

    // ------------------------------------------------------------------
    // Resource Lifecycle (Lazy Allocation, Reload, Logout, Shutdown)
    // ------------------------------------------------------------------

    private static boolean ensureCoreResources() {
        if (shaderFailed) {
            return false;
        }
        if (uberShader != null && spatialShader != null && depthCopyShader != null
                && volumetricShader != null && envFogShader != null && fullscreenVao != 0) {
            return true;
        }
        depthCopyShader = PostFxShader.create("depth_copy.fsh");
        volumetricShader = PostFxShader.create("volumetric.fsh");
        envFogShader = PostFxShader.create("env_fog.fsh");
        uberShader = PostFxShader.create("uber.fsh");
        spatialShader = PostFxShader.create("spatial.fsh");
        if (depthCopyShader == null || volumetricShader == null || envFogShader == null
                || uberShader == null || spatialShader == null) {
            deleteCoreShaders();
            shaderFailed = true;
            return false;
        }
        if (fullscreenVao == 0) {
            fullscreenVao = LightGl.genVertexArray();
        }
        return true;
    }

    private static void handlePendingReload() {
        if (!reloadRequested) {
            return;
        }
        reloadRequested = false;
        deleteCoreShaders();
        deleteBuiltInCustomShaders();
        PostFxTextures.freeBuiltInOnly();
        shaderFailed = false;
    }

    /** Schedules built-in shader + overlay texture reload on the next active render frame (F3+T). */
    public static void requestReload() {
        reloadRequested = true;
    }

    /** Resets per-world frame state on disconnect; keeps compiled built-in shaders alive for fast rejoin. */
    public static void onLogout() {
        worldDepthCaptured = false;
        hasCapturedViewPose = false;
        lastFrameNanos = 0L;
        ACTIVE_LAYERS.clear();
        FAILED_CUSTOM_SHADERS.clear();
        CUSTOM_SHADER_ERRORS.clear();
        LAST_CHAT_REPORTED_ERRORS.clear();
        ClientVolumetricLightCollector.clear();
        PING.free();
        PONG.free();
        VOL_TARGET.free();
        DEPTH_TARGET.free();
        HAND_DEPTH_TARGET.free();
    }

    /** Frees every GL object owned by PostFX on client shutdown. */
    public static void shutdown() {
        worldDepthCaptured = false;
        hasCapturedViewPose = false;
        lastFrameNanos = 0L;
        ACTIVE_LAYERS.clear();
        ClientVolumetricLightCollector.clear();
        PING.free();
        PONG.free();
        VOL_TARGET.free();
        DEPTH_TARGET.free();
        HAND_DEPTH_TARGET.free();
        deleteCoreShaders();
        deleteBuiltInCustomShaders();
        for (final PostFxShader custom : CUSTOM_SHADERS.values()) {
            if (custom != null) {
                custom.delete();
            }
        }
        CUSTOM_SHADERS.clear();
        FAILED_CUSTOM_SHADERS.clear();
        CUSTOM_SHADER_ERRORS.clear();
        LAST_CHAT_REPORTED_ERRORS.clear();
        PostFxTextures.freeAll();
        if (fullscreenVao != 0) {
            LightGl.deleteVertexArray(fullscreenVao);
            fullscreenVao = 0;
        }
        shaderFailed = false;
        reloadRequested = false;
    }

    private static void deleteBuiltInCustomShaders() {
        for (final PostFxShader shader : BUILTIN_CUSTOM_SHADERS.values()) {
            if (shader != null) {
                shader.delete();
            }
        }
        BUILTIN_CUSTOM_SHADERS.clear();
        FAILED_BUILTIN_SHADERS.clear();
        CUSTOM_SHADER_ERRORS.keySet().removeIf(k -> k.startsWith("builtin:"));
        LAST_CHAT_REPORTED_ERRORS.keySet().removeIf(k -> k.startsWith("builtin:"));
    }

    private static void deleteCoreShaders() {
        if (depthCopyShader != null) {
            depthCopyShader.delete();
            depthCopyShader = null;
        }
        if (volumetricShader != null) {
            volumetricShader.delete();
            volumetricShader = null;
        }
        if (envFogShader != null) {
            envFogShader.delete();
            envFogShader = null;
        }
        if (uberShader != null) {
            uberShader.delete();
            uberShader = null;
        }
        if (spatialShader != null) {
            spatialShader.delete();
            spatialShader = null;
        }
    }

    private static double monotonicSeconds() {
        return ((System.nanoTime() - START_NANOS) * 1.0e-9d) % 86400.0d;
    }

    private static float clamp(final float v, final float lo, final float hi) {
        if (!Float.isFinite(v)) {
            return lo;
        }
        return Math.max(lo, Math.min(hi, v));
    }

    // ------------------------------------------------------------------
    // Internal Data Types
    // ------------------------------------------------------------------

    private record ResolvedLayer(
            PostFxPreset preset,
            int priority,
            int sourceOrder,
            float baseWeight,
            PostFxBlendMode blendMode
    ) {
    }

    private static final class EvaluatedParams {
        float layerWeight;
        PostFxBlendMode blendMode = PostFxBlendMode.OVERRIDE;
        float tintOpacity;
        float vignetteIntensity;
        float overlay0Opacity;
        float overlay1Opacity;
        float exposure;
        float saturation;
        float invertAmount;
        float blurStrength;
        boolean dofEnabled;
        float dofFocusDist;
        float dofFocusRange;
        float barrelDistortion;
        float pixelSize;
        float chromaticAberration;
        float glitchStrength;
        float waveDistortionStrength;
        float waveDistortionSpeed;
        float customParam1;
        float customParam2;
        float customParam3;
        float customParam4;

        void populate(final PostFxPreset p, final float baseWeight, final PostFxBlendMode mode, final double timeSec) {
            float master = p.masterStrength();
            this.blendMode = mode;
            this.tintOpacity = p.tintOpacity();
            this.vignetteIntensity = p.vignetteIntensity();
            final List<PostFxOverlayLayer> overlays = p.overlays();
            this.overlay0Opacity = overlays.size() >= 1 ? overlays.get(0).opacity() : 0.0f;
            this.overlay1Opacity = overlays.size() >= 2 ? overlays.get(1).opacity() : 0.0f;
            this.exposure = p.exposure();
            this.saturation = p.saturation();
            this.invertAmount = p.invertAmount();
            this.blurStrength = p.blurStrength();
            this.dofEnabled = p.dofEnabled();
            this.dofFocusDist = p.dofFocusDist();
            this.dofFocusRange = p.dofFocusRange();
            this.barrelDistortion = p.barrelDistortion();
            this.pixelSize = p.pixelSize();
            this.chromaticAberration = p.chromaticAberration();
            this.glitchStrength = p.glitchStrength();
            this.waveDistortionStrength = p.waveDistortionStrength();
            this.waveDistortionSpeed = p.waveDistortionSpeed();
            this.customParam1 = p.customParam1();
            this.customParam2 = p.customParam2();
            this.customParam3 = p.customParam3();
            this.customParam4 = p.customParam4();

            final List<PostFxModulator> mods = p.modulators();
            for (int i = 0; i < mods.size(); i++) {
                final PostFxModulator mod = mods.get(i);
                final float v = mod.evaluate(timeSec);
                switch (mod.target()) {
                    case MASTER_STRENGTH -> master = clamp(v, 0.0f, 1.0f);
                    case TINT_OPACITY -> this.tintOpacity = clamp(v, 0.0f, 1.0f);
                    case VIGNETTE_INTENSITY -> this.vignetteIntensity = clamp(v, 0.0f, 1.0f);
                    case OVERLAY_OPACITY -> {
                        final float clamped = clamp(v, 0.0f, 1.0f);
                        if (overlays.size() >= 1) {
                            this.overlay0Opacity = clamped;
                        }
                        if (overlays.size() >= 2) {
                            this.overlay1Opacity = clamped;
                        }
                    }
                    case EXPOSURE -> this.exposure = clamp(v, -4.0f, 4.0f);
                    case SATURATION -> this.saturation = clamp(v, 0.0f, 3.0f);
                    case INVERT -> this.invertAmount = clamp(v, 0.0f, 1.0f);
                    case BLUR -> this.blurStrength = clamp(v, 0.0f, 1.0f);
                    case CHROMATIC -> this.chromaticAberration = clamp(v, 0.0f, 0.05f);
                    case GLITCH -> this.glitchStrength = clamp(v, 0.0f, 1.0f);
                    case DISTORTION -> this.waveDistortionStrength = clamp(v, 0.0f, 1.0f);
                    case CUSTOM_PARAM_1 -> this.customParam1 = v;
                    case CUSTOM_PARAM_2 -> this.customParam2 = v;
                    case CUSTOM_PARAM_3 -> this.customParam3 = v;
                    case CUSTOM_PARAM_4 -> this.customParam4 = v;
                }
            }
            this.layerWeight = clamp(baseWeight * master, 0.0f, 1.0f);
        }

        boolean needsSpatialPass() {
            return this.blurStrength > 0.001f
                    || this.dofEnabled
                    || Math.abs(this.barrelDistortion) > 0.001f
                    || this.pixelSize > 1.05f
                    || this.waveDistortionStrength > 0.001f;
        }
    }

    private static final class ColorTarget {
        private final int internalFormat;
        private final int format;
        private final int type;
        private final int filter;

        int framebuffer;
        int texture;
        int width;
        int height;

        ColorTarget(final int internalFormat, final int format, final int type, final int filter) {
            this.internalFormat = internalFormat;
            this.format = format;
            this.type = type;
            this.filter = filter;
        }

        boolean ensure(final int w, final int h) {
            if (w <= 0 || h <= 0) {
                return false;
            }
            if (this.framebuffer != 0 && this.width == w && this.height == h) {
                return true;
            }
            if (this.framebuffer == 0) {
                this.framebuffer = LightGl.genFramebuffer();
                this.texture = LightGl.genTexture();
            }
            this.width = w;
            this.height = h;

            LightGl.bindTexture(0, this.texture);
            LightGl.texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, this.filter);
            LightGl.texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, this.filter);
            LightGl.texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
            LightGl.texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
            GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, this.internalFormat, w, h, 0,
                    this.format, this.type, (ByteBuffer) null);
            LightGl.bindTexture(0, 0);

            LightGl.bindFramebuffer(GL30.GL_FRAMEBUFFER, this.framebuffer);
            LightGl.attachTexture(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, this.texture);
            final int status = GL30.glCheckFramebufferStatus(GL30.GL_FRAMEBUFFER);
            if (status != GL30.GL_FRAMEBUFFER_COMPLETE) {
                PhysMod.LOGGER.error("FrontMine PostFX: framebuffer incomplete (status=0x{}, {}x{})",
                        Integer.toHexString(status), w, h);
                free();
                return false;
            }
            return true;
        }

        void free() {
            LightGl.deleteFramebuffer(this.framebuffer);
            LightGl.deleteTexture(this.texture);
            this.framebuffer = 0;
            this.texture = 0;
            this.width = 0;
            this.height = 0;
        }
    }
}
