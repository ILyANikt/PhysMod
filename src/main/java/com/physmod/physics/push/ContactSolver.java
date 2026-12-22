package com.physmod.physics.push;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4dc;
import org.joml.Vector3d;
import org.joml.primitives.AABBic;
import org.valkyrienskies.core.api.ships.LoadedServerShip;

/**
 * AABB &harr; voxel contact detection for the PUSHING mechanic (Phase 4, see
 * {@code docs/mechanics/PUSHING.md}). Server thread only.
 *
 * <p>Given a player's <b>world</b> AABB and a loaded ship, this finds the nearest solid ship voxel
 * the player is touching and returns a contact <b>normal</b> (unit vector pointing OUT of the ship
 * surface toward the player) and a contact <b>point</b> on that surface, both in world axes.
 *
 * <p>Algorithm:
 * <ol>
 *   <li><b>Candidate selection (ship-local).</b> The eight corners of the player world AABB are
 *       transformed into the ship's model frame ({@code worldToShip}); their bounding box, intersected
 *       with the ship's integer claim ({@link org.valkyrienskies.core.api.ships.Ship#getShipAABB()}),
 *       gives the small set of shipyard voxels to examine. The window is cropped around the player's
 *       local centre and hard-capped so a tiny-scaled ship (huge local player extent) cannot trigger a
 *       large scan. Voxels are examined centre-outward (Chebyshev shells around the local centre) so
 *       the cap keeps the candidates nearest the player instead of biasing toward the min-X edge.</li>
 *   <li><b>Solid test.</b> A voxel is solid when its {@link BlockState#getCollisionShape} is non-empty
 *       (the Sable {@code isSolid} semantics — NOT merely "non-air").</li>
 *   <li><b>Contact (world space).</b> Each solid voxel's collision bounds are transformed back to world
 *       axes ({@code shipToWorld}) and compared against the <i>exact</i> player world AABB. The minimum
 *       translation vector (MTV) axis of least overlap is the contact normal; the contact point lies on
 *       the corresponding voxel face inside the overlap region. The deepest contact wins (tie-break:
 *       voxel centre nearest the player).</li>
 * </ol>
 *
 * <p>Approximation note: the player box is exact in world axes while a rotated voxel is represented by
 * its world-axis bounding box (conservative). This is accurate for the near-axis-aligned ships a player
 * normally walks into and stays plausible for rotated ships; it is a deliberate, documented trade-off
 * versus a full oriented-box SAT solver. All geometry is guarded against non-finite values.
 */
public final class ContactSolver {
    /** Skin (world blocks) added to voxel boxes so a touching-but-not-penetrating player still registers. */
    private static final double CONTACT_SKIN = 0.02;
    /** Hard cap on candidate voxels examined per player/ship/tick (anti-scan for tiny-scaled ships). */
    private static final int MAX_SCAN_VOXELS = 256;
    /** Maximum candidate window half-extent per axis (model blocks) around the player's local centre. */
    private static final int MAX_AXIS_WINDOW = 6;
    /** Degenerate-length guard. */
    private static final double EPS = 1.0e-9;

    private ContactSolver() {
    }

    /** A resolved contact between the player and a solid ship voxel. All vectors are world axes. */
    public static final class Contact {
        /** Unit normal pointing OUT of the ship surface toward the player (the push-out direction). */
        public final Vector3d normalWorld;
        /** Contact point on the voxel surface (world axes). */
        public final Vector3d pointWorld;
        /** The shipyard block that was contacted (for mass/friction lookup). */
        public final BlockPos voxelPos;
        /** Overlap depth along the normal (world blocks, >= 0). */
        public final double penetration;

        Contact(final Vector3d normalWorld, final Vector3d pointWorld, final BlockPos voxelPos, final double penetration) {
            this.normalWorld = normalWorld;
            this.pointWorld = pointWorld;
            this.voxelPos = voxelPos;
            this.penetration = penetration;
        }
    }

