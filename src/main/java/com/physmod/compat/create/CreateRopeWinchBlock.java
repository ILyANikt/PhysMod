package com.physmod.compat.create;

import com.physmod.content.rope.RopeWinchBlock;
import com.physmod.registry.ModBlockEntities;
import com.simibubi.create.content.kinetics.base.IRotate;
import com.simibubi.create.content.kinetics.base.KineticBlockEntity;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Direction.Axis;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityTicker;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import org.jetbrains.annotations.Nullable;

/**
 * Create-aware rope winch block (bug 4), instantiated by the registry ONLY when Create 0.5.1 is
 * present ({@link CreateCompat}). Extends the autonomous {@link RopeWinchBlock} (keeping its mount /
 * survival / collision / anchor logic and its FACING + AXIS_ALONG_FIRST_COORDINATE properties) and
 * implements Create's {@link IRotate} so the rotation propagator treats it as a kinetic component.
 *
 * <p>The rotation axis is PERPENDICULAR to FACING, selected by AXIS_ALONG_FIRST_COORDINATE — exactly
 * Create's {@code DirectionalAxisKineticBlock.getRotationAxis} (and identical to the drum/bar axis
 * already used by {@code RopeHolderBlock.buildShape}). {@link #hasShaftTowards} accepts a shaft on
 * either face along that axis, so a Create shaft lines up with the drum and drives the winch 1:1.
 *
 * <p>This class imports Create types and must never be loaded without Create — it is only reached
 * through {@link CreateCompat} when the guard passes.
 */
public class CreateRopeWinchBlock extends RopeWinchBlock implements IRotate {

    @Override
    public Axis getRotationAxis(final BlockState state) {
        final Direction facing = state.getValue(FACING);
        final boolean alongFirst = state.getValue(AXIS_ALONG_FIRST_COORDINATE);
        return switch (facing.getAxis()) {
            case X -> alongFirst ? Axis.Y : Axis.Z;
            case Y -> alongFirst ? Axis.X : Axis.Z;
            case Z -> alongFirst ? Axis.X : Axis.Y;
        };
    }

    @Override
    public boolean hasShaftTowards(final LevelReader world, final BlockPos pos, final BlockState state, final Direction face) {
        return face.getAxis() == getRotationAxis(state);
    }

    @Override
    @Nullable
    public BlockEntity newBlockEntity(final BlockPos pos, final BlockState state) {
        return new CreateRopeWinchBlockEntity(pos, state);
    }

    /**
     * B1 (bug-4 audit): Create's kinetic BEs are ticked through the BLOCK's {@code getTicker}
     * (Create's own blocks hand out a {@code SmartBlockEntityTicker} via {@code IBE}); the vanilla
     * {@code Block.getTicker} default is null. Without this override {@link KineticBlockEntity#tick()}
     * — the only consumer of {@code updateSpeed} / {@code attachKinetics()} — and
     * {@code SmartBlockEntity.tick()} (whose {@code initialize()} re-registers the BE in the kinetic
     * network on chunk load) would NEVER run: after a reload the winch stayed out of the network,
     * its stress was unaccounted, {@code overStressed} went stale and {@code preventSpeedUpdate}
     * never cleared.
     *
     * <p>Registered for BOTH sides — {@code KineticBlockEntity.tick()} guards its client-only parts
     * itself (DistExecutor). The cast is safe: the shared {@code ROPE_WINCH} BE type only yields the
     * kinetic variant when Create is present, the same {@link CreateCompat} guard that selects this
     * block. The autonomous {@code RopeWinchBlockEntity} needs no ticker (stateless, driven by
     * {@code RopeManager}).
     */
    @Override
    @Nullable
    public <T extends BlockEntity> BlockEntityTicker<T> getTicker(final Level level, final BlockState state, final BlockEntityType<T> type) {
        if (type != ModBlockEntities.ROPE_WINCH.get()) {
            return null;
        }
        return (lvl, pos, st, be) -> ((KineticBlockEntity) be).tick();
    }

    // ------------------------------------------------------------------------------------------------
    // Kinetic propagation hooks (mirror Create's KineticBlock). With the B1 ticker above the BE
    // self-attaches on its first tick (updateSpeed → attachKinetics) and re-joins the kinetic
    // network on every chunk load (SmartBlockEntity.initialize()).
    // ------------------------------------------------------------------------------------------------

    @Override
    public void onPlace(final BlockState state, final Level level, final BlockPos pos, final BlockState oldState, final boolean isMoving) {
        super.onPlace(state, level, pos, oldState, isMoving);
        if (level.getBlockEntity(pos) instanceof KineticBlockEntity kbe) {
            kbe.preventSpeedUpdate = 0;
            // Same block, same kinetic axis → a non-kinetic state change; skip a full re-propagation.
            if (oldState.getBlock() == state.getBlock()
                    && state.hasBlockEntity() == oldState.hasBlockEntity()
                    && getRotationAxis(oldState) == getRotationAxis(state)) {
                kbe.preventSpeedUpdate = 2;
            }
        }
    }

    @Override
    public void updateIndirectNeighbourShapes(final BlockState state, final LevelAccessor level, final BlockPos pos, final int flags, final int count) {
        super.updateIndirectNeighbourShapes(state, level, pos, flags, count);
        if (level.isClientSide()) {
            return;
        }
        if (level.getBlockEntity(pos) instanceof KineticBlockEntity kbe && kbe.preventSpeedUpdate <= 0) {
            kbe.warnOfMovement();
            kbe.clearKineticInformation();
            kbe.updateSpeed = true;
        }
    }

    // ------------------------------------------------------------------------------------------------
    // Wrench (IWrenchable): our FACING / AXIS property instances differ from Create's, so reproduce
    // the DirectionalAxis rotation logic against OUR properties. Clicking a face along FACING cycles
    // the drum axis; other faces rotate FACING around the clicked axis (survival-checked by the
    // default onWrenched).
    // ------------------------------------------------------------------------------------------------

    @Override
    public BlockState getRotatedBlockState(final BlockState state, final Direction targetedFace) {
        final Direction facing = state.getValue(FACING);
        if (facing.getAxis() == targetedFace.getAxis()) {
            return state.cycle(AXIS_ALONG_FIRST_COORDINATE);
        }
        BlockState newState = state;
        do {
            newState = newState.setValue(FACING, newState.getValue(FACING).getClockWise(targetedFace.getAxis()));
            if (targetedFace.getAxis() == Axis.Y) {
                newState = newState.cycle(AXIS_ALONG_FIRST_COORDINATE);
            }
        } while (newState.getValue(FACING).getAxis() == targetedFace.getAxis());
        return newState;
    }
}