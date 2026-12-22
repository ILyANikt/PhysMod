package com.physmod.elevator;

import com.physmod.mapgen.data.MapProject;
import com.physmod.mapgen.data.MapgenSavedData;
import com.physmod.mapgen.gen.ConnectorMatcher;
import com.physmod.mapgen.gen.MapPlanner;
import com.physmod.mapgen.model.MapTemplate;
import com.physmod.mapgen.model.PlacedNode;
import com.physmod.mapgen.model.TemplateConnector;
import com.physmod.mapgen.model.TemplateRole;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Vec3i;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.phys.AABB;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Standalone HEADLESS regression test for the native elevator (batch-2 PART B).
 *
 * <p>Run: {@code java -cp <test runtime classpath> com.physmod.elevator.ElevatorTest}
 * (no Minecraft launch / ServerLevel). Mirrors the MapgenFidelityTest harness pattern; exits non-zero
 * on any failed assertion.
 *
 * <ul>
 *   <li>T1: floor-list derivation from a synthetic shaft chain — ordered, deduped, spacing-filtered,
 *       sealed exits excluded, base stop included, single-stop shafts rejected.</li>
 *   <li>T2: call targeting selects the correct floor (nearest, deterministic tie-break).</li>
 *   <li>T3: cabin motion math reaches the target Y without overshoot (both directions, NaN-safe).</li>
 *   <li>T4: NBT round-trip of the bind record + map elevator registry; legacy-absent-safe; caps;
 *       idempotent upsert; identity removal; MapgenSavedData load/save round-trip.</li>
 *   <li>T5: elevator_shaft docks Y-only, same-zone, never stairwell; vertical-locked family; role alias.</li>
 *   <li>T6: regen re-bind idempotence — repeated derivation is byte-identical and deterministic.</li>
 * </ul>
 */
public final class ElevatorTest {

    private static int failures = 0;
    private static int checks = 0;

    public static void main(String[] args) {
        t1Floors();
        t2CallTargeting();
        t3Motion();
        t4Nbt();
        t5Docking();
        t6Idempotence();
        bootstrapProbe();
        System.out.println();
        System.out.println("ElevatorTest: " + checks + " checks, " + failures + " failures");
        if (failures > 0) {
            System.out.println("RESULT: FAIL");
            System.exit(1);
        }
        System.out.println("RESULT: PASS");
    }

    // ------------------------------------------------------------------
    // Synthetic shaft chain: 3×5×3 sections, UP/DOWN elevator_shaft + EAST room_door exit
    // ------------------------------------------------------------------

    /** One shaft section: root (1,0,1); DOWN rel (0,-0.5,0), UP rel (0,4.5,0), EAST exit rel (1.5,1,0). */
    private static MapTemplate shaftTemplate(final String id, final boolean withExit) {
        final MapTemplate tpl = new MapTemplate(id).role(TemplateRole.SHAFT).zoneGroup("core");
        tpl.size(new Vec3i(3, 5, 3));
        tpl.rootOffset(new BlockPos(1, 0, 1));
        tpl.addBoundsBox(new AABB(0, 0, 0, 3, 5, 3));
        tpl.addConnector(new TemplateConnector(0.0, -0.5, 0.0, Direction.DOWN, "elevator_shaft", "core", 0, null));
        tpl.addConnector(new TemplateConnector(0.0, 4.5, 0.0, Direction.UP, "elevator_shaft", "core", 0, null));
        if (withExit) {
            tpl.addConnector(new TemplateConnector(1.5, 1.0, 0.0, Direction.EAST, "room_door", "core", 0, null));
        }
        return tpl;
    }

