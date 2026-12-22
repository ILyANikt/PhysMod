package com.physmod.content.handle;

import com.physmod.registry.ModBlockEntities;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/**
 * Block entity for {@link HandleBlock}. Stateless by design: hold tracking lives in the server-side
 * {@code HandleHoldController} (per-player TTL map), so nothing here needs NBT persistence or
 * client sync — chunk reloads cannot desync holder counts.
 *
 * <p>Provides the grab point helpers used by both the server controller and the client renderer.
 */
public class HandleBlockEntity extends BlockEntity {
    public HandleBlockEntity(final BlockPos pos, final BlockState state) {
        super(ModBlockEntities.HANDLE.get(), pos, state);
    }

    /** Grab point of this handle in world coordinates (ship-aware). */
    public Vec3 getGrabCenter() {
        return getGrabCenter(this.level, this.worldPosition, this.getBlockState());
    }

    /** Grab point in world coordinates for an arbitrary handle state (works on both sides). */
    public static Vec3 getGrabCenter(final Level level, final BlockPos pos, final BlockState state) {
        return HandleBlock.grabCenterWorld(level, pos, state);
    }

    /** Grab point in shipyard (model) coordinates. */
    public static Vec3 getGrabCenterLocal(final BlockPos pos, final BlockState state) {
        return HandleBlock.grabCenterLocal(pos, state);
    }
}