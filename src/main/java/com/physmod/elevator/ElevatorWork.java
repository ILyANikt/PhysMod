package com.physmod.elevator;

import com.physmod.mapgen.data.MapgenSavedData;
import com.physmod.mapgen.data.TemplateLibrary;
import com.physmod.mapgen.gen.ConnectorMatcher;
import com.physmod.mapgen.gen.MapPlanner;
import com.physmod.mapgen.model.MapTemplate;
import com.physmod.mapgen.model.PlacedNode;
import com.physmod.mapgen.model.TemplateConnector;
import com.physmod.mapgen.place.TemplatePlacer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Tick-spread (re)bind work unit for the native elevator (B3, batch-2), driven by the TemplatePlacer
 * queue (unique per-job force-load ticket key, pause-on-unloaded, budgeted block ops).
 *
 * <p>Phases:
 * <ol>
 *   <li><b>derive</b> (first process tick, live registry): group placed {@code elevator_shaft} nodes
 *       into column stacks, derive floor lists, compute controller/call positions. Deterministic —
 *       registry order, sorted floors, no RNG. Stale fixtures of replaced binds join the removal list.</li>
 *   <li><b>remove</b>: clear fixtures (controller + call buttons) of binds whose shaft was cleared
 *       (regen) plus stale fixtures; deregister those binds. Landmark-protected positions are skipped.</li>
 *   <li><b>bind</b>: place ONE controller per shaft base, configure its BE (idempotent — an unchanged
 *       re-bind keeps the live cabin state), place per-floor call points, upsert the map's elevator
 *       registry. The cabin itself is (re)spawned by the controller's own server tick.</li>
 * </ol>
 *
 * <p>Landmark protection + place-mask are respected: no fixture is ever placed inside
 * {@code allLandmarkHulls()} (same-map + other maps + graveyard), and a stack whose controller position
 * is protected is skipped entirely.
 */
public final class ElevatorWork {

    /** One derived shaft binding ready to apply. {@code step} tracks sub-progress (budgeted). */
    static final class StackPlan {
        final ElevatorLogic.Column column;
        final List<Integer> floors;
        final BlockPos controllerPos;
        final List<CallPlan> calls;
        int step;
        boolean skipped;

        StackPlan(final ElevatorLogic.Column column, final List<Integer> floors, final BlockPos controllerPos,
                  final List<CallPlan> calls) {
            this.column = column;
            this.floors = floors;
            this.controllerPos = controllerPos;
            this.calls = calls;
        }
    }

    record CallPlan(BlockPos pos, int floorY) {
    }

    private final ServerLevel level;
    private final String mapId;
    private final List<ElevatorBind> unbind;
    private final List<BlockPos> removals;
    private final List<AABB> ticketHulls;
    private final Map<String, MapTemplate> tplCache = new HashMap<>();
    @Nullable
    private List<StackPlan> plans;
    private int removeIndex;
    private int planIndex;
    private boolean unbindDeregistered;
    private boolean done;

    private ElevatorWork(final ServerLevel level, final String mapId, final List<ElevatorBind> unbind,
                         final List<BlockPos> removals, final List<AABB> ticketHulls) {
        this.level = level;
        this.mapId = mapId;
        this.unbind = unbind;
        this.removals = removals;
        this.ticketHulls = ticketHulls;
    }