    private static PlacedNode shaftNode(final int index, final String id, final BlockPos pos, final int connCount,
                                        final boolean exitUsed) {
        final PlacedNode node = new PlacedNode(index, id, pos, Rotation.NONE, Mirror.NONE, "core",
                TemplateRole.SHAFT, false);
        node.bounds.add(new AABB(0, 0, 0, 3, 5, 3).move(pos));
        node.elevatorShaft = true;
        for (int i = 0; i < connCount; i++) {
            // connectors 0/1 = chain links (docked); connector 2 = side exit (usage parametrized)
            node.connectorUsed.add(i < 2 || exitUsed);
        }
        return node;
    }

    private static Map<String, MapTemplate> templates(final MapTemplate... tpls) {
        final Map<String, MapTemplate> map = new HashMap<>();
        for (final MapTemplate tpl : tpls) {
            map.put(tpl.id(), tpl);
        }
        return map;
    }

    // ------------------------------------------------------------------
    // T1 — floor derivation
    // ------------------------------------------------------------------

    private static void t1Floors() {
        final MapTemplate tpl = shaftTemplate("shaft", true);
        final Map<String, MapTemplate> tpls = templates(tpl);
        final BlockPos base = new BlockPos(100, 64, -200);
        final List<PlacedNode> stack = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            stack.add(shaftNode(i, "shaft", base.offset(0, 5 * i, 0), 3, true));
        }
        final List<Integer> floors = ElevatorLogic.deriveFloors(stack, tpls);
        check("T1 three floors derived", floors.size() == 3);
        check("T1 ordered ascending", floors.equals(List.of(65, 70, 75)));
        check("T1 base stop included (65)", floors.contains(65));

