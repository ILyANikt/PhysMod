package com.physmod.physics.push;

import com.physmod.config.PhysModServerConfig;
import com.physmod.physics.VsBridge;
import com.physmod.physics.handle.HandleHoldController;
import com.physmod.physics.punch.PunchMath;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3d;
import org.valkyrienskies.core.api.ships.LoadedServerShip;
import org.valkyrienskies.core.api.ships.LoadedShip;
import org.valkyrienskies.core.api.ships.Ship;
import org.valkyrienskies.core.api.ships.properties.ShipInertiaData;
import org.valkyrienskies.mod.common.VSGameUtilsKt;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.UUID;

/**
 * Server-side PUSHING mechanic (Phase 4, see {@code docs/mechanics/PUSHING.md}): a player pressing
 * against a Valkyrien Skies physical object transfers momentum into it. <b>Only players</b> push
 * (mobs/items/projectiles are out of scope); the player is <b>not</b> slowed (no reaction).
 *
 * <p>Per server tick (END), for each online player:
 * <ol>
 *   <li>Gates: alive, not spectator, not riding a vehicle, no active HANDLE hold (the PD controller
 *       owns that ship), per-player tick cooldown.</li>
 *   <li>Broad phase: {@link VSGameUtilsKt#getShipsIntersecting} against the (slightly inflated) player
 *       world AABB. Each candidate is resolved to a {@link LoadedServerShip}; static ships and the ship
 *       the player is mounted on are skipped (never push the ship under your own feet).</li>
 *   <li>{@link ContactSolver} finds the nearest solid voxel contact (world normal + point).</li>
 *   <li>The player's speed INTO the surface <b>relative to the moving surface</b> is sampled (see
 *       {@link #computeIntoSpeed}); if it exceeds a small floor, the normal effective mass at the
 *       contact is computed ({@link PunchMath}) and {@link PushImpulse} yields the impulse magnitude
 *       (mass-threshold falloff + clamp), further capped by a target-&Delta;v clamp.</li>
 *   <li>The impulse (world direction, into the surface) is applied at the shipyard contact point through
 *       the compat layer ({@link VsBridge#applyWorldImpulseToModelPos}) — works on VS 2.3 and 2.4. Only
 *       the first ship that accepts a push is affected per player/tick; the cooldown prevents spam.</li>
 * </ol>
 *
 * <p>Self-limiting: into-speed is measured RELATIVE to the surface velocity at the contact point
 * ({@code v + omega × r}), and the impulse is clamped so the contact point's speed change never exceeds
 * that relative approach (target-&Delta;v clamp). Once the object matches the player's speed the relative
 * into-speed drops to ~0 and pushing stops, so a pushed object settles near the player's speed instead
 * of being kicked away every cooldown.
 *
 * <p>Threading: server thread only (Forge {@code ServerTickEvent} END). The cooldown map is a plain
 * {@link HashMap} confined to that thread; entries are removed on logout and the map is cleared on
 * server start / world switch, so it never grows beyond the online player count. No Minecraft state is
 * touched from the physics thread — impulses are marshalled by the compat layer.
 */
public final class EntityPushHandler {
    /** Broad-phase inflation (world blocks) so a touching ship is still returned by the intersection query. */
    private static final double BROAD_SKIN = 0.1;
    /** Minimum into-surface speed (blocks/s) required to push — filters contact micro-jitter. */
    private static final double MIN_PUSH_SPEED = 0.05;
    /** Server tick rate; deltaMovement (blocks/tick) is scaled to blocks/s. */
    private static final double TICKS_PER_SECOND = 20.0;
    /**
     * Calibration of the input-driven "lean" speed: {@code getSpeed() * 20 * factor} approximates the
     * steady-state ground speed (default 0.1 &rarr; ~4.4 blocks/s &asymp; vanilla walk 4.317; sprint
     * ~0.13 &rarr; ~5.7 &asymp; 5.61). Exact feel is a deferred tuning item (see ROADMAP).
     */
    private static final double WALK_SPEED_FACTOR = 2.2;
    /** Below this combined input magnitude the player is treated as not actively moving. */
    private static final double MIN_INPUT = 1.0e-4;
    /** Degenerate effective-mass guard. */
    private static final double MIN_INV_MASS = 1.0e-12;

    /** Server-thread-only per-player push cooldowns (UUID -> remaining ticks). */
    private static final Map<UUID, Integer> COOLDOWNS = new HashMap<>();

    private EntityPushHandler() {
    }

