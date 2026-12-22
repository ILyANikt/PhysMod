package com.physmod.mixin.nvg;

import com.physmod.nvg.client.ClientNvgManager;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.entity.LivingEntityRenderer;
import net.minecraft.world.entity.LivingEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/**
 * Client-only Mixin delivering universal FLIR Thermal Vision entity highlighting for players,
 * vanilla mobs, armor, held items, and modded {@link LivingEntity} renderers.
 *
 * <p>When {@link ClientNvgManager#isThermalActive()} is {@code true}, forces
 * {@link LightTexture#FULL_BRIGHT} and delegates {@link MultiBufferSource} wrapping to
 * {@link ClientNvgManager#wrapThermalBuffer} (kept outside the mixin package). Strictly
 * depth-tested and occluded by solid walls/blocks, with zero overhead when thermal vision is off.</p>
 */
@Mixin(LivingEntityRenderer.class)
public abstract class ThermalEntityRenderMixin {

    @ModifyVariable(
            method = "render(Lnet/minecraft/world/entity/LivingEntity;FFLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;I)V",
            at = @At("HEAD"),
            argsOnly = true,
            index = 6
    )
    private int frontmine$thermalPackedLight(final int packedLight, final LivingEntity entity) {
        if (entity != null && !entity.isSpectator() && ClientNvgManager.isThermalActive()) {
            return LightTexture.FULL_BRIGHT;
        }
        return packedLight;
    }

    @ModifyVariable(
            method = "render(Lnet/minecraft/world/entity/LivingEntity;FFLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;I)V",
            at = @At("HEAD"),
            argsOnly = true,
            index = 5
    )
    private MultiBufferSource frontmine$thermalBufferSource(final MultiBufferSource buffer, final LivingEntity entity) {
        return ClientNvgManager.wrapThermalBuffer(buffer, entity);
    }
}
