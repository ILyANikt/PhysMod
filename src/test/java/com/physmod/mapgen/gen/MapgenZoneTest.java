package com.physmod.mapgen.gen;

import com.physmod.mapgen.MapgenTransform;
import com.physmod.mapgen.data.MapProject;
import com.physmod.mapgen.data.TemplateLibrary;
import com.physmod.mapgen.model.LandmarkRecord;
import com.physmod.mapgen.model.MapPlan;
import com.physmod.mapgen.model.MapTemplate;
import com.physmod.mapgen.model.MapgenBudgets;
import com.physmod.mapgen.model.PlacedNode;
import com.physmod.mapgen.model.TemplateConnector;
import com.physmod.mapgen.model.TemplateRole;
import com.physmod.mapgen.place.TemplatePlacer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Vec3i;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Standalone HEADLESS regression test for mapgen batch-2 PART A (A1 multi-landmark, A2 coordinate
 * zones, A3 landmark anti-burial place mask, A4 vertical rotation lock).
 *
 * <p>Run: {@code java -cp <test runtime classpath> com.physmod.mapgen.gen.MapgenZoneTest}
 * (no Minecraft launch / ServerLevel; pure server-safe logic only). Exits non-zero on any failed
 * assertion.
 *
 * <ul>
 *   <li>Z1: {@code MapProject.zoneAt} smallest-volume-wins overlap priority + name tie-break,
 *       legacy-absent-safe persistence round-trip, {@code zoneForHull}, caps.</li>
 *   <li>Z2: vertical lock — stairwell/shaft pairs dock at Rotation.NONE/Mirror.NONE for ALL 12 parent
 *       rotation×mirror combos (even with ROLLABLE joint flag); horizontal rollable still tries
 *       rotations beyond NONE (no lock leak); horizontal aligned stays locked to the parent.</li>
 *   <li>Z3: multi-landmark — three distant landmarks yield ONE connected plan via explicit
 *       inter-landmark corridor bridges; deterministic (same seed twice → identical plan NBT);
 *       landmarks do not count against maxRooms.</li>
 *   <li>Z4: place-mask — a PlaceJob batch skips blocks inside landmark hulls (reflection over the
 *       private job; no level needed), a landmark job excludes its own hull, and the shared
 *       {@code insideLandmarkHull} containment matches ClearJob semantics.</li>
 * </ul>
 */
public final class MapgenZoneTest {

    private static int failures = 0;
    private static int checks = 0;

    public static void main(String[] args) throws Exception {
        z1Zones();
        z2VerticalLock();
        z3MultiLandmark();
        z4PlaceMask();
        System.out.println();
        System.out.println("MapgenZoneTest: " + checks + " checks, " + failures + " failures");
        if (failures > 0) {
            System.out.println("RESULT: FAIL");
            System.exit(1);
        }
        System.out.println("RESULT: PASS");
    }

    // ------------------------------------------------------------------
    // Z1 — coordinate zone resolver + persistence
    // ------------------------------------------------------------------

