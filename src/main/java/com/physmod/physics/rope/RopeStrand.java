package com.physmod.physics.rope;

import com.physmod.config.PhysModServerConfig;
import com.physmod.physics.VsBridge;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jetbrains.annotations.Nullable;

import java.util.Arrays;
import java.util.List;

/**
 * A server-side Verlet rope chain (Phase 3, variant B — accepted decision). Nodes carry position and
 * previous position; segments are <b>max-distance</b> constraints (rope resists stretching, never
 * compression → natural sag under gravity), solved with XPBD position corrections plus an implicit
 * relative-velocity damping pass. No per-frame segment collision against ship geometry (variant B);
 * R4 (bug 2): every free node is collided against static world blocks each tick as a 0.125-half-extent
 * box (real VoxelShape boxes, min-axis push-out) plus a segment sweep, interleaved with the rigid
 * projection — slow sag no longer passes through blocks (the old fast-node-only gate, issue #344).
 *
 * <p>Mapping of the original Sable parameters (see {@code docs/mechanics/ROPE.md}):
 * <ul>
 *   <li>point mass 0.35, universal_drag 0.09 → per-node Verlet drag {@code 1/(1+drag*dt)};</li>
 *   <li>MIN_BOUND_STIFFNESS 150 / MIN_BOUND_DAMPING 10 → XPBD compliance {@code 1/stiffness} and
 *       axial velocity damping of taut segments;</li>
 *   <li>{@code set_limits(LinX, [0, length])} → RIGID max-distance projection after the soft XPBD
 *       solve (bug 6): every segment is position-corrected to {@code dist <= rest}, so the chain
 *       can never stretch past the sum of its segment lengths regardless of load;</li>
 *   <li>velocity motor damping 18 on all 3 axes → implicit inter-node relative velocity damping;</li>
 *   <li>SEGMENT_LENGTH 1.0, first segment fractional; nodes = floor(length)+1, capped at maxLength;</li>
 *   <li>gravity (0,-11,0) — original Sable scene gravity (configurable, see rope.gravityY).</li>
 * </ul>
 *
 * <p>Endpoint nodes are pinned to the holder anchors every tick (infinite mass); their velocity is
 * the anchor motion, so the damping reacts to moving ships. <b>R3: this chain is VISUAL only</b> —
 * the physical length limit between the endpoint ships is a real {@code VSDistanceJoint} managed by
 * {@code RopeManager} (implicit VS2 solver), not impulses derived from this chain. The chain supplies
 * sag / node positions for rendering. All state lives on the Minecraft server thread; dt = 1/20 s.
 */
public final class RopeStrand {
    /** Server tick period (seconds). */
    public static final double DT = 1.0 / 20.0;
    /** XPBD position-solve iterations per tick. */
    private static final int ITERATIONS = 6;
    /** Hard max-distance projection passes per tick (bug 6: original Sable set_limits(LinX,[0,length])). */
    private static final int RIGID_ITERATIONS = 16;
    /** Largest segment violation (blocks) tolerated after the rigid projection. */
    private static final double RIGID_TOLERANCE = 1.0e-4;
    /** Tunneling guard: maximum node displacement per tick (blocks), issue #344 lesson. */
    private static final double MAX_NODE_DISP = 1.5;
    /** R4 (bug 2): nodes slower than this (blocks/tick) skip the world-solid check. Lowered from 0.5
     *  to ~1e-4 so SLOW SAG is collided too — every free node is checked essentially every tick
     *  (the old gate let a rope settle straight through the blocks under it). */
    private static final double PUSHOUT_SPEED_THRESHOLD = 1.0e-4;
    /** R4 (bug 2): visual node collision half-extent (blocks) — original Sable point cuboid 0.125. */
    private static final double NODE_RADIUS = 0.125;
    /** R4: skin kept between a pushed node/sample and the solid face (blocks). */
    private static final double PUSHOUT_SKIN = 1.0e-3;
    /** R4: constraint↔push-out outer iterations so the XPBD/rigid solve cannot drag nodes back in. */
    private static final int COLLISION_OUTER_ITERATIONS = 3;
    /** R4 (audit W2): maximum spacing between sweep samples along a segment (blocks). Must be
     *  ≤ 2*NODE_RADIUS so consecutive sample boxes (half-extent NODE_RADIUS) OVERLAP: the old 0.5
     *  spacing left coverage gaps where a thin obstacle (glass pane 0.0625, iron bars, fence) sat
     *  between samples undetected. Cost: at most 2x the samples of the old spacing. */
    private static final double SWEEP_SAMPLE_SPACING = 2.0 * NODE_RADIUS;
    /** Degenerate-distance guard. */
    private static final double EPS = 1.0e-6;
    /** Parabola samples used when resampling the chain to a new length. */
    private static final int RESAMPLE_SAMPLES = 128;
    /** Round 6 (task 3): a full resample (topology change / wake) no longer snaps the nodes to the new
     *  layout. The old shape is arc-length-sampled onto the new node count and lerped toward the new
     *  layout over this many ticks (ends always pinned to the live anchors), removing the unnatural
     *  jump on a length change. The knot rides the Catmull-Rom spline of these blended nodes, so it
     *  stays on the ribbon throughout. */
    private static final int RESAMPLE_BLEND_TICKS = 3;

    private final RopeEndpoint start;
    private final RopeEndpoint end;

    private double[] x;
    private double[] y;
    private double[] z;
    private double[] px;
    private double[] py;
    private double[] pz;
    /** Segment rest lengths; {@code rest[0]} is the fractional first segment (START side). */
    private double[] rest;
    /** XPBD lagrange multipliers (reset each tick). */
    private double[] lambda;
    /** Scratch velocities for the damping pass (reused, no per-tick allocation). */
    private double[] vx;
    private double[] vy;
    private double[] vz;

