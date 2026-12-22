package com.physmod.mapgen.transfer;

import com.physmod.ambient.zone.AmbientZone;
import com.physmod.ambient.zone.ZoneSet;
import com.physmod.mapgen.MapgenTransform;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * Pure, server-safe rotation/mirror/translation of composite ambient {@link ZoneSet}s
 * (mapgen 13.5 PART L1 — VisualField + SoundPlayer transfer).
 *
 * <p>A {@code ZoneSet} persists its CSG result as a flat list of disjoint cuboids ({@code cut} is
 * decomposed into up to 6 remainder boxes at edit time), so transforming <b>every</b> constituent
 * AABB transforms the whole add/cut composite exactly — no re-evaluation of the CSG history is
 * needed. For 90° steps + axis mirrors the boxes stay axis-aligned and the transform is exact.
 *
 * <p>Convention matches {@link MapgenTransform} (vanilla {@code StructureTemplate}): mirror first
 * (LEFT_RIGHT negates Z, FRONT_BACK negates X), then clockwise 90° steps around +Y. Each box is
 * transformed around {@code center} and then shifted by {@code offset}:
 * <pre>p' = R(M(p − center)) + center + offset</pre>
 *
 * <p>No client classes, no random/state — every method is a pure function (headless-testable).
 */
public final class ZoneTransform {

    private ZoneTransform() {
    }

    /**
     * Rebuilds {@code src} with every constituent AABB rotated/mirrored around {@code center} and
     * translated by {@code offset}. The source set is never mutated. Boxes are appended in source
     * order; the {@link ZoneSet#MAX_ZONES} cap is enforced by {@link ZoneSet#add} (fail-closed).
     */
    public static ZoneSet rotateTranslate(final ZoneSet src, final Vec3 center, final int rotSteps,
                                          final Mirror mirror, final Vec3 offset) {
        final ZoneSet out = new ZoneSet();
        if (src == null || src.isEmpty()) {
            return out;
        }
        final Rotation rotation = MapgenTransform.rotationFromSteps(rotSteps);
        final Mirror mir = mirror == null ? Mirror.NONE : mirror;
        final Vec3 c = center == null ? Vec3.ZERO : center;
        final Vec3 off = offset == null ? Vec3.ZERO : offset;
        for (final AmbientZone zone : src.zones()) {
            final AABB moved = zone.box().move(-c.x, -c.y, -c.z);
            final AABB transformed = MapgenTransform.aabb(moved, rotation, mir);
            out.add(new AmbientZone(transformed.move(c.x + off.x, c.y + off.y, c.z + off.z)));
        }
        return out;
    }

    /** {@link Rotation}-enum convenience overload of {@link #rotateTranslate(ZoneSet, Vec3, int, Mirror, Vec3)}. */
    public static ZoneSet rotateTranslate(final ZoneSet src, final Vec3 center, final Rotation rotation,
                                          final Mirror mirror, final Vec3 offset) {
        return rotateTranslate(src, center, rotation == null ? 0 : rotation.ordinal(), mirror, offset);
    }

    /**
     * Transforms a single world point (e.g. a SoundPlayer POINT-source {@code sourcePoint}) with the
     * same convention: {@code p' = R(M(p − center)) + center + offset}. Y passes through the Y-rotation.
     */
    public static Vec3 transformPoint(final Vec3 point, final Vec3 center, final int rotSteps,
                                      final Mirror mirror, final Vec3 offset) {
        final Vec3 c = center == null ? Vec3.ZERO : center;
        final Vec3 off = offset == null ? Vec3.ZERO : offset;
        final double[] t = MapgenTransform.transformOffset(point.x - c.x, point.y - c.y, point.z - c.z,
                MapgenTransform.rotationFromSteps(rotSteps), mirror == null ? Mirror.NONE : mirror);
        return new Vec3(c.x + off.x + t[0], c.y + off.y + t[1], c.z + off.z + t[2]);
    }

    /** {@link Rotation}-enum convenience overload of {@link #transformPoint(Vec3, Vec3, int, Mirror, Vec3)}. */
    public static Vec3 transformPoint(final Vec3 point, final Vec3 center, final Rotation rotation,
                                      final Mirror mirror, final Vec3 offset) {
        return transformPoint(point, center, rotation == null ? 0 : rotation.ordinal(), mirror, offset);
    }

    /**
     * Rebases a world-space zone set into template-local space (subtracts {@code origin} from every
     * box). Used at capture so the persisted snapshot carries no absolute world coordinates.
     */
    public static ZoneSet rebase(final ZoneSet src, final Vec3 origin) {
        final ZoneSet out = new ZoneSet();
        if (src == null || src.isEmpty()) {
            return out;
        }
        for (final AmbientZone zone : src.zones()) {
            out.add(new AmbientZone(zone.box().move(-origin.x, -origin.y, -origin.z)));
        }
        return out;
    }
}
