package com.physmod.physics.rope;

import com.physmod.PhysMod;
import com.physmod.config.PhysModServerConfig;
import com.physmod.content.rope.RopeHolder;
import com.physmod.content.rope.RopeItem;
import com.physmod.content.rope.RopeWinchDrive;
import com.physmod.network.ModNetwork;
import com.physmod.network.S2CRopeSnapshotPacket;
import com.physmod.physics.VsBridge;
import com.physmod.physics.compat.VsCompatProvider;
import com.physmod.registry.ModItems;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.network.PacketDistributor;
import org.jetbrains.annotations.Nullable;
import org.joml.Vector3d;
import org.valkyrienskies.core.api.ships.LoadedServerShip;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Server-side ROPE controller (Phase 3, variant B). Per-level strand registry keyed by the START
 * (owner) holder position, ticked once per server tick from {@code ModCommonEvents} (END phase).
 *
 * <p>Responsibilities:
 * <ul>
 *   <li><b>Endpoint validation EVERY tick</b> (issue #1168): unloaded chunk → strand goes dormant
 *       (state kept, no simulation, no destruction); missing holder block / BE / ship → strand is
 *       severed, the coupling drops and tracking clients are notified. Every packet builder is
 *       null-guarded.</li>
 *   <li><b>Verlet simulation</b> delegated to {@link RopeStrand} — VISUAL only (sag under gravity,
 *       max-distance segments, inter-node damping, pinned ends). It no longer applies forces to the
 *       ships.</li>
 *   <li><b>Tension (R3/R4/Round 8)</b>: a single real {@code VSDistanceJoint} (2.4) /
 *       {@code VSRopeConstraint} (2.3) between the endpoint ships through {@link VsCompatProvider},
 *       {@code minDistance=0}, {@code maxDistance=physLength} (slew-limited visual length, R4 bug 4,
 *       &le;0.49 blocks/tick retract). Round 8 (VMod + VS Tournament parity): BOTH 2.3 and 2.4 use
 *       this native implicit joint with <b>mass-scaled near-rigid compliance</b>
 *       ({@code reducedMass = mA*mB/(mA+mB)} (or the single physical mass), {@code effK = min(1e8,
 *       max(rope.jointStiffness, reducedMass * 500))}, {@code compliance = max(1e-12, 1/effK)} →
 *       sag &lt; 0.02 blocks at any ship mass), NO companion {@code VSPosDampingConstraint} on 2.3, and
 *       a same-ship guard (both ends on the same ship → visual-only). {@code rope.stiffness}=150 is
 *       VISUAL-only (Verlet node load ~0.35 kg). The implicit VS2 solver enforces the unilateral
 *       max-distance limit conservatively without energy pumping. A static-world end anchors that
 *       side to the ground (null ship id). On 2.3 {@code updateDistanceConstraint} removes and
 *       recreates synchronously; on 2.4 {@code GTPA.updateJoint} updates in place. Lifecycle and
 *       100-tick diagnostics are logged when {@code rope.debugLog} is enabled. The round-6 explicit
 *       PD path remains in reserve only ({@code requiresExplicitRopePd() == false}).</li>
 *   <li><b>Winch drive</b>: manual extend/retract (C2S, validated) + redstone auto drive (powered →
 *       pay out; falling edge → reel in to the baseline recorded on the rising edge) + OPTIONAL Create
 *       kinetic drive (bug 4): when Create 0.5.1 supplies rotation, {@code speed/512} clamped to
 *       &plusmn;0.49 blocks/tick pays out / reels in continuously and takes priority over the redstone
 *       auto-step. Pay-out is refused while stretched beyond {@code rope.stretchPercent} (original
 *       stretched gate, bug 6); reeling in stays allowed as the recovery path. Manual + redstone remain
 *       the fallback whenever there is no Create rotation.</li>
 *   <li><b>Persistence</b> through {@link RopeSavedData}; live strands rebuild lazily when both
 *       endpoint chunks load.</li>
 *   <li><b>Sync</b>: S2C snapshots (world-space nodes + endpoint ship ids / local anchors) sent to
 *       players near the rope when nodes move beyond the original threshold {@code (1/16*0.1)^2},
 *       when an endpoint ship moves (round 4 bug 2, even below that threshold), or at least every
 *       20 ticks.</li>
 * </ul>
 *
 * <p>Threading: server thread only (plain HashMaps, cleared on {@code ServerAboutToStartEvent} and
 * level unload). Impulses are handed to VS2 through the compat layer, which marshals them onto the
 * physics thread; no Minecraft state is touched from the physics side.
 */
public final class RopeManager {
    /** Original sync threshold per node: (1/16 * 0.1)^2 blocks^2. */
    private static final double SYNC_THRESHOLD_SQ = (1.0 / 16.0 * 0.1) * (1.0 / 16.0 * 0.1);
    /** Round 4 (bug 2): endpoint-motion sync threshold (blocks^2). A moving endpoint ship forces a
     *  snapshot even when its per-tick anchor motion is below the per-node threshold above — slow ships
     *  otherwise synced only on the 20-tick keepalive, freezing the interpolated interior between
     *  snapshots while the renderer re-pinned the ends every frame. 1e-3 blocks/tick = 0.02 blocks/s. */
    private static final double ENDPOINT_SYNC_EPS_SQ = 1.0e-3 * 1.0e-3;
    /** Keepalive snapshot interval (ticks). */
    private static final int SYNC_KEEPALIVE_TICKS = 20;
    /** Extra radius over half the rope length for snapshot recipients. */
    private static final double SYNC_RADIUS_PAD = 24.0;
    /** Reach slack for attach/detach/winch interactions (network latency), mirrors HANDLE. */
    private static final double INTERACT_REACH_SLACK = 2.0;
    /** Degenerate-axis guard. */
    private static final double EPS = 1.0e-6;
    /** Minimum ticks between two manual winch steps per player (W2 abuse gate, mirrors PUNCH). */
    private static final int WINCH_COOLDOWN_TICKS = 3;
    /** R3: length delta (blocks) above which the rope joint's maxDistance is refreshed. Small enough
     *  to track the winch lerp, large enough to skip idle ticks (no per-tick joint churn at rest). */
    private static final double JOINT_LENGTH_EPS = 1.0e-3;
    /** R3: per-tick exponential lerp factor toward the winch length goal for DISCRETE drives (manual
     *  / redstone ±1 segment). R4 (bug 4): this lerp now drives the VISUAL length only (Verlet rest
     *  lengths + snapshot); the physical joint maxDistance follows a constant slew-rate limit
     *  ({@link #RETRACT_SLEW}) instead — an exponential maxDistance drop demanded ever-larger closing
     *  velocities from the ships and produced the huge retract acceleration. */
    private static final double WINCH_LERP = 0.5;
    /** R4 (bug 4): constant slew-rate limit (blocks/tick) for the joint maxDistance, mirroring the
     *  original kinetic clamp {@code clamp(speed/512, ±0.49)}. Retraction may shrink maxDistance by
     *  at most this much per tick. Round 4 (bug 3): this is a RATE limit only — there is NO absolute
     *  floor relative to the live anchor separation anymore, so maxDistance may fall BELOW the live
     *  distance and build real stretch (the winch actually pulls the ship in). Pay-out (slack increase)
     *  is not accelerated and follows the visual length immediately. */
    private static final double RETRACT_SLEW = 0.49;
    /** Minimum functional rope length (blocks). Reeling the winch to its limit shrinks the Verlet
     *  chain to a single segment (2 pinned nodes, no interior knots — expected), and the endpoint
     *  distance joint's {@code maxDistance} follows the length down. A near-zero {@code maxDistance}
     *  drives the VS2 distance constraint (Jolt/PhysX under the hood) into a degenerate regime where
     *  it no longer pulls/holds, so the rope appears to stretch without limit. This floor keeps the
     *  joint's {@code maxDistance} comfortably positive at the reel-in limit so the rope stays
     *  functional (pulls/holds at the minimum length). Applied as the lower length clamp together
     *  with the configured segment length ({@code max(segmentLength, MIN_ROPE_LENGTH)}), and as a
     *  final safety clamp on the joint {@code maxDistance} itself. Knots may still disappear at the
     *  limit (2-node parity) — that is visual only; the physics keeps working. */
    private static final double MIN_ROPE_LENGTH = 0.5;
    /** Mass-scaled stiffness multiplier (N/m per kg) for reduced mass: yields natural frequency
     *  {@code omega = sqrt(20000) ≈ 141 rad/s} (static 1g sag < 0.0005 blocks) — strong enough to
     *  reliably drag & lift heavy ships when reeling in while staying 5× smoother than 1e5. */
    private static final double MASS_STIFFNESS_SCALE = 2.0e4;
    /** Maximum effective stiffness (N/m). */
    private static final double MAX_EFFECTIVE_STIFFNESS = 1.0e10;
    /** Mass-scaled peak force multiplier (N per kg of reduced mass): overcomes ground friction &
     *  gravity on heavy VS2 ships during winch retraction while avoiding 1e10 rigid-spike explosions. */
    private static final double MASS_MAX_FORCE_SCALE = 2.5e3;
    /** Lower bound on per-strand joint maxForce (N) for light ships. */
    private static final double MIN_ROPE_MAX_FORCE = 2.0e5;
    /** Upper bound on per-strand joint maxForce (N) for very heavy ships. */
    private static final double MAX_ROPE_MAX_FORCE = 2.0e8;
    /** Minimum compliance floor (matches {@code VsCompat23/24.MIN_COMPLIANCE}) for diagnostic logs. */
    private static final double MIN_COMPLIANCE = 1.0e-12;
    /** Round 6/8: per-strand period (ticks) of the periodic joint/PD diagnostic log. */
    private static final int JOINT_LOG_PERIOD_TICKS = 100;

    /** Server-thread-only per-level registries. */
    private static final Map<ResourceKey<Level>, LevelRopes> LEVELS = new HashMap<>();
    /** Server-thread-only per-player winch cooldowns (UUID -> remaining ticks), mirrors PunchHandler. */
    private static final Map<UUID, Integer> WINCH_COOLDOWNS = new HashMap<>();

    private RopeManager() {
    }

    // ---------------------------------------------------------------------------------------------
    // Per-level state
    // ---------------------------------------------------------------------------------------------

    private static final class LevelRopes {
        final Map<BlockPos, StrandEntry> strands = new HashMap<>();
        boolean loadedFromData;
    }

    /** One strand: persisted record fields + transient simulation / sync state. */
    private static final class StrandEntry {
        final BlockPos owner;
        final BlockPos end;
        final RopeEndpoint start;
        final RopeEndpoint finish;
        /** Current animated VISUAL rope length (blocks) — drives the Verlet rest lengths and the
         *  sync snapshot. Lerps toward {@link #lengthGoal} for discrete winch drives. R4: no longer
         *  fed to the joint directly (see {@link #physLength}). */
        double length;
        /** R4 (bug 4): physical joint maxDistance (blocks). Follows {@link #length} with a constant
         *  slew-rate limit on retraction ({@link #RETRACT_SLEW}) so the implicit solver never sees a
         *  sudden max-distance drop that would slingshot the endpoint ships. */
        double physLength;
        /** Winch length goal (blocks); persisted. Equals {@link #length} at rest. */
        double lengthGoal;
        double baseline;
        @Nullable RopeStrand live;
        boolean dormant;
        @Nullable Boolean lastPowered;
        /** True only while redstone power actively extended the strand; prevents Create/manual/reloaded ropes from auto-retracting. */
        boolean redstoneExtended;
        int autoTicker;
        int syncTicker;
        float @Nullable [] lastSynced;
        /** Round 4 (bug 2): world anchors at the last snapshot, for endpoint-motion forced sync. */
        @Nullable Vec3 lastSyncedA;
        @Nullable Vec3 lastSyncedB;
        /** S2: reusable comparison scratch for maybeSync (no per-tick allocation while idle). */
        float @Nullable [] syncScratch;

        // --- R3: endpoint distance-joint lifecycle (server thread only) ---
        /** Confirmed live joint id, or null while absent / creation pending. */
        @Nullable Integer jointId;
        /** A create request is in flight (2.4 callback not yet marshaled back). */
        boolean jointPending;
        /** Generation token: bumped on every create request and every destroy, so a stale creation
         *  callback (strand severed / dormant / re-requested meanwhile) removes its own joint. */
        int jointGen;
        /** maxDistance the live/pending joint was created with (blocks). */
        double jointLength;
        /** Local anchors the live/pending joint was created with (detect holder rotation). */
        @Nullable Vec3 jointAnchorA;
        @Nullable Vec3 jointAnchorB;
        /** Round 8: endpoint ship ids the live/pending joint was created with (detect assembly/change). */
        @Nullable Long jointShipA;
        @Nullable Long jointShipB;
        /** Effective stiffness (mass-scaled), damping, and maxForce the live/pending joint was last
         *  parameterized with, so a runtime config edit or ship mass change refreshes even a resting
         *  joint. -1 = unset. */
        double jointStiffness = -1.0;
        double jointDamping = -1.0;
        double jointMaxForce = -1.0;
        /** Round 8: per-strand tick counter for the 100-tick periodic native-joint diagnostic log. */
        int jointLogTicker;

        // --- Unilateral axial velocity damper lifecycle (VS 2.3 companion to VSRopeConstraint) ---
        boolean damperActive;
        long damperShipA = -1L;
        long damperShipB = -1L;

        // --- Round 6: explicit PD distance-spring lifecycle (VS 2.3; server thread only) ---
        /** Stable per-strand key for the PD springs registered in each endpoint ship's PhysObjectCore.
         *  Transient (not persisted): springs are ephemeral and rebuilt from RopeSavedData on reload;
         *  a stale spring from a previous session self-TTLs (500 ms) on the physics thread. */
        final UUID ropeId = UUID.randomUUID();
        /** True while PD springs are published (2.3 path). Gates the create/destroy lifecycle log. */
        boolean pdActive;
        /** Ship ids the PD springs were published to (start/end), for explicit removal on destroy.
         *  -1 = none. A ship that unloaded before removal is cleaned by the spring's self-TTL. */
        long pdShipA = -1L;
        long pdShipB = -1L;
        /** Per-strand tick counter for the 100-tick periodic PD diagnostic log. */
        int pdLogTicker;

        // --- R2: last resolved WORLD anchors, for world-space removal targeting ---
        @Nullable Vec3 lastWorldA;
        @Nullable Vec3 lastWorldB;

        StrandEntry(final BlockPos owner, final BlockPos end, final double length, final double baseline) {
            this.owner = owner.immutable();
            this.end = end.immutable();
            this.start = new RopeEndpoint(RopeEndpoint.Type.START, owner);
            this.finish = new RopeEndpoint(RopeEndpoint.Type.END, end);
            this.length = length;
            this.physLength = length;
            this.lengthGoal = length;
            this.baseline = baseline;
        }
    }

    private static LevelRopes getLevelRopes(final ServerLevel level) {
        final LevelRopes ropes = LEVELS.computeIfAbsent(level.dimension(), k -> new LevelRopes());
        if (!ropes.loadedFromData) {
            ropes.loadedFromData = true;
            for (final RopeSavedData.Record record : RopeSavedData.get(level).getRecords()) {
                if (!ropes.strands.containsKey(record.owner())) {
                    final StrandEntry restored = new StrandEntry(
                            record.owner(), record.end(), record.length(), record.baseline());
                    restored.redstoneExtended = record.redstoneExtended();
                    ropes.strands.put(record.owner(), restored);
                }
            }
        }
        return ropes;
    }

    @Nullable
    private static StrandEntry findEntry(final LevelRopes ropes, final BlockPos holderPos) {
        final StrandEntry byOwner = ropes.strands.get(holderPos);
        if (byOwner != null) {
            return byOwner;
        }
        for (final StrandEntry entry : ropes.strands.values()) {
            if (entry.end.equals(holderPos)) {
                return entry;
            }
        }
        return null;
    }

    private static void persist(final ServerLevel level, final LevelRopes ropes) {
        final List<RopeSavedData.Record> records = new ArrayList<>(ropes.strands.size());
        for (final StrandEntry entry : ropes.strands.values()) {
            // R3: persist the winch GOAL (settled length), so a reload restores the target even if a
            // smooth lerp was in flight; the transient animated length is not persisted.
            records.add(new RopeSavedData.Record(
                    entry.owner, entry.end, entry.lengthGoal, entry.baseline, entry.redstoneExtended));
        }
        RopeSavedData.get(level).replaceRecords(records);
    }

    // ---------------------------------------------------------------------------------------------
    // Lifecycle hooks (ModCommonEvents)
    // ---------------------------------------------------------------------------------------------

    /** Fresh state on every server start / world switch (singleplayer, LAN). */
    public static void reset() {
        LEVELS.clear();
        WINCH_COOLDOWNS.clear();
    }

    /** Decrements all per-player winch cooldowns by one. Call once per server tick (END phase). */
    public static void tickCooldowns() {
        if (WINCH_COOLDOWNS.isEmpty()) {
            return;
        }
        final Iterator<Map.Entry<UUID, Integer>> iterator = WINCH_COOLDOWNS.entrySet().iterator();
        while (iterator.hasNext()) {
            final Map.Entry<UUID, Integer> entry = iterator.next();
            final int remaining = entry.getValue() - 1;
            if (remaining <= 0) {
                iterator.remove();
            } else {
                entry.setValue(remaining);
            }
        }
    }

    /** Cleanup on player logout (prevents stale cooldown entries). */
    public static void onPlayerLogout(final UUID uuid) {
        WINCH_COOLDOWNS.remove(uuid);
    }

    /** Drop the live registry when a level unloads; persisted records stay in the level's SavedData. */
    public static void onLevelUnload(final Level level) {
        if (level.isClientSide()) {
            return;
        }
        final LevelRopes ropes = LEVELS.remove(level.dimension());
        // S1 (defensive): destroy live endpoint joints BEFORE dropping the registry. On 2.3 the
        // constraint store is server-global and outlives a dimension unload — a surviving joint would
        // duplicate when the strand is rebuilt from RopeSavedData after the dimension reloads (W1).
        // On 2.4 the GTPA map is never pruned either, so removeConstraint stays a safe queue enqueue
        // mid-unload (javap-verified 2.4.11); the pipeline teardown drops any remainder. The W1 dedup
        // in createRopeJoint is the second line of defense if a removal ever fails to land.
        if (ropes != null && level instanceof ServerLevel serverLevel) {
            for (final StrandEntry entry : ropes.strands.values()) {
                destroyRopeJoint(serverLevel, entry, "level-unload");
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Server tick
    // ---------------------------------------------------------------------------------------------

    /** Once per server tick (END phase): validation, simulation, tension, winch drive, sync. */
    public static void tick(final MinecraftServer server) {
        for (final ServerLevel level : server.getAllLevels()) {
            final LevelRopes ropes = getLevelRopes(level);
            if (ropes.strands.isEmpty()) {
                continue;
            }
            final Iterator<Map.Entry<BlockPos, StrandEntry>> iterator = ropes.strands.entrySet().iterator();
            while (iterator.hasNext()) {
                final StrandEntry entry = iterator.next().getValue();
                final RopeEndpoint.Resolved ra = entry.start.resolve(level);
                final RopeEndpoint.Resolved rb = entry.finish.resolve(level);

                if (ra.status() == RopeEndpoint.Status.BROKEN || rb.status() == RopeEndpoint.Status.BROKEN) {
                    final BlockPos dropPos = ra.status() == RopeEndpoint.Status.BROKEN ? entry.owner : entry.end;
                    destroyRopeJoint(level, entry, "sever");
                    iterator.remove();
                    persist(level, ropes);
                    if (level.hasChunkAt(dropPos)) {
                        Block.popResource(level, dropPos, couplingStack());
                    }
                    broadcastRemoval(level, entry);
                    continue;
                }
                if (ra.status() == RopeEndpoint.Status.UNLOADED || rb.status() == RopeEndpoint.Status.UNLOADED) {
                    // R3: drop the joint while dormant — an endpoint ship may unload with its chunk.
                    destroyRopeJoint(level, entry, "dormant");
                    entry.dormant = true; // keep state; resume when both chunks load again
                    continue;
                }

                // R2: cache the resolved WORLD anchors for world-space removal targeting.
                entry.lastWorldA = ra.anchorWorld();
                entry.lastWorldB = rb.anchorWorld();

                // R3: smooth winch length lerp (discrete drives), velocity-preserving visual update.
                if (!entry.dormant) {
                    lerpLength(entry, ra, rb);
                }

                // Both endpoints valid. (Re)build the live chain lazily — never during chunk load.
                if (entry.live == null) {
                    entry.live = RopeStrand.create(entry.start, entry.finish, ra.anchorWorld(), rb.anchorWorld(),
                            entry.length, PhysModServerConfig.getRopeSegmentLength(), PhysModServerConfig.getRopeMaxLength());
                    entry.dormant = false;
                } else if (entry.dormant) {
                    // Wake up: relayout between the (possibly moved) anchors, zero velocity; settle any
                    // in-flight winch animation (the drive re-issues a goal next tick if still powered).
                    entry.lengthGoal = entry.length;
                    entry.physLength = entry.length; // R4: joint restarts at the settled visual length
                    entry.live.setLength(entry.length, ra.anchorWorld(), rb.anchorWorld(),
                            PhysModServerConfig.getRopeSegmentLength(), PhysModServerConfig.getRopeMaxLength());
                    entry.dormant = false;
                }

                final RopeStrand strand = entry.live;
                strand.tick(level, ra.anchorWorld(), rb.anchorWorld());
                tickWinch(level, ropes, entry, ra, rb);
                // R4 (bug 4): slew-limit the physical maxDistance before syncing the joint.
                // Round 4 (bug 3): rate limit only — no absolute floor, so the winch can pull.
                slewPhysicalLength(entry);
                // R3: the physical length limit is the implicit endpoint joint (not Verlet impulses).
                syncRopeJoint(level, entry, ra, rb);
                maybeSync(level, entry, strand, ra, rb);
            }
        }
    }

    /**
     * R3: lerps the animated VISUAL length toward the winch goal for DISCRETE drives (manual /
     * redstone), using the velocity-preserving {@link RopeStrand#setLengthSmooth} (no instant resample
     * / velocity reset, no retension). The continuous Create kinetic drive applies its small per-tick
     * delta directly through {@link #changeLength} (already smooth). R4 (bug 4): this exponential lerp
     * is VISUAL only — the joint maxDistance is slew-limited separately in {@link #slewPhysicalLength}.
     */
    private static void lerpLength(final StrandEntry entry, final RopeEndpoint.Resolved ra, final RopeEndpoint.Resolved rb) {
        final double delta = entry.lengthGoal - entry.length;
        if (Math.abs(delta) <= EPS) {
            return;
        }
        double next = entry.length + delta * WINCH_LERP;
        if (Math.abs(entry.lengthGoal - next) <= JOINT_LENGTH_EPS) {
            next = entry.lengthGoal;
        }
        entry.length = next;
        if (entry.live != null) {
            entry.live.setLengthSmooth(next, ra.anchorWorld(), rb.anchorWorld(),
                    PhysModServerConfig.getRopeSegmentLength(), PhysModServerConfig.getRopeMaxLength());
        }
    }

    /**
     * R4 (bug 4): moves the physical joint maxDistance ({@link StrandEntry#physLength}) toward the
     * animated visual length with a CONSTANT slew-rate limit instead of the exponential winch lerp:
     * <ul>
     *   <li>pay-out (target grows): follow immediately — more slack never accelerates the ships;</li>
     *   <li>retract (target shrinks): at most {@link #RETRACT_SLEW} blocks/tick (original kinetic
     *       {@code clamp(speed/512, ±0.49)}).</li>
     * </ul>
     * <b>Round 4 (bug 3):</b> the old absolute floor {@code max(next, endDist − RETRACT_SLEW)} pinned
     * maxDistance ≈ live separation − 0.49, so the joint stretch never exceeded ~0.49 and the pull
     * force stalled at stiffness·0.49 ≈ 73 N — far too weak to reel a ship in ("no pull after paying
     * out"). The floor is REMOVED: maxDistance may now drop BELOW the live anchor separation, building
     * real stretch (force = stiffness·stretch) so the winch actually pulls the ship toward the winch.
     * Slingshot protection is preserved by the RATE limit (the limit shrinks ≤0.49/tick, never a sudden
     * drop) together with the finite joint stiffness/damping (a damped spring, bounded force) — not by
     * blocking the pull. If a ship is held by other constraints the stretch (and thus the bounded pull)
     * simply grows until it yields or the winch reaches its goal.
     */
    private static void slewPhysicalLength(final StrandEntry entry) {
        final double target = entry.length;
        if (!Double.isFinite(target)) {
            return;
        }
        final double next;
        if (target >= entry.physLength) {
            next = target;
        } else {
            next = Math.max(target, entry.physLength - RETRACT_SLEW);
        }
        // Keep the physical maxDistance out of the degenerate near-zero regime at the reel-in limit
        // (the joint must stay valid so the rope keeps pulling/holding at minimum length).
        entry.physLength = Math.max(next, MIN_ROPE_LENGTH);
    }

    // ---------------------------------------------------------------------------------------------
    // R3: endpoint distance joint — the physical length limit (Verlet chain is visual-only)
    // ---------------------------------------------------------------------------------------------

    /**
     * Keeps the endpoint distance joint in sync with the strand: creates it when both ends resolve
     * and at least one is physical, updates {@code maxDistance}/anchors/compliance when the winch
     * length, ship mass, or config changes, and removes it otherwise. The joint is a unilateral
     * max-distance limit ({@code minDistance=0} → slack below the rope length), solved IMPLICITLY by
     * VS2 on BOTH 2.3 ({@code VSRopeConstraint}) and 2.4 ({@code VSDistanceJoint}).
     *
     * <p><b>Round 8 (VMod + VS Tournament parity on VS 2.3 &amp; 2.4):</b>
     * <ul>
     *   <li><b>Mass-scaled near-rigid compliance</b> (VS Tournament formula): VS2 ships weigh tens of
     *       tons (10 000–100 000+ kg). {@code refMass = max(1.0, massA, massB)} over physical ends;
     *       {@code effK = min(1e8, max(rope.jointStiffness, reducedMass * 500))} →
     *       {@code compliance = max(1e-12, 1 / effK)} (static sag &lt; 0.02 blocks at any mass),
     *       100 t → 1e-10; static sag &lt; 0.001 blocks at any ship mass).</li>
     *   <li><b>No companion damper on 2.3:</b> passes {@code damping = null} on 2.3 (and
     *       {@code VsCompat23} also skips {@code VSPosDampingConstraint} for rope constraints).</li>
     *   <li><b>Same-ship guard (VMod parity):</b> when both ends sit on the same ship, any joint is
     *       destroyed and the strand runs visual-only.</li>
     *   <li><b>Slingshot protection preserved:</b> {@code maxDistance} follows the slew-limited
     *       {@link StrandEntry#physLength} (&le;0.49 blocks/tick retract).</li>
     * </ul>
     */
    private static void syncRopeJoint(
            final ServerLevel level, final StrandEntry entry,
            final RopeEndpoint.Resolved ra, final RopeEndpoint.Resolved rb
    ) {
        final boolean want = ra.isOk() && rb.isOk() && (ra.isPhysical() || rb.isPhysical());
        if (!want) {
            destroyRopeJoint(level, entry, "no-physics-end");
            return;
        }
        // Round 8 (VMod parity): both ends on the SAME ship -> rigid body already holds the distance;
        // destroy any joint and keep the rope visual-only (Verlet still ticks/syncs).
        if (isSameShip(ra, rb)) {
            destroyRopeJoint(level, entry, "same-ship");
            return;
        }
        double len = entry.physLength;
        if (!Double.isFinite(len)) {
            return;
        }
        // Final safety: the physical length limit must ALWAYS be a valid positive value. Clamp instead
        // of skipping at small length — a degenerate limit at the reel-in limit is exactly what made the
        // rope stop pulling/holding. Preserved (never destroyed) at minimum length / 2-node strands.
        len = Math.max(len, MIN_ROPE_LENGTH);
        // Reserve explicit PD path (inactive in round 8: requiresExplicitRopePd() == false on 2.3 & 2.4).
        if (VsCompatProvider.get().requiresExplicitRopePd()) {
            syncRopePd(level, entry, ra, rb, len);
            return;
        }
        final Long shipA = shipIdOf(ra);
        final Long shipB = shipIdOf(rb);
        final Vec3 la = ra.anchorLocal();
        final Vec3 lb = rb.anchorLocal();
        final double reducedMass = referenceMass(ra, rb);
        final double effK = effectiveJointStiffness(reducedMass);
        final double maxForce = effectiveJointMaxForce(reducedMass);
        final boolean isVs23 = "2.3".equals(VsCompatProvider.get().version());
        final double c = PhysModServerConfig.getRopeDamping();
        // Round 8: no companion VSPosDampingConstraint on 2.3 VSRopeConstraint (unilateral 60 Hz axial
        // damper in PhysObjectCore handles taut separating velocity instead, with zero force while slack).
        final @Nullable Float dampParam = isVs23 ? null : (float) c;
        final double trackedDamp = isVs23 ? 0.0 : c;
        if (entry.jointId != null) {
            final boolean shipsChanged = !Objects.equals(shipA, entry.jointShipA)
                    || !Objects.equals(shipB, entry.jointShipB);
            if (shipsChanged) {
                destroyRopeJoint(level, entry, "ship-changed");
                createRopeJoint(level, entry, ra, rb, len, la, lb, reducedMass, effK, maxForce, dampParam, trackedDamp);
            } else {
                final boolean kChanged = entry.jointStiffness <= 0.0
                        || Math.abs(entry.jointStiffness - effK) > Math.max(1.0, entry.jointStiffness * 1.0e-3);
                final boolean maxForceChanged = entry.jointMaxForce <= 0.0
                        || Math.abs(entry.jointMaxForce - maxForce) > Math.max(1.0, entry.jointMaxForce * 1.0e-3);
                // Live joint: refresh when length, local anchors, mass-scaled stiffness/maxForce, or damping changed.
                // On 2.3 updateDistanceConstraint removes and recreates synchronously (VMod Hydraulics pattern);
                // on 2.4 GTPA.updateJoint updates in place.
                if (Math.abs(entry.jointLength - len) > JOINT_LENGTH_EPS
                        || !la.equals(entry.jointAnchorA) || !lb.equals(entry.jointAnchorB)
                        || kChanged || maxForceChanged || entry.jointDamping != trackedDamp) {
                    final int newId = VsCompatProvider.get().updateDistanceConstraint(level, entry.jointId,
                            shipA, toV3(la), shipB, toV3(lb), 0.0f, (float) len,
                            (float) effK, dampParam, maxForce);
                    if (newId >= 0) {
                        entry.jointId = newId;
                        entry.jointLength = len;
                        entry.jointAnchorA = la;
                        entry.jointAnchorB = lb;
                        entry.jointShipA = shipA;
                        entry.jointShipB = shipB;
                        entry.jointStiffness = effK;
                        entry.jointDamping = trackedDamp;
                        entry.jointMaxForce = maxForce;
                    } else {
                        destroyRopeJoint(level, entry, "update-failed"); // recreate next tick
                    }
                }
            }
        } else if (!entry.jointPending) {
            createRopeJoint(level, entry, ra, rb, len, la, lb, reducedMass, effK, maxForce, dampParam, trackedDamp);
        }
        // On VS 2.3, VSRopeConstraint has no axial damping: publish our unilateral 60 Hz axial velocity
        // damper alongside the active joint so taut snap-separating ships damp smoothly without slack drag.
        if (isVs23) {
            if (entry.jointId != null || entry.jointPending) {
                syncRopeDamper(level, entry, ra, rb, len, effK, maxForce);
            } else if (entry.damperActive) {
                clearRopeDamper(level, entry);
            }
        }
        // Round 8: periodic per-strand diagnostic (every 100 ticks) so server logs prove constraint
        // creation and holding (liveDist vs physLength vs jointId) on both VS 2.3 and 2.4.
        if (++entry.jointLogTicker >= JOINT_LOG_PERIOD_TICKS) {
            entry.jointLogTicker = 0;
            if (PhysModServerConfig.isRopeDebugLog() && PhysMod.LOGGER.isDebugEnabled()) {
                final double liveDist = ra.anchorWorld().distanceTo(rb.anchorWorld());
                final double stretch = liveDist - len;
                final double compliance = Math.max(MIN_COMPLIANCE, 1.0 / (float) effK);
                PhysMod.LOGGER.debug(
                        "[ROPE joint] tick owner={} end={} liveDist={} physLength={} stretch={} jointId={} shipA={} shipB={} mEff={} effK={} maxF={} compliance={}",
                        entry.owner.toShortString(), entry.end.toShortString(),
                        String.format(Locale.ROOT, "%.3f", liveDist),
                        String.format(Locale.ROOT, "%.3f", len),
                        String.format(Locale.ROOT, "%.3f", stretch),
                        entry.jointId, shipA, shipB,
                        String.format(Locale.ROOT, "%.1f", reducedMass),
                        String.format(Locale.ROOT, "%.3e", effK),
                        String.format(Locale.ROOT, "%.3e", maxForce),
                        String.format(Locale.ROOT, "%.3e", compliance));
            }
        }
    }

    private static void createRopeJoint(
            final ServerLevel level, final StrandEntry entry,
            final RopeEndpoint.Resolved ra, final RopeEndpoint.Resolved rb,
            final double len, final Vec3 la, final Vec3 lb,
            final double reducedMass, final double effK, final double maxForce,
            @Nullable final Float dampParam, final double trackedDamp
    ) {
        final int gen = ++entry.jointGen;
        final Long shipA = shipIdOf(ra);
        final Long shipB = shipIdOf(rb);
        entry.jointPending = true;
        entry.jointLength = len;
        entry.jointAnchorA = la;
        entry.jointAnchorB = lb;
        entry.jointShipA = shipA;
        entry.jointShipB = shipB;
        entry.jointStiffness = effK;
        entry.jointDamping = trackedDamp;
        entry.jointMaxForce = maxForce;
        final Vector3d va = toV3(la);
        final Vector3d vb = toV3(lb);
        // W1 (defensive): a constraint between the same ships may have survived a world reload or a
        // dimension unload (2.3 game-stage store; this strand was rebuilt with jointId=null and knows
        // nothing about it). Sweep matching orphans FIRST so recreation cannot leave a stale duplicate
        // behind. No-op on 2.4 (serialized=false joints are never persisted). See ROPE.md «W1/S1/S2».
        VsCompatProvider.get().removeOrphanedDistanceConstraints(level, shipA, va, shipB, vb);
        final boolean accepted = VsCompatProvider.get().createDistanceConstraint(level,
                shipA, va, shipB, vb, 0.0f, (float) len,
                (float) effK, dampParam, maxForce, false,
                id -> {
                    // Server thread (marshaled from the physics thread on 2.4, direct on 2.3).
                    if (gen != entry.jointGen) {
                        // Stale: the strand was severed / went dormant / re-requested meanwhile.
                        VsCompatProvider.get().removeConstraint(level, id);
                        return;
                    }
                    entry.jointId = id;
                    entry.jointPending = false;
                    if (PhysModServerConfig.isRopeDebugLog()) {
                        final double compliance = Math.max(MIN_COMPLIANCE, 1.0 / (float) effK);
                        PhysMod.LOGGER.info(
                                "[ROPE joint] create owner={} end={} id={} shipA={} shipB={} mEff={} effK={} maxF={} compliance={} len={}",
                                entry.owner.toShortString(), entry.end.toShortString(), id,
                                shipA, shipB,
                                String.format(Locale.ROOT, "%.1f", reducedMass),
                                String.format(Locale.ROOT, "%.3e", effK),
                                String.format(Locale.ROOT, "%.3e", maxForce),
                                String.format(Locale.ROOT, "%.3e", compliance),
                                String.format(Locale.ROOT, "%.3f", len));
                    }
                });
        if (!accepted) {
            entry.jointPending = false; // retry next tick
        }
    }

    /**
     * Reduced mass (kg) of the physical endpoint ship(s), floored at 1.0 kg:
     * <ul>
     *   <li>Two physical ships: {@code (mA * mB) / (mA + mB)} — prevents a heavy towing ship from
     *       over-stiffening the joint and slingshotting a lighter towed ship.</li>
     *   <li>One physical ship + static world/ship: {@code mPhys}.</li>
     * </ul>
     */
    private static double referenceMass(final RopeEndpoint.Resolved ra, final RopeEndpoint.Resolved rb) {
        final double mA = endpointMass(ra);
        final double mB = endpointMass(rb);
        if (mA > 0.0 && mB > 0.0) {
            final double sum = mA + mB;
            final double reduced = sum > 0.0 && Double.isFinite(sum) ? (mA * mB) / sum : Math.min(mA, mB);
            return Double.isFinite(reduced) ? Math.max(1.0, reduced) : 1.0;
        }
        return Math.max(1.0, Math.max(mA, mB));
    }

    private static double endpointMass(final RopeEndpoint.Resolved r) {
        if (!r.isPhysical() || r.ship() == null) {
            return 0.0;
        }
        final var inertia = r.ship().getInertiaData();
        if (inertia == null) {
            return 0.0;
        }
        final double m = inertia.getMass();
        return Double.isFinite(m) && m > 0.0 ? m : 0.0;
    }

    /**
     * Mass-scaled effective joint stiffness (N/m): {@code k = min(1e8, max(rope.jointStiffness,
     * reducedMass * 500))} → natural frequency {@code omega ≈ 22.4 rad/s} (1g sag ~0.02 blocks,
     * numerically smooth under sudden acceleration).
     */
    private static double effectiveJointStiffness(final double reducedMass) {
        final double floorK = PhysModServerConfig.getRopeJointStiffness();
        final double scaled = Math.max(floorK, reducedMass * MASS_STIFFNESS_SCALE);
        return Math.min(scaled, MAX_EFFECTIVE_STIFFNESS);
    }

    /**
     * Mass-scaled per-constraint peak force cap (N): {@code clamp(reducedMass * 150, 2.5e4, 2.5e7)},
     * limiting peak snap-taut acceleration to ~15g instead of the 1e10 N rigid ceiling.
     */
    private static double effectiveJointMaxForce(final double reducedMass) {
        return Mth.clamp(reducedMass * MASS_MAX_FORCE_SCALE, MIN_ROPE_MAX_FORCE, MAX_ROPE_MAX_FORCE);
    }

    /**
     * Destroys the strand's physical length limit: the native joint (2.3/2.4), any unilateral axial
     * dampers (2.3), AND/OR any reserve explicit PD springs. {@code reason} is logged for diagnostics
     * ({@code rope.debugLog}). The generation token invalidates any pending native creation callback.
     */
    private static void destroyRopeJoint(final ServerLevel level, final StrandEntry entry, final String reason) {
        entry.jointGen++;            // invalidate any pending creation callback
        entry.jointPending = false;
        if (entry.jointId != null) {
            VsCompatProvider.get().removeConstraint(level, entry.jointId);
            if (PhysModServerConfig.isRopeDebugLog()) {
                PhysMod.LOGGER.info("[ROPE joint] destroy strand owner={} end={} jointId={} reason={}",
                        entry.owner.toShortString(), entry.end.toShortString(), entry.jointId, reason);
            }
            entry.jointId = null;
        }
        entry.jointLength = -1.0;
        entry.jointAnchorA = null;
        entry.jointAnchorB = null;
        entry.jointShipA = null;
        entry.jointShipB = null;
        entry.jointStiffness = -1.0;
        entry.jointDamping = -1.0;
        entry.jointMaxForce = -1.0;
        entry.jointLogTicker = 0;
        clearRopeDamper(level, entry);
        // Reserve explicit PD springs.
        if (entry.pdActive) {
            removeRopePdSpring(level, entry.pdShipA, entry.ropeId);
            removeRopePdSpring(level, entry.pdShipB, entry.ropeId);
            if (PhysModServerConfig.isRopeDebugLog()) {
                PhysMod.LOGGER.info("[ROPE PD] destroy strand owner={} end={} shipA={} shipB={} reason={}",
                        entry.owner.toShortString(), entry.end.toShortString(), entry.pdShipA, entry.pdShipB, reason);
            }
            entry.pdActive = false;
        }
        entry.pdShipA = -1L;
        entry.pdShipB = -1L;
        entry.pdLogTicker = 0;
    }

    // ---------------------------------------------------------------------------------------------
    // Unilateral axial velocity damper (VS 2.3 companion to native VSRopeConstraint)
    // ---------------------------------------------------------------------------------------------

    private static void syncRopeDamper(
            final ServerLevel level, final StrandEntry entry,
            final RopeEndpoint.Resolved ra, final RopeEndpoint.Resolved rb,
            final double len, final double effK, final double maxForce
    ) {
        final long idA = publishRopeDamperEnd(entry, ra, rb, len, effK, maxForce);
        final long idB = publishRopeDamperEnd(entry, rb, ra, len, effK, maxForce);
        if (entry.damperShipA >= 0L && entry.damperShipA != idA) {
            removeRopeDamper(level, entry.damperShipA, entry.ropeId);
        }
        entry.damperShipA = idA;
        if (entry.damperShipB >= 0L && entry.damperShipB != idB) {
            removeRopeDamper(level, entry.damperShipB, entry.ropeId);
        }
        entry.damperShipB = idB;
        entry.damperActive = idA >= 0L || idB >= 0L;
    }

    private static long publishRopeDamperEnd(
            final StrandEntry entry,
            final RopeEndpoint.Resolved self, final RopeEndpoint.Resolved other,
            final double len, final double effK, final double maxForce
    ) {
        if (!self.isPhysical()) {
            return -1L;
        }
        final LoadedServerShip ship = self.ship();
        if (ship == null) {
            return -1L;
        }
        final Vec3 anchorLocal = self.anchorLocal();
        final Vec3 otherAnchorWorld = other.anchorWorld();
        Vector3d otherVel = new Vector3d();
        double otherMass = 0.0;
        boolean otherStatic = true;
        final LoadedServerShip otherShip = other.ship();
        if (otherShip != null && !otherShip.isStatic()) {
            otherStatic = false;
            final var inertia = otherShip.getInertiaData();
            if (inertia != null) {
                otherMass = inertia.getMass();
            }
            final Vector3d otherCom = new Vector3d(otherShip.getTransform().getPositionInWorld());
            final Vector3d rOther = new Vector3d(otherAnchorWorld.x, otherAnchorWorld.y, otherAnchorWorld.z).sub(otherCom);
            otherVel = new Vector3d(otherShip.getVelocity()).add(new Vector3d(otherShip.getOmega()).cross(rOther));
        }
        if (!Double.isFinite(otherMass) || otherMass < 0.0) {
            otherMass = 0.0;
        }
        if (!otherVel.isFinite()) {
            otherVel.zero();
        }
        VsBridge.getOrCreatePhysObject(ship).putRopeDamper(
                entry.ropeId, toV3(anchorLocal), toV3(otherAnchorWorld), otherVel,
                otherMass, otherStatic, len, effK, maxForce);
        return ship.getId();
    }

    private static void removeRopeDamper(final ServerLevel level, final long shipId, final UUID ropeId) {
        if (shipId < 0L) {
            return;
        }
        final LoadedServerShip ship = VsCompatProvider.get().lookupLoadedShipById(level, shipId);
        if (ship != null) {
            VsBridge.getOrCreatePhysObject(ship).removeRopeDamper(ropeId);
        }
    }

    private static void clearRopeDamper(final ServerLevel level, final StrandEntry entry) {
        if (entry.damperActive) {
            removeRopeDamper(level, entry.damperShipA, entry.ropeId);
            removeRopeDamper(level, entry.damperShipB, entry.ropeId);
            entry.damperActive = false;
        }
        entry.damperShipA = -1L;
        entry.damperShipB = -1L;
    }

    private static boolean isSameShip(final RopeEndpoint.Resolved ra, final RopeEndpoint.Resolved rb) {
        return ra.ship() != null && rb.ship() != null && ra.ship().getId() == rb.ship().getId();
    }

    // ---------------------------------------------------------------------------------------------
    // Round 6: explicit one-way PD distance-spring (VS 2.3 — native VSRopeConstraint not enforced)
    // ---------------------------------------------------------------------------------------------

    /**
     * Publishes the rope PD spring to each physical endpoint ship (server thread, every tick). The
     * physics thread then applies the one-way pull at 60 Hz through the proven HANDLE force path. No
     * native constraint is created on this path (single clean mechanism, no double-count). On first
     * activation a legacy-orphan sweep removes any pre-round-6 VSRopeConstraint between the same ships
     * and anchors so an old world cannot double-count. Logs create + a per-strand 100-tick diagnostic
     * when {@code rope.debugLog} is on.
     *
     * <p><b>W1 (same-ship guard):</b> when BOTH ends resolve to the SAME ship, the PD publication is
     * SKIPPED entirely. Both {@link #publishRopePdEnd} calls would write into ONE {@code PhysObjectCore}
     * under the SAME {@code entry.ropeId} key — the second overwrites the first goal, leaving a single
     * unbalanced pull (B toward A) with no reactive force at A. During reel-in the stretch stays &gt; 0,
     * so that net force never vanishes and the ship self-accelerates / flies off. A rigid body already
     * holds the distance between two of its own points internally, so the rope is VISUAL-ONLY on 2.3 in
     * this case (the Verlet chain still ticks/syncs). Any springs published before the ends became
     * same-ship are removed explicitly. (2.4 is unaffected: the native joint's internal forces are
     * balanced by the solver.) Different-ship and static-world ends keep the full equal-and-opposite PD.
     *
     * <p><b>S2:</b> when an end transitions to non-physical ({@link #publishRopePdEnd} returns -1: the
     * holder became a static-world anchor or its ship turned static), its previously published spring is
     * removed explicitly from the tracked {@code pdShipA/B} id instead of waiting for the 500 ms self-TTL.
     */
    private static void syncRopePd(
            final ServerLevel level, final StrandEntry entry,
            final RopeEndpoint.Resolved ra, final RopeEndpoint.Resolved rb, final double len
    ) {
        // W1: both ends on the SAME ship -> rigid body holds the distance; skip PD (visual-only on 2.3).
        final boolean sameShip = ra.ship() != null && rb.ship() != null
                && ra.ship().getId() == rb.ship().getId();
        if (sameShip) {
            if (entry.pdActive) {
                // Drop springs published before the ends became same-ship (both ids are the same ship;
                // the second removal is a harmless no-op). Do NOT wait for the self-TTL.
                removeRopePdSpring(level, entry.pdShipA, entry.ropeId);
                removeRopePdSpring(level, entry.pdShipB, entry.ropeId);
                if (PhysModServerConfig.isRopeDebugLog()) {
                    PhysMod.LOGGER.info("[ROPE PD] destroy strand owner={} end={} shipA={} shipB={} reason=same-ship (visual-only)",
                            entry.owner.toShortString(), entry.end.toShortString(), entry.pdShipA, entry.pdShipB);
                }
                entry.pdActive = false;
            }
            entry.pdShipA = -1L;
            entry.pdShipB = -1L;
        } else {
            if (!entry.pdActive) {
                // Defensive: clear any surviving native rope constraint (pre-round-6 world / dimension
                // reload) between the same ships + anchors. No-op when none survived.
                VsCompatProvider.get().removeOrphanedDistanceConstraints(
                        level, shipIdOf(ra), toV3(ra.anchorLocal()), shipIdOf(rb), toV3(rb.anchorLocal()));
            }
            final long idA = publishRopePdEnd(level, entry, ra, rb, len);
            final long idB = publishRopePdEnd(level, entry, rb, ra, len);
            // S2: an end that became non-physical (id=-1) drops its old spring explicitly (no TTL wait).
            if (idA >= 0L) {
                entry.pdShipA = idA;
            } else if (entry.pdShipA >= 0L) {
                removeRopePdSpring(level, entry.pdShipA, entry.ropeId);
                entry.pdShipA = -1L;
            }
            if (idB >= 0L) {
                entry.pdShipB = idB;
            } else if (entry.pdShipB >= 0L) {
                removeRopePdSpring(level, entry.pdShipB, entry.ropeId);
                entry.pdShipB = -1L;
            }
            if (!entry.pdActive && (idA >= 0L || idB >= 0L)) {
                entry.pdActive = true;
                if (PhysModServerConfig.isRopeDebugLog()) {
                    PhysMod.LOGGER.info("[ROPE PD] create strand owner={} end={} shipA={} shipB={} maxDist={} pdK={} pdCap={}",
                            entry.owner.toShortString(), entry.end.toShortString(), entry.pdShipA, entry.pdShipB,
                            String.format("%.3f", len), String.format("%.1f", PhysModServerConfig.getRopePdStiffness()),
                            String.format("%.1f", PhysModServerConfig.getRopePdMaxForce()));
                }
            }
        }
        // Periodic per-strand diagnostic (every 100 ticks): liveDist vs physLength vs applied force.
        // Runs in BOTH modes; same-ship shows forceA/forceB=0 + mode=visual-only so the log never masks
        // the state (a same-ship rope is intentionally force-free, not a "does not hold" bug).
        if (++entry.pdLogTicker >= JOINT_LOG_PERIOD_TICKS) {
            entry.pdLogTicker = 0;
            if (PhysModServerConfig.isRopeDebugLog()) {
                logPdDiagnostic(level, entry, ra, rb, len, sameShip);
            }
        }
    }

    /**
     * Publishes one end of the PD spring onto {@code self}'s ship core (server thread). Returns the
     * ship id published to, or -1 when this end is not a physical ship (static-world / static-ship end
     * receives no force — the OTHER end's spring pulls against it). The far endpoint ({@code other}) is
     * snapshotted from the game-stage ship: world anchor, point velocity {@code v + omega×r}, mass. A
     * static-world far end publishes zero velocity / zero mass / {@code otherStatic=true}.
     */
    private static long publishRopePdEnd(
            final ServerLevel level, final StrandEntry entry,
            final RopeEndpoint.Resolved self, final RopeEndpoint.Resolved other, final double len
    ) {
        if (!self.isPhysical()) {
            return -1L;
        }
        final LoadedServerShip ship = self.ship();
        if (ship == null) {
            return -1L;
        }
        final Vec3 anchorLocal = self.anchorLocal();
        final Vec3 otherAnchorWorld = other.anchorWorld();
        Vector3d otherVel = new Vector3d();
        double otherMass = 0.0;
        boolean otherStatic = true;
        final LoadedServerShip otherShip = other.ship();
        if (otherShip != null && !otherShip.isStatic()) {
            otherStatic = false;
            final var inertia = otherShip.getInertiaData();
            if (inertia != null) {
                otherMass = inertia.getMass();
            }
            // Far anchor point velocity in world axes: v + omega × (anchorWorld - COM).
            final Vector3d otherCom = new Vector3d(otherShip.getTransform().getPositionInWorld());
            final Vector3d rOther = new Vector3d(otherAnchorWorld.x, otherAnchorWorld.y, otherAnchorWorld.z).sub(otherCom);
            otherVel = new Vector3d(otherShip.getVelocity()).add(new Vector3d(otherShip.getOmega()).cross(rOther));
        }
        if (!Double.isFinite(otherMass) || otherMass < 0.0) {
            otherMass = 0.0;
        }
        if (!otherVel.isFinite()) {
            otherVel.zero();
        }
        VsBridge.getOrCreatePhysObject(ship).putRopeSpring(
                entry.ropeId, toV3(anchorLocal), toV3(otherAnchorWorld), otherVel, otherMass, otherStatic, len);
        return ship.getId();
    }

    /** Removes a strand's PD spring from one endpoint ship (server thread). Unloaded ship → self-TTL. */
    private static void removeRopePdSpring(final ServerLevel level, final long shipId, final UUID ropeId) {
        if (shipId < 0L) {
            return;
        }
        final LoadedServerShip ship = VsCompatProvider.get().lookupLoadedShipById(level, shipId);
        if (ship != null) {
            VsBridge.getOrCreatePhysObject(ship).removeRopeSpring(ropeId);
        }
    }

    /**
     * Per-strand 100-tick diagnostic: live anchor separation vs the physical length limit vs the force
     * magnitude the physics thread actually applied at each end (read back from the cores). A holding
     * rope shows {@code liveDist ≈ physLength} (small stretch) with a non-zero force balancing the load;
     * a rope that "does not hold" shows liveDist growing far past physLength with zero/absent force.
     * {@code sameShip} (W1) marks the intentional visual-only case: forceA/forceB=0 because the rigid
     * body holds the distance itself — NOT a holding failure.
     */
    private static void logPdDiagnostic(
            final ServerLevel level, final StrandEntry entry,
            final RopeEndpoint.Resolved ra, final RopeEndpoint.Resolved rb, final double len, final boolean sameShip
    ) {
        final double liveDist = ra.anchorWorld().distanceTo(rb.anchorWorld());
        final double stretch = liveDist - len;
        final double forceA = readRopePdForce(level, entry.pdShipA, entry.ropeId);
        final double forceB = readRopePdForce(level, entry.pdShipB, entry.ropeId);
        if (PhysMod.LOGGER.isDebugEnabled()) {
            PhysMod.LOGGER.debug("[ROPE PD] tick strand owner={} end={} liveDist={} physLength={} stretch={} forceA={} forceB={} shipA={} shipB={} mode={}",
                    entry.owner.toShortString(), entry.end.toShortString(),
                    String.format("%.3f", liveDist), String.format("%.3f", len), String.format("%.3f", stretch),
                    String.format("%.1f", forceA), String.format("%.1f", forceB), entry.pdShipA, entry.pdShipB,
                    sameShip ? "visual-only(same-ship)" : "PD");
        }
    }

    private static double readRopePdForce(final ServerLevel level, final long shipId, final UUID ropeId) {
        if (shipId < 0L) {
            return 0.0;
        }
        final LoadedServerShip ship = VsCompatProvider.get().lookupLoadedShipById(level, shipId);
        return ship != null ? VsBridge.getOrCreatePhysObject(ship).getRopeSpringForce(ropeId) : 0.0;
    }

    @Nullable
    private static Long shipIdOf(final RopeEndpoint.Resolved r) {
        return r.ship() != null ? r.ship().getId() : null;
    }

    private static Vector3d toV3(final Vec3 v) {
        return new Vector3d(v.x, v.y, v.z);
    }

    // ---------------------------------------------------------------------------------------------
    // Winch drive (Create kinetic + redstone auto + shared length change)
    // ---------------------------------------------------------------------------------------------

    private static void tickWinch(
            final ServerLevel level, final LevelRopes ropes, final StrandEntry entry,
            final RopeEndpoint.Resolved ra, final RopeEndpoint.Resolved rb
    ) {
        // The driving winch is the owner if it is a winch, otherwise the END holder if it is one.
        BlockPos winchPos = null;
        if (level.getBlockState(entry.owner).getBlock() instanceof RopeHolder holder && holder.isWinch()) {
            winchPos = entry.owner;
        } else if (level.getBlockState(entry.end).getBlock() instanceof RopeHolder holder && holder.isWinch()) {
            winchPos = entry.end;
        }
        if (winchPos == null) {
            return;
        }
        final BlockEntity winchBe = level.getBlockEntity(winchPos);
        final boolean powered = winchBe instanceof RopeWinchDrive winch && winch.isPowered();
        if (entry.lastPowered == null) {
            entry.lastPowered = powered; // first tick after load: no spurious rising edge
        } else if (powered && !entry.lastPowered) {
            entry.baseline = entry.length; // rising edge: remember the reel-in target
            entry.autoTicker = 0;
            persist(level, ropes);
        } else if (!powered && entry.lastPowered) {
            entry.autoTicker = 0; // S6: falling edge restarts the reel-in timer (no early first step)
        }
        entry.lastPowered = powered;

        // Create kinetic drive (bug 4): while rotation is supplied it takes priority over the redstone
        // auto-step. getMovementSpeed() is 0 without Create / without rotation / when overstressed, so
        // the redstone fallback below runs unchanged in those cases.
        final double kineticSpeed = winchBe instanceof RopeWinchDrive winch ? winch.getMovementSpeed() : 0.0;
        if (kineticSpeed != 0.0) {
            tickKineticWinch(level, ropes, entry, ra, rb, kineticSpeed);
            return;
        }

        final double segLen = PhysModServerConfig.getRopeSegmentLength();
        final double minLength = Math.max(segLen, MIN_ROPE_LENGTH);
        final double maxLength = PhysModServerConfig.getRopeMaxLength() * segLen;
        final int stepTicks = PhysModServerConfig.getRopeWinchStepTicks();
        if (powered) {
            // Pay-out (extend) is ALWAYS allowed up to maxLength — never blocked by stretch.
            if (entry.lengthGoal < maxLength - EPS && ++entry.autoTicker >= stepTicks) {
                entry.autoTicker = 0;
                final double base = extendBase(entry, ra, rb, segLen, maxLength);
                final double prevGoal = entry.lengthGoal;
                changeLength(level, ropes, entry, base + segLen, ra, rb, false, true);
                if (entry.lengthGoal > prevGoal + EPS) {
                    entry.redstoneExtended = true;
                }
            }
        } else if (entry.redstoneExtended && entry.lengthGoal > entry.baseline + EPS) {
            if (++entry.autoTicker >= stepTicks) {
                entry.autoTicker = 0;
                final double floor = retractFloor(ra, rb, minLength, maxLength);
                if (entry.lengthGoal > floor + EPS) {
                    final double target = Math.max(Math.max(entry.baseline, floor), entry.lengthGoal - segLen);
                    changeLength(level, ropes, entry, target, ra, rb, false, true);
                } else if (endpointsImmovable(ra, rb)) {
                    entry.redstoneExtended = false;
                }
                if (entry.lengthGoal <= entry.baseline + EPS) {
                    entry.redstoneExtended = false;
                }
            }
        } else {
            entry.redstoneExtended = false;
            entry.autoTicker = 0;
        }
    }

    /**
     * Create kinetic drive (bug 4): applies one continuous length step of {@code movementSpeed}
     * blocks ({@code speed/512} clamped to &plusmn;0.49 by the BE). Positive pays out (ALWAYS allowed
     * up to {@code maxLength}, recovering cleanly from any previously over-retracted state), negative
     * reels in (floored by {@link #retractFloor} so the winch never winds virtual negative slack
     * against immovable or blocked endpoints).
     */
    private static void tickKineticWinch(
            final ServerLevel level, final LevelRopes ropes, final StrandEntry entry,
            final RopeEndpoint.Resolved ra, final RopeEndpoint.Resolved rb, final double movementSpeed
    ) {
        final double segLen = PhysModServerConfig.getRopeSegmentLength();
        final double minLength = Math.max(segLen, MIN_ROPE_LENGTH);
        final double maxLength = PhysModServerConfig.getRopeMaxLength() * segLen;
        if (movementSpeed > 0.0) {
            // Pay-out (extend) is ALWAYS allowed up to maxLength.
            if (entry.lengthGoal >= maxLength - EPS) {
                return;
            }
            final double base = extendBase(entry, ra, rb, segLen, maxLength);
            changeLength(level, ropes, entry, base + movementSpeed, ra, rb, true, false);
        } else if (movementSpeed < 0.0) {
            final double floor = retractFloor(ra, rb, minLength, maxLength);
            if (entry.lengthGoal <= floor + EPS) {
                return; // already at or below tension floor; do not wind deeper into virtual debt
            }
            final double target = Math.max(floor, entry.lengthGoal + movementSpeed);
            changeLength(level, ropes, entry, target, ra, rb, true, false);
        }
    }

    /** True when the two endpoints cannot move closer (both static world/static ships, or same rigid ship). */
    private static boolean endpointsImmovable(final RopeEndpoint.Resolved ra, final RopeEndpoint.Resolved rb) {
        return (!ra.isPhysical() && !rb.isPhysical()) || isSameShip(ra, rb);
    }

    /**
     * Lower bound for RETRACTING (reeling in) a rope:
     * <ul>
     *   <li>Immovable endpoints (two static blocks or same rigid ship): {@code max(minLength, endDist)}
     *       — pulls taut to a straight line and stops there so pay-out immediately releases slack.</li>
     *   <li>At least one physical ship: {@code minLength} (no stretch-based block, matching round 4–8
     *       pulling behavior) so the winch can always shorten {@code maxDistance} below live separation
     *       and overcome ground friction/gravity to drag or lift the ship. {@link #extendBase} still
     *       guarantees instant slack recovery whenever paying back out.</li>
     * </ul>
     */
    private static double retractFloor(
            final RopeEndpoint.Resolved ra, final RopeEndpoint.Resolved rb,
            final double minLength, final double maxLength
    ) {
        if (!endpointsImmovable(ra, rb)) {
            return minLength;
        }
        final double endDist = ra.anchorWorld().distanceTo(rb.anchorWorld());
        if (!Double.isFinite(endDist)) {
            return minLength;
        }
        return Mth.clamp(Math.max(minLength, endDist), minLength, maxLength);
    }

    /**
     * Starting length when PAYING OUT (extending): if the strand was previously over-retracted
     * well below live anchor separation (e.g. from an old save or blocked pull where
     * {@code lengthGoal < endDist - segLen * 0.5}), snaps the base up to {@code min(endDist, maxLength)}
     * so pay-out immediately releases tension and visibly regains slack/knots instead of burning steps
     * in invisible virtual debt.
     */
    private static double extendBase(
            final StrandEntry entry, final RopeEndpoint.Resolved ra, final RopeEndpoint.Resolved rb,
            final double segLen, final double maxLength
    ) {
        final double endDist = ra.anchorWorld().distanceTo(rb.anchorWorld());
        if (Double.isFinite(endDist) && entry.lengthGoal < endDist - segLen * 0.5) {
            return Math.min(endDist, maxLength);
        }
        return entry.lengthGoal;
    }

    /**
     * R3: sets the winch length GOAL. For discrete drives ({@code smooth=true}: manual / redstone) the
     * animated length lerps toward the goal in {@link #lerpLength} (velocity-preserving, no instant
     * resample, no retension); the continuous Create kinetic drive ({@code smooth=false}) applies its
     * small per-tick delta directly via {@link RopeStrand#setLengthSmooth}. Manual changes also move
     * the redstone reel-in baseline. The goal is persisted; the joint {@code maxDistance} follows the
     * animated length through {@link #syncRopeJoint}.
     */
    private static void changeLength(
            final ServerLevel level, final LevelRopes ropes, final StrandEntry entry, final double newLength,
            final RopeEndpoint.Resolved ra, final RopeEndpoint.Resolved rb, final boolean manual, final boolean smooth
    ) {
        final double segLen = PhysModServerConfig.getRopeSegmentLength();
        final double minLength = Math.max(segLen, MIN_ROPE_LENGTH);
        final double maxLength = PhysModServerConfig.getRopeMaxLength() * segLen;
        double target = Mth.clamp(newLength, minLength, maxLength);
        // Defensive retract tension floor across all winch drives: never wind below retractFloor,
        // and if already below it (e.g. old save), refuse further retraction without jumping upward.
        if (target < entry.lengthGoal) {
            final double floor = retractFloor(ra, rb, minLength, maxLength);
            if (entry.lengthGoal <= floor + EPS) {
                return;
            }
            target = Math.max(target, floor);
        }
        if (Math.abs(target - entry.lengthGoal) < EPS) {
            return;
        }
        entry.lengthGoal = target;
        if (manual) {
            entry.baseline = target;
            entry.redstoneExtended = false;
        }
        if (!smooth) {
            // Continuous kinetic drive: apply the delta immediately (already smooth), preserving node
            // velocity — a full resample only happens when the segment count changes.
            entry.length = target;
            if (entry.live != null) {
                entry.live.setLengthSmooth(target, ra.anchorWorld(), rb.anchorWorld(), segLen, PhysModServerConfig.getRopeMaxLength());
            }
            sendSnapshot(level, entry, entry.live, ra, rb);
        }
        persist(level, ropes);
    }

    // ---------------------------------------------------------------------------------------------
    // Interaction API (called from C2S packet handlers / block removal, server thread)
    // ---------------------------------------------------------------------------------------------

    /**
     * Attaches a new rope between two holders. Validates sender, item, chunks, blocks, BEs, ships,
     * distance ({@code rope.maxLength}), existing ropes and player reach. Consumes one coupling.
     */
    public static boolean attach(final ServerPlayer player, final BlockPos start, final BlockPos end) {
        final ServerLevel level = player.serverLevel();
        if (player.isSpectator() || !player.isAlive() || start.equals(end)) {
            feedback(player, "message.frontmine.rope.attach.invalid");
            return false;
        }
        if (!(player.getMainHandItem().getItem() instanceof RopeItem)) {
            feedback(player, "message.frontmine.rope.attach.invalid");
            return false;
        }
        final LevelRopes ropes = getLevelRopes(level);
        if (findEntry(ropes, start) != null || findEntry(ropes, end) != null) {
            feedback(player, "message.frontmine.rope.attach.occupied");
            return false;
        }
        final RopeEndpoint epA = new RopeEndpoint(RopeEndpoint.Type.START, start);
        final RopeEndpoint epB = new RopeEndpoint(RopeEndpoint.Type.END, end);
        final RopeEndpoint.Resolved ra = epA.resolve(level);
        final RopeEndpoint.Resolved rb = epB.resolve(level);
        if (!ra.isOk() || !rb.isOk()) {
            feedback(player, "message.frontmine.rope.attach.invalid");
            return false;
        }
        final double dist = ra.anchorWorld().distanceTo(rb.anchorWorld());
        final double segLen = PhysModServerConfig.getRopeSegmentLength();
        final double maxLength = PhysModServerConfig.getRopeMaxLength() * segLen;
        if (!Double.isFinite(dist) || dist < segLen || dist > maxLength) {
            feedback(player, "message.frontmine.rope.attach.range");
            return false;
        }
        final double reach = player.getBlockReach() + INTERACT_REACH_SLACK;
        if (player.getEyePosition().distanceTo(ra.anchorWorld()) > reach
                || player.getEyePosition().distanceTo(rb.anchorWorld()) > reach) {
            feedback(player, "message.frontmine.rope.attach.far");
            return false;
        }

        final StrandEntry entry = new StrandEntry(start, end, dist, dist);
        entry.live = RopeStrand.create(epA, epB, ra.anchorWorld(), rb.anchorWorld(), dist,
                segLen, PhysModServerConfig.getRopeMaxLength());
        entry.lastWorldA = ra.anchorWorld();
        entry.lastWorldB = rb.anchorWorld();
        ropes.strands.put(entry.owner, entry);
        if (!player.getAbilities().instabuild) {
            player.getMainHandItem().shrink(1);
        }
        persist(level, ropes);
        sendSnapshot(level, entry, entry.live, ra, rb);
        feedback(player, "message.frontmine.rope.attach.success");
        return true;
    }

    /**
     * Explicit detach (shift-use on a roped holder). Returns the coupling to the player (drops it at
     * the holder when the inventory is full) and notifies tracking clients. W3: the holder chunk must
     * be loaded, the endpoint must resolve, and reach is ALWAYS enforced — a non-OK endpoint refuses
     * the detach instead of bypassing validation.
     */
    public static boolean detach(final ServerPlayer player, final BlockPos pos) {
        final ServerLevel level = player.serverLevel();
        final LevelRopes ropes = getLevelRopes(level);
        final StrandEntry entry = findEntry(ropes, pos);
        if (entry == null || player.isSpectator() || !player.isAlive()) {
            feedback(player, "message.frontmine.rope.detach.none");
            return false;
        }
        if (!level.hasChunkAt(pos)) {
            feedback(player, "message.frontmine.rope.detach.none");
            return false;
        }
        final RopeEndpoint.Resolved resolved = new RopeEndpoint(RopeEndpoint.Type.START, pos).resolve(level);
        if (!resolved.isOk()) {
            feedback(player, "message.frontmine.rope.detach.none");
            return false;
        }
        final double reach = player.getBlockReach() + INTERACT_REACH_SLACK;
        if (player.getEyePosition().distanceTo(resolved.anchorWorld()) > reach) {
            feedback(player, "message.frontmine.rope.attach.far");
            return false;
        }
        destroyRopeJoint(level, entry, "detach");
        ropes.strands.remove(entry.owner);
        persist(level, ropes);
        if (!player.getAbilities().instabuild) {
            final ItemStack stack = couplingStack();
            if (!player.getInventory().add(stack)) {
                // W3: never drop into an unloaded chunk; fall back to the player's position.
                final BlockPos dropPos = level.hasChunkAt(pos) ? pos : player.blockPosition();
                Block.popResource(level, dropPos, stack);
            }
        }
        broadcastRemoval(level, entry);
        feedback(player, "message.frontmine.rope.detach.success");
        return true;
    }

    /**
     * Manual winch step: extend (+1 segment) or retract (−1 segment). Validates reach, holder, rope
     * presence and length bounds: pay-out is always allowed up to {@code maxLength} (recovering
     * cleanly from any over-retracted state), while retraction respects {@link #retractFloor}.
     * Rate-limited per player (W2): at most one attempt per {@link #WINCH_COOLDOWN_TICKS} ticks, so a
     * modified client cannot spam persist + snapshot broadcasts.
     */
    public static boolean winch(final ServerPlayer player, final BlockPos pos, final boolean extend) {
        // W2 abuse gate: silent refusal while on cooldown (no feedback spam, no work performed).
        if (WINCH_COOLDOWNS.getOrDefault(player.getUUID(), 0) > 0) {
            return false;
        }
        final ServerLevel level = player.serverLevel();
        final LevelRopes ropes = getLevelRopes(level);
        final StrandEntry entry = findEntry(ropes, pos);
        if (entry == null || player.isSpectator() || !player.isAlive()) {
            feedback(player, "message.frontmine.rope.winch.norope");
            return false;
        }
        if (!(level.getBlockState(pos).getBlock() instanceof RopeHolder holder) || !holder.isWinch()) {
            feedback(player, "message.frontmine.rope.winch.norope");
            return false;
        }
        final RopeEndpoint.Resolved ra = entry.start.resolve(level);
        final RopeEndpoint.Resolved rb = entry.finish.resolve(level);
        if (!ra.isOk() || !rb.isOk()) {
            feedback(player, "message.frontmine.rope.winch.norope");
            return false;
        }
        final double reach = player.getBlockReach() + INTERACT_REACH_SLACK;
        final Vec3 winchAnchor = pos.equals(entry.owner) ? ra.anchorWorld() : rb.anchorWorld();
        if (player.getEyePosition().distanceTo(winchAnchor) > reach) {
            feedback(player, "message.frontmine.rope.attach.far");
            return false;
        }
        // Consume the cooldown for every validated attempt (even refused max/min/stretch steps) so
        // repeated spam cannot flood feedback messages either.
        WINCH_COOLDOWNS.put(player.getUUID(), WINCH_COOLDOWN_TICKS);
        final double segLen = PhysModServerConfig.getRopeSegmentLength();
        final double minLength = Math.max(segLen, MIN_ROPE_LENGTH);
        final double maxLength = PhysModServerConfig.getRopeMaxLength() * segLen;
        if (extend) {
            if (entry.lengthGoal >= maxLength - EPS) {
                feedback(player, "message.frontmine.rope.winch.max");
                return false;
            }
            // Pay-out (extend) is ALWAYS allowed up to maxLength — never blocked by stretch.
            final double base = extendBase(entry, ra, rb, segLen, maxLength);
            changeLength(level, ropes, entry, base + segLen, ra, rb, true, true);
            return true;
        }
        if (entry.lengthGoal <= minLength + EPS) {
            feedback(player, "message.frontmine.rope.winch.min");
            return false;
        }
        final double floor = retractFloor(ra, rb, minLength, maxLength);
        if (entry.lengthGoal <= floor + EPS) {
            feedback(player, "message.frontmine.rope.winch.stretched");
            return false;
        }
        changeLength(level, ropes, entry, Math.max(floor, entry.lengthGoal - segLen), ra, rb, true, true);
        return true;
    }

    /**
     * Called from {@code RopeHolderBlock.onRemove} when a holder is removed by any means (mined,
     * exploded, replaced, ship disassembly). Severs the strand and drops the coupling at the holder.
     */
    public static void onHolderRemoved(final ServerLevel level, final BlockPos pos) {
        final LevelRopes ropes = getLevelRopes(level);
        final StrandEntry entry = findEntry(ropes, pos);
        if (entry == null) {
            return;
        }
        destroyRopeJoint(level, entry, "holder-removed");
        ropes.strands.remove(entry.owner);
        persist(level, ropes);
        Block.popResource(level, pos, couplingStack());
        broadcastRemoval(level, entry);
    }

    /** True when a rope is attached to the given holder (either end). Server thread only. */
    public static boolean hasRope(final ServerLevel level, final BlockPos pos) {
        return findEntry(getLevelRopes(level), pos) != null;
    }

    // ---------------------------------------------------------------------------------------------
    // Sync
    // ---------------------------------------------------------------------------------------------

    private static void maybeSync(
            final ServerLevel level, final StrandEntry entry, final RopeStrand strand,
            final RopeEndpoint.Resolved ra, final RopeEndpoint.Resolved rb
    ) {
        entry.syncTicker++;
        final int n = strand.nodeCount();
        // S2: reuse the comparison scratch across ticks; only an actual sync allocates (the packet
        // array built by sendSnapshot, which also refreshes lastSynced — W2 throttle).
        float[] nodes = entry.syncScratch;
        if (nodes == null || nodes.length != n * 3) {
            nodes = new float[n * 3];
            entry.syncScratch = nodes;
        }
        boolean moved = entry.lastSynced == null || entry.lastSynced.length != nodes.length;
        for (int i = 0; i < n; i++) {
            nodes[i * 3] = (float) strand.nodeX(i);
            nodes[i * 3 + 1] = (float) strand.nodeY(i);
            nodes[i * 3 + 2] = (float) strand.nodeZ(i);
            if (!moved) {
                final double dx = nodes[i * 3] - entry.lastSynced[i * 3];
                final double dy = nodes[i * 3 + 1] - entry.lastSynced[i * 3 + 1];
                final double dz = nodes[i * 3 + 2] - entry.lastSynced[i * 3 + 2];
                if (dx * dx + dy * dy + dz * dz > SYNC_THRESHOLD_SQ) {
                    moved = true;
                }
            }
        }
        // Round 4 (bug 2): force a sync when either endpoint ship moved since the last snapshot, even
        // below the per-node threshold — keeps the interior interpolating smoothly while ships move.
        if (!moved && entry.lastSyncedA != null && entry.lastSyncedB != null) {
            if (ra.anchorWorld().distanceToSqr(entry.lastSyncedA) > ENDPOINT_SYNC_EPS_SQ
                    || rb.anchorWorld().distanceToSqr(entry.lastSyncedB) > ENDPOINT_SYNC_EPS_SQ) {
                moved = true;
            }
        }
        if (moved || entry.syncTicker >= SYNC_KEEPALIVE_TICKS) {
            // lastSynced + syncTicker are refreshed by sendSnapshot (W2 throttle); the scratch must
            // NOT become lastSynced — it is overwritten in place on the next tick.
            entry.syncTicker = 0;
            sendSnapshot(level, entry, strand, ra, rb);
        }
    }

    /** Builds and sends one snapshot; every input is null-guarded (lesson #1168). */
    private static void sendSnapshot(
            final ServerLevel level, final StrandEntry entry, @Nullable final RopeStrand strand,
            final RopeEndpoint.Resolved ra, final RopeEndpoint.Resolved rb
    ) {
        if (level == null || entry == null || strand == null || !ra.isOk() || !rb.isOk()) {
            return;
        }
        final int n = strand.nodeCount();
        final float[] nodes = new float[n * 3];
        for (int i = 0; i < n; i++) {
            nodes[i * 3] = (float) strand.nodeX(i);
            nodes[i * 3 + 1] = (float) strand.nodeY(i);
            nodes[i * 3 + 2] = (float) strand.nodeZ(i);
        }
        // W2 throttle: a forced snapshot (attach / length change) counts as this tick's sync for the
        // strand, so maybeSync cannot emit a second snapshot in the same tick (at most 1 per tick).
        entry.lastSynced = nodes;
        entry.syncTicker = 0;
        // Round 4 (bug 2): remember the synced world anchors for endpoint-motion forced sync.
        entry.lastSyncedA = ra.anchorWorld();
        entry.lastSyncedB = rb.anchorWorld();
        final S2CRopeSnapshotPacket packet = new S2CRopeSnapshotPacket(
                entry.owner, entry.end,
                ra.ship() != null ? ra.ship().getId() : -1L,
                rb.ship() != null ? rb.ship().getId() : -1L,
                ra.anchorLocal(), rb.anchorLocal(),
                entry.length, level.getGameTime(), nodes, false);
        final Vec3 mid = ra.anchorWorld().add(rb.anchorWorld()).scale(0.5);
        final double radius = entry.length * 0.5 + SYNC_RADIUS_PAD;
        ModNetwork.CHANNEL.send(PacketDistributor.NEAR.with(() ->
                new PacketDistributor.TargetPoint(mid.x, mid.y, mid.z, radius, level.dimension())), packet);
    }

    /** Removal notification (sever / detach / holder break). Null-guarded; works without a live strand. */
    private static void broadcastRemoval(final ServerLevel level, final StrandEntry entry) {
        if (level == null || entry == null) {
            return;
        }
        final S2CRopeSnapshotPacket packet = new S2CRopeSnapshotPacket(
                entry.owner, entry.end, -1L, -1L, Vec3.ZERO, Vec3.ZERO, 0.0, level.getGameTime(), new float[0], true);
        // R2: target in WORLD coordinates (like sendSnapshot), NOT the shipyard holder block positions.
        // owner/end are shipyard coords for ship-mounted holders; once the ship moves, a shipyard-centered
        // removal packet misses the tracking players and the client strand (knot) lingers at the broken
        // holder. lastWorldA/B cache the last resolved world anchors (the broken end can no longer resolve).
        final Vec3 a = entry.lastWorldA != null ? entry.lastWorldA : Vec3.atCenterOf(entry.owner);
        final Vec3 b = entry.lastWorldB != null ? entry.lastWorldB : Vec3.atCenterOf(entry.end);
        final Vec3 center = a.add(b).scale(0.5);
        // S6: both operands in BLOCKS — getRopeMaxLength() counts segments, convert via segmentLength.
        final double radius = Math.max(entry.lengthGoal,
                PhysModServerConfig.getRopeMaxLength() * PhysModServerConfig.getRopeSegmentLength()) * 0.5 + SYNC_RADIUS_PAD;
        ModNetwork.CHANNEL.send(PacketDistributor.NEAR.with(() ->
                new PacketDistributor.TargetPoint(center.x, center.y, center.z, radius, level.dimension())), packet);
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private static ItemStack couplingStack() {
        return new ItemStack(ModItems.ROPE_COUPLING.get());
    }

    private static void feedback(final ServerPlayer player, final String key) {
        player.displayClientMessage(Component.translatable(key), true);
    }
}