package com.physmod.physics.compat;

import com.physmod.physics.PhysBlockStateInfoProvider;
import com.physmod.physics.PhysObjectAttachment;
import com.physmod.physics.PhysObjectCore;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import org.jetbrains.annotations.Nullable;
import org.joml.Quaterniond;
import org.joml.Quaterniondc;
import org.joml.Vector3d;
import org.joml.Vector3dc;
import org.valkyrienskies.core.api.ships.LoadedServerShip;
import org.valkyrienskies.core.api.ships.PhysShip;
import org.valkyrienskies.core.api.ships.ServerShip;
import org.valkyrienskies.core.api.ships.Ship;
import org.valkyrienskies.core.internal.ShipTeleportData;
import org.valkyrienskies.core.internal.joints.VSDistanceJoint;
import org.valkyrienskies.core.internal.joints.VSFixedJoint;
import org.valkyrienskies.core.internal.joints.VSJoint;
import org.valkyrienskies.core.internal.joints.VSJointAndId;
import org.valkyrienskies.core.internal.joints.VSJointMaxForceTorque;
import org.valkyrienskies.core.internal.joints.VSJointPose;
import org.valkyrienskies.core.internal.joints.VSRevoluteJoint;
import org.valkyrienskies.core.internal.world.VsiServerShipWorld;
import org.valkyrienskies.mod.common.VSGameUtilsKt;
import org.valkyrienskies.mod.common.ValkyrienSkiesMod;
import org.valkyrienskies.mod.common.assembly.ShipAssembler;
import org.valkyrienskies.mod.common.util.GameToPhysicsAdapter;

import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Direct {@link VsCompat} implementation against the VS 2.4.11 baseline classpath.
 *
 * <p><b>VS 2.4-only class:</b> references {@code core.internal} joints/world, {@code ShipAssembler},
 * {@code GameToPhysicsAdapter} and the {@code PhysObjectAttachment} listener, none of which exist on
 * VS 2.3. Instantiated only when {@link VsCompatProvider} detects the 2.4 API at runtime.
 */
public final class VsCompat24 implements VsCompat {
    /** Fallback compliance when no finite stiffness is supplied (near-rigid). R4 (bug 4) introduced
     *  the finite stiffness→compliance (1/k) mapping; Round 8 feeds mass-scaled effective stiffness
     *  {@code max(rope.jointStiffness, refMass * 1e5)} → compliance {@code <= 1e-5 / mass} (near-rigid
     *  for multi-ton ships, sag < 0.001 blocks at any mass). Null-stiffness callers keep this clamp. */
    private static final double DEFAULT_COMPLIANCE = 1.0e-8;
    /** R4: compliance floor for very large finite stiffness (parity with VsCompat23). */
    private static final double MIN_COMPLIANCE = 1.0e-12;
    private static final float DEFAULT_MAX_FORCE = 1.0e10f;
    private static final float DEFAULT_MAX_TORQUE = 1.0e10f;
    /**
     * Soft compliance for the damping-only distance joint ({@link #createPosDampingConstraint}).
     * Deliberately far softer than {@link #DEFAULT_COMPLIANCE}: with a zero rest length the near-rigid
     * default would clamp the two anchors together like a weld, while this lets the damping term dominate.
     */
    private static final double POS_DAMPING_COMPLIANCE = 1.0e-3;

    @Override
    public String version() {
        return "2.4";
    }

    /**
     * Round 8: both 2.3 and 2.4 enforce native implicit rope joints with mass-scaled compliance;
     * 2.4 uses {@code VSDistanceJoint} through the implicit Krunch solver and never uses explicit PD.
     */
    @Override
    public boolean requiresExplicitRopePd() {
        return false;
    }

    // ---------------------------------------------------------------------------------------------
    // Lookup
    // ---------------------------------------------------------------------------------------------

    @Override
    public @Nullable LoadedServerShip lookupLoadedShip(final ServerLevel level, final BlockPos pos) {
        // getShipObjectManagingPos has an identical JVM descriptor in 2.3 and 2.4 (common lookup).
        return VSGameUtilsKt.getShipObjectManagingPos(level, pos);
    }

