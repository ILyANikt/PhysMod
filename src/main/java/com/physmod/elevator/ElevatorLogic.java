package com.physmod.elevator;

import com.physmod.mapgen.gen.ConnectorMatcher;
import com.physmod.mapgen.gen.MapPlanner;
import com.physmod.mapgen.model.MapTemplate;
import com.physmod.mapgen.model.PlacedNode;
import com.physmod.mapgen.model.TemplateConnector;
import net.minecraft.core.Direction;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * Pure, deterministic native-elevator math (B2/B3, batch-2): shaft-column grouping, floor-list
 * derivation from a placed shaft-node chain, cabin motion and call targeting. No {@code Level}
 * access, no RNG, no client classes — headless-testable and safe on a dedicated server.
 *
 * <p>Floor semantics: a floor Y is a <b>player feet level</b>. The cabin platform top stops exactly at
 * the floor Y ({@link #cabinYForFloor}); side exits (docked horizontal connectors of a shaft section)
 * contribute their mouth feet level {@code floor(worldMouthY - 0.5)}, and the shaft base contributes
 * its first interior level. Floors are ascending, deduplicated, at least {@link #MIN_FLOOR_SPACING}
 * apart (cabin + player clearance) and capped at {@link ElevatorBind#MAX_FLOORS}.
 */
public final class ElevatorLogic {

    /** Cabin platform height (blocks). The platform top is the standing surface. */
    public static final double CABIN_HEIGHT = 0.2d;
    /** Server-authoritative cabin speed (blocks per tick) — smooth 5 blocks/second. */
    public static final double SPEED = 0.25d;
    /** Minimum Y distance between two floor stops (player height + cabin clearance). */
    public static final int MIN_FLOOR_SPACING = 2;
    /** Manual-bind world scan half-window (blocks) around the bind position. */
    public static final int MANUAL_SCAN_RADIUS = 48;
    /** Maximum column footprint per axis (blocks) — larger shafts are not auto-bound. */
    public static final int MAX_COLUMN_AXIS = 8;

    private ElevatorLogic() {
    }

    /** Shaft column footprint: an XZ rectangle (block coordinates, sizes in blocks). */
    public record Column(int minX, int minZ, int sizeX, int sizeZ) {

        public Column {
            sizeX = Mth.clamp(sizeX, 1, MAX_COLUMN_AXIS);
            sizeZ = Mth.clamp(sizeZ, 1, MAX_COLUMN_AXIS);
        }

        /** Column of a world-space hull (integer-aligned bounds; face-touching tolerated). */
        public static Column ofHull(final AABB hull) {
            final int minX = Mth.floor(hull.minX + 1.0e-6);
            final int minZ = Mth.floor(hull.minZ + 1.0e-6);
            final int sizeX = Math.max(1, (int) Math.round(hull.maxX - hull.minX));
            final int sizeZ = Math.max(1, (int) Math.round(hull.maxZ - hull.minZ));
            return new Column(minX, minZ, sizeX, sizeZ);
        }

        public double centerX() {
            return this.minX + this.sizeX / 2.0d;
        }

        public double centerZ() {
            return this.minZ + this.sizeZ / 2.0d;
        }

        public boolean containsXZ(final int x, final int z) {
            return x >= this.minX && x < this.minX + this.sizeX && z >= this.minZ && z < this.minZ + this.sizeZ;
        }

        /** World-space column volume between two Y planes (entity scans / force-load footprints). */
        public AABB volume(final double minY, final double maxY) {
            return new AABB(this.minX, minY, this.minZ, this.minX + this.sizeX, maxY, this.minZ + this.sizeZ);
        }
    }

    /**
     * Groups native-elevator shaft nodes into vertical stacks by column footprint. Deterministic:
     * input registry order is preserved, columns appear in first-seen order ({@link LinkedHashMap}).
     * Nodes whose template is missing or carries no {@code elevator_shaft} connector are ignored.
     */
    public static Map<Column, List<PlacedNode>> groupShaftStacks(final List<PlacedNode> nodes,
                                                                 final Map<String, MapTemplate> templates) {
        final Map<Column, List<PlacedNode>> stacks = new LinkedHashMap<>();
        if (nodes == null) {
            return stacks;
        }
        for (final PlacedNode node : nodes) {
            final MapTemplate tpl = templates.get(node.templateId);
            if (!MapPlanner.isNativeElevatorShaft(tpl)) {
                continue;
            }
            final Column column = Column.ofHull(node.hull());
            stacks.computeIfAbsent(column, k -> new ArrayList<>()).add(node);
        }
        return stacks;
    }

    /**
     * Derives the ordered floor Y list of one shaft stack (B3): docked side exits (horizontal
     * non-vertical connectors) contribute their mouth feet level; the shaft base contributes its first
     * interior level. Result is ascending, deduplicated, spacing-filtered and clamped to the shaft
     * interior (a stop needs {@link #MIN_FLOOR_SPACING} blocks of headroom below the ceiling).
     * Returns an empty list when the stack yields fewer than 2 usable stops (no elevator).
     */
    public static List<Integer> deriveFloors(final List<PlacedNode> stack,
                                             final Map<String, MapTemplate> templates) {
        if (stack == null || stack.isEmpty()) {
            return List.of();
        }
        double minY = Double.POSITIVE_INFINITY;
        double maxY = Double.NEGATIVE_INFINITY;
        final TreeSet<Integer> candidates = new TreeSet<>();
        for (final PlacedNode node : stack) {
            final AABB hull = node.hull();
            minY = Math.min(minY, hull.minY);
            maxY = Math.max(maxY, hull.maxY);
            final MapTemplate tpl = templates.get(node.templateId);
            if (tpl == null) {
                continue;
            }
            final List<TemplateConnector> conns = tpl.connectors();
            for (int i = 0; i < conns.size(); i++) {
                final TemplateConnector c = conns.get(i);
                if (ConnectorMatcher.isVerticalType(c.type())) {
                    continue; // chain link (elevator_shaft / stairwell), not a floor exit
                }
                final Direction worldDir = MapPlanner.connectorWorldDir(node, c);
                if (worldDir.getAxis() == Direction.Axis.Y) {
                    continue;
                }
                // A sealed (undocked) exit is not a usable floor. Legacy nodes without usage records
                // keep all exits (connectorUsed empty).
                if (i < node.connectorUsed.size() && !node.connectorUsed.get(i)) {
                    continue;
                }
                final Vec3 mouth = MapPlanner.connectorWorldPos(node, tpl, c);
                candidates.add(Mth.floor(mouth.y - 0.5d));
            }
        }
        if (!Double.isFinite(minY) || !Double.isFinite(maxY) || maxY - minY < 3.0d) {
            return List.of();
        }
        final int base = Mth.floor(minY) + 1;
        final int ceiling = Mth.floor(maxY) - MIN_FLOOR_SPACING;
        candidates.add(base);
        return normalizeFloors(candidates, base, ceiling);
    }

    /**
     * Ascending, deduplicated, spacing-filtered floor list within {@code [low, high]}. Stops closer
     * than {@link #MIN_FLOOR_SPACING} to the previous kept stop are dropped (lower stop wins —
     * deterministic). Capped at {@link ElevatorBind#MAX_FLOORS}. Fewer than 2 stops → empty list.
     */
    public static List<Integer> normalizeFloors(final Iterable<Integer> raw, final int low, final int high) {
        final TreeSet<Integer> sorted = new TreeSet<>();
        for (final int y : raw) {
            if (y >= low && y <= high) {
                sorted.add(y);
            }
        }
        final List<Integer> out = new ArrayList<>();
        int last = Integer.MIN_VALUE;
        for (final int y : sorted) {
            if (out.size() >= ElevatorBind.MAX_FLOORS) {
                break;
            }
            if (out.isEmpty() || y - last >= MIN_FLOOR_SPACING) {
                out.add(y);
                last = y;
            }
        }
        return out.size() >= 2 ? out : List.of();
    }

    /**
     * One server-tick of cabin motion: moves {@code current} toward {@code target} by at most
     * {@code speed}, NEVER overshooting (exact arrival when within one step). NaN/Inf inputs are
     * neutralized to {@code current} (a corrupted target can never teleport the cabin).
     */
    public static double stepY(final double current, final double target, final double speed) {
        if (!Double.isFinite(current) || !Double.isFinite(target) || !Double.isFinite(speed) || speed <= 0.0d) {
            return Double.isFinite(current) ? current : 0.0d;
        }
        final double delta = target - current;
        if (Math.abs(delta) <= speed) {
            return target;
        }
        return current + Math.copySign(speed, delta);
    }

    /** Cabin entity bottom Y for a floor (platform top == player feet level). */
    public static double cabinYForFloor(final int floorY) {
        return floorY - CABIN_HEIGHT;
    }

    /**
     * Call targeting: index of the floor nearest to {@code y} (ties resolve to the LOWER index —
     * deterministic). Returns -1 for an empty floor list.
     */
    public static int nearestFloorIndex(final List<Integer> floors, final double y) {
        if (floors == null || floors.isEmpty() || !Double.isFinite(y)) {
            return -1;
        }
        int best = 0;
        double bestDist = Double.MAX_VALUE;
        for (int i = 0; i < floors.size(); i++) {
            final double dist = Math.abs(floors.get(i) - y);
            if (dist < bestDist - 1.0e-9) {
                best = i;
                bestDist = dist;
            }
        }
        return best;
    }

    /** Clamps a raw floor index into the valid range; -1 stays -1 (no floors). */
    public static int clampFloorIndex(final List<Integer> floors, final int index) {
        if (floors == null || floors.isEmpty()) {
            return -1;
        }
        return Mth.clamp(index, 0, floors.size() - 1);
    }
}