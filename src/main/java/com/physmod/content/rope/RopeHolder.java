package com.physmod.content.rope;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/**
 * Implemented by blocks that can anchor a physical rope end ({@link RopeWinchBlock},
 * {@link RopeConnectorBlock}). Rope ends attach ONLY to holder blocks — never to entities
 * (accepted Phase 3 decision, mirrors the original Aeronautics design).
 *
 * <p>The anchor is expressed in shipyard (model) coordinates; the rope simulation resolves it to
 * world space through the VS compat layer every tick, so holders mounted on moving ships work.
 */
public interface RopeHolder {
    /** Rope attachment point of this holder in shipyard (model) coordinates. */
    Vec3 getAnchorLocal(BlockPos pos, BlockState state);

    /** True for the winch (active length control), false for the static connector anchor. */
    boolean isWinch();
}