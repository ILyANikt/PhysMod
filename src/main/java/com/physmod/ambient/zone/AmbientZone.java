package com.physmod.ambient.zone;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * One axis-aligned ambient zone: a cuboid stored as six doubles ({@link AABB}).
 *
 * <p>Zones are the building blocks of a {@link ZoneSet}. A player is "inside" a zone when their feet
 * position satisfies {@link AABB#contains(Vec3)} (half-open: {@code min <= p < max}). Composite
 * (non-rectangular) regions are expressed as a union of {@code add} boxes minus {@code cut} boxes,
 * decomposed by {@link ZoneSet#cut} into a flat list of disjoint cuboids (the original CustomAmbient
 * 6-box CSG algorithm, re-implemented).
 *
 * <p>NBT schema (per zone, a {@link CompoundTag}): {@code MinX/MinY/MinZ/MaxX/MaxY/MaxZ} doubles.
 */
public final class AmbientZone {

    private final AABB box;

    public AmbientZone(final AABB box) {
        this.box = box;
    }

    public AmbientZone(final double minX, final double minY, final double minZ,
                       final double maxX, final double maxY, final double maxZ) {
        this(new AABB(minX, minY, minZ, maxX, maxY, maxZ));
    }

    public AABB box() {
        return this.box;
    }

    /** Half-open containment test against a point (player feet). */
    public boolean contains(final Vec3 point) {
        return this.box.contains(point);
    }

    public boolean intersects(final AABB other) {
        return this.box.intersects(other);
    }

    /** True when any axis has zero/negative extent (such a box holds no points and is dropped). */
    public boolean isDegenerate() {
        return this.box.minX >= this.box.maxX
                || this.box.minY >= this.box.maxY
                || this.box.minZ >= this.box.maxZ;
    }

    public CompoundTag save() {
        final CompoundTag tag = new CompoundTag();
        tag.putDouble("MinX", this.box.minX);
        tag.putDouble("MinY", this.box.minY);
        tag.putDouble("MinZ", this.box.minZ);
        tag.putDouble("MaxX", this.box.maxX);
        tag.putDouble("MaxY", this.box.maxY);
        tag.putDouble("MaxZ", this.box.maxZ);
        return tag;
    }

    /** Reads a zone from NBT; returns null when the tag is degenerate or non-finite (fail-closed). */
    public static AmbientZone load(final CompoundTag tag) {
        final double minX = tag.getDouble("MinX");
        final double minY = tag.getDouble("MinY");
        final double minZ = tag.getDouble("MinZ");
        final double maxX = tag.getDouble("MaxX");
        final double maxY = tag.getDouble("MaxY");
        final double maxZ = tag.getDouble("MaxZ");
        if (!isFinite(minX) || !isFinite(minY) || !isFinite(minZ)
                || !isFinite(maxX) || !isFinite(maxY) || !isFinite(maxZ)) {
            return null;
        }
        final AmbientZone zone = new AmbientZone(minX, minY, minZ, maxX, maxY, maxZ);
        return zone.isDegenerate() ? null : zone;
    }

    private static boolean isFinite(final double v) {
        return Double.isFinite(v);
    }
}