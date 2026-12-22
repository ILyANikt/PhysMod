package com.physmod.mapgen.model;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.phys.AABB;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Result of {@link com.physmod.mapgen.gen.MapPlanner} (mapgen 13.3): placed nodes, graph edges, seed,
 * bounding box, block total and connectivity validation.
 *
 * <p>Edges form a spanning tree grown from the landmarks plus {@code loopEdges} extra compatible cycles.
 * {@link #connected} is the flood-fill verdict from every landmark; {@link #validationMessage} carries a
 * human-readable summary for {@code /fm mapgen info}/{@code preview}.
 */
public final class MapPlan {

    /** A graph edge between two placed-node connectors (dock = direct, loop = extra cycle, corridor = routed). */
    public record Edge(int fromNode, int fromConnector, int toNode, int toConnector, String kind) {
        public CompoundTag toTag() {
            final CompoundTag t = new CompoundTag();
            t.putInt("FromNode", this.fromNode);
            t.putInt("FromConn", this.fromConnector);
            t.putInt("ToNode", this.toNode);
            t.putInt("ToConn", this.toConnector);
            t.putString("Kind", this.kind);
            return t;
        }

        public static Edge fromTag(final CompoundTag t) {
            return new Edge(t.getInt("FromNode"), t.getInt("FromConn"),
                    t.getInt("ToNode"), t.getInt("ToConn"), t.getString("Kind"));
        }
    }

    /** A dead-end open connector to seal with a wall/plug (world position + outward direction). */
    public record Cap(net.minecraft.core.BlockPos pos, net.minecraft.core.Direction dir) {
        public CompoundTag toTag() {
            final CompoundTag t = new CompoundTag();
            t.putInt("X", this.pos.getX());
            t.putInt("Y", this.pos.getY());
            t.putInt("Z", this.pos.getZ());
            t.putInt("Dir", this.dir.get3DDataValue());
            return t;
        }

        public static Cap fromTag(final CompoundTag t) {
            return new Cap(new net.minecraft.core.BlockPos(t.getInt("X"), t.getInt("Y"), t.getInt("Z")),
                    net.minecraft.core.Direction.from3DDataValue(t.getInt("Dir")));
        }
    }

    public long seed;
    public final List<PlacedNode> nodes = new ArrayList<>();
    public final List<Edge> edges = new ArrayList<>();
    public final List<Cap> caps = new ArrayList<>();
    @Nullable
    public AABB boundingBox;
    public int totalBlocks;
    public boolean connected;
    public String validationMessage = "";
    public MapgenBudgets budgets = new MapgenBudgets();

    public List<PlacedNode> nodes() {
        return Collections.unmodifiableList(this.nodes);
    }

    public List<Edge> edges() {
        return Collections.unmodifiableList(this.edges);
    }

    public int landmarkCount() {
        int n = 0;
        for (final PlacedNode node : this.nodes) {
            if (node.landmark) {
                n++;
            }
        }
        return n;
    }

    /**
     * Recomputes the union bounding box from the placed nodes' hulls (N-2, v0.1.49 audit: bbox ONLY —
     * {@link #totalBlocks} is accumulated by the planner during placement and is just reset to 0 here
     * when the node list is empty; this method does not recompute the block estimate).
     */
    public void recomputeBounds() {
        if (this.nodes.isEmpty()) {
            this.boundingBox = null;
            this.totalBlocks = 0;
            return;
        }
        double minX = Double.POSITIVE_INFINITY, minY = Double.POSITIVE_INFINITY, minZ = Double.POSITIVE_INFINITY;
        double maxX = Double.NEGATIVE_INFINITY, maxY = Double.NEGATIVE_INFINITY, maxZ = Double.NEGATIVE_INFINITY;
        for (final PlacedNode node : this.nodes) {
            final AABB h = node.hull();
            minX = Math.min(minX, h.minX);
            minY = Math.min(minY, h.minY);
            minZ = Math.min(minZ, h.minZ);
            maxX = Math.max(maxX, h.maxX);
            maxY = Math.max(maxY, h.maxY);
            maxZ = Math.max(maxZ, h.maxZ);
        }
        this.boundingBox = new AABB(minX, minY, minZ, maxX, maxY, maxZ);
    }

    public CompoundTag toTag() {
        final CompoundTag t = new CompoundTag();
        t.putLong("Seed", this.seed);
        t.putInt("TotalBlocks", this.totalBlocks);
        t.putBoolean("Connected", this.connected);
        t.putString("Validation", this.validationMessage);
        t.put("Budgets", this.budgets.toTag());
        if (this.boundingBox != null) {
            final CompoundTag bt = new CompoundTag();
            bt.putDouble("MinX", this.boundingBox.minX);
            bt.putDouble("MinY", this.boundingBox.minY);
            bt.putDouble("MinZ", this.boundingBox.minZ);
            bt.putDouble("MaxX", this.boundingBox.maxX);
            bt.putDouble("MaxY", this.boundingBox.maxY);
            bt.putDouble("MaxZ", this.boundingBox.maxZ);
            t.put("BoundingBox", bt);
        }
        final ListTag nodeList = new ListTag();
        for (final PlacedNode node : this.nodes) {
            nodeList.add(node.toTag());
        }
        t.put("Nodes", nodeList);
        final ListTag edgeList = new ListTag();
        for (final Edge edge : this.edges) {
            edgeList.add(edge.toTag());
        }
        t.put("Edges", edgeList);
        final ListTag capList = new ListTag();
        for (final Cap cap : this.caps) {
            capList.add(cap.toTag());
        }
        t.put("Caps", capList);
        return t;
    }

    public static MapPlan fromTag(final CompoundTag t) {
        final MapPlan plan = new MapPlan();
        plan.seed = t.getLong("Seed");
        plan.totalBlocks = t.getInt("TotalBlocks");
        plan.connected = t.getBoolean("Connected");
        plan.validationMessage = t.getString("Validation");
        if (t.contains("Budgets", Tag.TAG_COMPOUND)) {
            plan.budgets = MapgenBudgets.fromTag(t.getCompound("Budgets"));
        }
        if (t.contains("BoundingBox", Tag.TAG_COMPOUND)) {
            final CompoundTag bt = t.getCompound("BoundingBox");
            plan.boundingBox = new AABB(bt.getDouble("MinX"), bt.getDouble("MinY"), bt.getDouble("MinZ"),
                    bt.getDouble("MaxX"), bt.getDouble("MaxY"), bt.getDouble("MaxZ"));
        }
        if (t.contains("Nodes", Tag.TAG_LIST)) {
            final ListTag nodeList = t.getList("Nodes", Tag.TAG_COMPOUND);
            for (int i = 0; i < nodeList.size(); i++) {
                plan.nodes.add(PlacedNode.fromTag(nodeList.getCompound(i)));
            }
        }
        if (t.contains("Edges", Tag.TAG_LIST)) {
            final ListTag edgeList = t.getList("Edges", Tag.TAG_COMPOUND);
            for (int i = 0; i < edgeList.size(); i++) {
                plan.edges.add(Edge.fromTag(edgeList.getCompound(i)));
            }
        }
        if (t.contains("Caps", Tag.TAG_LIST)) {
            final ListTag capList = t.getList("Caps", Tag.TAG_COMPOUND);
            for (int i = 0; i < capList.size(); i++) {
                plan.caps.add(Cap.fromTag(capList.getCompound(i)));
            }
        }
        return plan;
    }
}
