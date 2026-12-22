package com.physmod.content.rope;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.jetbrains.annotations.Nullable;

/**
 * Static rope connector anchor (Phase 3). A passive holder: ropes attach to its hook, length control
 * happens on the winch at the other end (or on this strand's owner winch). The anchor sits at the
 * hook center: center − 0.25 · facingNormal.
 */
public class RopeConnectorBlock extends RopeHolderBlock {
    /** Anchor distance from the block center along FACING (hook center, toward the mount). */
    public static final double ANCHOR_INSET = -0.25;

    @Override
    public boolean isWinch() {
        return false;
    }

    @Override
    protected double anchorInset() {
        return ANCHOR_INSET;
    }

    @Override
    protected double[][] canonicalBoxes(final boolean verticalBar) {
        // The connector hook is symmetric around the facing axis; bar orientation only affects the
        // visual model, so both variants share the same conservative collision boxes.
        return new double[][]{
                {2, 2, 0, 14, 14, 1},          // mounting plate (model plate protrudes into the support)
                {3, 3, 0, 6, 13, 2},           // prong
                {10, 3, 0, 13, 13, 2},         // prong
                {3, 6, 2, 13, 10, 6}};         // hook block
    }

    @Override
    @Nullable
    public BlockEntity newBlockEntity(final BlockPos pos, final BlockState state) {
        return new RopeConnectorBlockEntity(pos, state);
    }
}