    private static void z1Zones() {
        // Legacy-absent: a project loaded from an empty tag has no zones -> resolver returns "".
        final MapProject legacy = MapProject.fromTag(new CompoundTag());
        check("Z1 legacy zoneAt empty", legacy.zoneAt(new BlockPos(15, 15, 15)).isEmpty());
        check("Z1 legacy zones empty", legacy.zones().isEmpty());

        final MapProject p = new MapProject();
        check("Z1 add outer box", p.addZoneBox("outer", new AABB(0, 0, 0, 100, 100, 100)));
        check("Z1 add inner box", p.addZoneBox("inner", new AABB(10, 10, 10, 20, 20, 20)));
        // Smallest-volume-wins: (15,15,15) is inside both -> inner (1000 vs 1e6).
        check("Z1 smallest-volume-wins", "inner".equals(p.zoneAt(new BlockPos(15, 15, 15))));
        check("Z1 outer-only region", "outer".equals(p.zoneAt(new BlockPos(50, 50, 50))));
        check("Z1 outside all zones", p.zoneAt(new BlockPos(200, 64, 200)).isEmpty());
        // Multi-box zone: a second disjoint box of the same zone still resolves.
        check("Z1 add inner box2", p.addZoneBox("inner", new AABB(200, 0, 200, 210, 10, 210)));
        check("Z1 multi-box resolve", "inner".equals(p.zoneAt(new BlockPos(205, 5, 205))));
        // Equal-volume overlap tie -> lexicographic zone name.
        check("Z1 add tie-a", p.addZoneBox("tie_a", new AABB(300, 0, 300, 310, 10, 310)));
        check("Z1 add tie-b", p.addZoneBox("tie_b", new AABB(300, 0, 300, 310, 10, 310)));
        check("Z1 tie name order", "tie_a".equals(p.zoneAt(new BlockPos(305, 5, 305))));
        // zoneForHull: hull fully inside inner box -> inner; hull spanning most of outer -> outer.
        check("Z1 hull in inner", "inner".equals(p.zoneForHull(new AABB(12, 12, 12, 18, 18, 18))));
        check("Z1 hull in outer", "outer".equals(p.zoneForHull(new AABB(5, 5, 5, 95, 95, 95))));
        check("Z1 hull exactly outer", "outer".equals(p.zoneForHull(new AABB(0, 0, 0, 100, 100, 100))));
        // Whitelist + weights.
        check("Z1 allow tpl", p.allowTemplate("inner", "room_a"));
        check("Z1 whitelist contains", p.allowedTemplates("inner").contains("room_a"));
        check("Z1 allow star clears", p.allowTemplate("inner", "*") && p.allowedTemplates("inner").isEmpty());
        check("Z1 weight set", p.setZoneWeight("inner", "room_a", 2.5));
        check("Z1 weight read", p.zoneWeight("inner", "room_a") != null && p.zoneWeight("inner", "room_a") == 2.5);
        // Persistence round-trip keeps volumes + rules.
        final MapProject q = MapProject.fromTag(p.toTag());
        check("Z1 roundtrip inner", "inner".equals(q.zoneAt(new BlockPos(15, 15, 15))));
        check("Z1 roundtrip outer", "outer".equals(q.zoneAt(new BlockPos(50, 50, 50))));
        check("Z1 roundtrip multi-box", "inner".equals(q.zoneAt(new BlockPos(205, 5, 205))));
        check("Z1 roundtrip weight", q.zoneWeight("inner", "room_a") != null && q.zoneWeight("inner", "room_a") == 2.5);
        check("Z1 roundtrip boxes", q.zoneBoxes("inner").size() == 2);
        // Caps: invalid box / oversized box / box cap.
        check("Z1 reject empty box", !p.addZoneBox("bad", new AABB(0, 0, 0, 0, 0, 0)));
        check("Z1 reject oversized", !p.addZoneBox("bad", new AABB(0, 0, 0, MapProject.MAX_ZONE_AXIS + 1, 10, 10)));
        final MapProject capP = new MapProject();
        boolean capOk = true;
        for (int i = 0; i < MapProject.MAX_ZONE_BOXES; i++) {
            capOk &= capP.addZoneBox("full", new AABB(i * 2, 0, 0, i * 2 + 1, 1, 1));
        }
        check("Z1 box cap reached", capOk && !capP.addZoneBox("full", new AABB(9000, 0, 0, 9001, 1, 1)));
        // Remove: box index, then whole zone.
        check("Z1 remove box", p.removeZone("inner", 0) && p.zoneBoxes("inner").size() == 1);
        check("Z1 remove zone", p.removeZone("inner", -1) && p.zoneBoxes("inner").isEmpty()
                && p.zoneWeight("inner", "room_a") == null);
        System.out.println("Z1 coordinate zones: resolver + persistence + caps verified");
    }

    // ------------------------------------------------------------------
    // Z2 — vertical rotation lock (A4) + horizontal regression
    // ------------------------------------------------------------------

