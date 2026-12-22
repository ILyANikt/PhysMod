package com.physmod.content.rope;

import com.physmod.registry.ModBlockEntities;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Block entity of the autonomous rope winch (the variant used when Create is NOT present).
 * Deliberately NOT a Create {@code KineticBlockEntity}: the winch is self-contained (manual use +
 * redstone drive, no rotational power required). When Create IS present the registry instead
 * instantiates the kinetic subclass {@code com.physmod.compat.create.CreateRopeWinchBlockEntity},
 * which extends Create's {@code KineticBlockEntity} and implements the same {@link RopeWinchDrive}.
 *
 * <p>Redstone power is read live from the level ({@link #isPowered()}); nothing is persisted here.
 * The powered/unpowered edge detection and the retract baseline live in the server-side
 * {@code RopeManager} strand entry (persisted through {@code RopeSavedData}).
 */
public class RopeWinchBlockEntity extends RopeHolderBlockEntity implements RopeWinchDrive {
    public RopeWinchBlockEntity(final BlockPos pos, final BlockState state) {
        super(ModBlockEntities.ROPE_WINCH.get(), pos, state);
    }

    /** True while any neighboring redstone signal powers this winch. Server thread only. */
    @Override
    public boolean isPowered() {
        return this.level != null && this.level.hasNeighborSignal(this.worldPosition);
    }

    /** No Create rotation on the autonomous variant — the kinetic drive is always idle. */
    @Override
    public double getMovementSpeed() {
        return 0.0;
    }

    @Override
    public float getRotationSpeed() {
        return 0.0f;
    }

    @Override
    public boolean isKinetic() {
        return false;
    }
}