    @Override
    public @Nullable LoadedServerShip lookupLoadedShipById(final ServerLevel level, final long shipId) {
        return VSGameUtilsKt.getShipObjectWorld(level).getLoadedShips().getById(shipId);
    }

    @Override
    public boolean shipExistsById(final ServerLevel level, final long shipId) {
        final VsiServerShipWorld world = VSGameUtilsKt.getShipObjectWorld(level);
        return world.getLoadedShips().getById(shipId) != null
                || world.getAllShips().getById(shipId) != null;
    }

    @Override
    public Iterable<? extends Ship> getLoadedShips(final ServerLevel level) {
        return VSGameUtilsKt.getShipObjectWorld(level).getLoadedShips();
    }

    @Override
    public Iterable<? extends Ship> getAllShips(final ServerLevel level) {
        return VSGameUtilsKt.getShipObjectWorld(level).getAllShips();
    }

    @Override
    public int getTotalShipCount(final ServerLevel level) {
        return VSGameUtilsKt.getShipObjectWorld(level).getAllShips().size();
    }

    // ---------------------------------------------------------------------------------------------
    // Assembly / attachment
    // ---------------------------------------------------------------------------------------------

    @Override
    public @Nullable ServerShip assemble(final ServerLevel level, final Set<BlockPos> worldBlocks, final double scale) {
        return ShipAssembler.assembleToShip(level, worldBlocks, scale);
    }

    @Override
    public void registerAttachments() {
        PhysObjectAttachment.register();
        PhysBlockStateInfoProvider.register();
    }

    @Override
    public PhysObjectCore getOrCreatePhysObject(final LoadedServerShip ship) {
        return PhysObjectAttachment.getOrCreate(ship);
    }

    // ---------------------------------------------------------------------------------------------
    // One-tick forces (GameToPhysicsAdapter)
    // ---------------------------------------------------------------------------------------------

    @Override
    public void applyWorldForceToModelPos(
            final ServerLevel level, final long shipId, final Vector3dc force, @Nullable final Vector3dc posInShipyard
    ) {
        GameToPhysicsAdapter gtpa = gtpa(level);
        if (posInShipyard != null) {
            gtpa.applyWorldForceToModelPos(shipId, force, new Vector3d(posInShipyard));
        } else {
            gtpa.applyWorldForce(shipId, force, null);
        }
    }

    @Override
    public void applyWorldForceToModelPosCapped(
            final ServerLevel level, final long shipId, final Vector3dc force,
            @Nullable final Vector3dc posInShipyard, final double maxMagnitude
    ) {
        // 2.4 GTPA applies forces verbatim (no internal clamp); the caller already capped the force
        // to maxMagnitude, so the standard model-pos path is exactly the capped semantics (W2).
        applyWorldForceToModelPos(level, shipId, force, posInShipyard);
    }

    @Override
    public void applyWorldForceToBodyPos(
            final ServerLevel level, final long shipId, final Vector3dc force, @Nullable final Vector3dc offsetFromCom
    ) {
        GameToPhysicsAdapter gtpa = gtpa(level);
        if (offsetFromCom != null) {
            gtpa.applyWorldForceToBodyPos(shipId, force, new Vector3d(offsetFromCom));
        } else {
            gtpa.applyWorldForce(shipId, force, null);
        }
    }

    /**
     * PHYSICS THREAD (round 4 HANDLE fix): world force AT the grab point via the 2.4-only
     * {@code PhysShip.applyWorldForceToModelPos(f, posInModel)}. Bytecode-verified (core 1.1.0+cf208d8b56):
     * it computes {@code posInModel − kinematics.positionInModel} and hands the result to
     * {@code applyWorldForceToBodyPos}, whose offset the solver consumes in BODY axes — i.e. exactly the
     * model-space grab point, correct at any ship rotation/scale. The legacy
     * {@code applyInvariantForceToPos} must NOT be used here with a world-axes offset: on 2.4 it delegates
     * to the same body-axes path verbatim, so a world offset would be re-rotated by the ship (wrong
     * point/torque — the round-4 "force at COM" bug). Force is pre-clamped by the caller; no re-clamp.
     */
    @Override
    public void applyWorldForceAtGrab(final PhysShip physShip, final Vector3dc forceWorld, final Vector3dc anchorLocal) {
        physShip.applyWorldForceToModelPos(forceWorld, new Vector3d(anchorLocal));
    }

