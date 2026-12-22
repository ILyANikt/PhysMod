package com.physmod.physics.handle;

import com.physmod.config.PhysModServerConfig;
import com.physmod.content.handle.HandleBlock;
import com.physmod.content.handle.HandleBlockEntity;
import com.physmod.network.ModNetwork;
import com.physmod.network.S2CHandleHoldersPacket;
import com.physmod.physics.VsBridge;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.network.PacketDistributor;
import org.joml.Vector3d;
import org.valkyrienskies.core.api.ships.LoadedServerShip;
import org.valkyrienskies.core.api.ships.LoadedShip;
import org.valkyrienskies.mod.common.VSGameUtilsKt;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.UUID;

/**
 * Server-side HANDLE hold mechanic (Phase 2, see {@code docs/mechanics/HANDLE.md}; bug 7 redesign).
 *
 * <p>Per-player controller with a TTL map ({@value #HOLD_TTL_TICKS} ticks): the client refreshes the
 * TTL with periodic scroll/keepalive packets; missing updates, logout, death, gate violations or an
 * explicit stop release the hold. All state lives on the Minecraft server thread (plain HashMaps,
 * cleared on logout and {@code ServerAboutToStartEvent}).
 *
 * <p><b>Mode 1 (no shift, or ANY static-world handle) — pull the PLAYER (original client
 * velocity-steering).</b> The server applies NO force to any ship; the client steers its own
 * {@code deltaMovement} every client tick toward
 * {@code grabWorld + look * (-(desiredRange*0.4) - max(-look.y, 0))} (see
 * {@code com.physmod.client.handle.ClientHandleHandler}). The server only validates gates, refreshes
 * the TTL and resets fall distance. Scroll/W-S changes {@code desiredRange} within
 * {@code [1, min(maxRange, reach)]}. For a handle on static blocks the grab center is its world
 * position, so looking up at a handle above pulls the player up to it (climb/pull-up); stance is a
 * soft gate for mode 2 only, so hanging mid-air keeps the steering alive.
 *
 * <p><b>Mode 2 (shift, ship handles only) — pull the STRUCTURE with a CONTINUOUS PD force.</b> Bug 7 root cause: the old
 * implementation applied point impulses ({@code F * dt} once per 20 Hz server tick) — a shove without
 * holding. The original (Sable {@code HandleConstraint}) re-applies a PD motor EVERY physics substep.
 * Now the controller only publishes the goal {@code eye + look * max(holdFloor, desiredRange)} on the
 * server tick (20 Hz) into a {@link com.physmod.physics.PhysObjectCore} handle spring; the VS2 physics
 * thread (60 Hz) applies {@code F = stiffness*(goal - pointWorld) - damping*vPoint} (clamped to
 * {@code handleMaxForce}, default 7000 N — round 3 lowered it from H7's 20000 N for a calmer lift;
 * still far above the original 120 N so multi-block structures can be lifted) plus an angular damping torque, EVERY physics tick, through the version-neutral legacy force
 * dictionary (works on VS 2.3 and 2.4 without compat-layer changes). Scroll clamps to
 * [holdFloor, holdMax] (server-side ≤ 2.5 by default).
 *
 * <p>Gates (both modes): alive, empty main hand, not spectator, not elytra-flying, chunk loaded, handle
 * block present, {@code dist(goal, grab) <= (reach + dropDistanceSlack)^2}
 * (S1; configurable slack, default 4, original hardcoded 2) — violations release the hold. Ship handles
 * additionally require the ship loaded and non-static; handles on STATIC world blocks are valid holds
 * too (no ship): they always use mode 1 player-pull — shift is normalized to mode 1 because there is no
 * structure to move (climb/pull-up to a static handle). Stance ({@code onGround || inWater || flying ||
 * onClimbable}) is NOT a start or release condition: grabbing mid-air (falling/jumping) is allowed and
 * the hold persists in the air (original Sable mode 1 steering has no stance requirement). Stance and
 * riding the held ship act as <i>soft</i> gates for the MODE 2 SHIP FORCE only, every tick: while they
 * fail the mode 2 spring is removed (no force) but the hold persists — mode 1 player steering is
 * unaffected, so a falling player can grab a handle and pull themselves up. While held, fall distance
 * is reset every tick (no fall damage on release).
 *
 * <p>Threading: server thread only. The goal is volatile-published into the ship attachment; the
 * physics thread reads it and touches no Minecraft state.
 */
