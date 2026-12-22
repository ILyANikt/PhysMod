package com.physmod.physics;

import com.physmod.physics.compat.VsCompatProvider;
import net.minecraft.server.level.ServerLevel;
import org.jetbrains.annotations.Nullable;
import org.joml.Quaterniondc;
import org.joml.Vector3dc;

import java.util.function.Consumer;

/**
 * Helper for creating and removing physical connections between ships, compatible with both
 * VS 2.3.0-beta.9 (constraints via {@code ServerShipWorldCore}) and VS 2.4.11 (PhysX-style joints
 * via {@code GameToPhysicsAdapter}). The version-specific mechanics live in
 * {@link com.physmod.physics.compat.VsCompat}; this class only validates inputs.
 *
 * <p>Positions are local (shipyard/model) coordinates. Passing {@code null} as {@code shipId0} or
 * {@code shipId1} anchors that side to the static world (at least one side must reference a ship).
 * All creation callbacks are marshaled back onto the Minecraft server thread. Returned ids are
 * opaque and only valid for removal through the same {@code ServerLevel}.
 */
public final class PhysJointHelper {
    private PhysJointHelper() {
    }

    public static boolean createDistanceJoint(
            final ServerLevel level,
            @Nullable final Long shipId0,
            final Vector3dc pos0,
            @Nullable final Long shipId1,
            final Vector3dc pos1,
            final float minDistance,
            final float maxDistance,
            @Nullable final Float stiffness,
            @Nullable final Float damping,
            final boolean serialized,
            @Nullable final Consumer<Integer> onJointCreated
    ) {
        if (shipId0 == null && shipId1 == null) {
            return false;
        }
        if (!pos0.isFinite() || !pos1.isFinite()) {
            return false;
        }
        if (!Float.isFinite(minDistance) || !Float.isFinite(maxDistance) || minDistance < 0.0f || minDistance > maxDistance) {
            return false;
        }
        if ((stiffness != null && (!Float.isFinite(stiffness) || stiffness < 0.0f))
                || (damping != null && (!Float.isFinite(damping) || damping < 0.0f))) {
            return false;
        }
        return VsCompatProvider.get().createDistanceConstraint(
                level, shipId0, pos0, shipId1, pos1, minDistance, maxDistance, stiffness, damping, serialized, onJointCreated
        );
    }

    public static boolean createHingeJoint(
            final ServerLevel level,
            @Nullable final Long shipId0,
            final Vector3dc pos0,
            final Quaterniondc orientation0,
            @Nullable final Long shipId1,
            final Vector3dc pos1,
            final Quaterniondc orientation1,
            final boolean serialized,
            @Nullable final Consumer<Integer> onJointCreated
    ) {
        if (shipId0 == null && shipId1 == null) {
            return false;
        }
        if (!pos0.isFinite() || !pos1.isFinite() || !orientation0.isFinite() || !orientation1.isFinite()) {
            return false;
        }
        return VsCompatProvider.get().createHingeConstraint(
                level, shipId0, pos0, orientation0, shipId1, pos1, orientation1, serialized, onJointCreated
        );
    }

    /** Rigid position + orientation lock between two local frames (2.4 VSFixedJoint / 2.3 attachment + fixed orientation). */
    public static boolean createFixedJoint(
            final ServerLevel level,
            @Nullable final Long shipId0,
            final Vector3dc pos0,
            final Quaterniondc orientation0,
            @Nullable final Long shipId1,
            final Vector3dc pos1,
            final Quaterniondc orientation1,
            final boolean serialized,
            @Nullable final Consumer<Integer> onJointCreated
    ) {
        if (shipId0 == null && shipId1 == null) {
            return false;
        }
        if (!pos0.isFinite() || !pos1.isFinite() || !orientation0.isFinite() || !orientation1.isFinite()) {
            return false;
        }
        return VsCompatProvider.get().createFixedOrientationConstraint(
                level, shipId0, pos0, orientation0, shipId1, pos1, orientation1, serialized, onJointCreated
        );
    }

    /** Damps the relative velocity of two local points (2.3 VSPosDampingConstraint / 2.4 damped zero-length distance joint). */
    public static boolean createPosDampingConstraint(
            final ServerLevel level,
            @Nullable final Long shipId0,
            final Vector3dc pos0,
            @Nullable final Long shipId1,
            final Vector3dc pos1,
            final double posDamping,
            @Nullable final Consumer<Integer> onCreated
    ) {
        if (shipId0 == null && shipId1 == null) {
            return false;
        }
        if (!pos0.isFinite() || !pos1.isFinite()) {
            return false;
        }
        if (!Double.isFinite(posDamping) || posDamping < 0.0) {
            return false;
        }
        return VsCompatProvider.get().createPosDampingConstraint(level, shipId0, pos0, shipId1, pos1, posDamping, onCreated);
    }

    public static void removeJoint(final ServerLevel level, final int jointId) {
        VsCompatProvider.get().removeConstraint(level, jointId);
    }
}