    private static void z2VerticalLock() throws Exception {
        final TemplateLibrary lib = memoryLibrary(List.of());
        final MapgenBudgets budgets = new MapgenBudgets();

        // Vertical templates: 3x4x3, root (1,0,1). Parent UP socket on top layer, child DOWN on bottom.
        // JOINT_ROLLABLE on purpose: the lock must apply regardless of the user joint flag.
        final MapTemplate upTpl = boxTemplate("stair_up", TemplateRole.STAIR, new Vec3i(3, 4, 3), new BlockPos(1, 0, 1),
                new TemplateConnector(0, 3, 0, Direction.UP, "stairwell", "", TemplateConnector.JOINT_ROLLABLE, null));
        final MapTemplate downTpl = boxTemplate("stair_down", TemplateRole.STAIR, new Vec3i(3, 4, 3), new BlockPos(1, 0, 1),
                new TemplateConnector(0, 0, 0, Direction.DOWN, "stairwell", "", TemplateConnector.JOINT_ROLLABLE, null));
        final BlockPos parentPos = new BlockPos(0, 64, 0);
        int verticalCombos = 0;
        for (final Rotation rot : Rotation.values()) {
            for (final Mirror mir : Mirror.values()) {
                final MapPlanner.Ctx c = new MapPlanner.Ctx(lib, budgets, 1234L, null, List.of(), List.of());
                final int idx = c.addNode(upTpl, parentPos, rot, mir, "", false, -1, -1);
                check("Z2 parent added rot=" + rot + " mir=" + mir, idx >= 0);
                final PlacedNode node = c.plan.nodes.get(idx);
                final TemplateConnector a = upTpl.connectors().get(0);
                final Vec3 meet = MapPlanner.connectorWorldPos(node, upTpl, a);
                final Direction dirA = MapPlanner.connectorWorldDir(node, a);
                final int[] placement = c.findPlacement(node, upTpl, a, dirA, meet, downTpl);
                check("Z2 vertical dock found rot=" + rot + " mir=" + mir, placement != null);
                if (placement != null) {
                    check("Z2 vertical Rotation.NONE rot=" + rot + " mir=" + mir, placement[1] == Rotation.NONE.ordinal());
                    check("Z2 vertical Mirror.NONE rot=" + rot + " mir=" + mir, placement[2] == Mirror.NONE.ordinal());
                    check("Z2 vertical stacks above rot=" + rot + " mir=" + mir, placement[4] == 68);
                }
                verticalCombos++;
            }
        }
        check("Z2 all 12 parent combos", verticalCombos == 12);

        // Shaft family: same lock for create_elevator_shaft.
        final MapTemplate shaftUp = boxTemplate("shaft_up", TemplateRole.SHAFT, new Vec3i(3, 4, 3), new BlockPos(1, 0, 1),
                new TemplateConnector(0, 3, 0, Direction.UP, "create_elevator_shaft", "", TemplateConnector.JOINT_ROLLABLE, null));
        final MapTemplate shaftDown = boxTemplate("shaft_down", TemplateRole.SHAFT, new Vec3i(3, 4, 3), new BlockPos(1, 0, 1),
                new TemplateConnector(0, 0, 0, Direction.DOWN, "create_elevator_shaft", "", TemplateConnector.JOINT_ROLLABLE, null));
        for (final Rotation rot : Rotation.values()) {
            final MapPlanner.Ctx c = new MapPlanner.Ctx(lib, budgets, 7L, null, List.of(), List.of());
            final int idx = c.addNode(shaftUp, parentPos, rot, Mirror.NONE, "", false, -1, -1);
            final PlacedNode node = c.plan.nodes.get(idx);
            final TemplateConnector a = shaftUp.connectors().get(0);
            final int[] placement = c.findPlacement(node, shaftUp, a, MapPlanner.connectorWorldDir(node, a),
                    MapPlanner.connectorWorldPos(node, shaftUp, a), shaftDown);
            check("Z2 shaft dock rot=" + rot, placement != null
                    && placement[1] == Rotation.NONE.ordinal() && placement[2] == Mirror.NONE.ordinal());
        }

        // Horizontal ROLLABLE regression: child NORTH socket only docks at COUNTERCLOCKWISE_90 —
        // finding it proves all 4 rotation candidates are still tried for horizontal rollable joints.
        final MapTemplate eastRoom = boxTemplate("room_e", TemplateRole.ROOM, new Vec3i(5, 4, 5), new BlockPos(2, 1, 2),
                new TemplateConnector(2, 0, 0, Direction.EAST, "room_door", "", TemplateConnector.JOINT_ROLLABLE, null));
        final MapTemplate northRoom = boxTemplate("room_n", TemplateRole.ROOM, new Vec3i(5, 4, 5), new BlockPos(2, 1, 2),
                new TemplateConnector(0, 0, -2, Direction.NORTH, "room_door", "", TemplateConnector.JOINT_ROLLABLE, null));
        final MapPlanner.Ctx hc = new MapPlanner.Ctx(lib, budgets, 99L, null, List.of(), List.of());
        final int hIdx = hc.addNode(eastRoom, parentPos, Rotation.NONE, Mirror.NONE, "", false, -1, -1);
        final PlacedNode hNode = hc.plan.nodes.get(hIdx);
        final TemplateConnector ha = eastRoom.connectors().get(0);
        final int[] hPlace = hc.findPlacement(hNode, eastRoom, ha, MapPlanner.connectorWorldDir(hNode, ha),
                MapPlanner.connectorWorldPos(hNode, eastRoom, ha), northRoom);
        check("Z2 horizontal rollable dock found", hPlace != null);
        // NORTH->WEST is reachable at CW90+LEFT_RIGHT (mirror loop) — a NON-NONE rotation proves the
        // steps loop still advances past 0 for horizontal rollable joints (vertical lock must not leak).
        check("Z2 horizontal rollable tries rotations beyond NONE",
                hPlace != null && hPlace[1] != Rotation.NONE.ordinal());
        check("Z2 horizontal rollable evaluated multiple candidates (canDock rejections)",
                hc.stats.canDock >= 3);

        // Horizontal ALIGNED regression: child locks to the PARENT orientation (rot CW90 + mirror LR).
        final MapTemplate eastAligned = boxTemplate("room_ea", TemplateRole.ROOM, new Vec3i(5, 4, 5), new BlockPos(2, 1, 2),
                new TemplateConnector(2, 0, 0, Direction.EAST, "room_door", "", TemplateConnector.JOINT_ALIGNED, null));
        final MapTemplate westAligned = boxTemplate("room_wa", TemplateRole.ROOM, new Vec3i(5, 4, 5), new BlockPos(2, 1, 2),
                new TemplateConnector(-2, 0, 0, Direction.WEST, "room_door", "", TemplateConnector.JOINT_ALIGNED, null));
        final MapPlanner.Ctx ac = new MapPlanner.Ctx(lib, budgets, 5L, null, List.of(), List.of());
        final int aIdx = ac.addNode(eastAligned, parentPos, Rotation.CLOCKWISE_90, Mirror.LEFT_RIGHT, "", false, -1, -1);
        final PlacedNode aNode = ac.plan.nodes.get(aIdx);
        final TemplateConnector aa = eastAligned.connectors().get(0);
        final int[] aPlace = ac.findPlacement(aNode, eastAligned, aa, MapPlanner.connectorWorldDir(aNode, aa),
                MapPlanner.connectorWorldPos(aNode, eastAligned, aa), westAligned);
        check("Z2 horizontal aligned dock found", aPlace != null);
        check("Z2 horizontal aligned locks parent rot",
                aPlace != null && aPlace[1] == Rotation.CLOCKWISE_90.ordinal() && aPlace[2] == Mirror.LEFT_RIGHT.ordinal());
        System.out.println("Z2 vertical lock: 12 stair combos + 4 shaft combos NONE/NONE; horizontal regression intact");
    }