    private double length;
    private Vec3 lastA;
    private Vec3 lastB;

    /** Round 6 (task 3): active resample blend state. {@code blendFrom} = old shape sampled onto the new
     *  node count; {@code blendTo} = the new target layout; {@code blendRemaining} counts down from
     *  {@link #RESAMPLE_BLEND_TICKS}. While active, {@link #tick} lerps free nodes from→to (kinematic,
     *  ends pinned) instead of running the free Verlet simulation. Null/0 when no blend is in flight. */
    private double @Nullable [] blendFromX;
    private double @Nullable [] blendFromY;
    private double @Nullable [] blendFromZ;
    private double @Nullable [] blendToX;
    private double @Nullable [] blendToY;
    private double @Nullable [] blendToZ;
    private int blendRemaining;

    private RopeStrand(final RopeEndpoint start, final RopeEndpoint end, final Vec3 a, final Vec3 b) {
        this.start = start;
        this.end = end;
        this.lastA = a;
        this.lastB = b;
    }

    /**
     * Creates a strand of the given total length between two world anchors. Segment count is
     * {@code floor(length / segmentLength)} (original {@code segments = floor(distance)}), the first
     * segment carries the fractional remainder; the chain is laid out as a sagging parabola.
     */
    public static RopeStrand create(
            final RopeEndpoint start, final RopeEndpoint end, final Vec3 a, final Vec3 b,
            final double length, final double segmentLength, final int maxSegments
    ) {
        final RopeStrand strand = new RopeStrand(start, end, a, b);
        strand.setLength(length, a, b, segmentLength, maxSegments);
        return strand;
    }

    public RopeEndpoint getStart() {
        return start;
    }

    public RopeEndpoint getEnd() {
        return end;
    }

    public double getLength() {
        return length;
    }

    public int nodeCount() {
        return x.length;
    }

    public double nodeX(final int i) {
        return x[i];
    }

    public double nodeY(final int i) {
        return y[i];
    }

    public double nodeZ(final int i) {
        return z[i];
    }

