package com.physmod.client.rope;

import com.physmod.config.PhysModServerConfig;
import com.physmod.content.rope.RopeHolder;
import com.physmod.network.S2CRopeSnapshotPacket;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Client-side rope strand registry (Phase 3). Physical-client only; fed exclusively by authoritative
 * {@link S2CRopeSnapshotPacket}s (the client never simulates ropes). R4 (bug 1): interior node
 * positions are TEMPORALLY interpolated between time-stamped snapshots (original
 * {@code ClientRopeStrand.tickInterpolation} semantics) — frame-rate independent, no per-frame
 * exponential chase. The rope ends are re-pinned every frame to the live ship render transforms by
 * {@link RopeBlockEntityRenderer}, so ropes stay attached to moving ships between snapshots.
 *
 * <p>Strands are keyed by the START (owner) holder; a secondary holder→owner index lets both holders
 * find their strand (interaction UX + connector-side rendering).
 */
public final class ClientRopeManager {
    /** R4: snapshots older than this many ticks behind the newest one are discarded (the bracketing
     *  pair immediately around the render time is always kept — see {@link ClientStrand#interpolate}). */
    private static final int SNAPSHOT_MAX_AGE_TICKS = 6;
    /** R4: hard ring cap (bounded memory even under a snapshot spam). */
    private static final int SNAPSHOT_RING_CAP = 8;
    /** Round 4 (bug 2): dead-reckoning window (ticks) past the newest snapshot. Was 1 tick, which froze
     *  the interior between sparse snapshots while the renderer re-pinned the ends every frame. With
     *  endpoint-motion forced sync (server) snapshots are ~per-tick during motion, so this is mainly a
     *  bounded safety margin for a delayed/missed snapshot: extrapolate along the last snapshot-to-
     *  snapshot velocity for up to this many ticks, then hold (never fly off on stale velocity forever). */
    private static final double DEAD_RECKON_MAX_TICKS = 4.0;

    /** R4: one time-stamped world-space snapshot (node array shared with the packet, never mutated). */
    private static final class Snapshot {
        final long tick;
        final float[] nodes;

        Snapshot(final long tick, final float[] nodes) {
            this.tick = tick;
            this.nodes = nodes;
        }
    }

    /** One client strand: endpoint bindings + snapshot ring + interpolated render nodes. */
    public static final class ClientStrand {
        public final BlockPos owner;
        public final BlockPos end;
        public long shipIdA;
        public long shipIdB;
        public Vec3 anchorA;
        public Vec3 anchorB;
        public double length;
        /** Latest snapshot node positions (world space, xyz triples). */
        public float[] target;
        /** Interpolated node positions used for rendering (world space, xyz triples). */
        public float[] render;
        /** R4: time-stamped snapshot ring, oldest → newest (client main thread only). */
        final List<Snapshot> snapshots = new ArrayList<>();
        /** Ship-local scratch positions for rendering when the owner sits on a ship (bug 5);
         *  resized with {@link #render}, never smoothed across frames. */
        public float[] local = new float[0];
        /** Accumulated rope length delta (blocks) driving the winch coil scroll — the autonomous
         *  analog of the original kinetic {@code clientAngle} (bug 3). */
        public double scrollTarget;
        /** Smoothed coil scroll offset actually used by the renderer. */
        public float scrollRender;

        ClientStrand(final BlockPos owner, final BlockPos end) {
            this.owner = owner;
            this.end = end;
            this.target = new float[0];
            this.render = new float[0];
        }

        public int nodeCount() {
            return target.length / 3;
        }

