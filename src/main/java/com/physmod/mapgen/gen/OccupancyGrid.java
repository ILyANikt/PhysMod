package com.physmod.mapgen.gen;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.phys.AABB;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

/**
 * Coarse 3D occupancy grid for corridor routing + fast collision rejection (mapgen 13.3).
 *
 * <p>Cells are {@code cellSize} blocks (default 4). Placed nodes mark their multi-box bounds as
 * occupied; {@link #findPath} runs a 3D A* (6-neighbour, cost = length + turn penalty) over free cells
 * to route corridors between connectors. Exact multi-box collision is still checked against placed
 * AABBs by the planner — the grid is a coarse accelerator, not the sole authority.
 *
 * <p>Server-thread only; bounded by the generation budgets (no unbounded growth).
 */
public final class OccupancyGrid {

    public static final int DEFAULT_CELL_SIZE = 4;
    private static final int OFFSET = 1 << 20;
    private static final long MASK = (1L << 21) - 1;
    private static final int TURN_PENALTY = 2;

    private final int cellSize;
    private final Set<Long> occupied = new HashSet<>();

    public OccupancyGrid() {
        this(DEFAULT_CELL_SIZE);
    }

    public OccupancyGrid(final int cellSize) {
        this.cellSize = Math.max(1, cellSize);
    }

    public int cellSize() {
        return this.cellSize;
    }

    // ------------------------------------------------------------------
    // Occupancy
    // ------------------------------------------------------------------

    /** Marks every cell intersecting {@code box} (world-space) as occupied. */
    public void occupy(final AABB box) {
        final int minCx = cellCoord(box.minX);
        final int minCy = cellCoord(box.minY);
        final int minCz = cellCoord(box.minZ);
        final int maxCx = cellCoord(box.maxX - 1.0e-6);
        final int maxCy = cellCoord(box.maxY - 1.0e-6);
        final int maxCz = cellCoord(box.maxZ - 1.0e-6);
        for (int cx = minCx; cx <= maxCx; cx++) {
            for (int cy = minCy; cy <= maxCy; cy++) {
                for (int cz = minCz; cz <= maxCz; cz++) {
                    this.occupied.add(key(cx, cy, cz));
                }
            }
        }
    }

    public void occupyAll(final List<AABB> boxes) {
        for (final AABB box : boxes) {
            occupy(box);
        }
    }

    /**
     * Best-effort release of the cells covered by {@code boxes} (used to roll back a failed corridor
     * bridge). The grid is a coarse accelerator, not the collision authority — exact multi-box AABB
     * checks still gate every placement — so freeing a cell shared with another node can only make A*
     * routing slightly less selective, never produce an overlapping placement.
     */
    public void release(final List<AABB> boxes) {
        for (final AABB box : boxes) {
            final int minCx = cellCoord(box.minX);
            final int minCy = cellCoord(box.minY);
            final int minCz = cellCoord(box.minZ);
            final int maxCx = cellCoord(box.maxX - 1.0e-6);
            final int maxCy = cellCoord(box.maxY - 1.0e-6);
            final int maxCz = cellCoord(box.maxZ - 1.0e-6);
            for (int cx = minCx; cx <= maxCx; cx++) {
                for (int cy = minCy; cy <= maxCy; cy++) {
                    for (int cz = minCz; cz <= maxCz; cz++) {
                        this.occupied.remove(key(cx, cy, cz));
                    }
                }
            }
        }
    }