    /**
     * Resizes the chain to a new total length (winch extend/retract). The new layout is a parabola
     * between the current anchors whose arc length equals the target. Round 6 (task 3): when this
     * resamples an EXISTING chain (topology change / wake), the nodes are NOT snapped to the new layout —
     * the old shape is arc-length-sampled onto the new node count and lerped toward the new layout over
     * {@link #RESAMPLE_BLEND_TICKS} ticks (ends always pinned), removing the unnatural jump on a length
     * change. The initial creation (no previous chain) places nodes directly.
     */
    public void setLength(final double newLength, final Vec3 a, final Vec3 b, final double segmentLength, final int maxSegments) {
        final double maxLength = maxSegments * segmentLength;
        final double target = Mth.clamp(newLength, segmentLength, maxLength);
        int segments = Math.max(1, Math.min(maxSegments, (int) Math.floor((target + EPS) / segmentLength)));
        double first = target - (segments - 1) * segmentLength;
        if (first <= EPS) {
            segments = Math.max(1, segments - 1);
            first = target - (segments - 1) * segmentLength;
        }
        final int n = segments + 1;

        // Round 6 (task 3): capture the OLD chain BEFORE reallocation so a resample can blend from the
        // current shape instead of snapping to the fresh layout.
        final double[] oldX = x;
        final double[] oldY = y;
        final double[] oldZ = z;
        final int oldN = oldX != null ? oldX.length : 0;

        if (x == null || x.length != n) {
            x = new double[n]; y = new double[n]; z = new double[n];
            px = new double[n]; py = new double[n]; pz = new double[n];
            vx = new double[n]; vy = new double[n]; vz = new double[n];
            lambda = new double[segments];
        }
        rest = new double[segments];
        rest[0] = first;
        for (int s = 1; s < segments; s++) {
            rest[s] = segmentLength;
        }

        // Target cumulative arc length of each node.
        final double[] targets = new double[n];
        for (int i = 1; i < n; i++) {
            targets[i] = first + (i - 1) * segmentLength;
        }

        // New target layout (tx/ty/tz): a sagging parabola (or straight line when taut) whose arc length
        // equals the target. Computed into temps so the resample blend can lerp toward it over ticks.
        final double[] tx = new double[n];
        final double[] ty = new double[n];
        final double[] tz = new double[n];
        final double spanX = b.x - a.x;
        final double spanY = b.y - a.y;
        final double spanZ = b.z - a.z;
        final double spanLen = Math.sqrt(spanX * spanX + spanY * spanY + spanZ * spanZ);

        if (spanLen < EPS || target <= spanLen + EPS) {
            // Taut (or degenerate): lay nodes along the straight line proportionally to rest length.
            for (int i = 0; i < n; i++) {
                final double t = targets[i] / target;
                tx[i] = a.x + spanX * t;
                ty[i] = a.y + spanY * t;
                tz[i] = a.z + spanZ * t;
            }
        } else {
            // Sagging parabola P(t) = a + span*t + sagDir*4*depth*t*(1-t), arc length ~= target.
            final double slack = target - spanLen;
            final double depth = Math.sqrt(3.0 * spanLen * slack / 8.0);
            final double ux = spanX / spanLen;
            final double uy = spanY / spanLen;
            final double uz = spanZ / spanLen;
            // World down projected perpendicular to the span.
            double dot = -uy;
            double sx = -ux * dot;
            double sy = -1.0 - uy * dot;
            double sz = -uz * dot;
            double sl = Math.sqrt(sx * sx + sy * sy + sz * sz);
            if (sl < EPS) {
                // Span is vertical: sag horizontally instead.
                dot = ux;
                sx = 1.0 - ux * dot;
                sy = -uy * dot;
                sz = -uz * dot;
                sl = Math.sqrt(sx * sx + sy * sy + sz * sz);
                if (sl < EPS) {
                    sx = 0.0; sy = 0.0; sz = 1.0; sl = 1.0;
                }
            }
            sx /= sl; sy /= sl; sz /= sl;

            // Sample the parabola and build cumulative arc length.
            final double[] sxArr = new double[RESAMPLE_SAMPLES + 1];
            final double[] syArr = new double[RESAMPLE_SAMPLES + 1];
            final double[] szArr = new double[RESAMPLE_SAMPLES + 1];
            final double[] cum = new double[RESAMPLE_SAMPLES + 1];
            for (int j = 0; j <= RESAMPLE_SAMPLES; j++) {
                final double t = (double) j / RESAMPLE_SAMPLES;
                final double bulge = 4.0 * depth * t * (1.0 - t);
                sxArr[j] = a.x + spanX * t + sx * bulge;
                syArr[j] = a.y + spanY * t + sy * bulge;
                szArr[j] = a.z + spanZ * t + sz * bulge;
                if (j > 0) {
                    final double dx = sxArr[j] - sxArr[j - 1];
                    final double dy = syArr[j] - syArr[j - 1];
                    final double dz = szArr[j] - szArr[j - 1];
                    cum[j] = cum[j - 1] + Math.sqrt(dx * dx + dy * dy + dz * dz);
                }
            }
            // Place each node at its target arc length along the sampled curve.
            int j = 0;
            for (int i = 0; i < n; i++) {
                final double s = Math.min(targets[i], cum[RESAMPLE_SAMPLES]);
                while (j < RESAMPLE_SAMPLES - 1 && cum[j + 1] < s) {
                    j++;
                }
                final double segArc = cum[j + 1] - cum[j];
                final double f = segArc > EPS ? (s - cum[j]) / segArc : 0.0;
                tx[i] = sxArr[j] + (sxArr[j + 1] - sxArr[j]) * f;
                ty[i] = syArr[j] + (syArr[j + 1] - syArr[j]) * f;
                tz[i] = szArr[j] + (szArr[j + 1] - szArr[j]) * f;
            }
        }

        if (oldN >= 2) {
            // Round 6 (task 3): resample of an EXISTING chain — blend from the old shape (arc-length
            // sampled onto the new node count) toward the new layout over RESAMPLE_BLEND_TICKS instead
            // of snapping. The endpoints are re-pinned to the live anchors every blend tick.
            final double[] fromX = new double[n];
            final double[] fromY = new double[n];
            final double[] fromZ = new double[n];
            sampleOldChain(oldX, oldY, oldZ, oldN, targets, target, fromX, fromY, fromZ);
            System.arraycopy(fromX, 0, x, 0, n);
            System.arraycopy(fromY, 0, y, 0, n);
            System.arraycopy(fromZ, 0, z, 0, n);
            blendFromX = fromX; blendFromY = fromY; blendFromZ = fromZ;
            blendToX = tx; blendToY = ty; blendToZ = tz;
            blendRemaining = RESAMPLE_BLEND_TICKS;
        } else {
            // Initial layout (no previous chain): place directly, no blend.
            System.arraycopy(tx, 0, x, 0, n);
            System.arraycopy(ty, 0, y, 0, n);
            System.arraycopy(tz, 0, z, 0, n);
            clearBlend();
        }

        // Zero node velocity; pin endpoints exactly.
        System.arraycopy(x, 0, px, 0, n);
        System.arraycopy(y, 0, py, 0, n);
        System.arraycopy(z, 0, pz, 0, n);
        x[0] = a.x; y[0] = a.y; z[0] = a.z;
        x[n - 1] = b.x; y[n - 1] = b.y; z[n - 1] = b.z;
        px[0] = a.x; py[0] = a.y; pz[0] = a.z;
        px[n - 1] = b.x; py[n - 1] = b.y; pz[n - 1] = b.z;
        // Keep the blend start endpoints consistent with the pinned anchors (the old chain's ends may
        // have been at slightly different anchors); the lerp then moves only the interior.
        if (blendRemaining > 0) {
            blendFromX[0] = a.x; blendFromY[0] = a.y; blendFromZ[0] = a.z;
            blendFromX[n - 1] = b.x; blendFromY[n - 1] = b.y; blendFromZ[n - 1] = b.z;
            blendToX[0] = a.x; blendToY[0] = a.y; blendToZ[0] = a.z;
            blendToX[n - 1] = b.x; blendToY[n - 1] = b.y; blendToZ[n - 1] = b.z;
        }

        this.length = target;
        this.lastA = a;
        this.lastB = b;
    }