    /**
     * Snapshot at enqueue (server tick): binds whose shaft intersects a cleared hull are scheduled for
     * unbind; the force-load footprint covers cleared hulls, unbind columns and every SHAFT-role node
     * (potential plans). Plans themselves derive lazily on the first process tick from the LIVE
     * registry, so a coalesced pending job always sees the latest placements. Null when there is
     * nothing to do (no shaft nodes, no unbinds).
     */
    @Nullable
    public static ElevatorWork prepare(final ServerLevel level, final String mapId,
                                       final List<AABB> clearedShaftHulls) {
        final MapgenSavedData data = MapgenSavedData.get(level);
        final List<ElevatorBind> unbind = new ArrayList<>();
        final List<BlockPos> removals = new ArrayList<>();
        for (final ElevatorBind bind : data.elevatorBinds(mapId)) {
            if (intersectsAny(columnVolume(bind), clearedShaftHulls)
                    || containsAny(clearedShaftHulls, bind.controllerPos())) {
                unbind.add(bind);
                removals.add(bind.controllerPos());
                removals.addAll(bind.calls());
            }
        }
        boolean hasShaftNodes = false;
        final List<AABB> hulls = new ArrayList<>(clearedShaftHulls);
        for (final PlacedNode node : data.placedNodes(mapId)) {
            if (node.elevatorShaft) {
                hasShaftNodes = true;
                hulls.add(node.hull());
            }
        }
        for (final ElevatorBind bind : unbind) {
            hulls.add(columnVolume(bind));
        }
        if (!hasShaftNodes && unbind.isEmpty()) {
            return null;
        }
        return new ElevatorWork(level, mapId, unbind, dedupPositions(removals), hulls);
    }

    /**
     * M-1 (v0.1.54 audit): a coalesced enqueue must NOT drop its cleared shaft hulls. Union the new
     * hulls into the force-load footprint and schedule any additional binds they intersect for unbind,
     * so successive clears/regens of the same map never orphan fixtures/cabin/registry entries.
     */
    public void mergeCleared(final List<AABB> moreHulls) {
        if (moreHulls.isEmpty()) {
            return;
        }
        final MapgenSavedData data = MapgenSavedData.get(this.level);
        for (final ElevatorBind bind : data.elevatorBinds(this.mapId)) {
            if (this.unbind.contains(bind)) {
                continue;
            }
            if (intersectsAny(columnVolume(bind), moreHulls) || containsAny(moreHulls, bind.controllerPos())) {
                this.unbind.add(bind);
                this.removals.add(bind.controllerPos());
                this.removals.addAll(bind.calls());
                this.ticketHulls.add(columnVolume(bind));
            }
        }
        this.ticketHulls.addAll(moreHulls);
        dedupInPlace(this.removals);
    }

    /** Force-load footprint (chunk ticketing happens in the placer job). */
    public List<AABB> ticketHulls() {
        return this.ticketHulls;
    }

    /**
     * Footprint of the lazily derived plans (ticketed by the placer job AFTER the first process tick):
     * column travel volumes, fixture positions and any pending removal positions. Empty before derive.
     */
    public List<AABB> planFootprint() {
        if (this.plans == null) {
            return List.of();
        }
        final List<AABB> out = new ArrayList<>();
        for (final StackPlan plan : this.plans) {
            out.add(plan.column.volume(plan.floors.get(0) - 2.0d,
                    plan.floors.get(plan.floors.size() - 1) + 2.0d));
            out.add(new AABB(plan.controllerPos));
            for (final CallPlan call : plan.calls) {
                out.add(new AABB(call.pos()));
            }
        }
        for (final BlockPos p : this.removals) {
            out.add(new AABB(p));
        }
        return out;
    }

    public boolean isDone() {
        return this.done;
    }