public final class HandleHoldController {
    /** Hold expires without a client keepalive after this many server ticks. */
    public static final int HOLD_TTL_TICKS = 20;
    /** Minimum ticks between two successful grabs per player (anti-spam). */
    private static final int START_COOLDOWN_TICKS = 5;
    /** Grace ticks after an explicit release during which PUNCH stays suppressed (the release click). */
    private static final int RELEASE_PUNCH_GRACE_TICKS = 2;
    /** Extra slack over min(maxRange, reach) allowed at grab time (network latency). */
    private static final double START_DISTANCE_SLACK = 0.5;
    /** Sentinel ship id for holds on STATIC world handles (no ship; always mode 1 player-pull). */
    private static final long NO_SHIP_ID = -1L;

    /** Server-thread-only per-player holds (UUID -> hold state). */
    private static final Map<UUID, Hold> HOLDS = new HashMap<>();
    /** Server-thread-only per-player grab cooldowns (UUID -> remaining ticks). */
    private static final Map<UUID, Integer> START_COOLDOWNS = new HashMap<>();
    /** Server-thread-only per-player post-release PUNCH suppression (UUID -> remaining ticks). */
    private static final Map<UUID, Integer> RELEASE_PUNCH_SUPPRESSION = new HashMap<>();

    private HandleHoldController() {
    }

    /** Mutable per-player hold state. Confined to the server thread. */
    private static final class Hold {
        final UUID playerId;
        final ResourceKey<Level> dimension;
        final BlockPos pos;
        final long shipId;
        /** True for handles on static world blocks (shipId = {@link #NO_SHIP_ID}, always mode 1). */
        final boolean staticHold;
        final boolean mode2;
        double desiredRange;
        int ttl = HOLD_TTL_TICKS;

