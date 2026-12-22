package com.physmod.content.rope;

import com.physmod.registry.ModBlockEntities;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;

/** Block entity of the static rope connector anchor. Stateless (see {@link RopeHolderBlockEntity}). */
public class RopeConnectorBlockEntity extends RopeHolderBlockEntity {
    public RopeConnectorBlockEntity(final BlockPos pos, final BlockState state) {
        super(ModBlockEntities.ROPE_CONNECTOR.get(), pos, state);
    }
}