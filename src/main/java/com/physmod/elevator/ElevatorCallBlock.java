package com.physmod.elevator;

import com.physmod.elevator.network.ElevatorNetwork;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BaseEntityBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityTicker;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.MapColor;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jetbrains.annotations.Nullable;

/**
 * Per-floor elevator call button (B2, batch-2): a small no-collision block at a shaft floor exit.
 * Right-click (any player, server-validated, rate-limited) calls the cabin to THIS floor — the
 * "usable from any floor" interaction. The linked controller is resolved server-side from the BE.
 */
public class ElevatorCallBlock extends BaseEntityBlock {

    private static final VoxelShape SHAPE = Block.box(6.0d, 6.0d, 6.0d, 10.0d, 10.0d, 10.0d);

    public ElevatorCallBlock() {
        super(Properties.of()
                .mapColor(MapColor.METAL)
                .strength(2.0f, 6.0f)
                .sound(SoundType.METAL)
                .noCollission()); // 1.20.1 mojmap spelling
    }

    @Override
    public VoxelShape getShape(final BlockState state, final BlockGetter level, final BlockPos pos,
                               final CollisionContext context) {
        return SHAPE;
    }

    @Override
    public RenderShape getRenderShape(final BlockState state) {
        return RenderShape.MODEL;
    }

    @Nullable
    @Override
    public BlockEntity newBlockEntity(final BlockPos pos, final BlockState state) {
        return new ElevatorCallBlockEntity(pos, state);
    }

    /**
     * L-1 (v0.1.54 audit): a call point whose controller is gone (e.g. removed while this chunk was
     * unloaded) self-removes once loaded, instead of lingering as a dead "no_controller" button.
     * Server-only, throttled to every 40 ticks; never removes while the controller chunk is unloaded.
     */
    @Nullable
    @Override
    public <T extends BlockEntity> BlockEntityTicker<T> getTicker(final Level level, final BlockState state,
                                                                  final BlockEntityType<T> type) {
        if (level.isClientSide()) {
            return null;
        }
        return createTickerHelper(type, ElevatorRegistry.CALL_BE.get(), (lvl, pos, st, be) -> {
            if (lvl.getGameTime() % 40L != 0L) {
                return;
            }
            final BlockPos cp = be.getControllerPos();
            if (cp.equals(BlockPos.ZERO) || !lvl.isLoaded(cp)) {
                return;
            }
            if (!(lvl.getBlockEntity(cp) instanceof ElevatorControllerBlockEntity)) {
                lvl.removeBlock(pos, false);
            }
        });
    }

    @Override
    public InteractionResult use(final BlockState state, final Level level, final BlockPos pos,
                                 final Player player, final InteractionHand hand, final BlockHitResult hit) {
        if (level.isClientSide()) {
            return InteractionResult.SUCCESS;
        }
        if (!(player instanceof ServerPlayer serverPlayer)
                || !(level.getBlockEntity(pos) instanceof ElevatorCallBlockEntity be)) {
            return InteractionResult.PASS;
        }
        if (!ElevatorNetwork.tryUse(serverPlayer, "call", 5L)) {
            serverPlayer.displayClientMessage(Component.translatable("message.frontmine.elevator.cooldown"), true);
            return InteractionResult.CONSUME;
        }
        final ElevatorControllerBlockEntity controller = be.findController();
        if (controller == null) {
            serverPlayer.displayClientMessage(Component.translatable("message.frontmine.elevator.no_controller"), true);
            return InteractionResult.CONSUME;
        }
        final int index = ElevatorLogic.nearestFloorIndex(controller.getFloors(), be.getFloorY());
        if (controller.requestFloor(index)) {
            serverPlayer.displayClientMessage(Component.translatable("message.frontmine.elevator.called",
                    controller.getFloors().get(index)), true);
        } else {
            serverPlayer.displayClientMessage(Component.translatable("message.frontmine.elevator.no_controller"), true);
        }
        return InteractionResult.CONSUME;
    }
}