        Hold(final UUID playerId, final ResourceKey<Level> dimension, final BlockPos pos, final long shipId,
             final boolean staticHold, final boolean mode2, final double desiredRange) {
            this.playerId = playerId;
            this.dimension = dimension;
            this.pos = pos;
            this.shipId = shipId;
            this.staticHold = staticHold;
            this.mode2 = mode2;
            this.desiredRange = desiredRange;
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Public API (called from network handlers / Forge events, server thread)
    // ---------------------------------------------------------------------------------------------

    /**
     * Attempts to start a hold. Validates every gate server-side; on success broadcasts the holder
     * to tracking clients and returns true. On failure the caller must send an inactive S2C entry
     * back to the sender so the optimistic client state is cleared.
     */
    public static boolean startHold(final ServerPlayer player, final BlockPos pos, final boolean mode2, double desiredRange) {
        final MinecraftServer server = player.getServer();
        final ServerLevel level = player.serverLevel();
        if (server == null) {
            return false;
        }
        if (player.isSpectator() || !player.isAlive() || !player.getMainHandItem().isEmpty() || player.isFallFlying()) {
            return false;
        }
        // NO stance gate at start: grabbing mid-air (falling/jumping) is allowed — mode 1 pulls the
        // player up to the handle (original Sable steering has no stance requirement). Stance only
        // soft-gates the mode 2 ship force in tick(); the hold itself persists in the air.
        final UUID uuid = player.getUUID();
        if (START_COOLDOWNS.getOrDefault(uuid, 0) > 0) {
            return false;
        }
        if (!level.hasChunkAt(pos)) {
            return false;
        }
        final BlockState state = level.getBlockState(pos);
        if (!(state.getBlock() instanceof HandleBlock)) {
            return false;
        }
        // Handles on STATIC world blocks are valid holds too: they pull the PLAYER (mode 1 client
        // steering, climb/pull-up). There is no structure to move, so shift is normalized to mode 1.
        final LoadedServerShip ship = VsBridge.getLoadedServerShipAt(level, pos).orElse(null);
        final boolean staticHold = ship == null || ship.isStatic();
        final boolean effectiveMode2 = mode2 && !staticHold;
        if (!staticHold) {
            final LoadedShip mounted = VSGameUtilsKt.getShipMountedTo(player);
            if (mounted != null && mounted.getId() == ship.getId()) {
                return false; // never hold the ship you stand on
            }
        }
        final Vec3 grabWorld = HandleBlockEntity.getGrabCenter(level, pos, state);
        final double distance = player.getEyePosition().distanceTo(grabWorld);
        final double maxStart = Math.min(PhysModServerConfig.getHandleMaxRange(), player.getBlockReach()) + START_DISTANCE_SLACK;
        if (!Double.isFinite(distance) || distance > maxStart) {
            return false;
        }
        desiredRange = clampDesiredRange(effectiveMode2, desiredRange, player.getBlockReach());

        // Replace an existing hold (grabbing a different handle switches).
        final Hold old = HOLDS.get(uuid);
        if (old != null) {
            final int oldHoldersBefore = countHolders(old.dimension, old.pos);
            HOLDS.remove(uuid);
            detachSpring(server, old);
            broadcast(server, player, old, false);
            if (!old.dimension.equals(level.dimension()) || !old.pos.equals(pos)) {
                updateComparatorIfNeeded(server, old, oldHoldersBefore);
            }
        }

        final int holdersBefore = countHolders(level.dimension(), pos);
        final Hold hold = new Hold(uuid, level.dimension(), pos.immutable(),
                staticHold ? NO_SHIP_ID : ship.getId(), staticHold, effectiveMode2, desiredRange);
        HOLDS.put(uuid, hold);
        START_COOLDOWNS.put(uuid, START_COOLDOWN_TICKS);
        player.resetFallDistance();
        if (effectiveMode2 && hasValidStance(player)) {
            // Continuous PD spring: the physics thread (60 Hz) applies the force every tick;
            // this only publishes the anchor + initial goal. Mode 1 has no server-side ship force.
            // Stance soft gate (original): mid-air the spring is not attached — tick() attaches it
            // once the stance becomes valid again; the hold itself is already live either way.
            final Vec3 grabLocal = HandleBlockEntity.getGrabCenterLocal(pos, state);
            VsBridge.getOrCreatePhysObject(ship).putHandleSpring(uuid, toJoml(grabLocal), toJoml(mode2Goal(player, hold)));
        }
        broadcast(server, player, hold, true);
        updateComparatorIfNeeded(server, hold, holdersBefore);
        return true;
    }

    /** Explicit release (client stop packet: RMB release / attack key / gate failure). Stops the continuous force / client steering. */
    public static void stopHold(final ServerPlayer player) {
        final UUID uuid = player.getUUID();
        final Hold hold = HOLDS.get(uuid);
        if (hold == null) {
            return;
        }
        final int holdersBefore = countHolders(hold.dimension, hold.pos);
        HOLDS.remove(uuid);
        // The release click must not also fire PUNCH: grace window covers stop/click packet ordering.
        RELEASE_PUNCH_SUPPRESSION.put(uuid, RELEASE_PUNCH_GRACE_TICKS);
        final MinecraftServer server = player.getServer();
        if (server == null) {
            return;
        }
        detachSpring(server, hold);
        updateComparatorIfNeeded(server, hold, holdersBefore);
        broadcast(server, player, hold, false);
    }

    /** Scroll / keepalive packet: updates the desired range (server-clamped) and refreshes the TTL. */
    public static void updateRange(final ServerPlayer player, final BlockPos pos, final double desiredRange) {
        final Hold hold = HOLDS.get(player.getUUID());
        if (hold == null || !hold.pos.equals(pos) || !Double.isFinite(desiredRange)) {
            return;
        }
        hold.desiredRange = clampDesiredRange(hold.mode2, desiredRange, player.getBlockReach());
        hold.ttl = HOLD_TTL_TICKS;
    }

    /** Number of players currently holding the handle at the given position (comparator output). */
    public static int countHolders(final ResourceKey<Level> dimension, final BlockPos pos) {
        int count = 0;
        for (final Hold hold : HOLDS.values()) {
            if (hold.dimension.equals(dimension) && hold.pos.equals(pos)) {
                count++;
            }
        }
        return count;
    }

    /** True while the player has an active handle hold (PUNCH is suppressed during a hold). */
    public static boolean hasActiveHold(final ServerPlayer player) {
        return HOLDS.containsKey(player.getUUID());
    }

    /**
     * True for a short grace window after an explicit release ({@link #stopHold}) so the attack-key
     * click that released the handle does not also trigger PUNCH, regardless of packet ordering.
     */
    public static boolean isReleasePunchSuppressed(final ServerPlayer player) {
        return RELEASE_PUNCH_SUPPRESSION.getOrDefault(player.getUUID(), 0) > 0;
    }

    /** Sends the current hold of {@code held} to a player who just started tracking them. */
    public static void sendHoldSnapshot(final ServerPlayer tracker, final ServerPlayer held) {
        final Hold hold = HOLDS.get(held.getUUID());
        if (hold != null) {
            ModNetwork.sendToPlayer(tracker,
                    S2CHandleHoldersPacket.single(held.getId(), hold.pos, hold.mode2, hold.desiredRange, true));
        }
    }

    /** Cleanup on player logout (no broadcast — the entity is leaving). */
    public static void onPlayerLogout(final ServerPlayer player) {
        final UUID uuid = player.getUUID();
        final Hold hold = HOLDS.get(uuid);
        final int holdersBefore = hold != null ? countHolders(hold.dimension, hold.pos) : 0;
        HOLDS.remove(uuid);
        START_COOLDOWNS.remove(uuid);
        RELEASE_PUNCH_SUPPRESSION.remove(uuid);
        final MinecraftServer server = player.getServer();
        if (hold != null && server != null) {
            detachSpring(server, hold);
            updateComparatorIfNeeded(server, hold, holdersBefore);
        }
    }

    /**
     * Fresh state on every server start / world switch (singleplayer, LAN). Handle springs are
     * transient attachment state: they are never serialized and die with the old world's ships.
     */
    public static void reset() {
        HOLDS.clear();
        START_COOLDOWNS.clear();
        RELEASE_PUNCH_SUPPRESSION.clear();
    }

    /**
     * Clamps a desired range to the mode-specific bounds. Mode 1: [1, min(maxRange, reach)];
     * mode 2: [holdFloor, holdMax]. Non-finite input falls back to the mode default.
     */
    public static double clampDesiredRange(final boolean mode2, double desiredRange, final double reach) {
        if (mode2) {
            final double floor = PhysModServerConfig.getHandleHoldFloor();
            if (!Double.isFinite(desiredRange)) {
                desiredRange = floor;
            }
            return Mth.clamp(desiredRange, floor, PhysModServerConfig.getHandleHoldMax());
        }
        if (!Double.isFinite(desiredRange)) {
            desiredRange = PhysModServerConfig.getHandleMode1LinkDistance();
        }
        final double max = Math.max(1.0, Math.min(PhysModServerConfig.getHandleMaxRange(), reach));
        return Mth.clamp(desiredRange, 1.0, max);
    }

    // ---------------------------------------------------------------------------------------------
    // Server tick
    // ---------------------------------------------------------------------------------------------

    /** Once per server tick (END phase): cooldowns, hold validation, goal publication, TTL expiry. */
    public static void tick(final MinecraftServer server) {
        tickDown(START_COOLDOWNS);
        tickDown(RELEASE_PUNCH_SUPPRESSION);
        if (HOLDS.isEmpty()) {
            return;
        }
        final Iterator<Map.Entry<UUID, Hold>> iterator = HOLDS.entrySet().iterator();
        while (iterator.hasNext()) {
            final Map.Entry<UUID, Hold> entry = iterator.next();
            final UUID uuid = entry.getKey();
            final Hold hold = entry.getValue();

            final ServerPlayer player = server.getPlayerList().getPlayer(uuid);
            if (player == null) {
                // Logged out between packets; logout hook normally catches this.
                removeHoldDuringTick(iterator, server, hold);
                continue;
            }
            final ServerLevel level = server.getLevel(hold.dimension);
            if (level == null || player.serverLevel() != level) {
                removeHoldDuringTick(iterator, server, hold); // dimension change / unloaded world
                broadcast(server, player, hold, false);
                continue;
            }
            if (!validate(player, level, hold)) {
                removeHoldDuringTick(iterator, server, hold);
                broadcast(server, player, hold, false);
                continue;
            }

            final BlockState state = level.getBlockState(hold.pos);
            final Vec3 grabLocal = HandleBlockEntity.getGrabCenterLocal(hold.pos, state);
            // Ship-aware: inside the shipyard this projects to world; for a STATIC handle (no ship
            // managing the pos) VSGameUtils.toWorldCoordinates returns the point as-is.
            final Vec3 grabWorld = VsBridge.toWorldPosition(level, grabLocal);
            if (!Double.isFinite(grabWorld.x) || !Double.isFinite(grabWorld.y) || !Double.isFinite(grabWorld.z)) {
                removeHoldDuringTick(iterator, server, hold);
                broadcast(server, player, hold, false);
                continue;
            }

            // Drop gate (S1): dist(goal, grab) <= (reach + dropDistanceSlack)^2. Mode 1 uses the eye as
            // reference (no server goal); mode 2 uses the camera hold goal. Slack is configurable
            // (default 4, was hardcoded 2) so heavy structures are not dropped before equilibrium.
            final Vec3 goal = hold.mode2 ? mode2Goal(player, hold) : player.getEyePosition();
            final double validRange = player.getBlockReach() + PhysModServerConfig.getHandleDropDistanceSlack();
            if (goal.distanceToSqr(grabWorld) > validRange * validRange) {
                removeHoldDuringTick(iterator, server, hold);
                broadcast(server, player, hold, false);
                continue;
            }

            // Soft gates (original semantics): while the stance is invalid or the player rides the
            // held ship, no force is applied but the hold persists; fall distance is still reset.
            final LoadedShip mounted = VSGameUtilsKt.getShipMountedTo(player);
            final boolean sameShip = mounted != null && mounted.getId() == hold.shipId;
            if (hold.mode2) {
                // Mode 2 exists only for ship handles (static holds are normalized to mode 1 at start).
                final LoadedServerShip ship = VsBridge.getLoadedServerShipById(level, hold.shipId).orElse(null);
                if (ship != null) {
                    if (hasValidStance(player) && !sameShip) {
                        // Publish the goal; the physics thread applies the continuous PD force at 60 Hz.
                        VsBridge.getOrCreatePhysObject(ship).putHandleSpring(uuid, toJoml(grabLocal), toJoml(goal));
                    } else {
                        VsBridge.getOrCreatePhysObject(ship).removeHandleSpring(uuid);
                    }
                }
            }
            // Mode 1 (incl. every static hold): no server-side ship force — the client steers the
            // player every client tick, even mid-air (stance is a soft gate for mode 2 only).
            player.resetFallDistance();

            hold.ttl--;
            if (hold.ttl <= 0) {
                removeHoldDuringTick(iterator, server, hold);
                broadcast(server, player, hold, false);
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Validation
    // ---------------------------------------------------------------------------------------------

    /**
     * True when every hard gate still passes. The goal-distance gate is checked in {@link #tick}
     * (it needs the mode-specific goal); stance and same-ship-mount are soft gates checked there too
     * (they pause mode 2 forces, not the hold). Static holds skip the ship lookup entirely; ship
     * handles must still be loaded and non-static (a ship turned static mid-hold releases it).
     */
    private static boolean validate(final ServerPlayer player, final ServerLevel level, final Hold hold) {
        if (player.isSpectator() || !player.isAlive() || player.isFallFlying()) {
            return false;
        }
        if (!player.getMainHandItem().isEmpty()) {
            return false;
        }
        if (!level.hasChunkAt(hold.pos)) {
            return false;
        }
        if (!(level.getBlockState(hold.pos).getBlock() instanceof HandleBlock)) {
            return false;
        }
        if (!hold.staticHold) {
            final LoadedServerShip ship = VsBridge.getLoadedServerShipById(level, hold.shipId).orElse(null);
            if (ship == null || ship.isStatic()) {
                return false;
            }
        }
        return true;
    }

    private static boolean hasValidStance(final ServerPlayer player) {
        return player.onGround() || player.isInWater() || player.getAbilities().flying || player.onClimbable();
    }

    // ---------------------------------------------------------------------------------------------
    // Mode 2 goal + spring lifecycle
    // ---------------------------------------------------------------------------------------------

    /** Mode 2 hold goal: {@code eye + look * max(holdFloor, desiredRange)} (original floor 2.0, scroll ≤ 2.5). */
    private static Vec3 mode2Goal(final ServerPlayer player, final Hold hold) {
        final double holdDistance = Math.max(PhysModServerConfig.getHandleHoldFloor(), hold.desiredRange);
        return player.getEyePosition().add(player.getLookAngle().scale(holdDistance));
    }

    /**
     * Removes the player's continuous spring from the held ship. No-op for mode 1 holds (no spring).
     *
     * <p>W1: the recorded dimension is tried first (fast path). If the level is unloaded or the ship
     * is not found there — e.g. the ship teleported to another dimension while held, or a 2.3 lookup
     * miss — every loaded level is scanned by ship id so the spring is always detached. Without this
     * fallback a missed lookup left a ghost spring pulling the ship toward a frozen goal forever (the
     * physics-thread self-TTL in {@link com.physmod.physics.PhysObjectCore} is the second line of
     * defense). Ship ids are globally unique, so the cross-level scan cannot match a wrong ship.
     */
    private static void detachSpring(final MinecraftServer server, final Hold hold) {
        if (!hold.mode2 || server == null) {
            return;
        }
        final ServerLevel level = server.getLevel(hold.dimension);
        if (level != null) {
            final LoadedServerShip ship = VsBridge.getLoadedServerShipById(level, hold.shipId).orElse(null);
            if (ship != null) {
                VsBridge.getOrCreatePhysObject(ship).removeHandleSpring(hold.playerId);
                return;
            }
        }
        // Fallback: scan every loaded level (the ship may have moved dimension while held).
        for (final ServerLevel other : server.getAllLevels()) {
            if (other == level) {
                continue; // already checked above
            }
            final LoadedServerShip ship = VsBridge.getLoadedServerShipById(other, hold.shipId).orElse(null);
            if (ship != null) {
                VsBridge.getOrCreatePhysObject(ship).removeHandleSpring(hold.playerId);
                return;
            }
        }
    }

    private static Vector3d toJoml(final Vec3 vec) {
        return new Vector3d(vec.x, vec.y, vec.z);
    }

    // ---------------------------------------------------------------------------------------------
    // Release helpers
    // ---------------------------------------------------------------------------------------------

    /** Decrements a per-player tick-counter map, removing expired entries. Server thread only. */
    private static void tickDown(final Map<UUID, Integer> counters) {
        if (counters.isEmpty()) {
            return;
        }
        final Iterator<Map.Entry<UUID, Integer>> iterator = counters.entrySet().iterator();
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

    /**
     * Removes the hold at the iterator's current position, detaches its continuous spring and
     * notifies comparators on a &gt;0 -&gt; 0 transition.
     */
    private static void removeHoldDuringTick(
            final Iterator<Map.Entry<UUID, Hold>> iterator, final MinecraftServer server, final Hold hold
    ) {
        final int holdersBefore = countHolders(hold.dimension, hold.pos);
        iterator.remove();
        detachSpring(server, hold);
        updateComparatorIfNeeded(server, hold, holdersBefore);
    }

    /**
     * Notifies comparators next to the handle when the holder count crosses the 0 &lt;-&gt; &gt;0 boundary
     * (analog signal is 15 while at least one player holds it, 0 otherwise). {@code holdersBefore} is
     * the count before the hold was added/removed. Skips unloaded chunks and missing handle blocks.
     */
    private static void updateComparatorIfNeeded(final MinecraftServer server, final Hold hold, final int holdersBefore) {
        final int holdersAfter = countHolders(hold.dimension, hold.pos);
        if ((holdersBefore == 0) == (holdersAfter == 0)) {
            return; // no 0 <-> >0 transition, signal unchanged
        }
        final ServerLevel level = server.getLevel(hold.dimension);
        if (level == null || !level.hasChunkAt(hold.pos)) {
            return;
        }
        final BlockState state = level.getBlockState(hold.pos);
        if (state.getBlock() instanceof HandleBlock) {
            level.updateNeighbourForOutputSignal(hold.pos, state.getBlock());
        }
    }

    private static void broadcast(final MinecraftServer server, final ServerPlayer player, final Hold hold, final boolean active) {
        if (server == null) {
            return;
        }
        final S2CHandleHoldersPacket packet =
                S2CHandleHoldersPacket.single(player.getId(), hold.pos, hold.mode2, hold.desiredRange, active);
        ModNetwork.CHANNEL.send(PacketDistributor.TRACKING_ENTITY.with(() -> player), packet);
        ModNetwork.sendToPlayer(player, packet);
    }
}