    /** Consumes up to {@code budget} block operations; returns the remaining budget (paused = unchanged). */
    public int process(int budget) {
        if (this.plans == null) {
            this.plans = derivePlans();
            // Stale fixtures of binds replaced by a re-bind (controller moved because the base floor
            // changed) join the removal phase before any new fixture is placed.
            for (final StackPlan plan : this.plans) {
                final ElevatorBind existing = findByColumn(plan.column);
                if (existing != null && !existing.controllerPos().equals(plan.controllerPos)) {
                    this.removals.add(existing.controllerPos());
                    this.removals.addAll(existing.calls());
                }
            }
            dedupInPlace(this.removals);
        }
        // Phase 1: removals (budgeted, pause-on-unloaded, landmark-protected positions skipped).
        final List<AABB> landmarkHulls = MapgenSavedData.get(this.level).allLandmarkHulls();
        while (budget > 0 && this.removeIndex < this.removals.size()) {
            final BlockPos p = this.removals.get(this.removeIndex);
            if (!this.level.isLoaded(p)) {
                return budget; // paused until loaded — never silently skip
            }
            if (!TemplatePlacer.insideLandmarkHull(p, landmarkHulls)) {
                final BlockState cur = this.level.getBlockState(p);
                if (cur.is(ElevatorRegistry.CONTROLLER_BLOCK.get()) || cur.is(ElevatorRegistry.CALL_BLOCK.get())) {
                    this.level.setBlock(p, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
                    budget--;
                }
            }
            this.removeIndex++;
        }
        if (this.removeIndex < this.removals.size()) {
            return budget;
        }
        if (!this.unbindDeregistered) {
            this.unbindDeregistered = true;
            if (!this.unbind.isEmpty()) {
                MapgenSavedData.get(this.level).removeElevatorBinds(this.mapId, this.unbind);
            }
        }
        // Phase 2: apply plans (budgeted, idempotent per step).
        while (budget > 0 && this.planIndex < this.plans.size()) {
            final StackPlan plan = this.plans.get(this.planIndex);
            if (plan.skipped) {
                this.planIndex++;
                continue;
            }
            final int before = budget;
            budget = processPlan(plan, budget, landmarkHulls);
            if (plan.skipped || plan.step > plan.calls.size() + 1) {
                this.planIndex++;
            } else if (budget == before) {
                return budget; // paused on an unloaded chunk
            }
        }
        if (this.planIndex >= this.plans.size()) {
            this.done = true;
        }
        return budget;
    }

    // ------------------------------------------------------------------
    // Plan derivation (deterministic, live registry)
    // ------------------------------------------------------------------

    private List<StackPlan> derivePlans() {
        final MapgenSavedData data = MapgenSavedData.get(this.level);
        final Map<String, MapTemplate> templates = loadTemplates(data.placedNodes(this.mapId));
        final Map<ElevatorLogic.Column, List<PlacedNode>> stacks =
                ElevatorLogic.groupShaftStacks(data.placedNodes(this.mapId), templates);
        final List<AABB> landmarkHulls = data.allLandmarkHulls();
        final List<StackPlan> out = new ArrayList<>();
        for (final Map.Entry<ElevatorLogic.Column, List<PlacedNode>> e : stacks.entrySet()) {
            final ElevatorLogic.Column column = e.getKey();
            final List<Integer> floors = ElevatorLogic.deriveFloors(e.getValue(), templates);
            if (floors.size() < 2) {
                continue; // not a usable elevator (single stop / no exits)
            }
            final BlockPos controllerPos = new BlockPos(
                    Mth.floor(column.centerX()), floors.get(0) - 1, Mth.floor(column.centerZ()));
            if (TemplatePlacer.insideLandmarkHull(controllerPos, landmarkHulls)) {
                continue; // landmark protection: never bury / replace landmark content
            }
            final List<CallPlan> calls = deriveCalls(this.level, e.getValue(), templates, landmarkHulls);
            out.add(new StackPlan(column, floors, controllerPos, calls));
        }
        return out;
    }

    /**
     * Per-floor call points: one block OUTSIDE the shaft at each docked side exit (room side, feet
     * level; one above when occupied). No-collision button — never blocks the doorway. Positions
     * inside landmark hulls are skipped; duplicates deduped in deterministic connector order.
     */
    static List<CallPlan> deriveCalls(final ServerLevel level, final List<PlacedNode> stack,
                                      final Map<String, MapTemplate> templates, final List<AABB> landmarkHulls) {
        final Set<BlockPos> seen = new LinkedHashSet<>();
        final List<CallPlan> out = new ArrayList<>();
        for (final PlacedNode node : stack) {
            final MapTemplate tpl = templates.get(node.templateId);
            if (tpl == null) {
                continue;
            }
            final List<TemplateConnector> conns = tpl.connectors();
            for (int i = 0; i < conns.size() && out.size() < ElevatorBind.MAX_CALLS; i++) {
                final TemplateConnector c = conns.get(i);
                if (ConnectorMatcher.isVerticalType(c.type())) {
                    continue;
                }
                final Direction dir = MapPlanner.connectorWorldDir(node, c);
                if (dir.getAxis() == Direction.Axis.Y) {
                    continue;
                }
                if (i < node.connectorUsed.size() && !node.connectorUsed.get(i)) {
                    continue; // sealed exit — no call point
                }
                final Vec3 mouth = MapPlanner.connectorWorldPos(node, tpl, c);
                final int floorY = Mth.floor(mouth.y - 0.5d);
                final BlockPos mouthBlock = BlockPos.containing(mouth);
                BlockPos candidate = mouthBlock.relative(dir);
                if (!placeableCall(level, candidate)) {
                    candidate = candidate.above();
                    if (!placeableCall(level, candidate)) {
                        continue;
                    }
                }
                if (TemplatePlacer.insideLandmarkHull(candidate, landmarkHulls) || !seen.add(candidate)) {
                    continue;
                }
                out.add(new CallPlan(candidate, floorY));
            }
        }
        return out;
    }

    private static boolean placeableCall(final ServerLevel level, final BlockPos p) {
        if (!level.isLoaded(p)) {
            return false;
        }
        final BlockState cur = level.getBlockState(p);
        return cur.isAir() || cur.canBeReplaced() || cur.is(ElevatorRegistry.CALL_BLOCK.get());
    }

    /** Empty work unit for the synchronous manual-bind path (no unbind/removal phases). */
    static ElevatorWork manual(final ServerLevel level, final String mapId) {
        return new ElevatorWork(level, mapId, new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
    }

    // ------------------------------------------------------------------
    // Plan application (shared by the job and the synchronous manual bind)
    // ------------------------------------------------------------------

    /**
     * Advances one plan by budgeted steps: 0 = controller, 1..N = call points, N+1 = registry upsert.
     * Idempotent — re-running a completed step is a no-op (existing controller/calls are kept, an
     * unchanged BE configuration preserves the live cabin state). Returns the remaining budget.
     */
    int processPlan(final StackPlan plan, int budget, final List<AABB> landmarkHulls) {
        while (budget > 0 && plan.step <= plan.calls.size() + 1) {
            if (plan.step == 0) {
                if (!this.level.isLoaded(plan.controllerPos)) {
                    return budget; // paused
                }
                if (TemplatePlacer.insideLandmarkHull(plan.controllerPos, landmarkHulls)) {
                    plan.skipped = true;
                    return budget;
                }
                final BlockState cur = this.level.getBlockState(plan.controllerPos);
                if (!cur.is(ElevatorRegistry.CONTROLLER_BLOCK.get())) {
                    this.level.setBlock(plan.controllerPos,
                            ElevatorRegistry.CONTROLLER_BLOCK.get().defaultBlockState(), Block.UPDATE_ALL);
                    budget--;
                }
                if (this.level.getBlockEntity(plan.controllerPos) instanceof ElevatorControllerBlockEntity be) {
                    be.configure(plan.column, plan.floors);
                }
                plan.step++;
            } else if (plan.step <= plan.calls.size()) {
                final CallPlan call = plan.calls.get(plan.step - 1);
                if (!this.level.isLoaded(call.pos())) {
                    return budget; // paused
                }
                final BlockState cur = this.level.getBlockState(call.pos());
                if (cur.is(ElevatorRegistry.CALL_BLOCK.get())) {
                    if (this.level.getBlockEntity(call.pos()) instanceof ElevatorCallBlockEntity be) {
                        be.setLink(plan.controllerPos, call.floorY());
                    }
                } else if (cur.isAir() || cur.canBeReplaced()) {
                    this.level.setBlock(call.pos(), ElevatorRegistry.CALL_BLOCK.get().defaultBlockState(),
                            Block.UPDATE_ALL);
                    if (this.level.getBlockEntity(call.pos()) instanceof ElevatorCallBlockEntity be) {
                        be.setLink(plan.controllerPos, call.floorY());
                    }
                    budget--;
                } // occupied by solid content: skip this call point (GUI can still call the floor)
                plan.step++;
            } else {
                final List<BlockPos> callPositions = new ArrayList<>(plan.calls.size());
                for (final CallPlan call : plan.calls) {
                    if (this.level.getBlockState(call.pos()).is(ElevatorRegistry.CALL_BLOCK.get())) {
                        callPositions.add(call.pos());
                    }
                }
                final ElevatorBind bind = new ElevatorBind(plan.controllerPos, plan.column, plan.floors, callPositions);
                MapgenSavedData.get(this.level).upsertElevatorBind(this.mapId, bind);
                plan.step++;
            }
        }
        return budget;
    }

    /** Synchronous single-plan application for the manual bind command (bounded: ≤ calls+2 ops). */
    void applyNow(final StackPlan plan) {
        final List<AABB> landmarkHulls = MapgenSavedData.get(this.level).allLandmarkHulls();
        processPlan(plan, ElevatorBind.MAX_CALLS + 8, landmarkHulls);
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    @Nullable
    private ElevatorBind findByColumn(final ElevatorLogic.Column column) {
        for (final ElevatorBind bind : MapgenSavedData.get(this.level).elevatorBinds(this.mapId)) {
            if (bind.column().equals(column)) {
                return bind;
            }
        }
        return null;
    }

    private Map<String, MapTemplate> loadTemplates(final List<PlacedNode> nodes) {
        final TemplateLibrary lib = TemplateLibrary.get(this.level.getServer());
        for (final PlacedNode node : nodes) {
            if (node.elevatorShaft && !this.tplCache.containsKey(node.templateId)) {
                this.tplCache.put(node.templateId, lib.loadTemplate(node.templateId));
            }
        }
        return this.tplCache;
    }

    static AABB columnVolume(final ElevatorBind bind) {
        final List<Integer> floors = bind.floors();
        final double minY = floors.isEmpty() ? bind.controllerPos().getY() - 1 : floors.get(0) - 2;
        final double maxY = floors.isEmpty() ? bind.controllerPos().getY() + 2
                : floors.get(floors.size() - 1) + 2;
        return bind.column().volume(minY, maxY);
    }

    private static boolean intersectsAny(final AABB volume, final List<AABB> hulls) {
        for (final AABB h : hulls) {
            if (volume.intersects(h)) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsAny(final List<AABB> hulls, final BlockPos p) {
        return TemplatePlacer.insideLandmarkHull(p, hulls);
    }

    private static List<BlockPos> dedupPositions(final List<BlockPos> in) {
        return new ArrayList<>(new LinkedHashSet<>(in));
    }

    private static void dedupInPlace(final List<BlockPos> list) {
        final Set<BlockPos> seen = new LinkedHashSet<>(list);
        list.clear();
        list.addAll(seen);
    }

    /** Manual-bind world scan: standable levels + side-exit levels in a column (see ElevatorBinder). */
    static List<Integer> scanFloors(final ServerLevel level, final BlockPos pos) {
        final int x = pos.getX();
        final int z = pos.getZ();
        final int lo = Math.max(level.getMinBuildHeight(), pos.getY() - ElevatorLogic.MANUAL_SCAN_RADIUS);
        final int hi = Math.min(level.getMaxBuildHeight() - 1, pos.getY() + ElevatorLogic.MANUAL_SCAN_RADIUS);
        final Set<Integer> raw = new java.util.TreeSet<>();
        final BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        for (int y = lo; y <= hi; y++) {
            cursor.set(x, y, z);
            if (!level.isLoaded(cursor) || !passable(level.getBlockState(cursor))) {
                continue;
            }
            cursor.set(x, y - 1, z);
            if (level.isLoaded(cursor) && level.getBlockState(cursor).blocksMotion()) {
                raw.add(y); // standable level inside the column
                continue;
            }
            for (final Direction dir : Direction.Plane.HORIZONTAL) {
                cursor.set(x + dir.getStepX(), y, z + dir.getStepZ());
                if (!level.isLoaded(cursor) || !passable(level.getBlockState(cursor))) {
                    continue;
                }
                cursor.set(x + dir.getStepX(), y - 1, z + dir.getStepZ());
                if (level.isLoaded(cursor) && level.getBlockState(cursor).blocksMotion()) {
                    raw.add(y); // side exit onto a solid floor
                    break;
                }
            }
        }
        return ElevatorLogic.normalizeFloors(raw, lo, hi);
    }

    private static boolean passable(final BlockState state) {
        return state.isAir() || !state.blocksMotion();
    }
}