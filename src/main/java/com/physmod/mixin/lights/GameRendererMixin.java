package com.physmod.mixin.lights;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.physmod.client.gizmo.ClientGizmoHook;
import com.physmod.lights.client.LightRenderer;
import net.minecraft.client.Camera;
import net.minecraft.client.renderer.GameRenderer;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Hooks the deferred custom light pass and 3D gizmo camera capture around the world and first-person
 * hand passes using only standard SpongePowered Mixin {@code @Inject} hooks (zero MixinExtras).
 *
 * <p><b>B1 fix:</b> Forge 1.20.1's {@code RenderLevelStageEvent.Stage.AFTER_LEVEL} passes the local
 * projection {@code PoseStack} rather than the view-rotation parameter {@code pMatrixStack}.
 * Injecting right after {@code LevelRenderer.renderLevel} inside {@code GameRenderer.renderLevel}
 * gives direct access to the TRUE camera view-rotation {@code poseStack} parameter alongside
 * {@code RenderSystem.getProjectionMatrix()} before {@code renderItemInHand} clears depth.
 */
@Mixin(GameRenderer.class)
public abstract class GameRendererMixin {

    @Shadow
    @Final
    private Camera mainCamera;

    @Inject(method = "renderLevel", at = @At("HEAD"))
    private void frontmine$beginFrame(final float partialTicks, final long finishTimeNano, final PoseStack poseStack, final CallbackInfo ci) {
        LightRenderer.beginFrame(this.mainCamera, partialTicks);
    }

    @Inject(
            method = "renderLevel",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/LevelRenderer;renderLevel(Lcom/mojang/blaze3d/vertex/PoseStack;FJZLnet/minecraft/client/Camera;Lnet/minecraft/client/renderer/GameRenderer;Lnet/minecraft/client/renderer/LightTexture;Lorg/joml/Matrix4f;)V",
                    shift = At.Shift.AFTER
            )
    )
    private void frontmine$afterWorld(final float partialTicks, final long finishTimeNano, final PoseStack poseStack, final CallbackInfo ci) {
        final Matrix4f projection = RenderSystem.getProjectionMatrix();
        ClientGizmoHook.capture(poseStack, projection, this.mainCamera.getPosition());
        LightRenderer.afterWorld(poseStack, projection);
        com.physmod.postfx.client.PostFxRenderer.captureViewRotation(poseStack.last().pose());
    }

    @Inject(method = "renderItemInHand", at = @At("HEAD"))
    private void frontmine$beforeHand(final PoseStack poseStack, final Camera camera, final float partialTicks, final CallbackInfo ci) {
        LightRenderer.beforeHand();
        com.physmod.postfx.client.PostFxRenderer.beforeHand();
    }

    @Inject(method = "renderLevel", at = @At("RETURN"))
    private void frontmine$afterHand(final float partialTicks, final long finishTimeNano, final PoseStack poseStack, final CallbackInfo ci) {
        LightRenderer.afterHand(RenderSystem.getProjectionMatrix());
        com.physmod.postfx.client.PostFxRenderer.renderBelowUi();
    }
}