    /** True when no occupied cell intersects {@code box}. */
    public boolean isFree(final AABB box) {
        final int minCx = cellCoord(box.minX);
        final int minCy = cellCoord(box.minY);
        final int minCz = cellCoord(box.minZ);
        final int maxCx = cellCoord(box.maxX - 1.0e-6);
        final int maxCy = cellCoord(box.maxY - 1.0e-6);
        final int maxCz = cellCoord(box.maxZ - 1.0e-6);
        for (int cx = minCx; cx <= maxCx; cx++) {
            for (int cy = minCy; cy <= maxCy; cy++) {
                for (int cz = minCz; cz <= maxCz; cz++) {
                    if (this.occupied.contains(key(cx, cy, cz))) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    public boolean isCellFree(final int cx, final int cy, final int cz) {
        return !this.occupied.contains(key(cx, cy, cz));
    }

    public int occupiedCells() {
        return this.occupied.size();
    }

    // ------------------------------------------------------------------
    // A* routing
    // ------------------------------------------------------------------

    /**
     * 3D A* between two world positions over free cells. Returns the path as cell-center world
     * positions (inclusive of start/goal cells), or {@code null} when unreachable within
     * {@code maxSteps} expansions. Start/goal cells are allowed even if occupied (they sit on node
     * boundaries).
     */
    @Nullable
    public List<BlockPos> findPath(final BlockPos start, final BlockPos goal, final int maxSteps) {
        final int sx = cellCoord(start.getX()), sy = cellCoord(start.getY()), sz = cellCoord(start.getZ());
        final int gx = cellCoord(goal.getX()), gy = cellCoord(goal.getY()), gz = cellCoord(goal.getZ());
        final long startKey = key(sx, sy, sz);
        final long goalKey = key(gx, gy, gz);
        if (startKey == goalKey) {
            return List.of(cellCenter(sx, sy, sz));
        }

        final Map<Long, Integer> bestG = new HashMap<>();
        final Map<Long, Long> cameFrom = new HashMap<>();
        final Map<Long, Integer> cameDir = new HashMap<>();
        final PriorityQueue<Node> open = new PriorityQueue<>();
        bestG.put(startKey, 0);
        cameDir.put(startKey, -1);
        open.add(new Node(startKey, sx, sy, sz, 0, heuristic(sx, sy, sz, gx, gy, gz), -1));

        int expansions = 0;
        final int limit = Math.max(1, maxSteps);
        while (!open.isEmpty() && expansions < limit) {
            final Node cur = open.poll();
            expansions++;
            if (cur.key == goalKey) {
                return reconstruct(cameFrom, goalKey, startKey);
            }
            final Integer curBest = bestG.get(cur.key);
            if (curBest == null || cur.g > curBest) {
                continue;
            }
            for (int d = 0; d < 6; d++) {
                final Direction dir = Direction.from3DDataValue(d);
                final int nx = cur.cx + dir.getStepX();
                final int ny = cur.cy + dir.getStepY();
                final int nz = cur.cz + dir.getStepZ();
                final long nk = key(nx, ny, nz);
                final boolean isGoal = nk == goalKey;
                if (!isGoal && !isCellFree(nx, ny, nz)) {
                    continue;
                }
                int stepCost = 1;
                if (cur.dir >= 0 && cur.dir != d) {
                    stepCost += TURN_PENALTY;
                }
                final int ng = cur.g + stepCost;
                final Integer prev = bestG.get(nk);
                if (prev != null && ng >= prev) {
                    continue;
                }
                bestG.put(nk, ng);
                cameFrom.put(nk, cur.key);
                cameDir.put(nk, d);
                open.add(new Node(nk, nx, ny, nz, ng, ng + heuristic(nx, ny, nz, gx, gy, gz), d));
            }
        }
        return null;
    }

    private List<BlockPos> reconstruct(final Map<Long, Long> cameFrom, final long goalKey, final long startKey) {
        final List<BlockPos> path = new ArrayList<>();
        long k = goalKey;
        while (k != startKey) {
            path.add(cellCenterOf(k));
            final Long prev = cameFrom.get(k);
            if (prev == null) {
                break;
            }
            k = prev;
        }
        path.add(cellCenterOf(startKey));
        java.util.Collections.reverse(path);
        return path;
    }

    private static int heuristic(final int x, final int y, final int z, final int gx, final int gy, final int gz) {
        return Math.abs(x - gx) + Math.abs(y - gy) + Math.abs(z - gz);
    }

    // ------------------------------------------------------------------
    // Cell math
    // ------------------------------------------------------------------

    private int cellCoord(final double world) {
        return (int) Math.floor(world / this.cellSize);
    }

    public BlockPos cellCenter(final int cx, final int cy, final int cz) {
        final int half = this.cellSize / 2;
        return new BlockPos(cx * this.cellSize + half, cy * this.cellSize + half, cz * this.cellSize + half);
    }

    private BlockPos cellCenterOf(final long key) {
        final int cx = (int) ((key >> 42) & MASK) - OFFSET;
        final int cy = (int) ((key >> 21) & MASK) - OFFSET;
        final int cz = (int) (key & MASK) - OFFSET;
        return cellCenter(cx, cy, cz);
    }

    private static long key(final int cx, final int cy, final int cz) {
        final long x = (cx + OFFSET) & MASK;
        final long y = (cy + OFFSET) & MASK;
        final long z = (cz + OFFSET) & MASK;
        return (x << 42) | (y << 21) | z;
    }

    private static final class Node implements Comparable<Node> {
        final long key;
        final int cx, cy, cz;
        final int g;
        final int f;
        final int dir;

        Node(final long key, final int cx, final int cy, final int cz, final int g, final int f, final int dir) {
            this.key = key;
            this.cx = cx;
            this.cy = cy;
            this.cz = cz;
            this.g = g;
            this.f = f;
            this.dir = dir;
        }

        @Override
        public int compareTo(final Node o) {
            final int c = Integer.compare(this.f, o.f);
            return c != 0 ? c : Integer.compare(this.g, o.g);
        }
    }
}
