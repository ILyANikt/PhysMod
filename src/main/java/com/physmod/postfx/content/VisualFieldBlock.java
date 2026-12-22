package com.physmod.postfx.content;

import com.physmod.postfx.data.VisualFieldSavedData;
import com.physmod.postfx.network.PostFxNetwork;
import com.physmod.postfx.network.S2COpenVisualFieldPacket;
import com.physmod.postfx.play.PostFxServerEngine;
import com.physmod.util.EditorPermissions;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BaseEntityBlock;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.MapColor;
import net.minecraft.world.phys.BlockHitResult;
import org.jetbrains.annotations.Nullable;

/**
 * Visual Field anchor block ({@code frontmine:visual_field}): defines a CSG region that applies a
 * configured {@link com.physmod.postfx.model.PostFxPreset} to non-excluded players standing inside.
 *
 * <p>Strictly Creative-only interaction ({@link EditorPermissions#canUseEditor}). Non-Creative
 * players receive {@link InteractionResult#PASS} (complete no-op).
 */
public class VisualFieldBlock extends BaseEntityBlock {

    public VisualFieldBlock() {
        super(Properties.of()
                .mapColor(MapColor.COLOR_PURPLE)
                .strength(2.0F, 6.0F)
                .sound(SoundType.AMETHYST)
                .requiresCorrectToolForDrops());
    }

    @Override
    public RenderShape getRenderShape(final BlockState state) {
        return RenderShape.MODEL;
    }

    @Nullable
    @Override
    public BlockEntity newBlockEntity(final BlockPos pos, final BlockState state) {
        return new VisualFieldBlockEntity(pos, state);
    }

    /** Sends the open-editor packet for this Visual Field (caller must already verify Creative). */
    public static void openEditor(final ServerPlayer player, final VisualFieldBlockEntity be) {
        PostFxNetwork.sendToPlayer(player, new S2COpenVisualFieldPacket(
                be.getBlockPos(),
                be.getConfig(),
                be.getZoneSet().size()
        ));
    }

    @Override
    public InteractionResult use(final BlockState state, final Level level, final BlockPos pos,
                                 final Player player, final InteractionHand hand, final BlockHitResult hit) {
        if (!EditorPermissions.canUseEditor(player)) {
            return InteractionResult.PASS;
        }
        if (level.isClientSide()) {
            return InteractionResult.SUCCESS;
        }
        if (player instanceof ServerPlayer serverPlayer
                && level.getBlockEntity(pos) instanceof VisualFieldBlockEntity be) {
            openEditor(serverPlayer, be);
        }
        return InteractionResult.CONSUME;
    }

    @Override
    public void onRemove(final BlockState state, final Level level, final BlockPos pos,
                         final BlockState newState, final boolean isMoving) {
        if (!state.is(newState.getBlock()) && level instanceof ServerLevel sl) {
            VisualFieldSavedData.remove(sl, pos);
            PostFxServerEngine.invalidateAll();
        }
        super.onRemove(state, level, pos, newState, isMoving);
    }
}
