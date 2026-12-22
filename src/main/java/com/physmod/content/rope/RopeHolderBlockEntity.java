package com.physmod.content.rope;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import com.physmod.config.PhysModServerConfig;
import com.physmod.physics.VsBridge;

/**
 * Shared base block entity for rope holders. Stateless by design (Phase 2 pattern): strand ownership,
 * length and winch baselines live in the server-side {@code RopeManager} + per-level
 * {@code RopeSavedData}, so chunk reloads cannot desync rope state and {@code load()} never touches
 * the manager from a chunk-worker thread (lesson from Aeronautics issue #1168).
 *
 * <p>The BE's existence is still part of the per-tick endpoint validation: a holder block without its
 * block entity is treated as a broken attachment.
 */
public abstract class RopeHolderBlockEntity extends BlockEntity implements RopeHolderEntity {
    protected RopeHolderBlockEntity(final BlockEntityType<?> type, final BlockPos pos, final BlockState state) {
        super(type, pos, state);
    }

    /** Anchor point of this holder in world coordinates (ship-aware, works on both sides). */
    @Override
    public Vec3 getAnchorWorld() {
        if (this.level == null || !(getBlockState().getBlock() instanceof RopeHolder holder)) {
            return Vec3.atCenterOf(this.worldPosition);
        }
        return VsBridge.toWorldPosition(this.level, holder.getAnchorLocal(this.worldPosition, getBlockState()));
    }

    /**
     * A rope strand can extend far beyond this block's chunk; inflate the render bounding box to the
     * maximum rope range so the BER is not culled while the rope is visible (client-side hint).
     * W3: {@code rope.maxLength} counts SEGMENTS — the range in blocks is maxLength*segmentLength
     * (segmentLength is configurable up to 4.0, so the old segment-count radius under-covered).
     */
    @Override
    public AABB getRenderBoundingBox() {
        return new AABB(this.worldPosition).inflate(
                PhysModServerConfig.getRopeMaxLength() * PhysModServerConfig.getRopeSegmentLength() + 16.0);
    }
}