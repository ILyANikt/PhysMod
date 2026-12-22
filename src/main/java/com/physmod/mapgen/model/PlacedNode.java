package com.physmod.mapgen.model;

import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.phys.AABB;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * One placed template instance in a {@link MapPlan} (mapgen 13.3): template id, world placement origin,
 * rotation/mirror, zone, role, landmark flag and world-space multi-box bounds.
 *
 * <p>{@code connectorUsed} tracks which of the template's connectors have been docked during planning
 * (transient planner state, persisted so regen/preview can report open sockets). {@code entityUuids}
 * records entities spawned for this node so {@code clear}/{@code regen} can discard them.
 */
public final class PlacedNode {

    public int index;
    public String templateId;
    public BlockPos pos;
    public Rotation rotation;
    public Mirror mirror;
    public String zone;
    public TemplateRole role;
    public boolean landmark;
    /**
     * B3 (batch-2): true when the placed template carries a native {@code elevator_shaft} connector
     * (set at placement from {@code MapPlanner.isNativeElevatorShaft}). Lets the elevator auto-bind
     * find shaft nodes cheaply without re-loading template payloads; legacy records default false.
     */
    public boolean elevatorShaft;
    /**
     * 13.5 PART L2: true when the placed template carries a {@code create_elevator_shaft} connector
     * (the guarded Create elevator variant). Set at placement; lets the Create transfer hook find
     * Create shaft nodes cheaply without re-loading template payloads. Legacy records default false.
     * Independent of {@link #elevatorShaft} (native subtype) — the two auto-bind paths never overlap.
     */
    public boolean createElevatorShaft;
    public int blockCount;
    public final List<AABB> bounds = new ArrayList<>();
    public final List<Boolean> connectorUsed = new ArrayList<>();
    public final List<java.util.UUID> entityUuids = new ArrayList<>();

    public PlacedNode() {
        this.templateId = "";
        this.pos = BlockPos.ZERO;
        this.rotation = Rotation.NONE;
        this.mirror = Mirror.NONE;
        this.zone = "";
        this.role = TemplateRole.UNKNOWN;
    }

    public PlacedNode(final int index, final String templateId, final BlockPos pos,
                      final Rotation rotation, final Mirror mirror, final String zone,
                      final TemplateRole role, final boolean landmark) {
        this.index = index;
        this.templateId = templateId;
        this.pos = pos.immutable();
        this.rotation = rotation;
        this.mirror = mirror;
        this.zone = zone;
        this.role = role;
        this.landmark = landmark;
    }

    public List<AABB> bounds() {
        return Collections.unmodifiableList(this.bounds);
    }

    /** Union hull of all bounds boxes (world-space); used for coarse occupancy + radius checks. */
    public AABB hull() {
        if (this.bounds.isEmpty()) {
            return new AABB(this.pos);
        }
        double minX = Double.POSITIVE_INFINITY, minY = Double.POSITIVE_INFINITY, minZ = Double.POSITIVE_INFINITY;
        double maxX = Double.NEGATIVE_INFINITY, maxY = Double.NEGATIVE_INFINITY, maxZ = Double.NEGATIVE_INFINITY;
        for (final AABB b : this.bounds) {
            minX = Math.min(minX, b.minX);
            minY = Math.min(minY, b.minY);
            minZ = Math.min(minZ, b.minZ);
            maxX = Math.max(maxX, b.maxX);
            maxY = Math.max(maxY, b.maxY);
            maxZ = Math.max(maxZ, b.maxZ);
        }
        return new AABB(minX, minY, minZ, maxX, maxY, maxZ);
    }

