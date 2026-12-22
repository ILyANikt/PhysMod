package com.physmod.compat.vs2;

import com.physmod.mapgen.transfer.SubsystemTransferHook;
import com.physmod.mapgen.transfer.TransferBinding;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.phys.AABB;

import java.util.List;

/**
 * Valkyrien Skies 2 subsystem-transfer hook (13.5 PART L3). Implements the {@link SubsystemTransferHook}
 * SPI so VS2 ships survive mapgen capture / place / clear. <b>Imports no VS2 types</b> — the shell loads
 * safely with or without VS2 and self-guards on {@link VsTransferReflect#available()} (mod loaded +
 * {@code [mapgen] vs2Ships} enabled). The VS2-importing {@link VsShipOps} is referenced only inside guarded
 * method bodies, so HotSpot resolves it lazily and it is never class-loaded without VS2 (the same firewall
 * pattern as {@code CreateCompat} / {@code CreateTransferHook}).
 *
 * <p>Capture reads ship blocks at shipyard coordinates (double precision) + scale/identity + bound
 * lights/loot. Place re-materializes via the mandated snapshot → static re-place → re-assemble pipeline
 * (new ship through the {@code VsCompat} SPI), remaps {@code oldShipId → newShipId} for ICopyableBlock BEs
 * and re-binds VS_SHIP lights + loot. Clear deletes wholly-cleared FrontMine-placed ships and reconciles
 * their bound content. Mirror-unsafe placements are skipped (L3-3); landmark protection + place-mask apply.
 *
 * <p>Registered additively at common setup ({@code TransferHooks.register}); a graceful no-op without VS2
 * or when {@code [mapgen] vs2Ships} is false. Fail-once isolation is provided by the SPI registry.
 */
public final class VsTransferHook implements SubsystemTransferHook {

    /** Hook id == the key of this hook's sub-tag in the template {@code Transfer} tag. */
    public static final String ID = "vs2";

    @Override
    public String id() {
        return ID;
    }

    /** True when the VS2 transfer lane is active (mod loaded + config enabled). Headless → false. */
    public static boolean isAvailable() {
        return VsTransferReflect.available();
    }

    @Override
    public void onCapture(final ServerLevel level, final List<AABB> bounds, final CompoundTag outSnapshot) {
        if (!VsTransferReflect.available() || level == null || bounds == null || bounds.isEmpty()) {
            return;
        }
        VsShipOps.capture(level, bounds, outSnapshot);
    }

    @Override
    public void onPlace(final ServerLevel level, final BlockPos origin, final Rotation rotation, final Mirror mirror,
                        final CompoundTag snapshot, final String mapId) {
        if (!VsTransferReflect.available() || level == null || origin == null || snapshot == null
                || !TransferBinding.subTagEnabled(snapshot)) {
            return;
        }
        VsShipOps.place(level, origin, rotation, mirror, snapshot, mapId);
    }

    @Override
    public void onClear(final ServerLevel level, final List<AABB> clearedHulls, final String mapId) {
        if (!VsTransferReflect.available() || level == null || clearedHulls == null || clearedHulls.isEmpty()) {
            return;
        }
        VsShipOps.clear(level, clearedHulls, mapId);
    }
}