        /**
         * R4 (bug 1): fills {@code out} with the interior node positions at render time
         * {@code t = gameTime + partialTick - 1} (vanilla-style one-tick interpolation delay).
         * Lerps between the two snapshots bracketing {@code t}; when {@code t} lies past the newest
         * snapshot (event-driven sync can skip ticks), dead-reckons along the last snapshot-to-snapshot
         * velocity for AT MOST {@link #DEAD_RECKON_MAX_TICKS} ticks, then holds. Single-segment winch
         * transitions (&plusmn;1 node) shift the existing ring buffer in {@link #onSnapshot} so
         * interpolation stays continuous; larger topology changes clear the ring and snap instead of
         * smearing mismatched arrays. Frame-rate independent: the result depends only on {@code t},
         * never on the frame count.
         */
        void interpolate(final double t, final float[] out) {
            final int size = snapshots.size();
            if (size == 0 || out.length == 0) {
                return;
            }
            final Snapshot newest = snapshots.get(size - 1);
            if (out.length != newest.nodes.length) {
                return; // render buffer not resized yet (onSnapshot keeps them in lockstep)
            }
            // Find the first snapshot at/after t (cur); prev is the one immediately before it.
            Snapshot prev = null;
            Snapshot cur = null;
            for (int i = 0; i < size; i++) {
                final Snapshot s = snapshots.get(i);
                if (s.tick >= t) {
                    cur = s;
                    break;
                }
                prev = s;
            }
            if (cur != null) {
                if (prev == null || prev.nodes.length != out.length || cur.nodes.length != out.length) {
                    System.arraycopy(cur.nodes, 0, out, 0, out.length);
                    return;
                }
                final double span = cur.tick - prev.tick;
                final double f = span > 0.0 ? Math.max(0.0, Math.min(1.0, (t - prev.tick) / span)) : 1.0;
                for (int i = 0; i < out.length; i++) {
                    out[i] = (float) (prev.nodes[i] + (cur.nodes[i] - prev.nodes[i]) * f);
                }
                return;
            }
            // t is past every snapshot: dead-reckon from the newest along the last known velocity,
            // capped at DEAD_RECKON_MAX_TICKS so a rope whose sync went quiet never flies off on stale
            // velocity (round 4 bug 2: raised from 1 tick so the interior keeps following smoothly
            // across a short sync gap instead of freezing while the ends are re-pinned every frame).
            final Snapshot before = size >= 2 ? snapshots.get(size - 2) : null;
            if (before == null || before.nodes.length != out.length) {
                System.arraycopy(newest.nodes, 0, out, 0, out.length);
                return;
            }
            final double span = newest.tick - before.tick;
            final double extra = Math.min(Math.max(t - newest.tick, 0.0), DEAD_RECKON_MAX_TICKS);
            final double k = span > 0.0 ? extra / span : 0.0;
            for (int i = 0; i < out.length; i++) {
                out[i] = (float) (newest.nodes[i] + (newest.nodes[i] - before.nodes[i]) * k);
            }
        }
    }

    private static final Map<BlockPos, ClientStrand> STRANDS = new HashMap<>();
    private static final Map<BlockPos, BlockPos> HOLDER_TO_OWNER = new HashMap<>();
    @Nullable
    private static ClientLevel lastLevel;

    private ClientRopeManager() {
    }

