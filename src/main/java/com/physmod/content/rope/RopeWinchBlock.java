package com.physmod.content.rope;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.jetbrains.annotations.Nullable;

/**
 * Autonomous rope winch (Phase 3). Extends / retracts the attached rope:
 * <ul>
 *   <li><b>Manual</b>: empty-hand use extends by one segment, shift-use retracts by one segment
 *       (server-validated C2S winch packet; retraction is refused while the rope is stretched beyond
 *       {@code rope.stretchPercent} — the original {@code maxRopeStretchAllowed} gate).</li>
 *   <li><b>Redstone</b>: while powered the winch pays out one segment every
 *       {@code rope.winchStepTicks} ticks; on the falling edge it reels back in to the baseline length
 *       recorded on the rising edge. No Create kinetic network is involved.</li>
 * </ul>
 *
 * <p>The rope anchor sits just in front of the drum: center + 0.3125 · facingNormal.
 */
public class RopeWinchBlock extends RopeHolderBlock {
    /** Anchor distance from the block center along FACING (drum front / rim exit). */
    public static final double ANCHOR_INSET = 0.3125;

    @Override
    public boolean isWinch() {
        return true;
    }

    @Override
    protected double anchorInset() {
        return ANCHOR_INSET;
    }

    @Override
    protected double[][] canonicalBoxes(final boolean verticalBar) {
        if (verticalBar) {
            return new double[][]{
                    {4, 0, 0, 12, 16, 3},      // mounting base plate
                    {5, 3, 5, 11, 13, 11},     // drum (axis Y)
                    {2, 2, 2, 4, 14, 14},      // rim slab
                    {12, 2, 2, 14, 14, 14}};   // rim slab
        }
        return new double[][]{
                {0, 4, 0, 16, 12, 3},          // mounting base plate
                {3, 5, 5, 13, 11, 11},         // drum (axis X)
                {0, 2, 2, 3, 14, 14},          // rim slab
                {13, 2, 2, 16, 14, 14}};       // rim slab
    }

    @Override
    @Nullable
    public BlockEntity newBlockEntity(final BlockPos pos, final BlockState state) {
        return new RopeWinchBlockEntity(pos, state);
    }
}