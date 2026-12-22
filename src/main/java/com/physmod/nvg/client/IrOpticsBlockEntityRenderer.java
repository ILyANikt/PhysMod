package com.physmod.nvg.client;

import com.mojang.blaze3d.vertex.PoseStack;
import com.physmod.nvg.IrOpticsBlockEntity;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.Sheets;
import net.minecraft.client.renderer.block.BlockRenderDispatcher;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer;
import net.minecraft.client.renderer.blockentity.BlockEntityRendererProvider;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.client.model.data.ModelData;

/**
 * Dynamic block-entity renderer for {@link com.physmod.nvg.IrOpticsBlock} ({@code frontmine:ir_optics}).
 *
 * <p>Renders the standard 4-way baked block model identically to a normal static block (including
 * on moving/rotating VS2 ships), except it completely suppresses rendering of the specific optics
 * block the local player is currently looking through so the housing never clips the viewport.</p>
 */
public final class IrOpticsBlockEntityRenderer implements BlockEntityRenderer<IrOpticsBlockEntity> {

    public IrOpticsBlockEntityRenderer(final BlockEntityRendererProvider.Context context) {
    }

    @Override
    public void render(
            final IrOpticsBlockEntity be,
            final float partialTick,
            final PoseStack poseStack,
            final MultiBufferSource bufferSource,
            final int packedLight,
            final int packedOverlay
    ) {
        if (ClientNvgManager.isViewingOpticsAt(be.getBlockPos())) {
            return;
        }
        final BlockState state = be.getBlockState();
        final BlockRenderDispatcher blockRenderer = Minecraft.getInstance().getBlockRenderer();
        final BakedModel model = blockRenderer.getBlockModel(state);
        poseStack.pushPose();
        try {
            blockRenderer.getModelRenderer().renderModel(
                    poseStack.last(),
                    bufferSource.getBuffer(Sheets.cutoutBlockSheet()),
                    state,
                    model,
                    1.0f, 1.0f, 1.0f,
                    packedLight,
                    packedOverlay,
                    ModelData.EMPTY,
                    null
            );
        } finally {
            poseStack.popPose();
        }
    }

    @Override
    public int getViewDistance() {
        return 128;
    }
}