    /**
     * Round 6 (task 3): samples the OLD polyline (oldN nodes) at the new nodes' proportional arc-length
     * fractions, producing a start shape for the resample blend that preserves the current rope silhouette
     * across a node-count change. All inputs are finite (anchors are finite-guarded upstream); the output
     * is finite by construction. Endpoints map to the old chain's ends (re-pinned to live anchors after).
     */
    private static void sampleOldChain(
            final double[] oldX, final double[] oldY, final double[] oldZ, final int oldN,
            final double[] targets, final double target,
            final double[] outX, final double[] outY, final double[] outZ
    ) {
        final double[] cum = new double[oldN];
        for (int i = 1; i < oldN; i++) {
            final double dx = oldX[i] - oldX[i - 1];
            final double dy = oldY[i] - oldY[i - 1];
            final double dz = oldZ[i] - oldZ[i - 1];
            cum[i] = cum[i - 1] + Math.sqrt(dx * dx + dy * dy + dz * dz);
        }
        final double oldTotal = cum[oldN - 1];
        final int n = targets.length;
        int j = 0;
        for (int i = 0; i < n; i++) {
            final double frac = target > EPS ? targets[i] / target : 0.0;
            final double s = frac * oldTotal;
            while (j < oldN - 2 && cum[j + 1] < s) {
                j++;
            }
            final double segArc = cum[j + 1] - cum[j];
            final double f = segArc > EPS ? (s - cum[j]) / segArc : 0.0;
            outX[i] = oldX[j] + (oldX[j + 1] - oldX[j]) * f;
            outY[i] = oldY[j] + (oldY[j + 1] - oldY[j]) * f;
            outZ[i] = oldZ[j] + (oldZ[j + 1] - oldZ[j]) * f;
        }
    }

    /** Round 6 (task 3): drops any in-flight resample blend (arrays freed, counter zeroed). */
    private void clearBlend() {
        blendFromX = null; blendFromY = null; blendFromZ = null;
        blendToX = null; blendToY = null; blendToZ = null;
        blendRemaining = 0;
    }

    /**
     * R3 / Round 8 (Sable winch mechanism): velocity-preserving length adjustment used by the winch.
     * <ul>
     *   <li><b>Same segment count:</b> updates {@code rest[]} in place (the fractional first segment
     *       absorbs the delta); node positions and velocities are untouched.</li>
     *   <li><b>+1 segment (pay-out across a segment boundary):</b> inserts ONE node at index 1
     *       (interpolated along old segment 0&rarr;1 at {@code first / (first + segmentLength)},
     *       velocity = average of old nodes 0 and 1) and shifts old nodes {@code 1..oldN-1} into
     *       {@code 2..newN-1} at their EXACT current positions and velocities ({@code x,y,z,px,py,pz});
     *       sets {@code rest[0] = first}, {@code rest[1..] = segmentLength}. No parabola rebuild!</li>
     *   <li><b>&minus;1 segment (reel-in across a segment boundary):</b> removes node 1 and shifts old
     *       nodes {@code 2..oldN-1} into {@code 1..newN-1} at their EXACT current positions and
     *       velocities; sets {@code rest[0] = first}, {@code rest[1..] = segmentLength}.</li>
     *   <li><b>|delta| &gt; 1 or uninitialized:</b> falls back to full {@link #setLength} (with the
     *       3-tick blend on existing chains).</li>
     * </ul>
     */
    public void setLengthSmooth(final double newLength, final Vec3 a, final Vec3 b, final double segmentLength, final int maxSegments) {
        final double maxLength = maxSegments * segmentLength;
        final double target = Mth.clamp(newLength, segmentLength, maxLength);
        int segments = Math.max(1, Math.min(maxSegments, (int) Math.floor((target + EPS) / segmentLength)));
        double first = target - (segments - 1) * segmentLength;
        if (first <= EPS) {
            segments = Math.max(1, segments - 1);
            first = target - (segments - 1) * segmentLength;
        }
        final int n = segments + 1;
        if (x == null || x.length < 2) {
            setLength(newLength, a, b, segmentLength, maxSegments);
            return;
        }
        final int oldN = x.length;
        final int oldSegments = oldN - 1;
        final int deltaSegments = segments - oldSegments;

        if (deltaSegments == 1) {
            // Round 8 (Sable winch pay-out): insert 1 node at index 1; preserve old nodes 1..oldN-1
            // at their exact positions and velocities (shifted into 2..n-1) — zero chain jump.
            clearBlend();
            final double[] nx = new double[n], ny = new double[n], nz = new double[n];
            final double[] npx = new double[n], npy = new double[n], npz = new double[n];

            // Node 0 unchanged.
            nx[0] = x[0]; ny[0] = y[0]; nz[0] = z[0];
            npx[0] = px[0]; npy[0] = py[0]; npz[0] = pz[0];

            // Inserted node 1: interpolate position along old segment 0->1, velocity = average of 0 and 1.
            final double denom = first + segmentLength;
            final double frac = denom > EPS ? Mth.clamp(first / denom, 0.0, 1.0) : 0.5;
            nx[1] = x[0] + (x[1] - x[0]) * frac;
            ny[1] = y[0] + (y[1] - y[0]) * frac;
            nz[1] = z[0] + (z[1] - z[0]) * frac;
            final double dvx = 0.5 * ((x[0] - px[0]) + (x[1] - px[1]));
            final double dvy = 0.5 * ((y[0] - py[0]) + (y[1] - py[1]));
            final double dvz = 0.5 * ((z[0] - pz[0]) + (z[1] - pz[1]));
            npx[1] = nx[1] - dvx;
            npy[1] = ny[1] - dvy;
            npz[1] = nz[1] - dvz;

            // Old nodes 1..oldN-1 shifted verbatim to 2..n-1.
            System.arraycopy(x, 1, nx, 2, oldN - 1);
            System.arraycopy(y, 1, ny, 2, oldN - 1);
            System.arraycopy(z, 1, nz, 2, oldN - 1);
            System.arraycopy(px, 1, npx, 2, oldN - 1);
            System.arraycopy(py, 1, npy, 2, oldN - 1);
            System.arraycopy(pz, 1, npz, 2, oldN - 1);

            x = nx; y = ny; z = nz;
            px = npx; py = npy; pz = npz;
            vx = new double[n]; vy = new double[n]; vz = new double[n];
            lambda = new double[segments];
            rest = new double[segments];
            rest[0] = first;
            for (int s = 1; s < segments; s++) {
                rest[s] = segmentLength;
            }
            this.length = target;
            this.lastA = a;
            this.lastB = b;
            return;
        }

        if (deltaSegments == -1 && oldN >= 3) {
            // Round 8 (Sable winch reel-in): remove node 1; preserve old nodes 2..oldN-1 at their
            // exact positions and velocities (shifted into 1..n-1) — zero chain jump.
            clearBlend();
            final double[] nx = new double[n], ny = new double[n], nz = new double[n];
            final double[] npx = new double[n], npy = new double[n], npz = new double[n];

            // Node 0 unchanged.
            nx[0] = x[0]; ny[0] = y[0]; nz[0] = z[0];
            npx[0] = px[0]; npy[0] = py[0]; npz[0] = pz[0];

            // Old nodes 2..oldN-1 shifted verbatim to 1..n-1 (old node 1 removed).
            System.arraycopy(x, 2, nx, 1, oldN - 2);
            System.arraycopy(y, 2, ny, 1, oldN - 2);
            System.arraycopy(z, 2, nz, 1, oldN - 2);
            System.arraycopy(px, 2, npx, 1, oldN - 2);
            System.arraycopy(py, 2, npy, 1, oldN - 2);
            System.arraycopy(pz, 2, npz, 1, oldN - 2);

            x = nx; y = ny; z = nz;
            px = npx; py = npy; pz = npz;
            vx = new double[n]; vy = new double[n]; vz = new double[n];
            lambda = new double[segments];
            rest = new double[segments];
            rest[0] = first;
            for (int s = 1; s < segments; s++) {
                rest[s] = segmentLength;
            }
            this.length = target;
            this.lastA = a;
            this.lastB = b;
            return;
        }

        if (deltaSegments != 0) {
            // |deltaSegments| > 1: full resample with 3-tick blend.
            setLength(newLength, a, b, segmentLength, maxSegments);
            return;
        }

        rest[0] = first;
        for (int s = 1; s < segments; s++) {
            rest[s] = segmentLength;
        }
        this.length = target;
        this.lastA = a;
        this.lastB = b;
        // Node positions / velocities preserved; the constraint passes adapt the chain to the new rest.
    }

