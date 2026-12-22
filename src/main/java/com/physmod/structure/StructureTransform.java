package com.physmod.structure;

import net.minecraft.core.Direction;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * Pure, server-safe rotation/mirror math for structure anchors (mapgen stage 13.1).
 *
 * <p>Conventions match {@link StructureAnchorBlockEntity} exactly:
 * <ul>
 *   <li>Horizontal rotation is expressed in <b>clockwise 90° steps around +Y</b> (0/90/180/270),
 *       the same convention as the anchor's {@code rotateXZ} and the 2D {@link Direction} data
 *       values (SOUTH=0, WEST=1, NORTH=2, EAST=3; +1 step = +90° CW).</li>
 *   <li>Mirror uses vanilla {@link Mirror}: {@code LEFT_RIGHT} negates X, {@code FRONT_BACK}
 *       negates Z (identical to {@code StructureTemplate} relative-position mirroring).</li>
 *   <li>Combined transforms apply <b>mirror first, then rotation</b> ({@link #transformOffset}).</li>
 *   <li>Yaw conventions differ per subsystem (historical, kept for regression): Loot Spot yaw
 *       <b>subtracts</b> the CW structure rotation ({@link #rotateLootYaw}), Custom Light yaw
 *       <b>adds</b> it ({@link #rotateLightYaw}).</li>
 * </ul>
 *
 * <p>No client classes, no random/state — every method is a pure function, unit-testable.
 */
public final class StructureTransform {

    private StructureTransform() {
    }

    /** Clockwise 90-degree steps around +Y in Minecraft XZ coordinates (same as the anchor BE). */
    public static double[] rotateXZ(final double x, final double z, final int stepsCw) {
        return switch (stepsCw & 3) {
            case 1 -> new double[]{-z, x};
            case 2 -> new double[]{-x, -z};
            case 3 -> new double[]{z, -x};
            default -> new double[]{x, z};
        };
    }

    /** Vanilla mirror in XZ: {@code LEFT_RIGHT} negates X, {@code FRONT_BACK} negates Z. */
    public static double[] mirrorXZ(final double x, final double z, final Mirror mirror) {
        return switch (mirror) {
            case LEFT_RIGHT -> new double[]{-x, z};
            case FRONT_BACK -> new double[]{x, -z};
            default -> new double[]{x, z};
        };
    }

    /** Combined offset transform: mirror first, then CW rotation; Y passes through unchanged. */
    public static double[] transformOffset(final double x, final double y, final double z,
                                           final int stepsCw, final Mirror mirror) {
        final double[] m = mirrorXZ(x, z, mirror);
        final double[] r = rotateXZ(m[0], m[1], stepsCw);
        return new double[]{r[0], y, r[1]};
    }

    /**
     * Rotates/mirrors an {@link AABB} around {@code center} (mirror first, then CW rotation) and
     * returns the axis-aligned hull of the transformed box, re-centered on {@code center}.
     * For 90° steps the result is exact (the transformed box stays axis-aligned).
     */
    public static AABB transformAABB(final AABB box, final Vec3 center, final int stepsCw, final Mirror mirror) {
        double minX = Double.POSITIVE_INFINITY;
        double minY = Double.POSITIVE_INFINITY;
        double minZ = Double.POSITIVE_INFINITY;
        double maxX = Double.NEGATIVE_INFINITY;
        double maxY = Double.NEGATIVE_INFINITY;
        double maxZ = Double.NEGATIVE_INFINITY;
        for (int i = 0; i < 8; i++) {
            final double cx = (i & 1) == 0 ? box.minX : box.maxX;
            final double cy = (i & 2) == 0 ? box.minY : box.maxY;
            final double cz = (i & 4) == 0 ? box.minZ : box.maxZ;
            final double[] t = transformOffset(cx - center.x, cy - center.y, cz - center.z, stepsCw, mirror);
            minX = Math.min(minX, t[0]);
            minY = Math.min(minY, t[1]);
            minZ = Math.min(minZ, t[2]);
            maxX = Math.max(maxX, t[0]);
            maxY = Math.max(maxY, t[1]);
            maxZ = Math.max(maxZ, t[2]);
        }
        return new AABB(center.x + minX, center.y + minY, center.z + minZ,
                center.x + maxX, center.y + maxY, center.z + maxZ);
    }

    /** Loot Spot yaw under CW structure rotation: subtracts (LootSpotRenderer rotates CCW). */
    public static float rotateLootYaw(final float yaw, final int stepsCw) {
        return Mth.wrapDegrees(yaw - (stepsCw & 3) * 90.0f);
    }

    /** Custom Light yaw under CW structure rotation: adds (Minecraft CW yaw convention). */
    public static float rotateLightYaw(final float yaw, final int stepsCw) {
        return Mth.wrapDegrees(yaw + (stepsCw & 3) * 90.0f);
    }

    /**
     * Yaw under vanilla mirror: {@code LEFT_RIGHT} (X negation) maps yaw → −yaw;
     * {@code FRONT_BACK} (Z negation) maps yaw → 180° − yaw.
     */
    public static float mirrorYaw(final float yaw, final Mirror mirror) {
        return switch (mirror) {
            case LEFT_RIGHT -> Mth.wrapDegrees(-yaw);
            case FRONT_BACK -> Mth.wrapDegrees(180.0f - yaw);
            default -> Mth.wrapDegrees(yaw);
        };
    }

    /** Mirrors a {@link Direction}: {@code LEFT_RIGHT} swaps EAST/WEST, {@code FRONT_BACK} NORTH/SOUTH. */
    public static Direction mirrorDirection(final Direction dir, final Mirror mirror) {
        return switch (mirror) {
            case LEFT_RIGHT -> switch (dir) {
                case EAST -> Direction.WEST;
                case WEST -> Direction.EAST;
                default -> dir;
            };
            case FRONT_BACK -> switch (dir) {
                case NORTH -> Direction.SOUTH;
                case SOUTH -> Direction.NORTH;
                default -> dir;
            };
            default -> dir;
        };
    }

    /** Combined connector-direction transform: mirror first, then CW rotation (UP/DOWN stay vertical). */
    public static Direction transformDirection(final Direction dir, final int stepsCw, final Mirror mirror) {
        return Rotation.values()[stepsCw & 3].rotate(mirrorDirection(dir, mirror));
    }
}