    public CompoundTag toTag() {
        final CompoundTag t = new CompoundTag();
        t.putInt("Index", this.index);
        t.putString("Template", this.templateId);
        t.putInt("PosX", this.pos.getX());
        t.putInt("PosY", this.pos.getY());
        t.putInt("PosZ", this.pos.getZ());
        t.putInt("Rotation", this.rotation.ordinal());
        t.putString("Mirror", this.mirror.getSerializedName());
        t.putString("Zone", this.zone);
        t.putString("Role", this.role.serialName());
        t.putBoolean("Landmark", this.landmark);
        t.putBoolean("ElevatorShaft", this.elevatorShaft);
        t.putBoolean("CreateElevatorShaft", this.createElevatorShaft);
        t.putInt("BlockCount", this.blockCount);
        final ListTag boxes = new ListTag();
        for (final AABB b : this.bounds) {
            final CompoundTag bt = new CompoundTag();
            bt.putDouble("MinX", b.minX);
            bt.putDouble("MinY", b.minY);
            bt.putDouble("MinZ", b.minZ);
            bt.putDouble("MaxX", b.maxX);
            bt.putDouble("MaxY", b.maxY);
            bt.putDouble("MaxZ", b.maxZ);
            boxes.add(bt);
        }
        t.put("Bounds", boxes);
        final ListTag used = new ListTag();
        for (final Boolean u : this.connectorUsed) {
            final CompoundTag ut = new CompoundTag();
            ut.putBoolean("Used", u);
            used.add(ut);
        }
        t.put("ConnectorUsed", used);
        final ListTag uuids = new ListTag();
        for (final java.util.UUID id : this.entityUuids) {
            final CompoundTag ut = new CompoundTag();
            ut.putUUID("Id", id);
            uuids.add(ut);
        }
        t.put("Entities", uuids);
        return t;
    }

    public static PlacedNode fromTag(final CompoundTag t) {
        final PlacedNode n = new PlacedNode();
        n.index = t.getInt("Index");
        n.templateId = t.getString("Template");
        n.pos = new BlockPos(t.getInt("PosX"), t.getInt("PosY"), t.getInt("PosZ"));
        n.rotation = Rotation.values()[Math.floorMod(t.getInt("Rotation"), 4)];
        n.mirror = mirrorByName(t.getString("Mirror"));
        n.zone = t.getString("Zone");
        n.role = TemplateRole.byName(t.getString("Role"));
        n.landmark = t.getBoolean("Landmark");
        n.elevatorShaft = t.getBoolean("ElevatorShaft"); // absent in legacy saves -> false
        n.createElevatorShaft = t.getBoolean("CreateElevatorShaft"); // absent in legacy saves -> false
        n.blockCount = t.getInt("BlockCount");
        if (t.contains("Bounds", Tag.TAG_LIST)) {
            final ListTag boxes = t.getList("Bounds", Tag.TAG_COMPOUND);
            for (int i = 0; i < boxes.size(); i++) {
                final CompoundTag bt = boxes.getCompound(i);
                n.bounds.add(new AABB(bt.getDouble("MinX"), bt.getDouble("MinY"), bt.getDouble("MinZ"),
                        bt.getDouble("MaxX"), bt.getDouble("MaxY"), bt.getDouble("MaxZ")));
            }
        }
        if (t.contains("ConnectorUsed", Tag.TAG_LIST)) {
            final ListTag used = t.getList("ConnectorUsed", Tag.TAG_COMPOUND);
            for (int i = 0; i < used.size(); i++) {
                n.connectorUsed.add(used.getCompound(i).getBoolean("Used"));
            }
        }
        if (t.contains("Entities", Tag.TAG_LIST)) {
            final ListTag uuids = t.getList("Entities", Tag.TAG_COMPOUND);
            for (int i = 0; i < uuids.size(); i++) {
                final CompoundTag ut = uuids.getCompound(i);
                if (ut.hasUUID("Id")) {
                    n.entityUuids.add(ut.getUUID("Id"));
                }
            }
        }
        return n;
    }

    public static Mirror mirrorByName(final String name) {
        if ("left_right".equals(name)) {
            return Mirror.LEFT_RIGHT;
        }
        if ("front_back".equals(name)) {
            return Mirror.FRONT_BACK;
        }
        return Mirror.NONE;
    }
}