    /** Clears node velocity and anchor history (used when a strand wakes up from dormancy). */
    public void resetMotion(final Vec3 a, final Vec3 b) {
        clearBlend();
        System.arraycopy(x, 0, px, 0, x.length);
        System.arraycopy(y, 0, py, 0, y.length);
        System.arraycopy(z, 0, pz, 0, z.length);
        this.lastA = a;
        this.lastB = b;
    }

    /**
     * Advances the chain one server tick: Verlet integration (gravity + universal drag), XPBD
     * max-distance constraint solve, implicit relative-velocity damping, tunneling push-out.
     * Endpoint nodes are pinned to the (possibly moving) holder anchors.
     */
    public void tick(final ServerLevel level, final Vec3 a, final Vec3 b) {
        final int n = x.length;
        final double mass = PhysModServerConfig.getRopePointMass();
        final double invM = 1.0 / mass;

        // Round 6 (task 3): an in-flight resample blend drives the free nodes kinematically from the old
        // shape toward the new layout over RESAMPLE_BLEND_TICKS (no gravity/Verlet during the blend), so
        // a length change no longer snaps the rope. Ends stay pinned to the live anchors; the rigid
        // projection keeps segments <= rest while blending. Normal simulation resumes when it completes.
        if (blendRemaining > 0 && blendFromX != null && blendToX != null
                && blendFromX.length == n && blendToX.length == n) {
            blendRemaining--;
            final double t = (double) (RESAMPLE_BLEND_TICKS - blendRemaining) / RESAMPLE_BLEND_TICKS;
            for (int i = 1; i < n - 1; i++) {
                x[i] = blendFromX[i] + (blendToX[i] - blendFromX[i]) * t;
                y[i] = blendFromY[i] + (blendToY[i] - blendFromY[i]) * t;
                z[i] = blendFromZ[i] + (blendToZ[i] - blendFromZ[i]) * t;
            }
            x[0] = a.x; y[0] = a.y; z[0] = a.z;
            x[n - 1] = b.x; y[n - 1] = b.y; z[n - 1] = b.z;
            projectRigid(invM);
            // Zero free-node velocity during the blend; endpoint prev = last anchors (velocity = motion).
            for (int i = 1; i < n - 1; i++) {
                px[i] = x[i]; py[i] = y[i]; pz[i] = z[i];
            }
            px[0] = lastA.x; py[0] = lastA.y; pz[0] = lastA.z;
            px[n - 1] = lastB.x; py[n - 1] = lastB.y; pz[n - 1] = lastB.z;
            this.lastA = a;
            this.lastB = b;
            if (blendRemaining <= 0) {
                clearBlend();
            }
            return;
        }

        final double dragF = 1.0 / (1.0 + PhysModServerConfig.getRopeDrag() * DT);
        final double gY = PhysModServerConfig.getRopeGravityY() * DT * DT;

        // Pin endpoints; their previous position is last tick's anchor → velocity = anchor motion.
        x[0] = a.x; y[0] = a.y; z[0] = a.z;
        px[0] = lastA.x; py[0] = lastA.y; pz[0] = lastA.z;
        x[n - 1] = b.x; y[n - 1] = b.y; z[n - 1] = b.z;
        px[n - 1] = lastB.x; py[n - 1] = lastB.y; pz[n - 1] = lastB.z;

        // Verlet integration of free nodes.
        for (int i = 1; i < n - 1; i++) {
            final double dxv = (x[i] - px[i]) * dragF;
            final double dyv = (y[i] - py[i]) * dragF;
            final double dzv = (z[i] - pz[i]) * dragF;
            double dx = dxv;
            double dy = dyv + gY;
            double dz = dzv;
            final double dispSq = dx * dx + dy * dy + dz * dz;
            if (dispSq > MAX_NODE_DISP * MAX_NODE_DISP) {
                final double scale = MAX_NODE_DISP / Math.sqrt(dispSq);
                dx *= scale; dy *= scale; dz *= scale;
            }
            px[i] = x[i]; py[i] = y[i]; pz[i] = z[i];
            x[i] += dx; y[i] += dy; z[i] += dz;
        }

        // XPBD max-distance constraints (rope: only stretch is corrected, compression is slack).
        Arrays.fill(lambda, 0.0);
        final double alpha = (1.0 / PhysModServerConfig.getRopeStiffness()) / (DT * DT);
        for (int iter = 0; iter < ITERATIONS; iter++) {
            for (int s = 0; s < n - 1; s++) {
                final double dx = x[s + 1] - x[s];
                final double dy = y[s + 1] - y[s];
                final double dz = z[s + 1] - z[s];
                final double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
                if (dist <= rest[s] || dist < EPS) {
                    continue;
                }
                final double w0 = s == 0 ? 0.0 : invM;
                final double w1 = s + 1 == n - 1 ? 0.0 : invM;
                final double wSum = w0 + w1;
                if (wSum <= 0.0) {
                    continue;
                }
                final double c = dist - rest[s];
                final double dl = (-c - alpha * lambda[s]) / (wSum + alpha);
                lambda[s] += dl;
                final double f = dl / dist;
                x[s] -= w0 * dx * f; y[s] -= w0 * dy * f; z[s] -= w0 * dz * f;
                x[s + 1] += w1 * dx * f; y[s + 1] += w1 * dy * f; z[s + 1] += w1 * dz * f;
            }
        }

        // Hard upper bound (bug 6): rigid max-distance projection, see projectRigid.
        projectRigid(invM);

        // Velocity pass: implicit inter-node damping (velocity motor 18, all axes) + axial damping
        // of taut segments (MIN_BOUND_DAMPING 10). Pinned endpoints have zero inverse mass.
        for (int i = 0; i < n; i++) {
            vx[i] = (x[i] - px[i]) / DT;
            vy[i] = (y[i] - py[i]) / DT;
            vz[i] = (z[i] - pz[i]) / DT;
        }
        final double velDamp = PhysModServerConfig.getRopeVelocityDamping();
        final double axDamp = PhysModServerConfig.getRopeDamping();
        for (int s = 0; s < n - 1; s++) {
            final double w0 = s == 0 ? 0.0 : invM;
            final double w1 = s + 1 == n - 1 ? 0.0 : invM;
            final double wSum = w0 + w1;
            if (wSum <= 0.0) {
                continue;
            }
            double rvx = vx[s + 1] - vx[s];
            double rvy = vy[s + 1] - vy[s];
            double rvz = vz[s + 1] - vz[s];
            final double k = 1.0 / (1.0 + velDamp * DT * wSum);
            final double fx = rvx * (1.0 - k);
            final double fy = rvy * (1.0 - k);
            final double fz = rvz * (1.0 - k);
            final double f0 = w0 / wSum;
            final double f1 = w1 / wSum;
            vx[s] += fx * f0; vy[s] += fy * f0; vz[s] += fz * f0;
            vx[s + 1] -= fx * f1; vy[s + 1] -= fy * f1; vz[s + 1] -= fz * f1;

            final double dx = x[s + 1] - x[s];
            final double dy = y[s + 1] - y[s];
            final double dz = z[s + 1] - z[s];
            final double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
            // S3: after the rigid projection a taut segment sits AT rest (dist <= rest), so the old
            // dist > rest gate almost never fired and the axial damping (MIN_BOUND_DAMPING 10) was
            // dead. Segments within the rigid-projection tolerance of their rest length are taut.
            if (dist >= rest[s] - RIGID_TOLERANCE && dist > EPS) {
                final double ax = dx / dist;
                final double ay = dy / dist;
                final double az = dz / dist;
                rvx = vx[s + 1] - vx[s];
                rvy = vy[s + 1] - vy[s];
                rvz = vz[s + 1] - vz[s];
                final double along = rvx * ax + rvy * ay + rvz * az;
                final double k2 = 1.0 / (1.0 + axDamp * DT * wSum);
                final double cx = ax * along * (1.0 - k2);
                final double cy = ay * along * (1.0 - k2);
                final double cz = az * along * (1.0 - k2);
                vx[s] += cx * f0; vy[s] += cy * f0; vz[s] += cz * f0;
                vx[s + 1] -= cx * f1; vy[s + 1] -= cy * f1; vz[s + 1] -= cz * f1;
            }
        }
        for (int i = 1; i < n - 1; i++) {
            px[i] = x[i] - vx[i] * DT;
            py[i] = y[i] - vy[i] * DT;
            pz[i] = z[i] - vz[i] * DT;
        }

        // R4 (bug 2): interleave the rigid max-distance projection with world-solid push-out so the
        // constraint solve cannot drag nodes back into blocks (and push-out cannot leave segments
        // stretched). The loop ends on a push-out pass: nodes finish OUTSIDE solids.
        for (int k = 0; k < COLLISION_OUTER_ITERATIONS; k++) {
            projectRigid(invM);
            pushOutOfWorldSolids(level);
        }

        this.lastA = a;
        this.lastB = b;
    }

