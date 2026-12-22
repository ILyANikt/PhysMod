package com.physmod.physics;

import com.physmod.config.PhysModServerConfig;
import com.physmod.physics.compat.VsCompatProvider;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;
import org.joml.Quaterniondc;
import org.joml.Vector3d;
import org.joml.Vector3dc;
import org.valkyrienskies.core.api.ships.LoadedServerShip;
import org.valkyrienskies.core.api.ships.ServerShip;
import org.valkyrienskies.core.api.ships.Ship;
import org.valkyrienskies.mod.common.VSGameUtilsKt;

import java.util.HashSet;
import java.util.Optional;
import java.util.Set;

/**
 * Java-friendly facade over Valkyrien Skies 2 for querying, transforming, assembling, and applying
 * server-thread impulses to physical objects (ships). Compatible with VS 2.3.0-beta.9 and 2.4.11.
 *
 * <p>Direct calls here use ONLY API whose JVM descriptor is identical in both VS generations
 * (verified against published jars): {@code VSGameUtilsKt.getDimensionId / isBlockInShipyard /
 * getShipManagingPos / getShipObjectManagingPos / toWorldCoordinates(Level, Vec3)} and stable
 * {@code Ship} transform getters. Everything that diverges (world access by id, assembly,
 * constraints/joints, attachment registration, GTPA impulses, teleport) goes through
 * {@link com.physmod.physics.compat.VsCompat}.
 */
public final class VsBridge {
    private static final double VS_PHYSICS_HZ = 60.0;
    private static final double MIN_SHIP_SCALE = 0.0625;
    private static final double MAX_SHIP_SCALE = 16.0;
    /**
     * Effectively-rigid safety cap (N) for rope CONSTRAINT impulses (W2). Matches the joint
     * {@code DEFAULT_MAX_FORCE} of VsCompat24 and is deliberately independent of the configurable
     * motor clamp {@code maxForceNewtons}: a low custom motor clamp must not soften the hard
     * max-distance rope limit (bug 6 regression). Only guards against non-finite / absurd spikes.
     */
    private static final double CONSTRAINT_FORCE_CAP = 1.0e10;

    private VsBridge() {
    }

    public static String getDimensionId(final Level level) {
        return VSGameUtilsKt.getDimensionId(level);
    }

    public static boolean isInShipyard(final Level level, final BlockPos pos) {
        return VSGameUtilsKt.isBlockInShipyard(level, pos);
    }

    public static Optional<Ship> getShipAt(final Level level, final BlockPos pos) {
        return Optional.ofNullable(VSGameUtilsKt.getShipManagingPos(level, pos));
    }

    public static Optional<LoadedServerShip> getLoadedServerShipAt(final ServerLevel level, final BlockPos pos) {
        // getShipObjectManagingPos exists with an identical descriptor in 2.3 and 2.4
        // (getLoadedShipManagingPos is 2.4-only).
        return Optional.ofNullable(VSGameUtilsKt.getShipObjectManagingPos(level, pos));
    }

    public static Optional<LoadedServerShip> getLoadedServerShipById(final ServerLevel level, final long shipId) {
        return Optional.ofNullable(VsCompatProvider.get().lookupLoadedShipById(level, shipId));
    }

    public static Vec3 toWorldPosition(final Level level, final Vec3 pos) {
        return VSGameUtilsKt.toWorldCoordinates(level, pos);
    }

    public static Vector3d toWorldPosition(final Ship ship, final Vector3dc shipPos) {
        return ship.getShipToWorld().transformPosition(shipPos, new Vector3d());
    }

    public static Vector3d toShipPosition(final Ship ship, final Vector3dc worldPos) {
        return ship.getWorldToShip().transformPosition(worldPos, new Vector3d());
    }

    /**
     * Returns the persistent FrontMine controller for a loaded ship, creating it with config defaults
     * and hooking it into the physics tick if absent (2.4: registered ShipPhysicsListener attachment;
     * 2.3: persisted core + ShipForcesInducer proxy).
     */
    public static PhysObjectCore getOrCreatePhysObject(final LoadedServerShip ship) {
        return VsCompatProvider.get().getOrCreatePhysObject(ship);
    }

    /**
     * Assembles a set of world blocks into a new Valkyrien Skies physical object (ship).
     * Rejects blocks already located in the shipyard, invalid scales, and counts exceeding
     * {@link PhysModServerConfig#MAX_ASSEMBLE_BLOCKS}.
     */
    public static Optional<ServerShip> assemblePhysicalObject(
            final ServerLevel level,
            final Set<BlockPos> blocks,
            final double scale
    ) {
        if (blocks.isEmpty() || blocks.size() > PhysModServerConfig.getMaxAssembleBlocks()) {
            return Optional.empty();
        }
        if (!Double.isFinite(scale) || scale < MIN_SHIP_SCALE || scale > MAX_SHIP_SCALE) {
            return Optional.empty();
        }
        Set<BlockPos> worldBlocks = new HashSet<>(blocks.size());
        for (BlockPos pos : blocks) {
            if (pos != null && !isInShipyard(level, pos)) {
                worldBlocks.add(pos.immutable());
            }
        }
        if (worldBlocks.isEmpty()) {
            return Optional.empty();
        }
        return Optional.ofNullable(VsCompatProvider.get().assemble(level, worldBlocks, scale));
    }