    /**
     * Finds the best contact between the player world AABB and the ship's solid voxels, or {@code null}
     * when nothing solid is touched. Never throws; every failure path is a silent {@code null}.
     *
     * @param level     the server level (shipyard blocks live in the same dimension)
     * @param ship      a loaded, non-static ship (caller gates static/loaded)
     * @param playerBox the player's exact world AABB
     */
    @Nullable
    public static Contact solve(final ServerLevel level, final LoadedServerShip ship, final AABB playerBox) {
        if (playerBox.hasNaN()) {
            return null;
        }
        final Matrix4dc worldToShip = ship.getWorldToShip();
        final Matrix4dc shipToWorld = ship.getShipToWorld();

        // --- 1. Candidate voxel range in the ship model frame --------------------------------------
        final Vector3d tmp = new Vector3d();
        double lMinX = Double.POSITIVE_INFINITY, lMinY = Double.POSITIVE_INFINITY, lMinZ = Double.POSITIVE_INFINITY;
        double lMaxX = Double.NEGATIVE_INFINITY, lMaxY = Double.NEGATIVE_INFINITY, lMaxZ = Double.NEGATIVE_INFINITY;
        for (int corner = 0; corner < 8; corner++) {
            final double cx = (corner & 1) == 0 ? playerBox.minX : playerBox.maxX;
            final double cy = (corner & 2) == 0 ? playerBox.minY : playerBox.maxY;
            final double cz = (corner & 4) == 0 ? playerBox.minZ : playerBox.maxZ;
            worldToShip.transformPosition(cx, cy, cz, tmp);
            if (!tmp.isFinite()) {
                return null;
            }
            lMinX = Math.min(lMinX, tmp.x); lMaxX = Math.max(lMaxX, tmp.x);
            lMinY = Math.min(lMinY, tmp.y); lMaxY = Math.max(lMaxY, tmp.y);
            lMinZ = Math.min(lMinZ, tmp.z); lMaxZ = Math.max(lMaxZ, tmp.z);
        }

        final AABBic claim = ship.getShipAABB();
        if (claim == null) {
            return null;
        }
        // Crop a bounded window around the player's local centre, then clamp to the ship claim.
        final int centreX = (int) Math.floor((lMinX + lMaxX) * 0.5);
        final int centreY = (int) Math.floor((lMinY + lMaxY) * 0.5);
        final int centreZ = (int) Math.floor((lMinZ + lMaxZ) * 0.5);
        final int x0 = Math.max(claim.minX(), Math.max((int) Math.floor(lMinX) - 1, centreX - MAX_AXIS_WINDOW));
        final int x1 = Math.min(claim.maxX(), Math.min((int) Math.floor(lMaxX) + 1, centreX + MAX_AXIS_WINDOW));
        final int y0 = Math.max(claim.minY(), Math.max((int) Math.floor(lMinY) - 1, centreY - MAX_AXIS_WINDOW));
        final int y1 = Math.min(claim.maxY(), Math.min((int) Math.floor(lMaxY) + 1, centreY + MAX_AXIS_WINDOW));
        final int z0 = Math.max(claim.minZ(), Math.max((int) Math.floor(lMinZ) - 1, centreZ - MAX_AXIS_WINDOW));
        final int z1 = Math.min(claim.maxZ(), Math.min((int) Math.floor(lMaxZ) + 1, centreZ + MAX_AXIS_WINDOW));
        if (x0 > x1 || y0 > y1 || z0 > z1) {
            return null;
        }

        final double pCentreX = (playerBox.minX + playerBox.maxX) * 0.5;
        final double pCentreY = (playerBox.minY + playerBox.maxY) * 0.5;
        final double pCentreZ = (playerBox.minZ + playerBox.maxZ) * 0.5;

        // --- 2./3. Scan solid voxels centre-outward, compute world-space MTV -------------------------
        // Chebyshev shells around the player's local centre: the hard cap keeps the voxels NEAREST the
        // player instead of biasing toward the min-X corner of the window (tiny-scaled ships). Every
        // window voxel belongs to exactly one shell, so coverage is preserved; scale ~1 windows are
        // smaller than the cap and behave exactly as before.
        Contact best = null;
        double bestPenetration = -1.0;
        double bestCentreDistSq = Double.POSITIVE_INFINITY;
        int scanned = 0;
        final BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();

        final int radiusX = Math.max(centreX - x0, x1 - centreX);
        final int radiusY = Math.max(centreY - y0, y1 - centreY);
        final int radiusZ = Math.max(centreZ - z0, z1 - centreZ);
        final int maxRadius = Math.max(radiusX, Math.max(radiusY, radiusZ));

        scan:
        for (int radius = 0; radius <= maxRadius; radius++) {
            for (int dx = -radius; dx <= radius; dx++) {
                final int x = centreX + dx;
                if (x < x0 || x > x1) {
                    continue;
                }
                for (int dy = -radius; dy <= radius; dy++) {
                    final int y = centreY + dy;
                    if (y < y0 || y > y1) {
                        continue;
                    }
                    for (int dz = -radius; dz <= radius; dz++) {
                        final int z = centreZ + dz;
                        if (z < z0 || z > z1) {
                            continue;
                        }
                        // Only voxels on the current shell (max(|dx|,|dy|,|dz|) == radius).
                        if (Math.max(Math.abs(dx), Math.max(Math.abs(dy), Math.abs(dz))) != radius) {
                            continue;
                        }
                        if (++scanned > MAX_SCAN_VOXELS) {
                            break scan;
                        }
                        cursor.set(x, y, z);
                        if (!level.hasChunkAt(cursor)) {
                            continue;
                        }
                        final BlockState state = level.getBlockState(cursor);
                        if (state.isAir()) {
                            continue;
                        }
                        final VoxelShape shape = state.getCollisionShape(level, cursor);
                        if (shape.isEmpty()) {
                            continue; // Sable isSolid == non-empty collision shape
                        }
                        final AABB localBounds = shape.bounds();
                        // Voxel collision box in world axes (transform its 8 corners).
                        final double wx0 = x + localBounds.minX, wx1 = x + localBounds.maxX;
                        final double wy0 = y + localBounds.minY, wy1 = y + localBounds.maxY;
                        final double wz0 = z + localBounds.minZ, wz1 = z + localBounds.maxZ;
                        double vMinX = Double.POSITIVE_INFINITY, vMinY = Double.POSITIVE_INFINITY, vMinZ = Double.POSITIVE_INFINITY;
                        double vMaxX = Double.NEGATIVE_INFINITY, vMaxY = Double.NEGATIVE_INFINITY, vMaxZ = Double.NEGATIVE_INFINITY;
                        boolean finite = true;
                        for (int corner = 0; corner < 8; corner++) {
                            final double vx = (corner & 1) == 0 ? wx0 : wx1;
                            final double vy = (corner & 2) == 0 ? wy0 : wy1;
                            final double vz = (corner & 4) == 0 ? wz0 : wz1;
                            shipToWorld.transformPosition(vx, vy, vz, tmp);
                            if (!tmp.isFinite()) {
                                finite = false;
                                break;
                            }
                            vMinX = Math.min(vMinX, tmp.x); vMaxX = Math.max(vMaxX, tmp.x);
                            vMinY = Math.min(vMinY, tmp.y); vMaxY = Math.max(vMaxY, tmp.y);
                            vMinZ = Math.min(vMinZ, tmp.z); vMaxZ = Math.max(vMaxZ, tmp.z);
                        }
                        if (!finite) {
                            continue;
                        }

                        // Overlap with the exact player box, inflated voxel by the contact skin.
                        final double ox = overlap(playerBox.minX, playerBox.maxX, vMinX - CONTACT_SKIN, vMaxX + CONTACT_SKIN);
                        final double oy = overlap(playerBox.minY, playerBox.maxY, vMinY - CONTACT_SKIN, vMaxY + CONTACT_SKIN);
                        final double oz = overlap(playerBox.minZ, playerBox.maxZ, vMinZ - CONTACT_SKIN, vMaxZ + CONTACT_SKIN);
                        if (ox <= 0.0 || oy <= 0.0 || oz <= 0.0) {
                            continue;
                        }

                        // MTV: axis of least overlap is the contact face normal.
                        final double vCentreX = (vMinX + vMaxX) * 0.5;
                        final double vCentreY = (vMinY + vMaxY) * 0.5;
                        final double vCentreZ = (vMinZ + vMaxZ) * 0.5;
                        final Vector3d normal = new Vector3d();
                        final Vector3d point = new Vector3d();
                        double penetration;
                        if (ox <= oy && ox <= oz) {
                            final double sign = pCentreX >= vCentreX ? 1.0 : -1.0;
                            normal.set(sign, 0.0, 0.0);
                            penetration = ox - CONTACT_SKIN;
                            point.set(sign > 0.0 ? vMaxX : vMinX,
                                    midOverlap(playerBox.minY, playerBox.maxY, vMinY, vMaxY),
                                    midOverlap(playerBox.minZ, playerBox.maxZ, vMinZ, vMaxZ));
                        } else if (oy <= ox && oy <= oz) {
                            final double sign = pCentreY >= vCentreY ? 1.0 : -1.0;
                            normal.set(0.0, sign, 0.0);
                            penetration = oy - CONTACT_SKIN;
                            point.set(midOverlap(playerBox.minX, playerBox.maxX, vMinX, vMaxX),
                                    sign > 0.0 ? vMaxY : vMinY,
                                    midOverlap(playerBox.minZ, playerBox.maxZ, vMinZ, vMaxZ));
                        } else {
                            final double sign = pCentreZ >= vCentreZ ? 1.0 : -1.0;
                            normal.set(0.0, 0.0, sign);
                            penetration = oz - CONTACT_SKIN;
                            point.set(midOverlap(playerBox.minX, playerBox.maxX, vMinX, vMaxX),
                                    midOverlap(playerBox.minY, playerBox.maxY, vMinY, vMaxY),
                                    sign > 0.0 ? vMaxZ : vMinZ);
                        }
                        penetration = Math.max(0.0, penetration);
                        if (!normal.isFinite() || !point.isFinite() || normal.lengthSquared() < EPS) {
                            continue;
                        }

                        final double centreDistSq = distSq(pCentreX, pCentreY, pCentreZ, vCentreX, vCentreY, vCentreZ);
                        // Deepest contact wins; tie-break by nearest voxel centre (stable on flat walls).
                        if (penetration > bestPenetration + EPS
                                || (Math.abs(penetration - bestPenetration) <= EPS && centreDistSq < bestCentreDistSq)) {
                            bestPenetration = penetration;
                            bestCentreDistSq = centreDistSq;
                            best = new Contact(normal, point, cursor.immutable(), penetration);
                        }
                    }
                }
            }
        }
        return best;
    }

    /** One-dimensional overlap of [aMin,aMax] and [bMin,bMax]; <= 0 means separated. */
    private static double overlap(final double aMin, final double aMax, final double bMin, final double bMax) {
        return Math.min(aMax, bMax) - Math.max(aMin, bMin);
    }

    /** Midpoint of the overlap region of two intervals (clamped to a sane contact coordinate). */
    private static double midOverlap(final double aMin, final double aMax, final double bMin, final double bMax) {
        final double lo = Math.max(aMin, bMin);
        final double hi = Math.min(aMax, bMax);
        return hi >= lo ? (lo + hi) * 0.5 : (aMin + aMax) * 0.5;
    }

    private static double distSq(final double ax, final double ay, final double az,
                                 final double bx, final double by, final double bz) {
        final double dx = ax - bx, dy = ay - by, dz = az - bz;
        return dx * dx + dy * dy + dz * dz;
    }
}