    /**
     * Hard upper bound (bug 6 fix — original Sable {@code set_limits(LinX, [0, length])} is a RIGID
     * max-distance joint limit). The XPBD pass is soft (compliance), so a sustained load can still
     * stretch segments; this rigid Gauss-Seidel projection guarantees {@code dist <= rest} for EVERY
     * segment by direct position correction (not a force). Endpoints stay pinned (zero inverse mass).
     * Iterations stop early once the largest violation is below tolerance, so a rope attached to
     * ground can never be stretched past the sum of its segment lengths.
     */
    private void projectRigid(final double invM) {
        final int n = x.length;
        for (int iter = 0; iter < RIGID_ITERATIONS; iter++) {
            double maxViolation = 0.0;
            for (int s = 0; s < n - 1; s++) {
                final double dx = x[s + 1] - x[s];
                final double dy = y[s + 1] - y[s];
                final double dz = z[s + 1] - z[s];
                final double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
                if (dist <= rest[s] || dist < EPS) {
                    continue;
                }
                final double w0 = s == 0 ? 0.0 : invM;
                final double w1 = s + 1 == n - 1 ? 0.0 : invM;
                final double wSum = w0 + w1;
                if (wSum <= 0.0) {
                    continue;
                }
                final double c = dist - rest[s];
                if (c > maxViolation) {
                    maxViolation = c;
                }
                final double f = c / dist;
                final double f0 = w0 / wSum;
                final double f1 = w1 / wSum;
                // R1: CONTRACT stretched nodes (dx points s→s+1, f>0): node s moves TOWARD s+1
                // (+dx), node s+1 moves TOWARD s (−dx). The previous inverted signs pushed stretched
                // nodes APART, doubling the violation every Gauss-Seidel iteration (2^16 per tick)
                // and launching the rope off the map on creation. XPBD pass already uses the
                // correct contraction signs (dl<0 there).
                x[s] += dx * f * f0; y[s] += dy * f * f0; z[s] += dz * f * f0;
                x[s + 1] -= dx * f * f1; y[s + 1] -= dy * f * f1; z[s + 1] -= dz * f * f1;
            }
            if (maxViolation < RIGID_TOLERANCE) {
                break;
            }
        }
    }

