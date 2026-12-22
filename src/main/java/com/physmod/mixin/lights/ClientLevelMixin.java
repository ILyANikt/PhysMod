package com.physmod.mixin.lights;

import com.physmod.lights.client.OcclusionGrids;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Invalidates cached 3D occlusion grids whenever a block changes on the client (covers both world and VS2 shipyard).
 */
@Mixin(ClientLevel.class)
public abstract class ClientLevelMixin {

    @Inject(method = "sendBlockUpdated", at = @At("TAIL"))
    private void frontmine$onBlockUpdated(final BlockPos pos, final BlockState oldState, final BlockState newState, final int flags, final CallbackInfo ci) {
        OcclusionGrids.blockChanged(pos);
    }
}