        // Sealed exit: only the base stop remains -> fewer than 2 -> no elevator.
        final List<PlacedNode> sealed = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            sealed.add(shaftNode(i, "shaft", base.offset(0, 5 * i, 0), 3, false));
        }
        check("T1 sealed exits yield no elevator", ElevatorLogic.deriveFloors(sealed, tpls).isEmpty());

        // Single section -> single stop -> no elevator.
        check("T1 single section rejected",
                ElevatorLogic.deriveFloors(List.of(stack.get(0)), tpls).isEmpty());

        // Spacing filter: exits at 65, 66, 70 -> 66 dropped (lower stop wins).
        final List<Integer> normalized = ElevatorLogic.normalizeFloors(List.of(70, 65, 66, 65), 60, 80);
        check("T1 spacing filter keeps lower stop", normalized.equals(List.of(65, 70)));

        // Dedup + ordering from unsorted input with duplicates.
        final List<Integer> dedup = ElevatorLogic.normalizeFloors(List.of(75, 65, 70, 65, 75), 60, 80);
        check("T1 dedup + sort", dedup.equals(List.of(65, 70, 75)));

        // Ceiling clamp: a stop above maxY-2 is dropped.
        final List<Integer> clamped = ElevatorLogic.normalizeFloors(List.of(65, 70, 78), 65, 77);
        check("T1 ceiling clamp", clamped.equals(List.of(65, 70)));

        // Column grouping: same footprint stacks together, different XZ separates.
        final List<PlacedNode> twoStacks = new ArrayList<>(stack);
        twoStacks.add(shaftNode(9, "shaft", new BlockPos(200, 64, -200), 3, true));
        final Map<ElevatorLogic.Column, List<PlacedNode>> groups = ElevatorLogic.groupShaftStacks(twoStacks, tpls);
        check("T1 two columns grouped separately", groups.size() == 2);
        check("T1 first column keeps 3 nodes", groups.values().iterator().next().size() == 3);

        // Non-shaft nodes are ignored by grouping (template WITHOUT elevator_shaft connectors).
        final MapTemplate roomTpl = new MapTemplate("room").role(TemplateRole.ROOM);
        roomTpl.size(new Vec3i(3, 5, 3));
        roomTpl.addBoundsBox(new AABB(0, 0, 0, 3, 5, 3));
        roomTpl.addConnector(new TemplateConnector(1.5, 1, 0, Direction.EAST, "room_door", "core", 0, null));
        final PlacedNode room = new PlacedNode(99, "room", base, Rotation.NONE, Mirror.NONE, "core",
                TemplateRole.ROOM, false);
        room.bounds.add(new AABB(0, 0, 0, 3, 5, 3).move(base));
        check("T1 non-shaft node ignored",
                ElevatorLogic.groupShaftStacks(List.of(room), templates(roomTpl)).isEmpty());
    }

    // ------------------------------------------------------------------
    // T2 — call targeting
    // ------------------------------------------------------------------

    private static void t2CallTargeting() {
        final List<Integer> floors = List.of(65, 70, 75);
        check("T2 exact floor", ElevatorLogic.nearestFloorIndex(floors, 70.0) == 1);
        check("T2 nearest above", ElevatorLogic.nearestFloorIndex(floors, 70.2) == 1);
        check("T2 nearest below", ElevatorLogic.nearestFloorIndex(floors, 69.8) == 1);
        check("T2 tie resolves lower", ElevatorLogic.nearestFloorIndex(floors, 67.5) == 0);
        check("T2 top clamp", ElevatorLogic.nearestFloorIndex(floors, 999.0) == 2);
        check("T2 bottom clamp", ElevatorLogic.nearestFloorIndex(floors, -999.0) == 0);
        check("T2 empty -> -1", ElevatorLogic.nearestFloorIndex(List.of(), 70.0) == -1);
        check("T2 NaN -> -1", ElevatorLogic.nearestFloorIndex(floors, Double.NaN) == -1);
        check("T2 clamp index", ElevatorLogic.clampFloorIndex(floors, 99) == 2);
        check("T2 clamp negative", ElevatorLogic.clampFloorIndex(floors, -5) == 0);
        check("T2 cabin Y for floor", Math.abs(ElevatorLogic.cabinYForFloor(70) - 69.8) < 1.0e-9);
    }

    // ------------------------------------------------------------------
    // T3 — cabin motion (no overshoot)
    // ------------------------------------------------------------------

    private static void t3Motion() {
        final double speed = ElevatorLogic.SPEED;
        // Ascending: 64.8 -> 74.8 in 0.25 steps, exact arrival, never above target.
        double y = 64.8;
        int steps = 0;
        while (y < 74.8 && steps < 1000) {
            final double next = ElevatorLogic.stepY(y, 74.8, speed);
            check("T3 ascend no overshoot step " + steps, next <= 74.8 + 1.0e-9 && next >= y);
            y = next;
            steps++;
        }
        check("T3 ascend exact arrival", y == 74.8);
        check("T3 ascend 40 steps (10 blocks / 0.25)", steps == 40);
        // Descending.
        y = 74.8;
        steps = 0;
        while (y > 64.8 && steps < 1000) {
            final double next = ElevatorLogic.stepY(y, 64.8, speed);
            check("T3 descend no overshoot step " + steps, next >= 64.8 - 1.0e-9 && next <= y);
            y = next;
            steps++;
        }
        check("T3 descend exact arrival", y == 64.8);
        // Fractional remainder lands exactly.
        check("T3 fractional arrival", ElevatorLogic.stepY(64.9, 65.0, speed) == 65.0);
        // Already at target.
        check("T3 idle stays", ElevatorLogic.stepY(70.0, 70.0, speed) == 70.0);
        // NaN/Inf neutralized.
        check("T3 NaN target neutralized", ElevatorLogic.stepY(70.0, Double.NaN, speed) == 70.0);
        check("T3 Inf target neutralized", ElevatorLogic.stepY(70.0, Double.POSITIVE_INFINITY, speed) == 70.0);
        check("T3 NaN current neutralized", ElevatorLogic.stepY(Double.NaN, 70.0, speed) == 0.0);
        check("T3 zero speed stays", ElevatorLogic.stepY(70.0, 75.0, 0.0) == 70.0);
    }

    // ------------------------------------------------------------------
    // T4 — NBT round-trip + registry (legacy-absent-safe)
    // ------------------------------------------------------------------

    private static void t4Nbt() {
        final ElevatorLogic.Column column = new ElevatorLogic.Column(100, -200, 3, 3);
        final ElevatorBind bind = new ElevatorBind(new BlockPos(101, 64, -199), column,
                List.of(65, 70, 75), List.of(new BlockPos(104, 65, -199), new BlockPos(104, 70, -199)));
        final ElevatorBind restored = ElevatorBind.fromTag(bind.toTag());
        check("T4 bind round-trip controller", restored.controllerPos().equals(bind.controllerPos()));
        check("T4 bind round-trip column", restored.column().equals(column));
        check("T4 bind round-trip floors", restored.floors().equals(bind.floors()));
        check("T4 bind round-trip calls", restored.calls().equals(bind.calls()));
        check("T4 bind sameState", restored.sameState(bind));
        // Legacy-absent: empty tag -> sane defaults, no floors.
        final ElevatorBind legacy = ElevatorBind.fromTag(new CompoundTag());
        check("T4 legacy bind empty floors", legacy.floors().isEmpty());
        check("T4 legacy bind default column >= 1", legacy.column().sizeX() >= 1 && legacy.column().sizeZ() >= 1);

        // MapProject registry: upsert / idempotence / replace-by-column / identity removal / cap.
        final MapProject project = new MapProject();
        check("T4 registry starts empty", project.elevators().isEmpty());
        check("T4 upsert adds", project.upsertElevator(bind));
        check("T4 idempotent upsert reports no change", !project.upsertElevator(bind));
        check("T4 registry size 1", project.elevators().size() == 1);
        final ElevatorBind moved = new ElevatorBind(new BlockPos(101, 63, -199), column,
                List.of(64, 70, 75), List.of());
        check("T4 replace by column", project.upsertElevator(moved));
        check("T4 replace keeps size 1", project.elevators().size() == 1);
        check("T4 replace updates controller", project.elevators().get(0).controllerPos().equals(moved.controllerPos()));
        check("T4 identity removal", project.removeElevators(List.of(moved)) == 1);
        check("T4 removal of foreign record is no-op", project.removeElevators(List.of(bind)) == 0);
        // Project NBT round-trip with elevators.
        project.upsertElevator(bind);
        final MapProject project2 = MapProject.fromTag(project.toTag());
        check("T4 project round-trip elevators", project2.elevators().size() == 1
                && project2.elevators().get(0).sameState(bind));
        // Legacy project tag (no Elevators key) -> empty registry.
        final CompoundTag legacyTag = new CompoundTag();
        check("T4 legacy project absent-safe", MapProject.fromTag(legacyTag).elevators().isEmpty());
        // Cap.
        final MapProject capped = new MapProject();
        for (int i = 0; i < MapProject.MAX_ELEVATORS; i++) {
            final ElevatorBind b = new ElevatorBind(new BlockPos(i, 64, 0),
                    new ElevatorLogic.Column(i * 4, 0, 3, 3), List.of(65, 70), List.of());
            check("T4 cap fill " + i, capped.upsertElevator(b));
        }
        final ElevatorBind overflow = new ElevatorBind(new BlockPos(9999, 64, 0),
                new ElevatorLogic.Column(9999, 0, 3, 3), List.of(65, 70), List.of());
        check("T4 cap rejects overflow", !capped.upsertElevator(overflow));

        // MapgenSavedData load/save round-trip (multi-map) with an elevator bind.
        final MapgenSavedData data = new MapgenSavedData();
        check("T4 saved-data upsert", data.upsertElevatorBind("default", bind));
        check("T4 saved-data idempotent", !data.upsertElevatorBind("default", bind));
        final CompoundTag saved = data.save(new CompoundTag());
        final MapgenSavedData data2 = MapgenSavedData.load(saved);
        check("T4 saved-data round-trip", data2.elevatorBinds("default").size() == 1
                && data2.elevatorBinds("default").get(0).sameState(bind));
        check("T4 saved-data lookup by controller",
                data2.findElevatorByController(bind.controllerPos()) != null);
        check("T4 saved-data lookup miss", data2.findElevatorByController(new BlockPos(1, 1, 1)) == null);
        check("T4 saved-data removal", data2.removeElevatorBinds("default",
                List.of(data2.elevatorBinds("default").get(0))) == 1);
        // Legacy saved-data (no Projects/Elevators) -> empty registries, default map present.
        final MapgenSavedData legacyData = MapgenSavedData.load(new CompoundTag());
        check("T4 legacy saved-data absent-safe", legacyData.elevatorBinds("default").isEmpty());
    }

    // ------------------------------------------------------------------
    // T5 — elevator_shaft docking rules
    // ------------------------------------------------------------------

    private static void t5Docking() {
        final TemplateConnector up = new TemplateConnector(0, 4.5, 0, Direction.UP, "elevator_shaft", "core", 0, null);
        final TemplateConnector down = new TemplateConnector(0, -0.5, 0, Direction.DOWN, "elevator_shaft", "core", 0, null);
        final TemplateConnector downOtherZone = new TemplateConnector(0, -0.5, 0, Direction.DOWN, "elevator_shaft", "other", 0, null);
        final TemplateConnector stair = new TemplateConnector(0, -0.5, 0, Direction.DOWN, "stairwell", "core", 0, null);
        final TemplateConnector createShaft = new TemplateConnector(0, -0.5, 0, Direction.DOWN, "create_elevator_shaft", "core", 0, null);
        final TemplateConnector door = new TemplateConnector(1.5, 1, 0, Direction.EAST, "room_door", "core", 0, null);

        check("T5 shaft family recognizes elevator_shaft", ConnectorMatcher.isShaft("elevator_shaft"));
        check("T5 vertical type (drives Part-A vertical lock)", ConnectorMatcher.isVerticalType("elevator_shaft"));
        check("T5 native subtype predicate", ConnectorMatcher.isNativeElevatorShaft("elevator_shaft"));
        check("T5 create variant is NOT native", !ConnectorMatcher.isNativeElevatorShaft("create_elevator_shaft"));
        check("T5 KNOWN_TYPES contains elevator_shaft", ConnectorMatcher.KNOWN_TYPES.contains("elevator_shaft"));
        check("T5 role alias elevator_shaft -> SHAFT", TemplateRole.byName("elevator_shaft") == TemplateRole.SHAFT);

        check("T5 UP/DOWN docks", ConnectorMatcher.canDock(Direction.UP, Direction.DOWN, up, down));
        check("T5 horizontal dock refused (Y-only)",
                !ConnectorMatcher.canDock(Direction.EAST, Direction.WEST, up,
                        new TemplateConnector(0, 0, 0, Direction.WEST, "elevator_shaft", "core", 0, null)));
        check("T5 same-direction refused", !ConnectorMatcher.canDock(Direction.UP, Direction.UP, up, down));
        check("T5 cross-zone refused", !ConnectorMatcher.canDock(Direction.UP, Direction.DOWN, up, downOtherZone));
        check("T5 never stairwell", !ConnectorMatcher.canDock(Direction.UP, Direction.DOWN, up, stair));
        check("T5 shaft family docks create variant", ConnectorMatcher.canDock(Direction.UP, Direction.DOWN, up, createShaft));
        check("T5 shaft never door", !ConnectorMatcher.compatible(up, door));
        check("T5 compatible same-zone shafts", ConnectorMatcher.compatible(up, down));

        // MapPlanner bind hook predicate.
        check("T5 planner hook matches native shaft template", MapPlanner.isNativeElevatorShaft(shaftTemplate("s", true)));
        final MapTemplate createOnly = new MapTemplate("c").role(TemplateRole.SHAFT);
        createOnly.addConnector(createShaft);
        check("T5 planner hook ignores create-only template", !MapPlanner.isNativeElevatorShaft(createOnly));
        check("T5 planner hook null-safe", !MapPlanner.isNativeElevatorShaft(null));

        // Socket math: the EAST exit mouth feet level is exactly origin.y + 1 (floor derivation input).
        final MapTemplate tpl = shaftTemplate("s", true);
        final PlacedNode node = shaftNode(0, "s", new BlockPos(100, 64, -200), 3, true);
        final var mouth = MapPlanner.connectorWorldPos(node, tpl, tpl.connectors().get(2));
        check("T5 exit mouth Y", Math.abs(mouth.y - 65.5) < 1.0e-9);
        check("T5 exit mouth feet level", net.minecraft.util.Mth.floor(mouth.y - 0.5) == 65);
        check("T5 chain links vertical", MapPlanner.connectorWorldDir(node, tpl.connectors().get(0)) == Direction.DOWN
                && MapPlanner.connectorWorldDir(node, tpl.connectors().get(1)) == Direction.UP);
    }

    // ------------------------------------------------------------------
    // T6 — regen re-bind idempotence / determinism
    // ------------------------------------------------------------------

    private static void t6Idempotence() {
        final MapTemplate tpl = shaftTemplate("shaft", true);
        final Map<String, MapTemplate> tpls = templates(tpl);
        final BlockPos base = new BlockPos(100, 64, -200);
        final List<PlacedNode> stack = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            stack.add(shaftNode(i, "shaft", base.offset(0, 5 * i, 0), 3, true));
        }
        final List<Integer> first = ElevatorLogic.deriveFloors(stack, tpls);
        for (int run = 0; run < 5; run++) {
            check("T6 re-bind derivation identical run " + run, ElevatorLogic.deriveFloors(stack, tpls).equals(first));
        }
        // Reversed input order yields the same sorted floors (order-independent derivation).
        final List<PlacedNode> reversed = new ArrayList<>(stack);
        java.util.Collections.reverse(reversed);
        check("T6 order-independent floors", ElevatorLogic.deriveFloors(reversed, tpls).equals(first));
        // Bind record built twice from the same derivation is state-identical (registry upsert no-op).
        final ElevatorLogic.Column column = ElevatorLogic.Column.ofHull(stack.get(0).hull());
        final ElevatorBind a = new ElevatorBind(new BlockPos(101, 64, -199), column, first, List.of());
        final ElevatorBind b = new ElevatorBind(new BlockPos(101, 64, -199), column,
                ElevatorLogic.deriveFloors(stack, tpls), List.of());
        check("T6 re-bind record state-identical", a.sameState(b));
        final MapProject project = new MapProject();
        project.upsertElevator(a);
        check("T6 re-bind upsert is no-op", !project.upsertElevator(b));
        // normalizeFloors is idempotent.
        check("T6 normalize idempotent", ElevatorLogic.normalizeFloors(first, 60, 80).equals(first));
    }

    // ------------------------------------------------------------------
    // Bootstrap probe (registries usable for the block-based paths)
    // ------------------------------------------------------------------

    private static void bootstrapProbe() {
        try {
            net.minecraft.SharedConstants.tryDetectVersion();
            try {
                net.minecraft.server.Bootstrap.bootStrap();
            } catch (Throwable late) {
                System.out.println("B: late bootstrap init ignored (" + late.getClass().getSimpleName() + ")");
            }
            check("B iron block state usable (cabin renderer)",
                    net.minecraft.world.level.block.Blocks.IRON_BLOCK.defaultBlockState() != null);
            check("B air state usable (fixture removal)",
                    net.minecraft.world.level.block.Blocks.AIR.defaultBlockState().isAir());
        } catch (Throwable t) {
            System.out.println("B: SKIP (headless registry bootstrap unavailable: " + t + ")");
        }
    }

    // ------------------------------------------------------------------

    private static void check(final String name, final boolean ok) {
        checks++;
        if (!ok) {
            failures++;
            System.out.println("FAIL: " + name);
        }
    }

    private ElevatorTest() {
    }
}