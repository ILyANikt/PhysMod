package com.physmod.mapgen.model;

import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.phys.AABB;
import org.jetbrains.annotations.Nullable;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Generation budgets (mapgen 13.3): global caps plus optional per-zone bounding boxes.
 *
 * <p>Global: {@code maxRooms} (growable nodes), {@code maxBlocks} (total placed blocks),
 * {@code maxRadius} (distance from the NEAREST landmark — A1, batch-2: multi-landmark maps grow
 * around every landmark, not just the first), {@code loopEdges} (extra cycles beyond the
 * spanning tree), and an optional hard {@code boundingBox}. Per-zone bounds restrict where nodes of a
 * given {@code zoneGroup} may land (ANCHORS_TZ §5). Defaults come from the SERVER config
 * {@code [mapgen]} section; the plan command may override them per run.
 *
 * <p>A2 (batch-2): {@link #perZoneBudgets} adds per-zone {@code maxRooms}/{@code maxBlocks} caps on
 * top of the spatial {@link #perZoneBounds} ({@code /fm mapgen zone budget <zone> rooms=<n> blocks=<n>}).
 * -1 = unlimited. Landmarks never count against any room/block budget.
 */
public final class MapgenBudgets {

    public int maxRooms = 64;
    public int maxBlocks = 200_000;
    public int maxRadius = 256;
    public int loopEdges = 4;
    @Nullable
    public AABB boundingBox;
    public final Map<String, AABB> perZoneBounds = new LinkedHashMap<>();
    /** A2 (batch-2): per-zone growable-node / block caps; -1 = unlimited. Persisted; legacy-absent-safe. */
    public final Map<String, ZoneBudget> perZoneBudgets = new LinkedHashMap<>();

    /** A2 (batch-2): per-zone generation caps. -1 means unlimited for that dimension. */
    public static final class ZoneBudget {
        public int maxRooms = -1;
        public int maxBlocks = -1;

        public ZoneBudget() {
        }

        public ZoneBudget(final int maxRooms, final int maxBlocks) {
            this.maxRooms = maxRooms;
            this.maxBlocks = maxBlocks;
        }

        public ZoneBudget copy() {
            return new ZoneBudget(this.maxRooms, this.maxBlocks);
        }
    }

    public MapgenBudgets() {
    }

    public MapgenBudgets copy() {
        final MapgenBudgets b = new MapgenBudgets();
        b.maxRooms = this.maxRooms;
        b.maxBlocks = this.maxBlocks;
        b.maxRadius = this.maxRadius;
        b.loopEdges = this.loopEdges;
        b.boundingBox = this.boundingBox;
        b.perZoneBounds.putAll(this.perZoneBounds);
        for (final Map.Entry<String, ZoneBudget> e : this.perZoneBudgets.entrySet()) {
            b.perZoneBudgets.put(e.getKey(), e.getValue().copy());
        }
        return b;
    }

    /** True when {@code box} (world-space) fits the global bounding box and radius around {@code center}. */
    public boolean withinGlobal(final AABB box, @Nullable final BlockPos center) {
        return withinGlobal(box, center == null ? List.of() : List.of(center));
    }

    /**
     * A1 (batch-2): radius is measured from the NEAREST landmark center, not the first one — a node
     * passes when its hull center lies within {@code maxRadius} of ANY landmark. Empty center list
     * disables the radius check (bounding box still applies). Deterministic iteration order.
     */
    public boolean withinGlobal(final AABB box, final List<BlockPos> centers) {
        if (this.boundingBox != null) {
            // require the whole box inside the hard bounding box
            if (box.minX < this.boundingBox.minX || box.minY < this.boundingBox.minY || box.minZ < this.boundingBox.minZ
                    || box.maxX > this.boundingBox.maxX || box.maxY > this.boundingBox.maxY || box.maxZ > this.boundingBox.maxZ) {
                return false;
            }
        }
        if (centers != null && !centers.isEmpty() && this.maxRadius > 0) {
            final double hx = (box.minX + box.maxX) * 0.5;
            final double hz = (box.minZ + box.maxZ) * 0.5;
            final double r2 = (double) this.maxRadius * this.maxRadius;
            boolean near = false;
            for (final BlockPos c : centers) {
                final double cx = hx - c.getX();
                final double cz = hz - c.getZ();
                if (cx * cx + cz * cz <= r2) {
                    near = true;
                    break;
                }
            }
            if (!near) {
                return false;
            }
        }
        return true;
    }

    /** True when {@code box} fits the per-zone bound for {@code zone} (if one is configured). */
    public boolean withinZone(final String zone, final AABB box) {
        final AABB limit = this.perZoneBounds.get(zone);
        if (limit == null) {
            return true;
        }
        return box.minX >= limit.minX && box.minY >= limit.minY && box.minZ >= limit.minZ
                && box.maxX <= limit.maxX && box.maxY <= limit.maxY && box.maxZ <= limit.maxZ;
    }

    public CompoundTag toTag() {
        final CompoundTag t = new CompoundTag();
        t.putInt("MaxRooms", this.maxRooms);
        t.putInt("MaxBlocks", this.maxBlocks);
        t.putInt("MaxRadius", this.maxRadius);
        t.putInt("LoopEdges", this.loopEdges);
        if (this.boundingBox != null) {
            t.put("BoundingBox", boxTag(this.boundingBox));
        }
        final ListTag zones = new ListTag();
        for (final Map.Entry<String, AABB> e : this.perZoneBounds.entrySet()) {
            final CompoundTag zt = boxTag(e.getValue());
            zt.putString("Zone", e.getKey());
            zones.add(zt);
        }
        t.put("PerZone", zones);
        // A2 (batch-2): per-zone room/block caps (absent in legacy saves -> empty map).
        if (!this.perZoneBudgets.isEmpty()) {
            final ListTag zb = new ListTag();
            for (final Map.Entry<String, ZoneBudget> e : this.perZoneBudgets.entrySet()) {
                final CompoundTag zt = new CompoundTag();
                zt.putString("Zone", e.getKey());
                zt.putInt("Rooms", e.getValue().maxRooms);
                zt.putInt("Blocks", e.getValue().maxBlocks);
                zb.add(zt);
            }
            t.put("PerZoneBudgets", zb);
        }
        return t;
    }

    public static MapgenBudgets fromTag(final CompoundTag t) {
        final MapgenBudgets b = new MapgenBudgets();
        b.maxRooms = t.getInt("MaxRooms");
        b.maxBlocks = t.getInt("MaxBlocks");
        b.maxRadius = t.getInt("MaxRadius");
        b.loopEdges = t.getInt("LoopEdges");
        if (t.contains("BoundingBox", Tag.TAG_COMPOUND)) {
            b.boundingBox = boxFromTag(t.getCompound("BoundingBox"));
        }
        if (t.contains("PerZone", Tag.TAG_LIST)) {
            final ListTag zones = t.getList("PerZone", Tag.TAG_COMPOUND);
            for (int i = 0; i < zones.size(); i++) {
                final CompoundTag zt = zones.getCompound(i);
                b.perZoneBounds.put(zt.getString("Zone"), boxFromTag(zt));
            }
        }
        if (t.contains("PerZoneBudgets", Tag.TAG_LIST)) {
            final ListTag zb = t.getList("PerZoneBudgets", Tag.TAG_COMPOUND);
            for (int i = 0; i < zb.size(); i++) {
                final CompoundTag zt = zb.getCompound(i);
                final String zone = zt.getString("Zone");
                if (!zone.isEmpty()) {
                    b.perZoneBudgets.put(zone, new ZoneBudget(zt.getInt("Rooms"), zt.getInt("Blocks")));
                }
            }
        }
        return b;
    }

    private static CompoundTag boxTag(final AABB box) {
        final CompoundTag t = new CompoundTag();
        t.putDouble("MinX", box.minX);
        t.putDouble("MinY", box.minY);
        t.putDouble("MinZ", box.minZ);
        t.putDouble("MaxX", box.maxX);
        t.putDouble("MaxY", box.maxY);
        t.putDouble("MaxZ", box.maxZ);
        return t;
    }

    private static AABB boxFromTag(final CompoundTag t) {
        return new AABB(t.getDouble("MinX"), t.getDouble("MinY"), t.getDouble("MinZ"),
                t.getDouble("MaxX"), t.getDouble("MaxY"), t.getDouble("MaxZ"));
    }
}
