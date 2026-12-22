package com.physmod.mixin;

import com.mojang.blaze3d.systems.RenderSystem;
import com.physmod.postfx.client.ClientAtmosphereRenderer;
import net.minecraft.client.Camera;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.FogRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Applies FrontMine's atmosphere fog color, terrain fog distances/shape, sky-tint clear color,
 * and sky-fog push-out directly at the tail of {@link FogRenderer#setupColor} and
 * {@link FogRenderer#setupFog} so Vanilla, Embeddium, Distant Horizons, and Oculus all observe
 * consistent fog uniforms and custom skyboxes are never washed out by vanilla {@code FOG_SKY}.
 */
@Mixin(value = FogRenderer.class, priority = 900)
public abstract class FogRendererMixin {

    @Shadow
    private static float fogRed;

    @Shadow
    private static float fogGreen;

    @Shadow
    private static float fogBlue;

    @Inject(method = "setupColor", at = @At("TAIL"))
    private static void frontmine$afterSetupColor(
            final Camera camera,
            final float partialTick,
            final ClientLevel level,
            final int renderDistanceChunks,
            final float bossColorModifier,
            final CallbackInfo ci
    ) {
        final float[] rgb = ClientAtmosphereRenderer.applyFogColorMixin(camera, partialTick, fogRed, fogGreen, fogBlue);
        if (rgb != null) {
            fogRed = rgb[0];
            fogGreen = rgb[1];
            fogBlue = rgb[2];
            RenderSystem.clearColor(fogRed, fogGreen, fogBlue, 0.0f);
            RenderSystem.setShaderFogColor(fogRed, fogGreen, fogBlue);
        }
    }

    @Inject(method = "setupFog", at = @At("TAIL"))
    private static void frontmine$afterSetupFog(
            final Camera camera,
            final FogRenderer.FogMode fogMode,
            final float farPlaneDistance,
            final boolean nearFog,
            final float partialTick,
            final CallbackInfo ci
    ) {
        ClientAtmosphereRenderer.applyFogDistancesMixin(camera, fogMode);
    }
}
