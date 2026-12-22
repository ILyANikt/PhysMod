package com.physmod.physics;

import com.physmod.PhysMod;
import net.minecraft.core.Registry;
import net.minecraft.world.level.block.state.BlockState;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.valkyrienskies.core.internal.world.chunks.VsiBlockType;
import org.valkyrienskies.mod.common.BlockStateInfo;
import org.valkyrienskies.mod.common.BlockStateInfoProvider;

/**
 * Programmatic hook for dynamic block mass / block-type overrides in Valkyrien Skies 2.
 * Static per-block mass values should normally live in {@code data/frontmine/vs_mass/*.json}.
 */
public final class PhysBlockStateInfoProvider implements BlockStateInfoProvider {
    private static final int PROVIDER_PRIORITY = 150;

    public static void register() {
        Registry.register(
                BlockStateInfo.INSTANCE.getREGISTRY(),
                PhysMod.id("blockstate_info"),
                new PhysBlockStateInfoProvider()
        );
    }

    @Override
    public int getPriority() {
        return PROVIDER_PRIORITY;
    }

    @Override
    @Nullable
    public Double getBlockStateMass(@NotNull final BlockState blockState) {
        return null;
    }

    @Override
    @Nullable
    public VsiBlockType getBlockStateType(@NotNull final BlockState blockState) {
        return null;
    }
}