    // ---------------------------------------------------------------------------------------------
    // Joints
    // ---------------------------------------------------------------------------------------------

    @Override
    public boolean createDistanceConstraint(
            final ServerLevel level,
            @Nullable final Long shipId0, final Vector3dc localPos0,
            @Nullable final Long shipId1, final Vector3dc localPos1,
            final float minDistance, final float maxDistance,
            @Nullable final Float stiffness, @Nullable final Float damping,
            final boolean serialized,
            @Nullable final Consumer<Integer> onCreated
    ) {
        return createDistanceConstraint(level, shipId0, localPos0, shipId1, localPos1,
                minDistance, maxDistance, stiffness, damping, null, serialized, onCreated);
    }

    @Override
    public boolean createDistanceConstraint(
            final ServerLevel level,
            @Nullable final Long shipId0, final Vector3dc localPos0,
            @Nullable final Long shipId1, final Vector3dc localPos1,
            final float minDistance, final float maxDistance,
            @Nullable final Float stiffness, @Nullable final Float damping,
            @Nullable final Double maxForce,
            final boolean serialized,
            @Nullable final Consumer<Integer> onCreated
    ) {
        VSJoint joint = buildDistanceJoint(shipId0, localPos0, shipId1, localPos1,
                minDistance, maxDistance, stiffness, damping, maxForce);
        if (serialized) {
            joint = joint.serialized();
        }
        addJoint(level, joint, onCreated);
        return true;
    }

    /**
     * R3: updates the rope distance joint in place via {@code GTPA.updateJoint}. The id is unchanged
     * (no remove/recreate, no creation-callback race), so the winch can lerp {@code maxDistance}
     * smoothly every tick. The implicit Krunch solver re-solves the unilateral max-distance limit
     * conservatively — no double-counted motor+constraint impulse, no energy pump.
     */
    @Override
    public int updateDistanceConstraint(
            final ServerLevel level, final int constraintId,
            @Nullable final Long shipId0, final Vector3dc localPos0,
            @Nullable final Long shipId1, final Vector3dc localPos1,
            final float minDistance, final float maxDistance,
            @Nullable final Float stiffness, @Nullable final Float damping
    ) {
        return updateDistanceConstraint(level, constraintId, shipId0, localPos0, shipId1, localPos1,
                minDistance, maxDistance, stiffness, damping, null);
    }

    @Override
    public int updateDistanceConstraint(
            final ServerLevel level, final int constraintId,
            @Nullable final Long shipId0, final Vector3dc localPos0,
            @Nullable final Long shipId1, final Vector3dc localPos1,
            final float minDistance, final float maxDistance,
            @Nullable final Float stiffness, @Nullable final Float damping,
            @Nullable final Double maxForce
    ) {
        VSJoint joint = buildDistanceJoint(shipId0, localPos0, shipId1, localPos1,
                minDistance, maxDistance, stiffness, damping, maxForce);
        gtpa(level).updateJoint(new VSJointAndId(constraintId, joint));
        return constraintId;
    }

