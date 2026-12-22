package com.physmod.mixin.lights;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.physmod.lights.client.HandLensCapture;
import com.physmod.lights.client.LightShaderCompat;
import com.physmod.lights.item.FlashlightItem;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.ItemInHandRenderer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix3f;
import org.joml.Vector3f;
import org.joml.Vector4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Client-only capture of the REAL rendered flashlight front-lens world transform.
 *
 * <p>Injects at HEAD of {@link ItemInHandRenderer#renderItem}, which (for third-person hands) is
 * called from {@code ItemInHandLayer.renderArmWithItem} AFTER the arm pose + vanilla hand offset
 * have been applied to the {@code PoseStack}, but BEFORE the item's JSON display transform. We
 * replicate exactly what {@code ItemRenderer.render} does next — apply the baked model's
 * {@code ItemTransform} for this display context, then translate {@code (-0.5, -0.5, -0.5)} — on a
 * pushed pose, and sample the front-lens vertex in the model's {@code [0,1]} item space
 * {@code (0.5, 0.5, 0.1546875)} (model pixels {@code (8, 8, 2.475)} / 16). Because the pose already
 * includes the {@code (-0.5)} centering, the lens must be sampled in pre-centering model coordinates;
 * sampling the already-centered offset {@code (0, 0, -0.3453125)} here would double-center and sink
 * the captured lens ~0.7 blocks below/forward of the real lens.
 *
 * <p>At this point the {@code PoseStack} maps model-local space to <strong>view space</strong>: the
 * level-render pose stack already carries the camera rotation (roll/pitch/yaw) and
 * {@code EntityRenderDispatcher} translates by {@code entityPos - cameraPos}, so a sampled point is
 * camera-rotated with the camera at the origin. To recover the true world lens position we FIRST
 * un-rotate the sampled view-space point/direction by the inverse view rotation
 * ({@link RenderSystem#getInverseViewRotationMatrix()}, set from the level-render pose each frame),
 * yielding camera-relative world axes, and only THEN add the main camera position. The barrel
 * forward is the model {@code -Z} axis transformed the same way. Both are stored in
 * {@link HandLensCapture} keyed by entity id + hand for the beacon renderer to consume later in the
 * same frame. (Skipping the un-rotation double-applies the camera rotation in the beacon and
 * detaches the glare from the lens.)
 *
 * <p>Only third-person hand renders are captured (first-person local beacons are skipped anyway,
 * and first-person hand poses live in view space, not world space). Shadow passes are ignored.
 */
@Mixin(ItemInHandRenderer.class)
public abstract class ItemInHandRendererLensCaptureMixin {

    /**
     * front_lens center in the baked model's {@code [0,1]} item space: model pixels {@code (8, 8, 2.475)}
     * divided by 16. This is the lens vertex position <em>before</em> the render's
     * {@code (-0.5, -0.5, -0.5)} centering translate, so it must be sampled through the FULL render pose
     * (display transform + centering). Sampling the already-centered offset {@code (0, 0, -0.3453125)}
     * on top of the {@code translate(-0.5)} double-centers and drops the lens ~0.7 blocks below/forward.
     */
    private static final float FRONTMINE$LENS_MODEL_X = 0.5f;        // 8 / 16
    private static final float FRONTMINE$LENS_MODEL_Y = 0.5f;        // 8 / 16
    private static final float FRONTMINE$LENS_MODEL_Z = 0.1546875f;  // 2.475 / 16

    private static final Vector4f FRONTMINE$TMP_POS = new Vector4f();
    private static final Vector4f FRONTMINE$TMP_DIR = new Vector4f();
    private static final Vector3f FRONTMINE$TMP_POS3 = new Vector3f();
    private static final Vector3f FRONTMINE$TMP_DIR3 = new Vector3f();

    @Inject(
            method = "renderItem(Lnet/minecraft/world/entity/LivingEntity;Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/item/ItemDisplayContext;ZLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;I)V",
            at = @At("HEAD")
    )
    private void frontmine$captureFlashlightLens(
            final LivingEntity entity,
            final ItemStack stack,
            final ItemDisplayContext transformType,
            final boolean leftHand,
            final PoseStack poseStack,
            final MultiBufferSource buffer,
            final int packedLight,
            final CallbackInfo ci
    ) {
        if (entity == null || stack.isEmpty() || !(stack.getItem() instanceof FlashlightItem)) {
            return;
        }
        if (transformType != ItemDisplayContext.THIRD_PERSON_RIGHT_HAND
                && transformType != ItemDisplayContext.THIRD_PERSON_LEFT_HAND) {
            return;
        }
        if (LightShaderCompat.isRenderingShadowPass()) {
            return;
        }
        final Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.gameRenderer == null) {
            return;
        }

        poseStack.pushPose();
        try {
            // Mirror ItemRenderer.render / ForgeHooksClient.handleCameraTransforms exactly.
            final BakedModel model = mc.getItemRenderer().getModel(stack, mc.level, entity, entity.getId());
            model.getTransforms().getTransform(transformType).apply(leftHand, poseStack);
            poseStack.translate(-0.5F, -0.5F, -0.5F);

            final var pose = poseStack.last().pose();
            // Sample the lens vertex in [0,1] model space through the exact render pose (display
            // transform + (-0.5) centering). This is precisely where the front_lens quad is drawn.
            FRONTMINE$TMP_POS.set(FRONTMINE$LENS_MODEL_X, FRONTMINE$LENS_MODEL_Y, FRONTMINE$LENS_MODEL_Z, 1.0f).mul(pose);
            FRONTMINE$TMP_DIR.set(0.0f, 0.0f, -1.0f, 0.0f).mul(pose);

            // The pose maps model-local into VIEW space (the level-render pose stack already carries
            // the camera rotation). Un-rotate back to camera-relative WORLD axes before adding the
            // camera position; otherwise the beacon re-applies the camera rotation and the glare
            // floats off the lens (the old double-rotation bug).
            final Matrix3f invViewRot = RenderSystem.getInverseViewRotationMatrix();
            FRONTMINE$TMP_POS3.set(FRONTMINE$TMP_POS.x(), FRONTMINE$TMP_POS.y(), FRONTMINE$TMP_POS.z());
            invViewRot.transform(FRONTMINE$TMP_POS3);
            FRONTMINE$TMP_DIR3.set(FRONTMINE$TMP_DIR.x(), FRONTMINE$TMP_DIR.y(), FRONTMINE$TMP_DIR.z());
            invViewRot.transform(FRONTMINE$TMP_DIR3);

            final double dirX = FRONTMINE$TMP_DIR3.x();
            final double dirY = FRONTMINE$TMP_DIR3.y();
            final double dirZ = FRONTMINE$TMP_DIR3.z();
            final double dirLen = Math.sqrt(dirX * dirX + dirY * dirY + dirZ * dirZ);
            if (dirLen < 1.0e-6d) {
                return;
            }

            final Vec3 cam = mc.gameRenderer.getMainCamera().getPosition();
            final Vec3 worldPos = new Vec3(
                    cam.x + FRONTMINE$TMP_POS3.x(),
                    cam.y + FRONTMINE$TMP_POS3.y(),
                    cam.z + FRONTMINE$TMP_POS3.z()
            );
            final Vec3 worldForward = new Vec3(dirX / dirLen, dirY / dirLen, dirZ / dirLen);

            final HumanoidArm arm = transformType == ItemDisplayContext.THIRD_PERSON_RIGHT_HAND
                    ? HumanoidArm.RIGHT : HumanoidArm.LEFT;
            final boolean offhand = arm != entity.getMainArm();
            HandLensCapture.put(entity.getId(), offhand, worldPos, worldForward);
        } finally {
            poseStack.popPose();
        }
    }
}