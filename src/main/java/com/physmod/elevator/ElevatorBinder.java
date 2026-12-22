package com.physmod.elevator;

import com.physmod.config.PhysModServerConfig;
import com.physmod.mapgen.data.MapProject;
import com.physmod.mapgen.data.MapgenSavedData;
import com.physmod.mapgen.data.TemplateLibrary;
import com.physmod.mapgen.model.MapTemplate;
import com.physmod.mapgen.model.PlacedNode;
import com.physmod.mapgen.place.TemplatePlacer;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.AABB;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Native-elevator binding facade (B3/B4, batch-2), server-thread only:
 * <ul>
 *   <li>{@link #requestBind} — mapgen auto-bind hook: enqueues the tick-spread (re)bind job after a
 *       shaft placement/clear (unique ticket key, pause-on-unloaded, landmark-masked).</li>
 *   <li>{@link #bindManual} / {@link #unbindManual} — {@code /fm mapgen elevator bind/unbind <pos>}
 *       for user-built shafts too: graph-derived floors when the column belongs to placed shaft
 *       nodes, otherwise a deterministic world scan (standable + side-exit levels).</li>
 *   <li>{@link #onControllerRemoved} — breaking the controller discards the cabin, removes its call
 *       points and deregisters the bind.</li>
 * </ul>
 *
 * <p>No RNG anywhere: floor derivation, column grouping and fixture positions are pure functions of
 * the placed-node registry / world state, so regen re-binds are idempotent.
 */
public final class ElevatorBinder {

    /** Manual-bind outcome for command feedback. */
    public enum BindStatus { BOUND, DISABLED, NO_FLOORS, PROTECTED, UNLOADED, CAP }

    public record BindOutcome(BindStatus status, @Nullable BlockPos controllerPos, List<Integer> floors) {
        static BindOutcome of(final BindStatus status) {
            return new BindOutcome(status, null, List.of());
        }
    }

    private ElevatorBinder() {
    }

    /**
     * Auto-bind hook (called from the placer on the server tick after a recorded native-shaft
     * placement or clear). The job coalesces per dimension+map while queued and always re-derives
     * from the LIVE registry when it runs, so rapid regen chains converge to the final state.
     */
    public static void requestBind(final ServerLevel level, final String mapId) {
        TemplatePlacer.enqueueElevatorJob(level, mapId, List.of());
    }

    // ------------------------------------------------------------------
    // Manual bind / unbind (commands)
    // ------------------------------------------------------------------

    /**
     * Binds an elevator at {@code pos} (any block of the shaft column). Prefers the placed-node graph
     * (generated shafts); falls back to a deterministic world scan for user-built shafts (1×1 column).
     * Synchronous but bounded (≤ {@link ElevatorBind#MAX_CALLS} + 2 block ops); respects the landmark
     * place-mask and the registry cap.
     */
    public static BindOutcome bindManual(final ServerLevel level, final String mapId, final BlockPos pos) {
        if (!PhysModServerConfig.isMapgenEnabled() || !PhysModServerConfig.isMapgenNativeElevators()) {
            return BindOutcome.of(BindStatus.DISABLED);
        }
        final MapgenSavedData data = MapgenSavedData.get(level);
        final MapProject project = data.project(mapId);
        if (project == null) {
            return BindOutcome.of(BindStatus.NO_FLOORS);
        }
        // 1) Graph-first: a placed shaft stack whose column contains the bind position.
        final Map<String, MapTemplate> templates = loadShaftTemplates(level, data.placedNodes(mapId));
        final Map<ElevatorLogic.Column, List<PlacedNode>> stacks =
                ElevatorLogic.groupShaftStacks(data.placedNodes(mapId), templates);
        ElevatorLogic.Column column = null;
        List<Integer> floors = List.of();
        List<PlacedNode> stack = null;
        for (final Map.Entry<ElevatorLogic.Column, List<PlacedNode>> e : stacks.entrySet()) {
            if (e.getKey().containsXZ(pos.getX(), pos.getZ())) {
                column = e.getKey();
                stack = e.getValue();
                break; // deterministic: first column in registry order
            }
        }
        if (column != null) {
            floors = ElevatorLogic.deriveFloors(stack, templates);
        } else {
            // 2) User-built shaft: scan the 1×1 column around the bind position.
            column = new ElevatorLogic.Column(pos.getX(), pos.getZ(), 1, 1);
            floors = ElevatorWork.scanFloors(level, pos);
        }
        if (floors.size() < 2) {
            return BindOutcome.of(BindStatus.NO_FLOORS);
        }
        // 3) Controller position: keep a user-placed controller block, else the shaft base slab.
        final BlockPos controllerPos = level.getBlockState(pos).is(ElevatorRegistry.CONTROLLER_BLOCK.get())
                ? pos.immutable()
                : new BlockPos(Mth.floor(column.centerX()), floors.get(0) - 1, Mth.floor(column.centerZ()));
        if (!level.isLoaded(controllerPos)) {
            return BindOutcome.of(BindStatus.UNLOADED);
        }
        final List<AABB> landmarkHulls = data.allLandmarkHulls();
        if (TemplatePlacer.insideLandmarkHull(controllerPos, landmarkHulls)) {
            return BindOutcome.of(BindStatus.PROTECTED);
        }
        final ElevatorBind existing = findBind(data, mapId, controllerPos, column);
        if (existing == null && project.elevators().size() >= MapProject.MAX_ELEVATORS) {
            return BindOutcome.of(BindStatus.CAP);
        }
        // 4) Apply (bounded, idempotent) — controller + calls + registry; cabin spawns on BE tick.
        final List<ElevatorWork.CallPlan> calls;
        if (stack != null) {
            calls = ElevatorWork.deriveCalls(level, stack, templates, landmarkHulls);
        } else {
            // User-built shaft: no connector graph — place one call point per floor at the first
            // placeable adjacent block (deterministic E/W/S/N order), so every floor can call.
            calls = new ArrayList<>();
            for (final int floorY : floors) {
                for (final net.minecraft.core.Direction dir : net.minecraft.core.Direction.Plane.HORIZONTAL) {
                    final BlockPos c = new BlockPos(pos.getX() + dir.getStepX(), floorY, pos.getZ() + dir.getStepZ());
                    if (!level.isLoaded(c) || TemplatePlacer.insideLandmarkHull(c, landmarkHulls)) {
                        continue;
                    }
                    final var cur = level.getBlockState(c);
                    if (cur.isAir() || cur.canBeReplaced() || cur.is(ElevatorRegistry.CALL_BLOCK.get())) {
                        calls.add(new ElevatorWork.CallPlan(c, floorY));
                        break;
                    }
                }
            }
        }
        final ElevatorWork.StackPlan plan = new ElevatorWork.StackPlan(column, floors, controllerPos, calls);
        final ElevatorWork work = ElevatorWork.manual(level, mapId);
        work.applyNow(plan);
        if (plan.skipped) {
            return BindOutcome.of(BindStatus.PROTECTED);
        }
        return new BindOutcome(BindStatus.BOUND, controllerPos, floors);
    }

    /**
     * Unbinds the elevator at {@code pos} (controller position or any block of its column): discards
     * the cabin, removes controller + call fixtures and deregisters the bind. Returns 1 when removed,
     * 0 when no bind matches, -1 when a fixture chunk is unloaded (nothing is touched in that case).
     */
    public static int unbindManual(final ServerLevel level, final String mapId, final BlockPos pos) {
        final MapgenSavedData data = MapgenSavedData.get(level);
        final ElevatorBind bind = findBind(data, mapId, pos, null);
        if (bind == null) {
            return 0;
        }
        final List<BlockPos> fixtures = new ArrayList<>();
        fixtures.add(bind.controllerPos());
        fixtures.addAll(bind.calls());
        for (final BlockPos p : fixtures) {
            if (!level.isLoaded(p)) {
                return -1;
            }
        }
        discardCabins(level, bind.column(),
                bind.floors().isEmpty() ? bind.controllerPos().getY() - 1 : bind.floors().get(0) - 2,
                bind.floors().isEmpty() ? bind.controllerPos().getY() + 2
                        : bind.floors().get(bind.floors().size() - 1) + 2);
        for (final BlockPos p : fixtures) {
            final var cur = level.getBlockState(p);
            if (cur.is(ElevatorRegistry.CONTROLLER_BLOCK.get()) || cur.is(ElevatorRegistry.CALL_BLOCK.get())) {
                level.setBlock(p, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
            }
        }
        data.removeElevatorBinds(mapId, List.of(bind));
        return 1;
    }

    /**
     * Controller broken / replaced (block {@code onRemove}, server): discard the cabin, remove the
     * bind's call points and deregister. The BE is still readable at this point (vanilla removes it
     * after {@code onRemove}).
     */
    public static void onControllerRemoved(final ServerLevel level, final BlockPos pos) {
        ElevatorLogic.Column column = new ElevatorLogic.Column(pos.getX(), pos.getZ(), 1, 1);
        double minY = pos.getY() - 1.0d;
        double maxY = pos.getY() + 2.0d;
        if (level.getBlockEntity(pos) instanceof ElevatorControllerBlockEntity be) {
            column = be.getColumn();
            if (!be.getFloors().isEmpty()) {
                minY = be.getFloors().get(0) - 2.0d;
                maxY = be.getFloors().get(be.getFloors().size() - 1) + 2.0d;
            }
            if (be.getCabinUuid() != null) {
                final var e = level.getEntity(be.getCabinUuid());
                if (e instanceof ElevatorCabinEntity cabin) {
                    cabin.discard();
                }
            }
        }
        discardCabins(level, column, minY, maxY);
        final MapgenSavedData data = MapgenSavedData.get(level);
        final MapgenSavedData.ElevatorLocation loc = data.findElevatorByController(pos);
        if (loc != null) {
            for (final BlockPos callPos : loc.bind().calls()) {
                if (level.isLoaded(callPos)
                        && level.getBlockState(callPos).is(ElevatorRegistry.CALL_BLOCK.get())) {
                    level.setBlock(callPos, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
                }
            }
            data.removeElevatorBinds(loc.mapId(), List.of(loc.bind()));
        }
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    /** Finds a bind by controller position OR column containment (deterministic registry order). */
    @Nullable
    private static ElevatorBind findBind(final MapgenSavedData data, final String mapId,
                                         final BlockPos pos, @Nullable final ElevatorLogic.Column column) {
        for (final ElevatorBind bind : data.elevatorBinds(mapId)) {
            if (bind.controllerPos().equals(pos)) {
                return bind;
            }
        }
        if (column != null) {
            for (final ElevatorBind bind : data.elevatorBinds(mapId)) {
                if (bind.column().equals(column)) {
                    return bind;
                }
            }
        } else {
            for (final ElevatorBind bind : data.elevatorBinds(mapId)) {
                if (bind.column().containsXZ(pos.getX(), pos.getZ())) {
                    return bind;
                }
            }
        }
        return null;
    }

    private static Map<String, MapTemplate> loadShaftTemplates(final ServerLevel level,
                                                               final List<PlacedNode> nodes) {
        final TemplateLibrary lib = TemplateLibrary.get(level.getServer());
        final Map<String, MapTemplate> out = new HashMap<>();
        for (final PlacedNode node : nodes) {
            if (node.elevatorShaft && !out.containsKey(node.templateId)) {
                out.put(node.templateId, lib.loadTemplate(node.templateId));
            }
        }
        return out;
    }

    /** Discards every cabin entity inside the column volume (bounded scan; unbind/orphan cleanup). */
    static void discardCabins(final ServerLevel level, final ElevatorLogic.Column column,
                              final double minY, final double maxY) {
        final AABB volume = column.volume(minY, maxY);
        for (final ElevatorCabinEntity cabin : level.getEntitiesOfClass(ElevatorCabinEntity.class, volume)) {
            cabin.discard();
        }
    }
}