    private static VSJoint buildDistanceJoint(
            @Nullable final Long shipId0, final Vector3dc localPos0,
            @Nullable final Long shipId1, final Vector3dc localPos1,
            final float minDistance, final float maxDistance,
            @Nullable final Float stiffness, @Nullable final Float damping,
            @Nullable final Double maxForce
    ) {
        // R4 (bug 4): a finite stiffness maps DIRECTLY to compliance 1/k (same semantics as
        // VsCompat23.complianceFromStiffness), so the rope joint is a damped spring with bounded
        // force on BOTH VS versions. Null/non-finite stiffness keeps the near-rigid default.
        double compliance = DEFAULT_COMPLIANCE;
        if (stiffness != null && Float.isFinite(stiffness) && stiffness > 0.0f) {
            compliance = Math.max(MIN_COMPLIANCE, 1.0 / stiffness);
        }
        float resolvedMaxForce = DEFAULT_MAX_FORCE;
        if (maxForce != null && Double.isFinite(maxForce) && maxForce > 0.0) {
            resolvedMaxForce = (float) Math.min(maxForce, DEFAULT_MAX_FORCE);
        }
        return new VSDistanceJoint(
                shipId0,
                new VSJointPose(new Vector3d(localPos0), new Quaterniond()),
                shipId1,
                new VSJointPose(new Vector3d(localPos1), new Quaterniond()),
                new VSJointMaxForceTorque(resolvedMaxForce, DEFAULT_MAX_TORQUE),
                compliance,
                minDistance,
                maxDistance,
                null,
                stiffness,
                damping
        );
    }

    @Override
    public boolean createHingeConstraint(
            final ServerLevel level,
            @Nullable final Long shipId0, final Vector3dc localPos0, final Quaterniondc localRot0,
            @Nullable final Long shipId1, final Vector3dc localPos1, final Quaterniondc localRot1,
            final boolean serialized,
            @Nullable final Consumer<Integer> onCreated
    ) {
        VSJoint joint = new VSRevoluteJoint(
                shipId0,
                new VSJointPose(new Vector3d(localPos0), new Quaterniond(localRot0)),
                shipId1,
                new VSJointPose(new Vector3d(localPos1), new Quaterniond(localRot1)),
                new VSJointMaxForceTorque(DEFAULT_MAX_FORCE, DEFAULT_MAX_TORQUE),
                DEFAULT_COMPLIANCE,
                null,
                null,
                null,
                null,
                true
        );
        if (serialized) {
            joint = joint.serialized();
        }
        addJoint(level, joint, onCreated);
        return true;
    }

    @Override
    public boolean createFixedOrientationConstraint(
            final ServerLevel level,
            @Nullable final Long shipId0, final Vector3dc localPos0, final Quaterniondc localRot0,
            @Nullable final Long shipId1, final Vector3dc localPos1, final Quaterniondc localRot1,
            final boolean serialized,
            @Nullable final Consumer<Integer> onCreated
    ) {
        VSJoint joint = new VSFixedJoint(
                shipId0,
                new VSJointPose(new Vector3d(localPos0), new Quaterniond(localRot0)),
                shipId1,
                new VSJointPose(new Vector3d(localPos1), new Quaterniond(localRot1)),
                new VSJointMaxForceTorque(DEFAULT_MAX_FORCE, DEFAULT_MAX_TORQUE),
                DEFAULT_COMPLIANCE
        );
        if (serialized) {
            joint = joint.serialized();
        }
        addJoint(level, joint, onCreated);
        return true;
    }