    /** R4: reusable min-penetration correction scratch and block cursor (no per-tick allocation). */
    private final double[] pushScratch = new double[3];
    private final BlockPos.MutableBlockPos pushPos = new BlockPos.MutableBlockPos();
    /** S2: constant unit-cube box list for the full-block fast path — avoids the per-call
     *  {@code VoxelShape.toAabbs()} list allocation (~1500/tick) for the most common solid shape. */
    private static final List<AABB> FULL_BLOCK_BOXES = List.of(new AABB(0.0, 0.0, 0.0, 1.0, 1.0, 1.0));

    /**
     * R4 (bug 2): world-solid collision for the VISUAL nodes (replaces the old fast-node-only point
     * push-out that let the rope sag straight through blocks). Two passes:
     * <ul>
     *   <li><b>Nodes</b>: every free node (speed gate lowered to ~1e-4, i.e. essentially always) is
     *       treated as a box of half-extent {@link #NODE_RADIUS} (original Sable point cuboid 0.125)
     *       and pushed out of overlapping block collision shapes along the minimum-penetration axis
     *       of the REAL shape boxes ({@code VoxelShape.toAabbs()}, not just the shape bounds — slabs
     *       and stairs collide correctly). Velocity into the wall is killed.</li>
     *   <li><b>Sweep</b>: segments whose BOTH nodes are free are sampled at ≤
     *       {@link #SWEEP_SAMPLE_SPACING} (= 2*NODE_RADIUS, audit W2: overlapping sample-box coverage
     *       so thin obstacles cannot hide between samples); a penetrating sample is pushed out by
     *       translating BOTH segment nodes by the FULL correction (audit W1: rigid translation
     *       preserves segment length and node velocity; the old half-correction left ~1/8 residual
     *       penetration after 3 outer iterations). Adjacent segments are re-tightened by the next
     *       {@link #projectRigid} pass. This catches blocks a thin segment crosses between its nodes.</li>
     * </ul>
     * Shipyard geometry is skipped (variant B does not simulate collision against moving ships);
     * pinned endpoint nodes are never moved. Called interleaved with {@link #projectRigid} (outer loop
     * in {@link #tick}) so the constraint solve cannot drag nodes back into solids.
     */
    private void pushOutOfWorldSolids(final ServerLevel level) {
        final int n = x.length;
        final double thresholdSq = PUSHOUT_SPEED_THRESHOLD * PUSHOUT_SPEED_THRESHOLD;
        // Node pass.
        for (int i = 1; i < n - 1; i++) {
            final double dx = x[i] - px[i];
            final double dy = y[i] - py[i];
            final double dz = z[i] - pz[i];
            if (dx * dx + dy * dy + dz * dz < thresholdSq) {
                continue;
            }
            if (pushPointOutOfSolids(level, x[i], y[i], z[i])) {
                x[i] += pushScratch[0];
                y[i] += pushScratch[1];
                z[i] += pushScratch[2];
                px[i] = x[i]; py[i] = y[i]; pz[i] = z[i]; // kill velocity into the wall
            }
        }
        // Sweep pass: only segments with two FREE nodes (pinned ends are never moved).
        for (int s = 1; s < n - 2; s++) {
            final double ax = x[s], ay = y[s], az = z[s];
            final double dx = x[s + 1] - ax;
            final double dy = y[s + 1] - ay;
            final double dz = z[s + 1] - az;
            final double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
            if (dist < EPS) {
                continue;
            }
            final int samples = Math.max(1, (int) Math.ceil(dist / SWEEP_SAMPLE_SPACING));
            for (int j = 0; j < samples; j++) {
                final double t = (j + 0.5) / samples;
                if (pushPointOutOfSolids(level, ax + dx * t, ay + dy * t, az + dz * t)) {
                    // Audit W1: translate BOTH nodes by the FULL correction — a rigid segment
                    // translation preserves length and velocity. The old half-correction per node
                    // moved the penetrating sample only c/2, leaving ~1/8 of the penetration after
                    // the 3 outer iterations. Neighbouring segments stretched by the translation
                    // are re-tightened by the next projectRigid pass.
                    final double cx = pushScratch[0];
                    final double cy = pushScratch[1];
                    final double cz = pushScratch[2];
                    x[s] += cx; y[s] += cy; z[s] += cz;
                    x[s + 1] += cx; y[s + 1] += cy; z[s + 1] += cz;
                    // Preserve node velocity: shift prev positions by the same full correction.
                    px[s] += cx; py[s] += cy; pz[s] += cz;
                    px[s + 1] += cx; py[s + 1] += cy; pz[s + 1] += cz;
                    break; // one correction per segment per pass; the outer iterations converge
                }
            }
        }
    }