    // ------------------------------------------------------------------
    // Z3 — multi-landmark connectivity + determinism (A1)
    // ------------------------------------------------------------------

    private static void z3MultiLandmark() throws Exception {
        // Landmark: 5x5x5 with four corridor_small sockets on the side faces (inset 0.5 mouth centers).
        final MapTemplate lm = new MapTemplate("lm_core").role(TemplateRole.LANDMARK).zoneGroup("core");
        lm.size(new Vec3i(5, 5, 5));
        lm.rootOffset(new BlockPos(2, 2, 2));
        lm.addBoundsBox(new AABB(0, 0, 0, 5, 5, 5));
        lm.addConnector(new TemplateConnector(2, 0, 0, Direction.EAST, "corridor_small", "core", 0, null));
        lm.addConnector(new TemplateConnector(-2, 0, 0, Direction.WEST, "corridor_small", "core", 0, null));
        lm.addConnector(new TemplateConnector(0, 0, 2, Direction.SOUTH, "corridor_small", "core", 0, null));
        lm.addConnector(new TemplateConnector(0, 0, -2, Direction.NORTH, "corridor_small", "core", 0, null));
        // Corridor: 5-long straight segment, WEST/EAST corridor_small sockets.
        final MapTemplate cor = new MapTemplate("corridor").role(TemplateRole.CORRIDOR).zoneGroup("core");
        cor.size(new Vec3i(5, 3, 3));
        cor.rootOffset(new BlockPos(2, 1, 1));
        cor.addBoundsBox(new AABB(0, 0, 0, 5, 3, 3));
        cor.addConnector(new TemplateConnector(-2, 0, 0, Direction.WEST, "corridor_small", "core", 0, null));
        cor.addConnector(new TemplateConnector(2, 0, 0, Direction.EAST, "corridor_small", "core", 0, null));
        final TemplateLibrary lib = memoryLibrary(List.of(lm, cor));

        // Three DISTANT landmarks: A(0,64,0), B(40,64,0), C(0,64,40) — growth alone would never
        // connect them within budgets; the explicit inter-landmark pass must bridge A-B and A-C.
        final List<LandmarkRecord> landmarks = List.of(
                new LandmarkRecord("alpha", "lm_core", new BlockPos(0, 64, 0), Rotation.NONE, Mirror.NONE, "core"),
                new LandmarkRecord("bravo", "lm_core", new BlockPos(40, 64, 0), Rotation.NONE, Mirror.NONE, "core"),
                new LandmarkRecord("charlie", "lm_core", new BlockPos(0, 64, 40), Rotation.NONE, Mirror.NONE, "core"));
        final MapgenBudgets budgets = new MapgenBudgets();
        budgets.maxRadius = 256;

        final MapPlan plan = MapPlanner.planCore(lib, landmarks, budgets, 42L, List.of(), List.of(), null, null);
        check("Z3 three landmarks placed", plan.landmarkCount() == 3);
        check("Z3 plan connected (flood-fill from EVERY landmark)", plan.connected);
        check("Z3 validation ok", "ok".equals(plan.validationMessage));
        int corridorEdges = 0;
        for (final MapPlan.Edge e : plan.edges) {
            if ("corridor".equals(e.kind())) {
                corridorEdges++;
            }
        }
        check("Z3 inter-landmark corridor edges present", corridorEdges >= 2);
        // Explicit inter-landmark reachability: BFS from landmark 0 must reach the other landmarks.
        check("Z3 landmarks in one component", landmarksConnected(plan));
        // Determinism: same seed twice -> byte-identical plan NBT.
        final MapPlan plan2 = MapPlanner.planCore(lib, landmarks, budgets, 42L, List.of(), List.of(), null, null);
        check("Z3 deterministic (same seed identical NBT)", plan.toTag().equals(plan2.toTag()));

        // Landmarks do not count vs maxRooms: exactly 14 corridor segments fit the two 7-segment
        // bridges with maxRooms=14, and the plan stays connected.
        final MapgenBudgets tight = new MapgenBudgets();
        tight.maxRooms = 14;
        final MapPlan tightPlan = MapPlanner.planCore(lib, landmarks, tight, 42L, List.of(), List.of(), null, null);
        int growable = 0;
        for (final PlacedNode n : tightPlan.nodes) {
            if (!n.landmark) {
                growable++;
            }
        }
        check("Z3 tight budget connected", tightPlan.connected);
        check("Z3 landmarks exempt from maxRooms (14 growable + 3 landmarks)",
                growable == 14 && tightPlan.nodes.size() == 17);

        // maxRadius from NEAREST landmark: a node 100 blocks from B but 140 from A passes with
        // radius 120 (would fail under the old first-landmark-only rule).
        final MapgenBudgets radius = new MapgenBudgets();
        radius.maxRadius = 120;
        final AABB nearB = new AABB(130, 64, 0, 135, 69, 5); // center x=132.5: 92.5 from B(40), 132.5 from A(0)
        check("Z3 nearest-landmark radius passes", radius.withinGlobal(nearB,
                List.of(new BlockPos(0, 64, 0), new BlockPos(40, 64, 0))));
        check("Z3 first-landmark-only would fail", !radius.withinGlobal(nearB, new BlockPos(0, 64, 0)));
        System.out.println("Z3 multi-landmark: 3 distant landmarks connected, " + corridorEdges
                + " corridor edges, deterministic, budgets respected");
    }