    /** Processes every online player once per server tick (END phase). */
    public static void tick(final MinecraftServer server) {
        if (!PhysModServerConfig.isPushEnabled()) {
            return;
        }
        for (final ServerPlayer player : server.getPlayerList().getPlayers()) {
            tickPlayer(player);
        }
    }

    private static void tickPlayer(final ServerPlayer player) {
        // --- Gates -------------------------------------------------------------------------------
        if (!player.isAlive() || player.isSpectator() || player.isPassenger()) {
            return;
        }
        // An active HANDLE hold means the PD controller owns the player's interaction with a ship.
        if (HandleHoldController.hasActiveHold(player)) {
            return;
        }
        final UUID uuid = player.getUUID();
        if (COOLDOWNS.getOrDefault(uuid, 0) > 0) {
            return;
        }

        final ServerLevel level = player.serverLevel();
        final AABB playerBox = player.getBoundingBox();
        if (playerBox.hasNaN()) {
            return;
        }
        // Never push the ship the player is mounted on (standing/riding) — avoids self-pushing while walking.
        final LoadedShip mounted = VSGameUtilsKt.getShipMountedTo(player);

        // --- Broad phase -------------------------------------------------------------------------
        final Iterable<Ship> candidates = VSGameUtilsKt.getShipsIntersecting(level, playerBox.inflate(BROAD_SKIN));
        for (final Ship candidate : candidates) {
            final LoadedServerShip ship = VsBridge.getLoadedServerShipById(level, candidate.getId()).orElse(null);
            if (ship == null || ship.isStatic()) {
                continue;
            }
            if (mounted != null && mounted.getId() == ship.getId()) {
                continue;
            }

            // --- Contact -------------------------------------------------------------------------
            final ContactSolver.Contact contact = ContactSolver.solve(level, ship, playerBox);
            if (contact == null) {
                continue;
            }
            final Vector3d normal = contact.normalWorld; // world axes, OUT of the surface toward player
            // Surface velocity at the contact point (rigid body): v + omega × (point − COM). Into-speed
            // is measured RELATIVE to this so a player keeping pace with a moving object does not keep
            // pumping momentum into it. getVelocity/getOmega are stable across VS 2.3/2.4.
            final Vector3d contactOffset = new Vector3d(contact.pointWorld)
                    .sub(ship.getTransform().getPositionInWorld());
            final Vector3d surfaceVel = new Vector3d(ship.getVelocity())
                    .add(new Vector3d(ship.getOmega()).cross(contactOffset));
            if (!surfaceVel.isFinite()) {
                continue;
            }
            final double intoSpeed = computeIntoSpeed(player, normal, surfaceVel);
            if (intoSpeed <= MIN_PUSH_SPEED) {
                continue;
            }

            // --- Effective mass at the contact (body frame) ---------------------------------------
            final Vector3d localContact = VsBridge.toShipPosition(ship, contact.pointWorld);
            final Vector3d posRelCom = new Vector3d(localContact).sub(ship.getTransform().getPositionInShip());
            // Push direction is INTO the surface (opposite the outward normal); rotate without scaling.
            final Vector3d pushDirWorld = new Vector3d(normal).negate();
            final Vector3d localDir = ship.getTransform().getShipToWorldRotation()
                    .transformInverse(pushDirWorld, new Vector3d());
            final ShipInertiaData inertia = ship.getInertiaData();
            final double inverseNormalMass = PunchMath.getInverseNormalMass(
                    posRelCom, localDir, inertia.getMass(), inertia.getMomentOfInertiaTensor());
            if (!Double.isFinite(inverseNormalMass) || inverseNormalMass < MIN_INV_MASS) {
                continue;
            }
            final double effectiveMass = 1.0 / inverseNormalMass;

            // --- Impulse -------------------------------------------------------------------------
            final double rawMagnitude = PushImpulse.computeMagnitude(
                    intoSpeed,
                    effectiveMass,
                    PhysModServerConfig.getPushPlayerMass(),
                    PhysModServerConfig.getPushCoefficient(),
                    PhysModServerConfig.getPushFriction(),
                    PhysModServerConfig.getPushMassThreshold(),
                    PhysModServerConfig.getPushMaxImpulse());
            if (rawMagnitude <= 0.0) {
                continue;
            }
            // Target-Δv clamp: the contact point may not be accelerated past the player's relative
            // approach speed (Δv_normal = J / effectiveMass <= intoSpeed). A light object thus settles
            // near the player's speed in one push instead of being kicked away (Δv ≫ approach).
            // Calibration of maxImpulse/playerMass for light objects is a deferred tuning item.
            final double magnitude = Math.min(rawMagnitude, effectiveMass * intoSpeed);
            if (magnitude <= 0.0) {
                continue;
            }

            // World-direction impulse into the surface, applied at the shipyard contact point (compat 2.3/2.4).
            final Vector3d impulse = new Vector3d(normal).mul(-magnitude);
            VsBridge.applyWorldImpulseToModelPos(level, ship.getId(), impulse, localContact);

            final int cooldownTicks = PhysModServerConfig.getPushCooldownTicks();
            if (cooldownTicks > 0) {
                COOLDOWNS.put(uuid, cooldownTicks);
            }
            return; // only the first ship that accepts a push, per player/tick
        }
    }

