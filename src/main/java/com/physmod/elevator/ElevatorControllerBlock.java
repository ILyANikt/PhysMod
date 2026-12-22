package com.physmod.elevator;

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
import net.minecraft.world.level.block.entity.BlockEntityTicker;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.MapColor;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraftforge.network.NetworkHooks;
import org.jetbrains.annotations.Nullable;

/**
 * Native elevator controller block (B2, batch-2): placed once at the base of an elevator shaft by the
 * mapgen auto-bind (or manually via {@code /fm mapgen elevator bind}). Its top surface is the lowest
 * floor stop. Right-click opens the floor-call GUI for ANY player (riding is gameplay, not editing);
 * the server tick drives the cabin. Breaking it discards the cabin and unbinds the shaft.
 *
 * <p>Dedicated-server safe: the only client-facing code path is the vanilla {@code openScreen} hop.
 */
public class ElevatorControllerBlock extends BaseEntityBlock {

    public ElevatorControllerBlock() {
        super(Properties.of()
                .mapColor(MapColor.METAL)
                .strength(3.0f, 6.0f)
                .sound(SoundType.METAL));
    }

    @Override
    public RenderShape getRenderShape(final BlockState state) {
        return RenderShape.MODEL;
    }

    @Nullable
    @Override
    public BlockEntity newBlockEntity(final BlockPos pos, final BlockState state) {
        return new ElevatorControllerBlockEntity(pos, state);
    }

    @Nullable
    @Override
    public <T extends BlockEntity> BlockEntityTicker<T> getTicker(final Level level, final BlockState state,
                                                                  final BlockEntityType<T> type) {
        if (level.isClientSide()) {
            return null; // server-authoritative: no client cabin physics
        }
        return createTickerHelper(type, ElevatorRegistry.CONTROLLER_BE.get(),
                ElevatorControllerBlockEntity::serverTick);
    }

    @Override
    public InteractionResult use(final BlockState state, final Level level, final BlockPos pos,
                                 final Player player, final InteractionHand hand, final BlockHitResult hit) {
        if (level.isClientSide()) {
            return InteractionResult.SUCCESS;
        }
        if (player instanceof ServerPlayer serverPlayer
                && level.getBlockEntity(pos) instanceof ElevatorControllerBlockEntity be) {
            NetworkHooks.openScreen(serverPlayer, be, buf -> {
                buf.writeBlockPos(pos);
                final var floors = be.getFloors();
                buf.writeVarInt(floors.size());
                for (final int y : floors) {
                    buf.writeVarInt(y);
                }
                buf.writeInt((int) Math.round(be.getCabinY() * 100.0d));
                buf.writeVarInt(be.getTargetFloor());
                buf.writeBoolean(be.isMoving());
            });
            return InteractionResult.CONSUME;
        }
        return InteractionResult.PASS;
    }

    @Override
    public void onRemove(final BlockState state, final Level level, final BlockPos pos,
                         final BlockState newState, final boolean isMoving) {
        if (!state.is(newState.getBlock()) && level instanceof ServerLevel sl) {
            ElevatorBinder.onControllerRemoved(sl, pos);
        }
        super.onRemove(state, level, pos, newState, isMoving);
    }
}