package com.physmod.mapgen.transfer;

import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.phys.AABB;

import java.util.List;

/**
 * Service-provider interface for mapgen 13.5 <b>subsystem transfer</b>: mod-specific content that the
 * vanilla structure pipeline cannot capture/restore on its own (Create contraptions, FrontMine
 * Fog/VisualField/SoundPlayer zones, Valkyrien Skies 2 ships, ...).
 *
 * <p>Lifecycle (all callbacks run on the <b>server thread</b>; implementations must guard the logical
 * side themselves and never reference client-only classes):
 * <ul>
 *   <li>{@link #onCapture} runs <b>before</b> {@code StructureTemplate.fillFromWorld} so a hook may
 *       temporarily disassemble contraptions / materialize fixtures into real blocks + BE NBT and have
 *       them captured. {@code bounds} are the world-space capture union (a single hull AABB for region
 *       capture, the anchor's union boxes for anchor capture); the capture origin is the hull min corner.
 *       The hook writes its private snapshot into {@code outSnapshot} (stored under {@link #id()} in the
 *       template's {@code Transfer} tag). Relative positions must be relative to the capture min corner.
 *       The disassembly is <b>temporary</b>: {@link #onCaptureComplete} runs right after the vanilla
 *       capture read the world, and the hook restores the SOURCE there (v0.1.55 M-7 — capture is
 *       non-destructive; the Create hook re-assembles the controllers it disassembled).</li>
 *   <li>{@link #onPlace} runs <b>after</b> the static paste + finalize pass of a recorded placement.
 *       {@code origin}/{@code rotation}/{@code mirror} are the placement transform; {@code snapshot} is
 *       this hook's own capture sub-tag (empty when nothing was captured). The hook re-materializes /
 *       re-assembles its subsystems in bind-time orientation. It may enqueue its own tick-spread jobs
 *       ({@link TransferJob}) instead of doing heavy work inline.</li>
 *   <li>{@link #onClear} runs after a clear job finished; {@code clearedHulls} are the world-space hulls
 *       of the nodes actually removed. The hook disassembles / removes its fixtures inside those hulls.</li>
 * </ul>
 *
 * <p>Hooks are registered once at common setup via {@link TransferHooks#register}. The registry invokes
 * them in registration order and <b>fails once</b>: a hook that throws is disabled for the session and
 * logged a single time, so one broken compat can never stall the whole transfer pipeline.
 */
public interface SubsystemTransferHook {

    /** Stable, unique hook id (also the key of this hook's sub-tag in the template {@code Transfer} tag). */
    String id();

    /**
     * Capture-side hook, invoked BEFORE {@code fillFromWorld}. Write this hook's snapshot into
     * {@code outSnapshot}; use positions relative to the hull min corner of {@code bounds}.
     */
    void onCapture(ServerLevel level, List<AABB> bounds, CompoundTag outSnapshot);

    /**
     * Capture-complete hook, invoked AFTER {@code StructureTemplate.fillFromWorld} has read the world
     * (both region and anchor capture, before the template is saved). A hook that temporarily
     * materialized content in {@link #onCapture} (e.g. disassembled Create contraptions) restores the
     * SOURCE world here — capture is non-destructive (v0.1.55 M-7). Default: no-op. Server thread;
     * fail-once isolated like the other callbacks.
     */
    default void onCaptureComplete(ServerLevel level, List<AABB> bounds) {
    }

    /**
     * Place-side hook, invoked AFTER the static paste + finalize. {@code snapshot} is this hook's own
     * capture sub-tag (never null; empty when nothing was captured).
     */
    void onPlace(ServerLevel level, BlockPos origin, Rotation rotation, Mirror mirror, CompoundTag snapshot, String mapId);

    /** Clear-side hook, invoked after the cleared nodes were removed and deregistered. */
    void onClear(ServerLevel level, List<AABB> clearedHulls, String mapId);
}