    /** Called on the client main thread via DistExecutor from the snapshot packet handler. */
    public static void onSnapshot(final S2CRopeSnapshotPacket packet) {
        final Minecraft minecraft = Minecraft.getInstance();
        if (minecraft.level == null) {
            return;
        }
        if (minecraft.level != lastLevel) {
            clear();
            lastLevel = minecraft.level;
        }
        if (packet.removed() || packet.nodes().length == 0) {
            remove(packet.owner());
            return;
        }
        ClientStrand strand = STRANDS.get(packet.owner());
        if (strand == null || !strand.end.equals(packet.end())) {
            if (strand != null) {
                remove(strand.owner);
            }
            strand = new ClientStrand(packet.owner(), packet.end());
            STRANDS.put(packet.owner(), strand);
        }
        strand.shipIdA = packet.shipIdA();
        strand.shipIdB = packet.shipIdB();
        strand.anchorA = packet.anchorA();
        strand.anchorB = packet.anchorB();
        // Coil scroll: accumulate length changes (winch steps) like the original clientAngle += speed.
        // The first snapshot (length still 0) seeds the baseline without a scroll jump.
        if (strand.length > 0.0) {
            strand.scrollTarget += packet.length() - strand.length;
        }
        strand.length = packet.length();
        // Round 8 (Sable winch continuity): when the winch crosses a single segment boundary (+1 or -1
        // node), shift/insert/remove node 1 in every snapshot already in the ring buffer instead of
        // clearing it! The server inserted/removed at index 1 while keeping the rest of the chain at
        // its exact world positions, so shifting the ring preserves smooth temporal interpolation
        // across the boundary with ZERO hard snap. Only clear the ring on |delta| > 1 or initial sync.
        final float[] newNodesArr = packet.nodes();
        final int oldNodes = strand.target.length / 3;
        final int newNodes = newNodesArr.length / 3;
        final int deltaNodes = newNodes - oldNodes;
        if (deltaNodes != 0) {
            final List<Snapshot> ring = strand.snapshots;
            if (deltaNodes == 1 && oldNodes >= 2) {
                final double segLen = PhysModServerConfig.getRopeSegmentLength();
                final double first = packet.length() - (newNodes - 2) * segLen;
                final float frac = (segLen > 1.0e-6 && Double.isFinite(first) && first > 0.0)
                        ? (float) Math.max(0.0, Math.min(1.0, first / (first + segLen)))
                        : 0.5f;
                final int expectedOldLen = oldNodes * 3;
                for (int i = 0; i < ring.size(); i++) {
                    final Snapshot s = ring.get(i);
                    if (s.nodes.length != expectedOldLen) {
                        ring.clear();
                        break;
                    }
                    final float[] shifted = new float[newNodes * 3];
                    // Node 0 unchanged.
                    shifted[0] = s.nodes[0];
                    shifted[1] = s.nodes[1];
                    shifted[2] = s.nodes[2];
                    // Inserted node 1: interpolate between old node 0 and old node 1.
                    shifted[3] = s.nodes[0] + (s.nodes[3] - s.nodes[0]) * frac;
                    shifted[4] = s.nodes[1] + (s.nodes[4] - s.nodes[1]) * frac;
                    shifted[5] = s.nodes[2] + (s.nodes[5] - s.nodes[2]) * frac;
                    // Old nodes 1..oldNodes-1 shifted to 2..newNodes-1.
                    System.arraycopy(s.nodes, 3, shifted, 6, (oldNodes - 1) * 3);
                    ring.set(i, new Snapshot(s.tick, shifted));
                }
            } else if (deltaNodes == -1 && oldNodes >= 3) {
                final int expectedOldLen = oldNodes * 3;
                for (int i = 0; i < ring.size(); i++) {
                    final Snapshot s = ring.get(i);
                    if (s.nodes.length != expectedOldLen) {
                        ring.clear();
                        break;
                    }
                    final float[] shifted = new float[newNodes * 3];
                    // Node 0 unchanged; old node 1 removed; old nodes 2..oldNodes-1 shifted to 1..newNodes-1.
                    shifted[0] = s.nodes[0];
                    shifted[1] = s.nodes[1];
                    shifted[2] = s.nodes[2];
                    System.arraycopy(s.nodes, 6, shifted, 3, (oldNodes - 2) * 3);
                    ring.set(i, new Snapshot(s.tick, shifted));
                }
            } else {
                ring.clear();
            }
        }
        strand.target = newNodesArr;
        if (strand.render.length != strand.target.length) {
            strand.render = strand.target.clone(); // resized scratch; next render frame fills via interpolate()
            strand.local = new float[strand.target.length];
        }
        // R4: push the time-stamped snapshot; two packets of the same tick replace each other
        // (forced attach/winch snapshot + maybeSync are throttled to one per tick, but be safe).
        final List<Snapshot> ring = strand.snapshots;
        if (!ring.isEmpty() && ring.get(ring.size() - 1).tick == packet.interpolationTick()) {
            ring.remove(ring.size() - 1);
        }
        ring.add(new Snapshot(packet.interpolationTick(), packet.nodes()));
        // Discard stale snapshots (older than 6 ticks behind the newest), but ALWAYS keep the last
        // two: they are the bracketing / dead-reckoning pair for event-driven sync, which can skip
        // many ticks between snapshots on a slow-moving rope. Hard cap bounds memory regardless.
        final long newestTick = packet.interpolationTick();
        while (ring.size() > 2 && ring.get(0).tick < newestTick - SNAPSHOT_MAX_AGE_TICKS) {
            ring.remove(0);
        }
        while (ring.size() > SNAPSHOT_RING_CAP) {
            ring.remove(0);
        }
        HOLDER_TO_OWNER.values().removeIf(packet.owner()::equals);
        HOLDER_TO_OWNER.put(packet.owner(), packet.owner());
        HOLDER_TO_OWNER.put(packet.end(), packet.owner());
    }

