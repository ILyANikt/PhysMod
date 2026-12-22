package com.physmod.compat.vs2;

import net.minecraft.core.BlockPos;
import org.jetbrains.annotations.Nullable;

import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * VS2-free session registry for the ship-transfer lane (v0.1.55 C-2). Lives OUTSIDE the VS2-importing
 * {@link VsShipOps} so common lifecycle events ({@code MapgenEvents} on ServerAboutToStart /
 * ServerStopped) can reset it <b>without class-loading any VS2 type</b> — no {@code NoClassDefFoundError}
 * on a server without VS2, and no cross-world ship-id aliasing (a stale id from a previous world could
 * otherwise match a PLAYER's ship in the next world and delete it).
 *
 * <p>Holds two session registries keyed by {@code dimension|map}:
 * <ul>
 *   <li><b>placed ships</b> — ids of FrontMine-placed (re-assembled) ships; clear deletes exactly these,
 *       never a player's own ship in the region.</li>
 *   <li><b>left-static blocks</b> — positions of ship blocks whose re-assemble FAILED and stayed static
 *       (v0.1.55 LOW), so a later clear/regen can remove them instead of orphaning untracked stone.</li>
 * </ul>
 *
 * <p>M-5 (v0.1.55): an UNLOADED ship is not a deleted ship — {@link #dropOnAbsent} encodes the
 * "drop only on confirmed deletion" decision (absent from the loaded lookup AND absent from the
 * exists-by-id probe). Server-thread only, like the rest of the transfer lane. Imports only vanilla
 * {@link BlockPos} + JDK types — headless-testable with or without VS2 on the classpath.
 */
public final class VsShipRegistry {

    private static final Map<String, Set<Long>> PLACED_SHIPS = new HashMap<>();
    private static final Map<String, Set<BlockPos>> STATIC_BLOCKS = new HashMap<>();

    private VsShipRegistry() {
    }

    // ------------------------------------------------------------------
    // Placed ships
    // ------------------------------------------------------------------

    /** Tracks a FrontMine-placed ship id under {@code dimension|map}. */
    public static void registerShip(final String key, final long shipId) {
        PLACED_SHIPS.computeIfAbsent(key, k -> new LinkedHashSet<>()).add(shipId);
    }

    /** Live tracked-id set for the key (null when nothing tracked); removals mutate the registry. */
    @Nullable
    public static Set<Long> ships(final String key) {
        return PLACED_SHIPS.get(key);
    }

    // ------------------------------------------------------------------
    // Left-static blocks (assembly failure)
    // ------------------------------------------------------------------

    /** Tracks ship blocks left static after a failed re-assemble so regen/clear can remove them. */
    public static void registerStatic(final String key, final Collection<BlockPos> positions) {
        if (positions == null || positions.isEmpty()) {
            return;
        }
        STATIC_BLOCKS.computeIfAbsent(key, k -> new LinkedHashSet<>()).addAll(positions);
    }

    /** Live left-static position set for the key (null when nothing tracked). */
    @Nullable
    public static Set<BlockPos> staticBlocks(final String key) {
        return STATIC_BLOCKS.get(key);
    }

    // ------------------------------------------------------------------
    // Lifecycle + decisions
    // ------------------------------------------------------------------

    /** Drops BOTH registries (server start/stop — world switch; headless tests). */
    public static void reset() {
        PLACED_SHIPS.clear();
        STATIC_BLOCKS.clear();
    }

    /**
     * M-5 decision table: a tracked id is dropped ONLY on confirmed deletion — the ship is absent from
     * the loaded lookup ({@code loaded == false}) AND the exists-by-id probe (loaded OR unloaded) says
     * it is gone ({@code exists == false}). An unloaded-but-existing ship keeps its id (it may load
     * again); a loaded ship is never dropped by the scan (deletion happens in the clear job).
     */
    public static boolean dropOnAbsent(final boolean loaded, final boolean exists) {
        return !loaded && !exists;
    }

    /** Headless diagnostics: number of tracked dimension|map ship keys. */
    public static int shipKeyCount() {
        return PLACED_SHIPS.size();
    }

    /** Headless diagnostics: number of tracked dimension|map left-static keys. */
    public static int staticKeyCount() {
        return STATIC_BLOCKS.size();
    }
}