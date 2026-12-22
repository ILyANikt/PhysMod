package com.physmod.elevator.client;

import com.mojang.blaze3d.vertex.PoseStack;
import com.physmod.elevator.ElevatorCabinEntity;
import com.physmod.elevator.ElevatorLogic;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.EntityRendererProvider;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.level.block.Blocks;

/**
 * Cabin platform visual (CLIENT-only): a scaled iron-block slab rendered through the vanilla block
 * renderer (same technique as the falling-block renderer) — no custom entity texture required. The
 * footprint follows the shaft column size synced via entity data; position interpolation is handled
 * by the vanilla entity tracker (update interval 1).
 */
public class ElevatorCabinRenderer extends EntityRenderer<ElevatorCabinEntity> {

    public ElevatorCabinRenderer(final EntityRendererProvider.Context context) {
        super(context);
    }

    @Override
    public void render(final ElevatorCabinEntity entity, final float entityYaw, final float partialTick,
                       final PoseStack poseStack, final MultiBufferSource buffer, final int packedLight) {
        poseStack.pushPose();
        // The dispatcher already translated to the interpolated entity position (bottom-center).
        poseStack.scale(entity.getSizeX(), (float) ElevatorLogic.CABIN_HEIGHT, entity.getSizeZ());
        poseStack.translate(-0.5d, 0.0d, -0.5d);
        net.minecraft.client.Minecraft.getInstance().getBlockRenderer().renderSingleBlock(
                Blocks.IRON_BLOCK.defaultBlockState(), poseStack, buffer, packedLight, OverlayTexture.NO_OVERLAY);
        poseStack.popPose();
        super.render(entity, entityYaw, partialTick, poseStack, buffer, packedLight);
    }

    @Override
    public ResourceLocation getTextureLocation(final ElevatorCabinEntity entity) {
        return InventoryMenu.BLOCK_ATLAS;
    }
}