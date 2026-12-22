package com.physmod.content.rope;

/**
 * Drive interface of a rope winch block entity, implemented by BOTH the autonomous
 * {@link RopeWinchBlockEntity} (manual + redstone only) and the optional Create kinetic winch
 * ({@code com.physmod.compat.create.CreateRopeWinchBlockEntity}). It carries NO Create imports, so
 * common code ({@code RopeManager}, the client renderer) can query the drive without ever loading a
 * Create class — the kinetic implementation is only instantiated when Create is present.
 *
 * <p>Sign convention (FrontMine): a POSITIVE {@link #getMovementSpeed()} PAYS OUT (extends the rope),
 * a negative one REELS IN. This matches the original Aeronautics {@code extension += movementSpeed}
 * accumulator (positive grows the strand). The stretched gate clamps the drive to reeling-in only,
 * consistent with the bug-6 manual/redstone gate.
 */
public interface RopeWinchDrive {
    /** True while any neighboring redstone signal powers this winch (fallback drive). Server thread. */
    boolean isPowered();

    /**
     * Kinetic pay-out/reel-in speed in BLOCKS PER TICK, clamped to &plusmn;0.49 (original
     * {@code clamp(convertToLinear(getSpeed()), -.49, .49)}, {@code convertToLinear = speed/512}).
     * Returns 0 when there is no Create rotation (or Create is absent, or the network is
     * overstressed — Create's {@code getSpeed()} already collapses to 0 then). Positive = extend.
     */
    double getMovementSpeed();

    /**
     * Effective Create rotation speed in RPM for the client axle visual (0 when no rotation /
     * overstressed / Create absent). The renderer derives the axle angle from this exactly like
     * Create's {@code KineticBlockEntityRenderer.getAngleForTe}.
     */
    float getRotationSpeed();

    /** True when this winch is the Create kinetic variant (renders a drive axle). False otherwise. */
    boolean isKinetic();
}