    /**
     * Relative speed (blocks/s) at which the player presses INTO the surface along the outward contact
     * normal, measured against the surface velocity at the contact point ({@code v + omega × r}).
     *
     * <p>Two sources are combined with a max so the mechanic works both for genuine momentum and for
     * steady walking:
     * <ul>
     *   <li><b>Actual velocity</b> ({@code deltaMovement * 20} minus {@code surfaceVel}) — captures
     *       falling onto a ship, sprint-jumping/knockback into it, or being driven by another body.</li>
     *   <li><b>Input lean</b> — VS2 entity collision clips the into-surface component of the actual
     *       velocity to ~0 at tick boundaries when the player is pressed against a surface, so steady
     *       walking would otherwise register nothing. The current movement input ({@code xxa}/{@code zza})
     *       is rotated to world axes with the exact vanilla yaw formula and scaled by an approximate
     *       ground speed ({@code getSpeed() * 20 * WALK_SPEED_FACTOR}), then likewise taken relative to
     *       {@code surfaceVel}. Only its into-surface component contributes, and only while the player is
     *       actively providing input.</li>
     * </ul>
     * Because both terms are relative, a player keeping pace with (or overtaken by) a moving object
     * registers &lt;= 0 and pumps no impulse — the object settles near the player's speed instead of
     * being kicked away every cooldown. The result is clamped to &gt;= 0 (receding never pushes).
     */
    private static double computeIntoSpeed(final ServerPlayer player, final Vector3d normal, final Vector3d surfaceVel) {
        // Actual momentum relative to the moving surface at the contact point.
        final Vec3 dm = player.getDeltaMovement();
        final double relX = dm.x * TICKS_PER_SECOND - surfaceVel.x;
        final double relY = dm.y * TICKS_PER_SECOND - surfaceVel.y;
        final double relZ = dm.z * TICKS_PER_SECOND - surfaceVel.z;
        final double intoActual = -(relX * normal.x + relY * normal.y + relZ * normal.z);

        // Input-driven lean (exact vanilla yaw rotation of the (xxa, zza) input vector), also relative
        // to the surface: if the surface already recedes at/above the intended walking speed, the
        // relative into-component is <= 0 and no full impulse is pumped.
        double intoInput = 0.0;
        double ix = player.xxa;
        double iz = player.zza;
        final double inputLenSq = ix * ix + iz * iz;
        if (inputLenSq > MIN_INPUT) {
            if (inputLenSq > 1.0) {
                final double inv = 1.0 / Math.sqrt(inputLenSq);
                ix *= inv;
                iz *= inv;
            }
            final float yaw = player.getYRot();
            final double sin = Mth.sin(yaw * Mth.DEG_TO_RAD);
            final double cos = Mth.cos(yaw * Mth.DEG_TO_RAD);
            final double wx = ix * cos - iz * sin;
            final double wz = iz * cos + ix * sin;
            final double speed = player.getSpeed() * TICKS_PER_SECOND * WALK_SPEED_FACTOR;
            // Intended input velocity is horizontal; subtract the full surface velocity (incl. y).
            final double inRelX = wx * speed - surfaceVel.x;
            final double inRelY = -surfaceVel.y;
            final double inRelZ = wz * speed - surfaceVel.z;
            intoInput = -(inRelX * normal.x + inRelY * normal.y + inRelZ * normal.z);
        }

        final double result = Math.max(0.0, Math.max(intoActual, intoInput));
        return Double.isFinite(result) ? result : 0.0;
    }

    /** Decrements all per-player cooldowns by one. Call once per server tick (END phase). */
    public static void tickCooldowns() {
        if (COOLDOWNS.isEmpty()) {
            return;
        }
        final Iterator<Map.Entry<UUID, Integer>> iterator = COOLDOWNS.entrySet().iterator();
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

    /** Cleanup on player logout (prevents stale entries). */
    public static void onPlayerLogout(final UUID uuid) {
        COOLDOWNS.remove(uuid);
    }

    /** Clears all state on server start / world switch (singleplayer, LAN). */
    public static void reset() {
        COOLDOWNS.clear();
    }
}