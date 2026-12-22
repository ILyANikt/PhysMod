package com.physmod.physics.push;

/**
 * Pure impulse math for the PUSHING mechanic (Phase 4, see {@code docs/mechanics/PUSHING.md}).
 * No Minecraft or Valkyrien Skies types are referenced; the caller supplies config-derived values.
 *
 * <p>Model (units: mass kg, speed blocks/s &asymp; m/s, impulse N&middot;s):
 * <pre>
 *   J_raw = playerMass * intoSpeed * coefficient          // momentum the player presses into the surface
 *   J     = J_raw * friction                              // uniform grip / transfer efficiency
 *   if (effectiveMass &gt; massThreshold)
 *       J *= massThreshold / effectiveMass                // linear falloff: heavy objects barely move
 *   J     = clamp(J, 0, maxImpulse)                       // safety cap
 * </pre>
 *
 * <p>The player is deliberately <b>not</b> slowed (no reaction) — the decided scope is "impulse to the
 * object only". {@code effectiveMass} is the normal effective mass at the contact point (linear +
 * angular inertia, {@code PunchMath.getInverseNormalMass}), so pushing far from the centre of mass
 * "feels heavier" and the mass threshold accounts for torque, not just total mass.
 *
 * <p>Friction note: per-block {@code vs_mass} friction is not exposed by a stable public API common to
 * VS 2.3 and 2.4 (the 2.4 holder {@code VSBlockStateInfo} is package-private and 2.4-only), so a single
 * configurable friction coefficient is used as a uniform transfer-efficiency approximation. This is the
 * sanctioned "otherwise default" path from the phase brief; per-block friction reading is a deferred
 * tuning item.
 */
public final class PushImpulse {
    private PushImpulse() {
    }

    /**
     * Computes the push impulse magnitude (N&middot;s) transferred to the object. Returns 0 for any
     * degenerate / non-finite input or when the player is not pressing into the surface.
     *
     * @param intoSpeed     player speed component INTO the surface along the contact normal (blocks/s, &gt; 0)
     * @param effectiveMass normal effective mass at the contact point (kg, &gt; 0)
     * @param playerMass    assumed player mass (kg)
     * @param coefficient   global impulse transfer multiplier
     * @param friction      uniform grip / transfer efficiency in [0, 1]
     * @param massThreshold effective-mass threshold (kg); above it the impulse falls off linearly (&lt;= 0 disables)
     * @param maxImpulse    safety clamp on the resulting impulse (N&middot;s); must be finite and &gt; 0 — an
     *                      invalid cap returns 0 (fail-closed: the clamp is never silently disabled)
     */
    public static double computeMagnitude(
            final double intoSpeed,
            final double effectiveMass,
            final double playerMass,
            final double coefficient,
            final double friction,
            final double massThreshold,
            final double maxImpulse
    ) {
        if (!Double.isFinite(intoSpeed) || intoSpeed <= 0.0) {
            return 0.0;
        }
        if (!Double.isFinite(effectiveMass) || effectiveMass <= 0.0) {
            return 0.0;
        }
        if (!Double.isFinite(playerMass) || playerMass <= 0.0 || !Double.isFinite(coefficient)) {
            return 0.0;
        }
        // Fail-closed safety cap: an invalid maxImpulse must never disable the clamp (fail-open).
        if (!Double.isFinite(maxImpulse) || maxImpulse <= 0.0) {
            return 0.0;
        }
        double impulse = playerMass * intoSpeed * coefficient;
        // Uniform friction approximation (clamped to a sane efficiency range).
        final double grip = Double.isFinite(friction) ? Math.max(0.0, Math.min(1.0, friction)) : 0.0;
        impulse *= grip;
        // Heavy-object falloff: scale down once the effective mass exceeds the threshold.
        if (Double.isFinite(massThreshold) && massThreshold > 0.0 && effectiveMass > massThreshold) {
            impulse *= massThreshold / effectiveMass;
        }
        if (!Double.isFinite(impulse) || impulse <= 0.0) {
            return 0.0;
        }
        return Math.min(impulse, maxImpulse);
    }
}