    /**
     * Applies a one-tick world-space impulse (N*s) converted to an equivalent 60 Hz physics-tick force.
     *
     * @param posInShipyard Position in the ship's shipyard (model) coordinates, or {@code null} to apply at center of mass.
     */
    public static void applyWorldImpulseToModelPos(
            final ServerLevel level,
            final long shipId,
            final Vector3dc impulseNewtonSeconds,
            @Nullable final Vector3dc posInShipyard
    ) {
        if (!impulseNewtonSeconds.isFinite()) {
            return;
        }
        if (posInShipyard != null && !posInShipyard.isFinite()) {
            return;
        }
        Vector3d force = new Vector3d(impulseNewtonSeconds).mul(VS_PHYSICS_HZ);
        clampForce(force);
        VsCompatProvider.get().applyWorldForceToModelPos(level, shipId, force, posInShipyard);
    }

    /**
     * Applies a one-tick world-space CONSTRAINT impulse (N*s) at a shipyard (model) position,
     * bypassing the global {@code maxForceNewtons} motor clamp (W2). Used by the rigid rope
     * max-distance limit: the impulse is capped only by the dedicated effectively-rigid
     * {@link #CONSTRAINT_FORCE_CAP}, so a custom low {@code maxForceNewtons} (e.g. 100 N) cannot
     * turn the hard limit into a soft one. On 2.3 the explicit cap is carried through the force
     * queue as well (the standard enqueue would re-clamp to the global value).
     *
     * @param posInShipyard Position in the ship's shipyard (model) coordinates, or {@code null} to apply at center of mass.
     */
    public static void applyWorldConstraintImpulseToModelPos(
            final ServerLevel level,
            final long shipId,
            final Vector3dc impulseNewtonSeconds,
            @Nullable final Vector3dc posInShipyard
    ) {
        if (!impulseNewtonSeconds.isFinite()) {
            return;
        }
        if (posInShipyard != null && !posInShipyard.isFinite()) {
            return;
        }
        Vector3d force = new Vector3d(impulseNewtonSeconds).mul(VS_PHYSICS_HZ);
        clampMagnitude(force, CONSTRAINT_FORCE_CAP);
        VsCompatProvider.get().applyWorldForceToModelPosCapped(level, shipId, force, posInShipyard, CONSTRAINT_FORCE_CAP);
    }

    /**
     * Applies a one-tick world-space impulse (N*s) at an offset relative to the ship's center of mass.
     * The offset is expressed in <b>world axes</b> (not ship/body space): it is added to the ship's
     * world center-of-mass position, and the impulse direction is likewise world-space.
     *
     * @param offsetFromCom Offset from the center of mass in world axes, or {@code null} to apply at center of mass.
     */
    public static void applyWorldImpulseToBodyPos(
            final ServerLevel level,
            final long shipId,
            final Vector3dc impulseNewtonSeconds,
            @Nullable final Vector3dc offsetFromCom
    ) {
        if (!impulseNewtonSeconds.isFinite()) {
            return;
        }
        if (offsetFromCom != null && !offsetFromCom.isFinite()) {
            return;
        }
        Vector3d force = new Vector3d(impulseNewtonSeconds).mul(VS_PHYSICS_HZ);
        clampForce(force);
        VsCompatProvider.get().applyWorldForceToBodyPos(level, shipId, force, offsetFromCom);
    }

    public static boolean teleportShip(
            final ServerLevel level,
            final ServerShip ship,
            final Vector3dc newWorldPos,
            final Quaterniondc newRotation,
            final Vector3dc newVelocity,
            final Vector3dc newOmega,
            @Nullable final Double newScale
    ) {
        if (!newWorldPos.isFinite() || !newRotation.isFinite() || !newVelocity.isFinite() || !newOmega.isFinite()) {
            return false;
        }
        if (newScale != null && (!Double.isFinite(newScale) || newScale < MIN_SHIP_SCALE || newScale > MAX_SHIP_SCALE)) {
            return false;
        }
        return VsCompatProvider.get().teleportShip(level, ship, newWorldPos, newRotation, newVelocity, newOmega, newScale);
    }

    public static void clampForce(final Vector3d force) {
        clampMagnitude(force, PhysModServerConfig.getMaxForceNewtons());
    }

    public static void clampMagnitude(final Vector3d vector, final double maxMagnitude) {
        if (!vector.isFinite() || !Double.isFinite(maxMagnitude) || maxMagnitude <= 0.0) {
            vector.zero();
            return;
        }
        double lengthSquared = vector.lengthSquared();
        if (Double.isInfinite(lengthSquared)) {
            double maxComponent = Math.max(Math.abs(vector.x), Math.max(Math.abs(vector.y), Math.abs(vector.z)));
            if (maxComponent > 0.0) {
                vector.div(maxComponent).normalize(maxMagnitude);
            } else {
                vector.zero();
            }
            return;
        }
        if (lengthSquared > maxMagnitude * maxMagnitude) {
            vector.normalize(maxMagnitude);
        }
    }
}