    private static void remove(final BlockPos owner) {
        final ClientStrand strand = STRANDS.remove(owner);
        if (strand != null) {
            HOLDER_TO_OWNER.remove(strand.owner);
            HOLDER_TO_OWNER.remove(strand.end);
        }
        HOLDER_TO_OWNER.values().removeIf(owner::equals);
    }

    /**
     * R2: removes the strand attached to the given holder (owner or end). Called client-side when a
     * holder block is removed ({@code RopeHolderBlock.onRemove} on the client) — the local mirror of
     * the original {@code RopeStrandHolderBehavior.destroy/unload → removeClientStrand}, so a broken
     * holder never leaves a lingering knot even if the server removal packet is missed.
     */
    public static void removeByHolder(final BlockPos holderPos) {
        final BlockPos owner = HOLDER_TO_OWNER.get(holderPos);
        if (owner != null) {
            remove(owner);
        }
    }

    /**
     * R2: drops strands whose holder block no longer exists client-side (e.g. a removal packet missed
     * because the ship moved out of NEAR range). Only prunes when the holder chunk is loaded and the
     * block is definitively not a holder — unloaded chunks are left to the server (no false prune).
     */
    public static void pruneMissingHolders(final ClientLevel level) {
        if (STRANDS.isEmpty()) {
            return;
        }
        for (final ClientStrand strand : new ArrayList<>(STRANDS.values())) {
            if (holderGone(level, strand.owner) || holderGone(level, strand.end)) {
                remove(strand.owner);
            }
        }
    }

    private static boolean holderGone(final ClientLevel level, final BlockPos pos) {
        if (!level.hasChunkAt(pos)) {
            return false; // unloaded: cannot decide client-side, leave it to the server
        }
        return !(level.getBlockState(pos).getBlock() instanceof RopeHolder);
    }

    @Nullable
    public static ClientStrand getByOwner(final BlockPos owner) {
        return STRANDS.get(owner);
    }

    /** Finds the strand attached to either holder position (owner or end). */
    @Nullable
    public static ClientStrand getByHolder(final BlockPos holderPos) {
        final BlockPos owner = HOLDER_TO_OWNER.get(holderPos);
        return owner != null ? STRANDS.get(owner) : null;
    }

    public static boolean hasRope(final BlockPos holderPos) {
        return getByHolder(holderPos) != null;
    }

    /** World/dimension change cleanup (also invoked from the client tick handler). */
    public static void checkLevel(@Nullable final ClientLevel level) {
        if (level != lastLevel) {
            clear();
            lastLevel = level;
        }
    }

    public static void clear() {
        STRANDS.clear();
        HOLDER_TO_OWNER.clear();
    }
}