    /** BFS over plan edges from the first landmark; true when every landmark is reached. */
    private static boolean landmarksConnected(final MapPlan plan) {
        final int n = plan.nodes.size();
        final List<List<Integer>> adj = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            adj.add(new ArrayList<>());
        }
        for (final MapPlan.Edge e : plan.edges) {
            adj.get(e.fromNode()).add(e.toNode());
            adj.get(e.toNode()).add(e.fromNode());
        }
        int root = -1;
        for (int i = 0; i < n; i++) {
            if (plan.nodes.get(i).landmark) {
                root = i;
                break;
            }
        }
        if (root < 0) {
            return false;
        }
        final boolean[] seen = new boolean[n];
        final java.util.ArrayDeque<Integer> queue = new java.util.ArrayDeque<>();
        queue.add(root);
        seen[root] = true;
        while (!queue.isEmpty()) {
            final int cur = queue.poll();
            for (final int nb : adj.get(cur)) {
                if (!seen[nb]) {
                    seen[nb] = true;
                    queue.add(nb);
                }
            }
        }
        for (int i = 0; i < n; i++) {
            if (plan.nodes.get(i).landmark && !seen[i]) {
                return false;
            }
        }
        return true;
    }

    // ------------------------------------------------------------------
    // Z4 — place-time landmark mask (A3)
    // ------------------------------------------------------------------

    private static void z4PlaceMask() throws Exception {
        // Shared containment helper (ClearJob semantics): block-center inside hull.
        final List<AABB> hulls = List.of(new AABB(1, 64, 1, 2, 65, 2));
        check("Z4 inside hull skipped", TemplatePlacer.insideLandmarkHull(new BlockPos(1, 64, 1), hulls));
        check("Z4 outside hull placed", !TemplatePlacer.insideLandmarkHull(new BlockPos(0, 64, 0), hulls));
        check("Z4 boundary outside placed", !TemplatePlacer.insideLandmarkHull(new BlockPos(2, 64, 2), hulls));
        check("Z4 empty hull list placed", !TemplatePlacer.insideLandmarkHull(new BlockPos(1, 64, 1), List.of()));

        // 3x1x3 stone slab template with a real structure NBT payload (9 blocks).
        final MapTemplate tpl = new MapTemplate("slab").role(TemplateRole.ROOM).zoneGroup("core");
        tpl.size(new Vec3i(3, 1, 3));
        tpl.rootOffset(new BlockPos(1, 0, 1));
        tpl.addBoundsBox(new AABB(0, 0, 0, 3, 1, 3));
        tpl.structureTag(slabStructure());
        final BlockPos pos = new BlockPos(0, 64, 0);

        // Generated-room job: the center block (1,64,1) lies inside the landmark hull -> skipped.
        final Object job = newPlaceJob(tpl, pos, false, hulls);
        check("Z4 prepare ok", (Boolean) invoke(job, "prepare"));
        final Object batch = invoke(job, "buildNextBatch");
        check("Z4 batch built", batch != null);
        check("Z4 masked block skipped (8 of 9)", fieldInt(batch, "blockCount") == 8);
        @SuppressWarnings("unchecked")
        final List<BlockPos> locals = (List<BlockPos>) field(batch, "localPositions");
        check("Z4 center absent from batch", !locals.contains(new BlockPos(1, 0, 1)));
        check("Z4 corners present", locals.contains(new BlockPos(0, 0, 0)) && locals.contains(new BlockPos(2, 0, 2)));
        check("Z4 masked counter", fieldInt(job, "maskedBlocks") == 1);

        // Far-away hull: quick-reject keeps all 9 blocks (no per-block cost in the common case).
        final Object farJob = newPlaceJob(tpl, pos, false, List.of(new AABB(500, 64, 500, 510, 70, 510)));
        invoke(farJob, "prepare");
        final Object farBatch = invoke(farJob, "buildNextBatch");
        check("Z4 far hull keeps all 9", fieldInt(farBatch, "blockCount") == 9);
        check("Z4 mask inactive for far hull", !fieldBool(farJob, "maskActive"));

        // Landmark job re-placing an already-registered landmark: its OWN hull is excluded, so the
        // re-place is not self-masked (other landmarks' hulls still protect).
        final AABB own = new AABB(0, 64, 0, 3, 65, 3);
        final Object lmJob = newPlaceJob(tpl, pos, true, List.of(own));
        invoke(lmJob, "prepare");
        final Object lmBatch = invoke(lmJob, "buildNextBatch");
        check("Z4 landmark self-hull excluded (9 of 9)", fieldInt(lmBatch, "blockCount") == 9);
        // ...but a DIFFERENT landmark's hull still masks the landmark job.
        final Object lmJob2 = newPlaceJob(tpl, pos, true, List.of(own, new AABB(0, 64, 0, 1, 65, 1)));
        invoke(lmJob2, "prepare");
        final Object lmBatch2 = invoke(lmJob2, "buildNextBatch");
        check("Z4 other landmark hull masks landmark job (8 of 9)", fieldInt(lmBatch2, "blockCount") == 8);
        System.out.println("Z4 place-mask: landmark-hull blocks skipped, self-hull excluded, quick-reject intact");
    }

    /** 3x1x3 stone structure NBT (palette + 9 blocks, Y-major capture order). */
    private static CompoundTag slabStructure() {
        final CompoundTag src = new CompoundTag();
        final ListTag palette = new ListTag();
        final CompoundTag stone = new CompoundTag();
        stone.putString("Name", "minecraft:stone");
        palette.add(stone);
        final ListTag blocks = new ListTag();
        for (int y = 0; y < 1; y++) {
            for (int z = 0; z < 3; z++) {
                for (int x = 0; x < 3; x++) {
                    final CompoundTag b = new CompoundTag();
                    b.putInt("state", 0);
                    final ListTag p = new ListTag();
                    p.add(IntTag.valueOf(x));
                    p.add(IntTag.valueOf(y));
                    p.add(IntTag.valueOf(z));
                    b.put("pos", p);
                    blocks.add(b);
                }
            }
        }
        src.put("palette", palette);
        src.put("blocks", blocks);
        src.putInt("DataVersion", 3465);
        return src;
    }

    private static Object newPlaceJob(final MapTemplate tpl, final BlockPos pos, final boolean landmark,
                                      final List<AABB> hulls) throws Exception {
        final Class<?> cls = Class.forName("com.physmod.mapgen.place.TemplatePlacer$PlaceJob");
        final Constructor<?> ctor = cls.getDeclaredConstructor(net.minecraft.server.level.ServerLevel.class,
                String.class, MapTemplate.class, BlockPos.class, Rotation.class, Mirror.class,
                boolean.class, boolean.class, String.class, List.class);
        ctor.setAccessible(true);
        return ctor.newInstance(null, "default", tpl, pos, Rotation.NONE, Mirror.NONE, true, landmark, "core", hulls);
    }

    private static Object invoke(final Object target, final String method) throws Exception {
        final Method m = target.getClass().getDeclaredMethod(method);
        m.setAccessible(true);
        return m.invoke(target);
    }

    private static Object field(final Object target, final String name) throws Exception {
        final Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    private static int fieldInt(final Object target, final String name) throws Exception {
        return (Integer) field(target, name);
    }

    private static boolean fieldBool(final Object target, final String name) throws Exception {
        return (Boolean) field(target, name);
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    /** Single-box template with one socket (bounds = full footprint). */
    private static MapTemplate boxTemplate(final String id, final TemplateRole role, final Vec3i size,
                                           final BlockPos root, final TemplateConnector c) {
        final MapTemplate tpl = new MapTemplate(id).role(role);
        tpl.size(size);
        tpl.rootOffset(root);
        tpl.addBoundsBox(new AABB(0, 0, 0, size.getX(), size.getY(), size.getZ()));
        tpl.addConnector(c);
        return tpl;
    }

    /**
     * In-memory library via reflection over the private index/payload cache (test-only seam; the
     * production disk path is never touched, so no FML game dir is required headless).
     */
    private static TemplateLibrary memoryLibrary(final List<MapTemplate> tpls) throws Exception {
        final TemplateLibrary lib = new TemplateLibrary();
        final Field indexF = TemplateLibrary.class.getDeclaredField("index");
        indexF.setAccessible(true);
        @SuppressWarnings("unchecked")
        final Map<String, TemplateLibrary.IndexEntry> index = (Map<String, TemplateLibrary.IndexEntry>) indexF.get(lib);
        final Field cacheF = TemplateLibrary.class.getDeclaredField("payloadCache");
        cacheF.setAccessible(true);
        @SuppressWarnings("unchecked")
        final Map<String, MapTemplate> cache = (Map<String, MapTemplate>) cacheF.get(lib);
        final Method of = TemplateLibrary.IndexEntry.class.getDeclaredMethod("of", MapTemplate.class);
        of.setAccessible(true);
        for (final MapTemplate tpl : tpls) {
            index.put(tpl.id(), (TemplateLibrary.IndexEntry) of.invoke(null, tpl));
            cache.put(tpl.id(), tpl);
        }
        return lib;
    }

    private static void check(final String name, final boolean ok) {
        checks++;
        if (!ok) {
            failures++;
            System.out.println("FAIL: " + name);
        }
    }

    private MapgenZoneTest() {
    }
}