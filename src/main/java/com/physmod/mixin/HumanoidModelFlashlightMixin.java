package com.physmod.mixin;

import com.physmod.lights.item.FlashlightItem;
import com.physmod.nvg.BinocularsItem;
import com.physmod.nvg.client.ClientBinocularsManager;
import net.minecraft.client.model.HumanoidModel;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Client-only Mixin adjusting humanoid 3rd-person arm poses for FrontMine tactical equipment:
 * <ul>
 *   <li>Raises both arms inward to eye level in a two-handed glassing stance whenever an entity is
 *       holding {@link BinocularsItem} and {@link ClientBinocularsManager#isPlayerUsingBinoculars}
 *       is {@code true}.</li>
 *   <li>Forces neutral arms when a lingering binoculars {@code usingItem} remains after a non-RMB
 *       exit (no glassing), suppressing the vanilla SPYGLASS pose.</li>
 *   <li>Raises and aims any arm holding a {@link FlashlightItem} or flare gun along the entity's
 *       head pitch and yaw.</li>
 * </ul>
 *
 * <p>Because {@code PlayerModel#setupAnim} invokes {@code super.setupAnim(...)} before copying
 * {@code leftArm}/{@code rightArm} into {@code leftSleeve}/{@code rightSleeve}, injecting at
 * {@code TAIL} of {@link HumanoidModel#setupAnim} automatically keeps player jacket sleeves aligned.
 */
@Mixin(HumanoidModel.class)
public abstract class HumanoidModelFlashlightMixin {

    @Shadow
    public ModelPart head;

    @Shadow
    public ModelPart rightArm;

    @Shadow
    public ModelPart leftArm;

    @Shadow
    public HumanoidModel.ArmPose rightArmPose;

    @Shadow
    public HumanoidModel.ArmPose leftArmPose;

    @Inject(
            method = "setupAnim(Lnet/minecraft/world/entity/LivingEntity;FFFFF)V",
            at = @At("TAIL")
    )
    private void frontmine$aimFlashlightArms(
            final LivingEntity entity,
            final float limbSwing,
            final float limbSwingAmount,
            final float ageInTicks,
            final float netHeadYaw,
            final float headPitch,
            final CallbackInfo ci
    ) {
        if (entity == null || entity.isVisuallySwimming() || entity.isFallFlying() || entity.isSleeping()) {
            return;
        }

        // Two-handed binocular glassing pose (both arms raised inward to eye level)
        if (BinocularsItem.isHoldingBinoculars(entity)
                && ClientBinocularsManager.isPlayerUsingBinoculars(entity)) {
            final float headPitchRad = Mth.clamp(this.head.xRot, -1.25f, 1.25f);
            this.rightArm.xRot = headPitchRad - 1.55f;
            this.rightArm.yRot = this.head.yRot - 0.42f;
            this.rightArm.zRot = 0.0f;

            this.leftArm.xRot = headPitchRad - 1.55f;
            this.leftArm.yRot = this.head.yRot + 0.42f;
            this.leftArm.zRot = 0.0f;
            return;
        }

        // M-1 (v0.1.43 audit): a lingering server-side usingItem on binoculars (after a non-RMB exit
        // while RMB is still held) must NOT show the vanilla SPYGLASS arm pose when not glassing.
        // Force neutral arms; the glassing pose above is driven by the synced view flag instead.
        if (BinocularsItem.isHoldingBinoculars(entity)
                && !ClientBinocularsManager.isPlayerUsingBinoculars(entity)
                && entity.isUsingItem()
                && entity.getUseItem().getItem() instanceof BinocularsItem) {
            this.rightArm.xRot = 0.0f;
            this.rightArm.yRot = 0.0f;
            this.rightArm.zRot = 0.0f;
            this.leftArm.xRot = 0.0f;
            this.leftArm.yRot = 0.0f;
            this.leftArm.zRot = 0.0f;
            return;
        }

        final ItemStack mainStack = entity.getMainHandItem();
        final ItemStack offStack = entity.getOffhandItem();
        final boolean mainFlashlight = mainStack.getItem() instanceof FlashlightItem
                || com.physmod.flare.FlareGunItem.isFlareGun(mainStack);
        final boolean offFlashlight = offStack.getItem() instanceof FlashlightItem
                || com.physmod.flare.FlareGunItem.isFlareGun(offStack);
        if (!mainFlashlight && !offFlashlight) {
            return;
        }

        final boolean mainIsRight = entity.getMainArm() == HumanoidArm.RIGHT;
        final boolean rightHasFlashlight = mainIsRight ? mainFlashlight : offFlashlight;
        final boolean leftHasFlashlight = mainIsRight ? offFlashlight : mainFlashlight;

        if (this.rightArmPose == HumanoidModel.ArmPose.BOW_AND_ARROW
                || this.rightArmPose == HumanoidModel.ArmPose.CROSSBOW_HOLD
                || this.rightArmPose == HumanoidModel.ArmPose.CROSSBOW_CHARGE
                || this.rightArmPose == HumanoidModel.ArmPose.SPYGLASS
                || this.leftArmPose == HumanoidModel.ArmPose.BOW_AND_ARROW
                || this.leftArmPose == HumanoidModel.ArmPose.CROSSBOW_HOLD
                || this.leftArmPose == HumanoidModel.ArmPose.CROSSBOW_CHARGE
                || this.leftArmPose == HumanoidModel.ArmPose.SPYGLASS) {
            return;
        }
        final boolean swinging = entity.attackAnim > 0.0f;
        final boolean swingRight = swinging && ((entity.swingingArm == InteractionHand.MAIN_HAND) == mainIsRight);
        final boolean swingLeft = swinging && ((entity.swingingArm == InteractionHand.MAIN_HAND) != mainIsRight);

        final boolean usingItem = entity.isUsingItem();
        final InteractionHand usedHand = entity.getUsedItemHand();
        final boolean usingRight = usingItem && ((usedHand == InteractionHand.MAIN_HAND) == mainIsRight);
        final boolean usingLeft = usingItem && ((usedHand == InteractionHand.MAIN_HAND) != mainIsRight);

        if (rightHasFlashlight && !usingRight && !swingRight) {
            this.rightArm.xRot = this.head.xRot - ((float) Math.PI / 2.0f) + 0.14f;
            this.rightArm.yRot = this.head.yRot - 0.06f;
            this.rightArm.zRot = 0.0f;
        }
        if (leftHasFlashlight && !usingLeft && !swingLeft) {
            this.leftArm.xRot = this.head.xRot - ((float) Math.PI / 2.0f) + 0.14f;
            this.leftArm.yRot = this.head.yRot + 0.06f;
            this.leftArm.zRot = 0.0f;
        }
    }
}
