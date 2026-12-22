package com.physmod.ambient.zone;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * A composite ambient region: an ordered list of {@link AmbientZone} cuboids whose union defines
 * membership ({@link #contains} = "inside ANY box").
 *
 * <ul>
 *   <li><b>add</b> = append a box (union).</li>
 *   <li><b>cut</b> = subtract a box from EVERY existing zone via the original 6-box CSG
 *       decomposition of {@code A \ B}. The intersection {@code I = A ∩ B} is computed; the parts of
 *       {@code A} outside {@code B} are emitted as up to six disjoint cuboids:
 *       <pre>
 *         left   : [A.minX, I.minX] × A.fullY × A.fullZ
 *         right  : [I.maxX, A.maxX] × A.fullY × A.fullZ
 *         bottom : I.fullX × [A.minY, I.minY] × A.fullZ
 *         top    : I.fullX × [I.maxY, A.maxY] × A.fullZ
 *         front  : I.fullX × I.fullY × [A.minZ, I.minZ]
 *         back   : I.fullX × I.fullY × [I.maxZ, A.maxZ]
 *       </pre>
 *       Degenerate (zero-extent) pieces are dropped, so the result is an exact partition of
 *       {@code A \ B} with no overlaps and no gaps. A box that does not intersect {@code A} leaves it
 *       unchanged.</li>
 * </ul>
 *
 * <p>NBT schema: a {@link ListTag} named {@code Zones} of per-zone {@link CompoundTag}s
 * (see {@link AmbientZone#save()}).
 *
 * <p>Instances are confined to the server thread (owned by a Sound Player block entity).
 */
public final class ZoneSet {

    /** Hard cap on the number of cuboids a single set may hold (CSG can multiply boxes by up to 6). */
    public static final int MAX_ZONES = 256;

    private final List<AmbientZone> zones = new ArrayList<>();
    /** Read-only view handed to callers (S8): mutation must go through add/cut/clear/load. */
    private final List<AmbientZone> zonesView = Collections.unmodifiableList(this.zones);

    public List<AmbientZone> zones() {
        return this.zonesView;
    }

    public int size() {
        return this.zones.size();
    }

    public boolean isEmpty() {
        return this.zones.isEmpty();
    }

    /** Membership: the point lies in ANY constituent box. */
    public boolean contains(final Vec3 point) {
        for (final AmbientZone zone : this.zones) {
            if (zone.contains(point)) {
                return true;
            }
        }
        return false;
    }

    /** Appends a box (union). Returns false when degenerate or the cap would be exceeded. */
    public boolean add(final AmbientZone zone) {
        if (zone == null || zone.isDegenerate() || this.zones.size() >= MAX_ZONES) {
            return false;
        }
        this.zones.add(zone);
        return true;
    }

    /**
     * Subtracts {@code cutter} from every zone (6-box CSG). Returns false when the resulting box
     * count would exceed {@link #MAX_ZONES} (the set is left unchanged in that case — fail-closed).
     */
    public boolean cut(final AmbientZone cutter) {
        if (cutter == null || cutter.isDegenerate() || this.zones.isEmpty()) {
            return false;
        }
        final AABB b = cutter.box();
        final List<AmbientZone> result = new ArrayList<>();
        for (final AmbientZone zone : this.zones) {
            subtract(zone.box(), b, result);
            if (result.size() > MAX_ZONES) {
                return false; // overflow guard; original list untouched
            }
        }
        this.zones.clear();
        this.zones.addAll(result);
        return true;
    }

    /** Removes all zones. */
    public void clear() {
        this.zones.clear();
    }

    /** Deep-ish copy of this zone set (each {@link AmbientZone} wraps an immutable {@link AABB}). */
    public ZoneSet copy() {
        final ZoneSet out = new ZoneSet();
        out.zones.addAll(this.zones);
        return out;
    }

    /** Value equality on the ordered list of constituent boxes. */
    public boolean sameZones(final ZoneSet other) {
        if (other == null || this.zones.size() != other.zones.size()) {
            return false;
        }
        for (int i = 0; i < this.zones.size(); i++) {
            if (!this.zones.get(i).box().equals(other.zones.get(i).box())) {
                return false;
            }
        }
        return true;
    }

    /** Smallest cuboid enclosing every zone (used for highlights / GUI clear-all); null when empty. */
    public AABB bounds() {
        if (this.zones.isEmpty()) {
            return null;
        }
        double minX = Double.POSITIVE_INFINITY, minY = Double.POSITIVE_INFINITY, minZ = Double.POSITIVE_INFINITY;
        double maxX = Double.NEGATIVE_INFINITY, maxY = Double.NEGATIVE_INFINITY, maxZ = Double.NEGATIVE_INFINITY;
        for (final AmbientZone zone : this.zones) {
            final AABB a = zone.box();
            minX = Math.min(minX, a.minX); minY = Math.min(minY, a.minY); minZ = Math.min(minZ, a.minZ);
            maxX = Math.max(maxX, a.maxX); maxY = Math.max(maxY, a.maxY); maxZ = Math.max(maxZ, a.maxZ);
        }
        return new AABB(minX, minY, minZ, maxX, maxY, maxZ);
    }

    /**
     * Emits the disjoint pieces of {@code a \ b} into {@code out}. When the boxes do not overlap the
     * whole of {@code a} is emitted unchanged.
     */
    private static void subtract(final AABB a, final AABB b, final List<AmbientZone> out) {
        final double ix1 = Math.max(a.minX, b.minX);
        final double iy1 = Math.max(a.minY, b.minY);
        final double iz1 = Math.max(a.minZ, b.minZ);
        final double ix2 = Math.min(a.maxX, b.maxX);
        final double iy2 = Math.min(a.maxY, b.maxY);
        final double iz2 = Math.min(a.maxZ, b.maxZ);

        if (ix1 >= ix2 || iy1 >= iy2 || iz1 >= iz2) {
            out.add(new AmbientZone(a)); // no intersection
            return;
        }

        // left / right: full Y and Z of A, X outside the intersection.
        addBox(out, a.minX, a.minY, a.minZ, ix1, a.maxY, a.maxZ);
        addBox(out, ix2, a.minY, a.minZ, a.maxX, a.maxY, a.maxZ);
        // bottom / top: X trimmed to the intersection, full Z of A, Y outside the intersection.
        addBox(out, ix1, a.minY, a.minZ, ix2, iy1, a.maxZ);
        addBox(out, ix1, iy2, a.minZ, ix2, a.maxY, a.maxZ);
        // front / back: X and Y trimmed to the intersection, Z outside the intersection.
        addBox(out, ix1, iy1, a.minZ, ix2, iy2, iz1);
        addBox(out, ix1, iy1, iz2, ix2, iy2, a.maxZ);
    }

    private static void addBox(final List<AmbientZone> out,
                               final double x1, final double y1, final double z1,
                               final double x2, final double y2, final double z2) {
        if (x1 >= x2 || y1 >= y2 || z1 >= z2) {
            return; // degenerate piece
        }
        out.add(new AmbientZone(x1, y1, z1, x2, y2, z2));
    }

    // ------------------------------------------------------------------
    // NBT
    // ------------------------------------------------------------------

    public ListTag save() {
        final ListTag list = new ListTag();
        for (final AmbientZone zone : this.zones) {
            list.add(zone.save());
        }
        return list;
    }

    public void load(final ListTag list) {
        this.zones.clear();
        for (int i = 0; i < list.size() && this.zones.size() < MAX_ZONES; i++) {
            final Tag tag = list.get(i);
            if (tag instanceof CompoundTag compound) {
                final AmbientZone zone = AmbientZone.load(compound);
                if (zone != null) {
                    this.zones.add(zone);
                }
            }
        }
    }
}