    /**
     * Approximates the 2.3 {@code VSPosDampingConstraint}: 2.4 has no dedicated pos-damping joint, so a
     * zero-length {@link VSDistanceJoint} with a {@code damping} coefficient damps the relative velocity
     * of the two anchor points (closest 2.4 equivalent).
     *
     * <p>Behavioral caveats — this is a damper approximation, not a pure damper:
     * <ul>
     *   <li>Uses the soft {@link #POS_DAMPING_COMPLIANCE} instead of the near-rigid
     *       {@link #DEFAULT_COMPLIANCE}. With {@code min = max = 0} a stiff compliance would clamp the
     *       anchors together like a weld; the soft compliance lets the damping term dominate. A weak
     *       residual spring (pulling the anchors toward coincidence) remains.</li>
     *   <li>{@code posDamping} is clamped to {@link Float#MAX_VALUE} before the {@code float} cast, so a
     *       large finite {@code double} (e.g. {@code 1e300}) cannot overflow to {@code Infinity}.</li>
     *   <li>{@code min = max = 0} is a supported point-coincidence rest length and does not by itself
     *       produce NaN. The singular case is a degenerate (zero-length) constraint axis, which arises
     *       when the two anchors are permanently coincident; that statically-detectable case (same body,
     *       same local point) is rejected below.</li>
     * </ul>
     */
    @Override
    public boolean createPosDampingConstraint(
            final ServerLevel level,
            @Nullable final Long shipId0, final Vector3dc localPos0,
            @Nullable final Long shipId1, final Vector3dc localPos1,
            final double posDamping,
            @Nullable final Consumer<Integer> onCreated
    ) {
        if (!Double.isFinite(posDamping) || posDamping < 0.0) {
            return false;
        }
        // Degenerate-axis guard: anchors that are the same point on the same body (ship or ground) are
        // permanently coincident, so the distance-constraint axis has zero length and the joint
        // constrains nothing. Reject rather than feed a zero-length axis to the solver.
        if (Objects.equals(shipId0, shipId1) && localPos0.equals(localPos1)) {
            return false;
        }
        float damping = (float) Math.min(posDamping, Float.MAX_VALUE);
        VSJoint joint = new VSDistanceJoint(
                shipId0,
                new VSJointPose(new Vector3d(localPos0), new Quaterniond()),
                shipId1,
                new VSJointPose(new Vector3d(localPos1), new Quaterniond()),
                new VSJointMaxForceTorque(DEFAULT_MAX_FORCE, DEFAULT_MAX_TORQUE),
                POS_DAMPING_COMPLIANCE,
                0.0f,
                0.0f,
                null,
                null,
                damping
        );
        addJoint(level, joint, onCreated);
        return true;
    }

    @Override
    public void removeConstraint(final ServerLevel level, final int constraintId) {
        gtpa(level).removeJoint(constraintId);
    }

    /**
     * W1: no-op on 2.4. Rope joints are created with {@code serialized=false}, so they are never
     * persisted with the world, and the per-dimension physics pipeline (holding the live joints) is
     * torn down when the level unloads — there is no restored joint a recreation could duplicate.
     * {@code RopeManager.onLevelUnload} additionally destroys live joints before dropping its
     * registry (S1); the GTPA removal is a queue enqueue, safe even mid-unload.
     */
    @Override
    public int removeOrphanedDistanceConstraints(
            final ServerLevel level,
            @Nullable final Long shipId0, final Vector3dc localPos0,
            @Nullable final Long shipId1, final Vector3dc localPos1
    ) {
        return 0;
    }

    /**
     * Queues a joint on the VS2 physics thread; the creation callback runs on the 60 Hz physics thread
     * and is marshaled back onto the Minecraft server thread before touching any caller state.
     */
    private void addJoint(final ServerLevel level, final VSJoint joint, @Nullable final Consumer<Integer> onCreated) {
        gtpa(level).addJoint(joint, 0, id -> {
            if (onCreated != null) {
                level.getServer().execute(() -> onCreated.accept(id));
            }
        });
    }

    // ---------------------------------------------------------------------------------------------
    // Teleport
    // ---------------------------------------------------------------------------------------------

    @Override
    public boolean teleportShip(
            final ServerLevel level,
            final ServerShip ship,
            final Vector3dc newWorldPos,
            final Quaterniondc newRotation,
            final Vector3dc newVelocity,
            final Vector3dc newOmega,
            @Nullable final Double newScale
    ) {
        VsiServerShipWorld world = VSGameUtilsKt.getShipObjectWorld(level);
        ShipTeleportData teleportData = ValkyrienSkiesMod.getVsCore().newShipTeleportData(
                new Vector3d(newWorldPos),
                new Quaterniond(newRotation),
                new Vector3d(newVelocity),
                new Vector3d(newOmega),
                VSGameUtilsKt.getDimensionId(level),
                newScale,
                null
        );
        world.teleportShip(ship, teleportData);
        return true;
    }

    private static GameToPhysicsAdapter gtpa(final ServerLevel level) {
        return ValkyrienSkiesMod.getOrCreateGTPA(VSGameUtilsKt.getDimensionId(level));
    }
}