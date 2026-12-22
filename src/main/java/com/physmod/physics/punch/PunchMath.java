package com.physmod.physics.punch;

import org.jetbrains.annotations.Nullable;
import org.joml.Matrix3d;
import org.joml.Matrix3dc;
import org.joml.Vector3d;
import org.joml.Vector3dc;

/**
 * Pure math for the PUNCH mechanic (empty-hand shove of a physical object).
 *
 * <p>Reimplementation of the concepts documented in {@code docs/mechanics/PUNCH.md}
 * (Eriksonn punch curve + effective mass at a point along a direction). No Minecraft or
 * Valkyrien Skies types are referenced here; all vectors use JOML.
 *
 * <p>Units: mass in kg, impulse in N*s. The effective mass accounts for both linear and
 * angular inertia: a hit far from the center of mass "feels heavier" because part of the
 * impulse goes into torque ({@code tau = r x J}).
 */
public final class PunchMath {
    /** Below this squared direction length the direction is treated as degenerate. */
    private static final double MIN_DIR_LENGTH_SQ = 1.0e-12;
    /** Below this absolute determinant the inertia tensor is treated as singular. */
    private static final double MIN_TENSOR_DETERMINANT = 1.0e-12;

    private PunchMath() {
    }

    /**
     * Eriksonn punch curve (exact formula from {@code docs/mechanics/PUNCH.md}, verified against
     * the original source; constants S=2, E=0.5, k=0.8, p=1.75). C1-continuous at x=1
     * (value 1, slope 0.8).
     *
     * <ul>
     *   <li>{@code x < 1}: {@code ((0.55*u - 0.2)*u + 1) * x} with {@code u = x - 1} —
     *       piecewise polynomial; impulse approaches 1.75 velocity units as mass approaches 0.</li>
     *   <li>{@code x >= 1}: {@code 2*(sqrt(u + 1.5625) - 1.25) + 1} — power falloff; a ship of
     *       thousands of mass units only micro-shifts ({@code dv = J/m}).</li>
     * </ul>
     *
     * @param x effective mass at the hit point along the hit direction (kg); non-finite or
     *          non-positive input yields 0 (no impulse)
     * @return dimensionless strength scalar (>= 0 for valid mass)
     */
    public static double punchCurve(final double x) {
        if (!Double.isFinite(x) || x <= 0.0) {
            return 0.0;
        }
        final double u = x - 1.0;
        if (x < 1.0) {
            return ((0.55 * u - 0.2) * u + 1.0) * x;
        }
        return 2.0 * (Math.sqrt(u + 1.5625) - 1.25) + 1.0;
    }

    /**
     * Inverse effective ("normal") mass at a point along a direction:
     * {@code c = (pos - COM) x normalize(dir); result = c . (I^-1 . c) + 1/m}.
     *
     * <p>All inputs must be expressed in the SAME frame — the ship body frame (ship/model axes;
     * the inertia tensor is a body-frame tensor about the center of mass). The caller converts the
     * world hit point with {@code worldToShip.transformPosition} and the world direction with the
     * inverse ship-to-world rotation (no scaling), then subtracts the COM in model coordinates.
     *
     * <p>Degenerate inputs fall back gracefully:
     * <ul>
     *   <li>mass &lt;= 0 / non-finite → {@link Double#POSITIVE_INFINITY} (effective mass 0 → curve 0 → no impulse);</li>
     *   <li>degenerate direction, null/singular inertia tensor → pure linear term {@code 1/m}.</li>
     * </ul>
     *
     * @param posRelCom     hit position MINUS center of mass, body/ship axes
     * @param dir           hit direction, body/ship axes (normalized internally)
     * @param mass          total ship mass (kg)
     * @param inertiaTensor body-frame inertia tensor about the COM; may be null
     * @return inverse effective mass (1/kg), always &gt; 0 for finite positive mass
     */
    public static double getInverseNormalMass(
            final Vector3dc posRelCom,
            final Vector3dc dir,
            final double mass,
            @Nullable final Matrix3dc inertiaTensor
    ) {
        if (!Double.isFinite(mass) || mass <= 0.0) {
            return Double.POSITIVE_INFINITY;
        }
        final double linearTerm = 1.0 / mass;
        if (posRelCom == null || dir == null || !posRelCom.isFinite() || !dir.isFinite()) {
            return linearTerm;
        }
        final double dirLengthSq = dir.lengthSquared();
        if (!Double.isFinite(dirLengthSq) || dirLengthSq < MIN_DIR_LENGTH_SQ) {
            return linearTerm;
        }
        // c = r x normalize(dir)
        final Vector3d unitDir = new Vector3d(dir).div(Math.sqrt(dirLengthSq));
        final Vector3d c = new Vector3d(posRelCom).cross(unitDir);
        if (!c.isFinite() || inertiaTensor == null) {
            return linearTerm;
        }
        // Rotational term c . (I^-1 . c); guard singular / non-physical tensors.
        final double determinant = inertiaTensor.determinant();
        if (!Double.isFinite(determinant) || Math.abs(determinant) < MIN_TENSOR_DETERMINANT) {
            return linearTerm;
        }
        final Matrix3d inverse = new Matrix3d(inertiaTensor).invert();
        if (inverse == null) {
            return linearTerm;
        }
        final Vector3d inverseTimesC = inverse.transform(c, new Vector3d());
        final double rotationalTerm = c.dot(inverseTimesC);
        if (!Double.isFinite(rotationalTerm) || rotationalTerm < 0.0) {
            return linearTerm;
        }
        final double result = rotationalTerm + linearTerm;
        return Double.isFinite(result) && result > 0.0 ? result : linearTerm;
    }

    /**
     * Final punch strength scalar: {@code punchCurve(effectiveMass) * strengthMultiplier * attributeStrength}.
     * Non-finite results collapse to 0 (no impulse). Negative attribute values are allowed (pull instead
     * of shove), matching the original attribute range [-100, 100].
     *
     * @param effectiveMass      effective mass at the hit point (kg)
     * @param strengthMultiplier config multiplier (FrontMine default 20; Sable original 2.1)
     * @param attributeStrength  per-player PUNCH_STRENGTH attribute value (default 1.0)
     */
    public static double computeStrength(
            final double effectiveMass,
            final double strengthMultiplier,
            final double attributeStrength
    ) {
        final double strength = punchCurve(effectiveMass) * strengthMultiplier * attributeStrength;
        return Double.isFinite(strength) ? strength : 0.0;
    }
}