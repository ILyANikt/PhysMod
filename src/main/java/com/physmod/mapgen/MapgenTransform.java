package com.physmod.mapgen;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import net.minecraft.world.phys.AABB;

/**
 * Pure, server-safe rotation/mirror math for mapgen placement (mapgen 13.2/13.3).
 *
 * <p><b>Convention — matches vanilla {@link StructureTemplate} exactly</b> (verified against 1.20.1
 * bytecode), which is the substrate {@code placeInWorld} uses:
 * <ul>
 *   <li>Mirror is applied <b>first</b>: {@link Mirror#LEFT_RIGHT} negates <b>Z</b>
 *       ({@code OctahedralGroup.INVERT_Z}), {@link Mirror#FRONT_BACK} negates <b>X</b>
 *       ({@code INVERT_X}). NOTE: this is the vanilla structure convention and is the <b>opposite
 *       axis naming</b> from {@link com.physmod.structure.StructureTransform#mirrorXZ} (13.1 anchor
 *       helper). Mapgen deliberately follows vanilla so metadata transforms stay consistent with the
 *       blocks {@code placeInWorld} actually places.</li>
 *   <li>Then clockwise 90° steps around +Y: {@link Rotation#NONE}=0, {@link Rotation#CLOCKWISE_90}=1,
 *       {@link Rotation#CLOCKWISE_180}=2, {@link Rotation#COUNTERCLOCKWISE_90}=3 (=270° CW). The XZ
 *       rotation formula is identical to {@code StructureTransform.rotateXZ}.</li>
 *   <li>Integer block positions delegate to {@link StructureTemplate#transform} with a ZERO pivot
 *       (a pure linear map for 90° steps), guaranteeing connector/bounds math agrees with placement.</li>
 * </ul>
 *
 * <p>No client classes, no random/state — every method is a pure function.
 */
public final class MapgenTransform {

    private MapgenTransform() {
    }

    /** Clockwise 90° steps around +Y (0/1/2/3 → 0/90/180/270 CW), same formula as the anchor BE. */
    public static double[] rotateXZ(final double x, final double z, final int stepsCw) {
        return switch (stepsCw & 3) {
            case 1 -> new double[]{-z, x};
            case 2 -> new double[]{-x, -z};
            case 3 -> new double[]{z, -x};
            default -> new double[]{x, z};
        };
    }

    /** Vanilla structure mirror in XZ: LEFT_RIGHT negates Z, FRONT_BACK negates X. */
    public static double[] mirrorXZ(final double x, final double z, final Mirror mirror) {
        return switch (mirror) {
            case LEFT_RIGHT -> new double[]{x, -z};
            case FRONT_BACK -> new double[]{-x, z};
            default -> new double[]{x, z};
        };
    }

    /** Combined offset transform: mirror first (vanilla axes), then CW rotation; Y passes through. */
    public static double[] transformOffset(final double x, final double y, final double z,
                                           final Rotation rotation, final Mirror mirror) {
        final double[] m = mirrorXZ(x, z, mirror);
        final double[] r = rotateXZ(m[0], m[1], rotation.ordinal());
        return new double[]{r[0], y, r[1]};
    }

    /** Integer block-position transform via vanilla {@link StructureTemplate#transform} (ZERO pivot). */
    public static BlockPos transformBlockPos(final BlockPos pos, final Rotation rotation, final Mirror mirror) {
        return StructureTemplate.transform(pos, mirror, rotation, BlockPos.ZERO);
    }

    /** Combined direction transform: vanilla {@link Mirror#mirror(Direction)} then {@link Rotation#rotate}. */
    public static Direction transformDirection(final Direction dir, final Rotation rotation, final Mirror mirror) {
        return rotation.rotate(mirror.mirror(dir));
    }

    /**
     * Rotates/mirrors an {@link AABB} around the origin (mirror first, then CW rotation) and returns the
     * axis-aligned hull of the transformed box. For 90° steps the result is exact (boxes stay
     * axis-aligned). Used for template-local bounds boxes (relative to the placement origin).
     */
    public static AABB aabb(final AABB box, final Rotation rotation, final Mirror mirror) {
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
            final double[] t = transformOffset(cx, cy, cz, rotation, mirror);
            minX = Math.min(minX, t[0]);
            minY = Math.min(minY, t[1]);
            minZ = Math.min(minZ, t[2]);
            maxX = Math.max(maxX, t[0]);
            maxY = Math.max(maxY, t[1]);
            maxZ = Math.max(maxZ, t[2]);
        }
        return new AABB(minX, minY, minZ, maxX, maxY, maxZ);
    }

    /**
     * Block-aligned AABB transform matching vanilla {@link StructureTemplate#placeInWorld} with
     * {@code pivot = BlockPos.ZERO}: an integer block {@code [bx, bx+1]} moves to
     * {@code [T_block(bx), T_block(bx)+1]}. Equivalent to {@link #aabb} shifted by {@code +1} on
     * any horizontal axis whose basis vector is negated by the rotation/mirror.
     */
    public static AABB blockAlignedAabb(final AABB box, final Rotation rotation, final Mirror mirror) {
        final AABB base = aabb(box, rotation, mirror);
        final BlockPos ex = transformBlockPos(new BlockPos(1, 0, 0), rotation, mirror);
        final BlockPos ez = transformBlockPos(new BlockPos(0, 0, 1), rotation, mirror);
        final double shiftX = (ex.getX() + ez.getX()) < 0 ? 1.0 : 0.0;
        final double shiftZ = (ex.getZ() + ez.getZ()) < 0 ? 1.0 : 0.0;
        return new AABB(base.minX + shiftX, base.minY, base.minZ + shiftZ,
                base.maxX + shiftX, base.maxY, base.maxZ + shiftZ);
    }

    /**
     * Yaw under the vanilla structure transform: mirror first (LEFT_RIGHT/Z-flip → {@code 180−yaw},
     * FRONT_BACK/X-flip → {@code −yaw}), then CW rotation adds {@code 90°×steps} (Minecraft CW yaw).
     */
    public static float transformYaw(final float yaw, final Rotation rotation, final Mirror mirror) {
        float y = yaw;
        if (mirror == Mirror.LEFT_RIGHT) {
            y = 180.0f - y;
        } else if (mirror == Mirror.FRONT_BACK) {
            y = -y;
        }
        y += (rotation.ordinal() & 3) * 90.0f;
        return Mth.wrapDegrees(y);
    }

    /** Maps a CW-step count (0-3) to the vanilla {@link Rotation} enum. */
    public static Rotation rotationFromSteps(final int stepsCw) {
        return Rotation.values()[stepsCw & 3];
    }
}
