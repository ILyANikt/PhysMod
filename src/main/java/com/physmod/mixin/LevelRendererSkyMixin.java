package com.physmod.mixin;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.physmod.postfx.client.AstroSkyRenderer;
import com.physmod.postfx.client.SkyDomeRenderer;
import net.minecraft.client.Camera;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.LevelRenderer;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Injects FrontMine's sky gradient dome, equirectangular skybox dome, and realistic astronomical
 * night sky directly inside {@link LevelRenderer#renderSky} and {@link LevelRenderer#renderEndSky}.
 *
 * <p>Drawing inside {@code renderSky} with vanilla {@code GameRenderer::getPositionColorShader} /
 * {@code getPositionTexColorShader} and {@code frontmine:astro_moon} ensures custom skies sit
 * strictly behind clouds, terrain, water, Distant Horizons LODs, and particles, while preserving
 * native daytime sky &amp; weather and staying conflict-free with Embeddium/Oculus.</p>
 */
@Mixin(value = LevelRenderer.class, priority = 900)
public abstract class LevelRendererSkyMixin {

    @Unique
    private boolean frontmine$endSkyRendered;
    @Unique
    private boolean frontmine$suppressedCelestials;

    @Inject(
            method = "renderSky(Lcom/mojang/blaze3d/vertex/PoseStack;Lorg/joml/Matrix4f;FLnet/minecraft/client/Camera;ZLjava/lang/Runnable;)V",
            at = @At("HEAD")
    )
    private void frontmine$beforeRenderSky(
            final PoseStack poseStack,
            final Matrix4f projectionMatrix,
            final float partialTick,
            final Camera camera,
            final boolean isFoggy,
            final Runnable skyFogSetup,
            final CallbackInfo ci
    ) {
        this.frontmine$endSkyRendered = false;
        this.frontmine$suppressedCelestials = false;
    }

    /**
     * Suppresses vanilla's blocky square Sun and Moon quads cleanly (alpha = 0 under additive blend)
     * when {@link AstroSkyRenderer} is active, targeting {@code SUN_LOCATION} directly so higher-priority
     * mods injecting {@code setShaderTexture} earlier are unaffected.
     */
    @Inject(
            method = "renderSky(Lcom/mojang/blaze3d/vertex/PoseStack;Lorg/joml/Matrix4f;FLnet/minecraft/client/Camera;ZLjava/lang/Runnable;)V",
            at = @At(
                    value = "FIELD",
                    target = "Lnet/minecraft/client/renderer/LevelRenderer;SUN_LOCATION:Lnet/minecraft/resources/ResourceLocation;",
                    shift = At.Shift.BEFORE
            ),
            require = 0
    )
    private void frontmine$suppressVanillaSunMoon(
            final PoseStack poseStack,
            final Matrix4f projectionMatrix,
            final float partialTick,
            final Camera camera,
            final boolean isFoggy,
            final Runnable skyFogSetup,
            final CallbackInfo ci
    ) {
        if (!isFoggy && AstroSkyRenderer.isActive(camera)) {
            RenderSystem.setShaderColor(0.0f, 0.0f, 0.0f, 0.0f);
            this.frontmine$suppressedCelestials = true;
        }
    }

    /**
     * Restores {@code setShaderColor(1,1,1,1)} immediately after vanilla's Moon draw and before
     * stars / {@code darkBuffer} / other sky mods, and suppresses vanilla's blocky white star dots.
     */
    @Redirect(
            method = "renderSky(Lcom/mojang/blaze3d/vertex/PoseStack;Lorg/joml/Matrix4f;FLnet/minecraft/client/Camera;ZLjava/lang/Runnable;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/multiplayer/ClientLevel;getStarBrightness(F)F"
            ),
            require = 0
    )
    private float frontmine$redirectStarBrightness(final ClientLevel level, final float partialTick) {
        if (this.frontmine$suppressedCelestials) {
            RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
            this.frontmine$suppressedCelestials = false;
            return 0.0f;
        }
        if (AstroSkyRenderer.isActive(null)) {
            return 0.0f;
        }
        return level.getStarBrightness(partialTick);
    }

    @Inject(
            method = "renderSky(Lcom/mojang/blaze3d/vertex/PoseStack;Lorg/joml/Matrix4f;FLnet/minecraft/client/Camera;ZLjava/lang/Runnable;)V",
            at = @At("RETURN")
    )
    private void frontmine$afterRenderSky(
            final PoseStack poseStack,
            final Matrix4f projectionMatrix,
            final float partialTick,
            final Camera camera,
            final boolean isFoggy,
            final Runnable skyFogSetup,
            final CallbackInfo ci
    ) {
        if (this.frontmine$suppressedCelestials) {
            RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
            this.frontmine$suppressedCelestials = false;
        }
        if (this.frontmine$endSkyRendered) {
            this.frontmine$endSkyRendered = false;
            return;
        }
        SkyDomeRenderer.renderInSkyPass(poseStack, projectionMatrix, partialTick, camera);
        if (!isFoggy) {
            AstroSkyRenderer.render(poseStack, projectionMatrix, partialTick, camera);
        }
    }

    @Inject(
            method = "renderEndSky(Lcom/mojang/blaze3d/vertex/PoseStack;)V",
            at = @At("RETURN")
    )
    private void frontmine$afterRenderEndSky(final PoseStack poseStack, final CallbackInfo ci) {
        this.frontmine$endSkyRendered = true;
        SkyDomeRenderer.renderInEndSky(poseStack);
    }
}