    /**
     * R4: accumulates the minimum-axis correction pushing the box (point ± {@link #NODE_RADIUS}) out
     * of every overlapping world-solid shape box into {@link #pushScratch}; returns true if any
     * penetration was found. Each candidate box is tested against the ALREADY-corrected point, so
     * multiple overlapping solids compose; the outer constraint↔push-out loop resolves the rest.
     */
    private boolean pushPointOutOfSolids(final ServerLevel level, final double px0, final double py0, final double pz0) {
        pushScratch[0] = 0.0; pushScratch[1] = 0.0; pushScratch[2] = 0.0;
        boolean pushed = false;
        final double r = NODE_RADIUS;
        final int minX = Mth.floor(px0 - r), maxX = Mth.floor(px0 + r);
        // Audit W3: scan one extra cell DOWN — vanilla shapes may protrude UP to 1.5 blocks into the
        // cell above their own (fences/walls): a node resting ON a fence (by+1.625) floors into by+1
        // (air) only, so the fence's own cell by must be included or the node falls through the
        // 1.5-tall collision box. One extra cell covers every vanilla upward protrusion (max 0.5).
        final int minY = Mth.floor(py0 - r) - 1, maxY = Mth.floor(py0 + r);
        final int minZ = Mth.floor(pz0 - r), maxZ = Mth.floor(pz0 + r);
        for (int bx = minX; bx <= maxX; bx++) {
            for (int by = minY; by <= maxY; by++) {
                for (int bz = minZ; bz <= maxZ; bz++) {
                    pushPos.set(bx, by, bz);
                    if (!level.hasChunkAt(pushPos) || VsBridge.isInShipyard(level, pushPos)) {
                        continue;
                    }
                    final BlockState state = level.getBlockState(pushPos);
                    if (state.isAir()) {
                        continue;
                    }
                    final VoxelShape shape = state.getCollisionShape(level, pushPos);
                    if (shape.isEmpty()) {
                        continue;
                    }
                    // S2: Shapes.block() is the cached vanilla full-cube singleton — reuse a constant
                    // unit AABB instead of allocating a fresh list via toAabbs() every call.
                    for (final AABB box : shape == Shapes.block() ? FULL_BLOCK_BOXES : shape.toAabbs()) {
                        final double cx = px0 + pushScratch[0];
                        final double cy = py0 + pushScratch[1];
                        final double cz = pz0 + pushScratch[2];
                        final double nMinX = cx - r, nMaxX = cx + r;
                        final double nMinY = cy - r, nMaxY = cy + r;
                        final double nMinZ = cz - r, nMaxZ = cz + r;
                        final double bMinX = box.minX + bx, bMaxX = box.maxX + bx;
                        final double bMinY = box.minY + by, bMaxY = box.maxY + by;
                        final double bMinZ = box.minZ + bz, bMaxZ = box.maxZ + bz;
                        if (nMaxX <= bMinX || nMinX >= bMaxX
                                || nMaxY <= bMinY || nMinY >= bMaxY
                                || nMaxZ <= bMinZ || nMinZ >= bMaxZ) {
                            continue;
                        }
                        // Six candidate escape distances (node box vs solid box); smallest wins.
                        double best = nMaxX - bMinX; int face = 0; // -X
                        double cand = bMaxX - nMinX; if (cand < best) { best = cand; face = 1; } // +X
                        cand = nMaxY - bMinY; if (cand < best) { best = cand; face = 2; } // -Y
                        cand = bMaxY - nMinY; if (cand < best) { best = cand; face = 3; } // +Y
                        cand = nMaxZ - bMinZ; if (cand < best) { best = cand; face = 4; } // -Z
                        cand = bMaxZ - nMinZ; if (cand < best) { best = cand; face = 5; } // +Z
                        final double out = best + PUSHOUT_SKIN;
                        switch (face) {
                            case 0 -> pushScratch[0] -= out;
                            case 1 -> pushScratch[0] += out;
                            case 2 -> pushScratch[1] -= out;
                            case 3 -> pushScratch[1] += out;
                            case 4 -> pushScratch[2] -= out;
                            default -> pushScratch[2] += out;
                        }
                        pushed = true;
                    }
                }
            }
        }
        return pushed;
    }
}