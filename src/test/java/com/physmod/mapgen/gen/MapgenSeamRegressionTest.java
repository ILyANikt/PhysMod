package com.physmod.mapgen.gen;

import com.physmod.mapgen.data.TemplateLibrary;
import com.physmod.mapgen.model.LandmarkRecord;
import com.physmod.mapgen.model.MapPlan;
import com.physmod.mapgen.model.MapTemplate;
import com.physmod.mapgen.model.MapgenBudgets;
import com.physmod.mapgen.model.PlacedNode;
import com.physmod.mapgen.model.TemplateConnector;
import com.physmod.mapgen.model.TemplateRole;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Vec3i;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;

/**
 * Standalone headless regression tests for 13.9a/b/e (no JUnit, no Minecraft launch):
 * <ul>
 *   <li>S1: {@code socketsTouchPhysically} rejects gap &gt; TOUCH_EPSILON and lateral mismatch,
 *       accepts flush opposite faces.</li>
 *   <li>S2: {@code banDeadEnds=true} tries to close open sockets with compatible 1-socket
 *       terminators (including DEAD_END) and marks {@code plan.connected=false} with
 *       {@code open_sockets:N} instead of masking unresolved sockets with ordinary Caps.</li>
 *   <li>S3: {@code capOuterBlockPos} places cap blocks on the OUTER face (outside the node hull)
 *       for both positive and negative face normals.</li>
 *   <li>S4: {@code dockOrigin} refuses silent coincident fallback that overlaps the parent hull.</li>
 * </ul>
 */
public final class MapgenSeamRegressionTest {

    private static int checks = 0;
    private static int failures = 0;

    public static void main(String[] args) throws Exception {
        s1PhysicalFaceContact();
        s2BanDeadEndsNoMasking();
        s3CapOuterFace();
        s4DockOriginNoParentOverlap();
        s5AllRotMirrorAlignment();
        s6BanDeadEndsLeafPruningConverges();
        s7MaxBlocksExhaustedTerminatorCloses();
        System.out.println("MapgenSeamRegressionTest: " + checks + " checks, " + failures + " failures");
        if (failures > 0) {
            System.out.println("RESULT: FAIL");
            System.exit(1);
        }
        System.out.println("RESULT: PASS");
    }

    private static void check(final boolean cond, final String msg) {
        checks++;
        if (!cond) {
            failures++;
            System.out.println("FAIL: " + msg);
        }
    }

    private static void s1PhysicalFaceContact() {
        final PlacedNode a = new PlacedNode(0, "a", BlockPos.ZERO, Rotation.NONE, Mirror.NONE, "z", TemplateRole.ROOM, false);
        a.bounds.add(new AABB(0, 0, 0, 4, 4, 4));
        final PlacedNode bFlush = new PlacedNode(1, "b", new BlockPos(4, 0, 0), Rotation.NONE, Mirror.NONE, "z", TemplateRole.ROOM, false);
        bFlush.bounds.add(new AABB(4, 0, 0, 8, 4, 4));
        final PlacedNode bGap = new PlacedNode(2, "c", new BlockPos(5, 0, 0), Rotation.NONE, Mirror.NONE, "z", TemplateRole.ROOM, false);
        bGap.bounds.add(new AABB(5, 0, 0, 9, 4, 4));

        check(MapPlanner.socketsTouchPhysically(a, new Vec3(4, 2, 2), Direction.EAST,
                bFlush, new Vec3(4, 2, 2), Direction.WEST), "flush opposite faces must touch");
        check(!MapPlanner.socketsTouchPhysically(a, new Vec3(4, 2, 2), Direction.EAST,
                bGap, new Vec3(5, 2, 2), Direction.WEST), "1-block gap must NOT touch");
        check(!MapPlanner.socketsTouchPhysically(a, new Vec3(4, 2, 2), Direction.EAST,
                bFlush, new Vec3(4, 2, 3), Direction.WEST), "lateral offset must NOT touch");
    }

    private static void s2BanDeadEndsNoMasking() throws Exception {
        final MapTemplate landmark = makeTemplate("lm", TemplateRole.LANDMARK, "z",
                new Vec3i(4, 4, 4), List.of(new TemplateConnector(3, 1, 1, Direction.EAST, "room_door", "z", 0, null)));
        final TemplateLibrary libNoTerm = mockLibrary(List.of(landmark));
        final LandmarkRecord lmRec = new LandmarkRecord("lm", "lm", BlockPos.ZERO, Rotation.NONE, Mirror.NONE, "z");
        final MapgenBudgets budgets = new MapgenBudgets();
        budgets.maxRooms = 16;
        budgets.maxBlocks = 10000;
        budgets.loopEdges = 0;
        budgets.maxRadius = 128;

        final MapPlan openPlan = MapPlanner.planCore(libNoTerm, List.of(lmRec), budgets, 1L,
                List.of(), List.of(), null, null, null, Boolean.TRUE);
        check(!openPlan.connected, "banDeadEnds=true with unresolved open socket must set connected=false");
        check(openPlan.caps.isEmpty(), "banDeadEnds=true must NOT emit ordinary caps for unresolved sockets");
        check(openPlan.validationMessage != null && openPlan.validationMessage.startsWith("open_sockets:"),
                "validationMessage must report open_sockets:*, got " + openPlan.validationMessage);

        final MapTemplate deadEnd = makeTemplate("de", TemplateRole.DEAD_END, "z",
                new Vec3i(2, 4, 4), List.of(new TemplateConnector(0, 1, 1, Direction.WEST, "room_door", "z", 0, null)));
        final TemplateLibrary libWithTerm = mockLibrary(List.of(landmark, deadEnd));
        final MapPlan closedPlan = MapPlanner.planCore(libWithTerm, List.of(lmRec), budgets, 1L,
                List.of(), List.of(), null, null, null, Boolean.TRUE);
        check(closedPlan.connected, "banDeadEnds=true with compatible 1-socket DEAD_END terminator must be connected");
        check(closedPlan.caps.isEmpty(), "closed terminator plan must emit no ordinary caps");
        check(closedPlan.nodes.size() == 2, "expected landmark + 1 terminator node, got " + closedPlan.nodes.size());
    }

    private static void s3CapOuterFace() {
        final List<AABB> bounds = List.of(new AABB(0, 0, 0, 4, 4, 4));
        final BlockPos eastCap = MapPlanner.capOuterBlockPos(bounds, new Vec3(4.0, 2.0, 2.0), Direction.EAST);
        check(eastCap.getX() == 4, "EAST cap must sit at x=4 (outside [0,4)), got " + eastCap);
        final BlockPos westCap = MapPlanner.capOuterBlockPos(bounds, new Vec3(0.0, 2.0, 2.0), Direction.WEST);
        check(westCap.getX() == -1, "WEST cap must sit at x=-1 (outside [0,4)), got " + westCap);
        final BlockPos northCap = MapPlanner.capOuterBlockPos(bounds, new Vec3(2.0, 2.0, 0.0), Direction.NORTH);
        check(northCap.getZ() == -1, "NORTH cap must sit at z=-1 (outside [0,4)), got " + northCap);
        final BlockPos southCap = MapPlanner.capOuterBlockPos(bounds, new Vec3(2.0, 2.0, 4.0), Direction.SOUTH);
        check(southCap.getZ() == 4, "SOUTH cap must sit at z=4 (outside [0,4)), got " + southCap);
    }

    private static void s4DockOriginNoParentOverlap() {
        final PlacedNode parent = new PlacedNode(0, "p", BlockPos.ZERO, Rotation.NONE, Mirror.NONE, "z", TemplateRole.ROOM, false);
        parent.bounds.add(new AABB(0, 0, 0, 4, 4, 4));
        final MapTemplate child = makeTemplate("c", TemplateRole.ROOM, "z",
                new Vec3i(4, 4, 4), List.of(new TemplateConnector(0, 1, 1, Direction.EAST, "room_door", "z", 0, null)));
        // Non-opposite direction (EAST vs EAST) whose coincident fallback would overlap parent.
        final BlockPos origin = MapPlanner.dockOrigin(parent, Direction.EAST, new Vec3(2, 2, 2),
                child, child.connectors().get(0), Rotation.NONE, Mirror.NONE,
                child.transformedBounds(Rotation.NONE, Mirror.NONE));
        check(origin == null, "dockOrigin must return null instead of overlapping parent hull, got " + origin);
    }

    private static void s5AllRotMirrorAlignment() {
        // Verify all 12 Rotation x Mirror combinations agree with StructureTemplate.transform(pos, mirror, rot, ZERO)
        // for connectorWorldPos, transformedBounds, and single-block [bx, bx+1] mapping.
        final BlockPos origin = new BlockPos(10, 64, -20);
        final BlockPos rootOffset = new BlockPos(2, 1, 3);
        final int relX = 1, relY = 0, relZ = -1;
        final MapTemplate tpl = new MapTemplate("s5")
                .role(TemplateRole.ROOM)
                .size(new Vec3i(5, 4, 5))
                .rootOffset(rootOffset);
        tpl.addBoundsBox(new AABB(0, 0, 0, 5, 4, 5));
        tpl.addConnector(new TemplateConnector(relX, relY, relZ, Direction.EAST, "door", "z", 0, null));
        final BlockPos connLocal = rootOffset.offset(relX, relY, relZ);

        for (final Rotation rot : Rotation.values()) {
            for (final Mirror mir : Mirror.values()) {
                final PlacedNode node = new PlacedNode(0, "s5", origin, rot, mir, "z", TemplateRole.ROOM, false);
                final BlockPos tConn = com.physmod.mapgen.MapgenTransform.transformBlockPos(connLocal, rot, mir);
                final Vec3 expected = new Vec3(origin.getX() + tConn.getX() + 0.5,
                        origin.getY() + tConn.getY() + 0.5, origin.getZ() + tConn.getZ() + 0.5);
                final Vec3 actual = MapPlanner.connectorWorldPos(node, tpl, tpl.connectors().get(0));
                check(actual.distanceTo(expected) < 1.0e-9,
                        "s5 connectorWorldPos rot=" + rot + " mir=" + mir + " expected=" + expected + " actual=" + actual);

                // Single unit block [0,1]^3 must stay [0,1]^3 for every rot x mirror.
                final AABB unit = com.physmod.mapgen.MapgenTransform.blockAlignedAabb(new AABB(0, 0, 0, 1, 1, 1), rot, mir);
                check(Math.abs(unit.minX) < 1.0e-9 && Math.abs(unit.maxX - 1.0) < 1.0e-9
                                && Math.abs(unit.minY) < 1.0e-9 && Math.abs(unit.maxY - 1.0) < 1.0e-9
                                && Math.abs(unit.minZ) < 1.0e-9 && Math.abs(unit.maxZ - 1.0) < 1.0e-9,
                        "s5 unit block rot=" + rot + " mir=" + mir + " got=" + unit);

                // Transformed template bounds must contain the transformed connector block center.
                final AABB worldBounds = tpl.transformedBounds(rot, mir).get(0).move(origin);
                check(worldBounds.contains(actual),
                        "s5 bounds contain connector rot=" + rot + " mir=" + mir);
            }
        }
    }

    private static void s6BanDeadEndsLeafPruningConverges() throws Exception {
        final MapTemplate landmark = makeTemplate("lm", TemplateRole.LANDMARK, "z",
                new Vec3i(5, 4, 5),
                List.of(new TemplateConnector(4, 1, 2, Direction.EAST, "door", "z", 0, null)));
        final MapTemplate hall = makeTemplate("hall", TemplateRole.ROOM, "z",
                new Vec3i(5, 4, 5),
                List.of(new TemplateConnector(0, 1, 2, Direction.WEST, "door", "z", 0, null),
                        new TemplateConnector(4, 1, 2, Direction.EAST, "door", "z", 0, null)));
        final MapTemplate cap = makeTemplate("cap", TemplateRole.DEAD_END, "z",
                new Vec3i(2, 4, 5),
                List.of(new TemplateConnector(0, 1, 2, Direction.WEST, "door", "z", 0, null)));
        final TemplateLibrary lib = mockLibrary(List.of(landmark, hall, cap));
        final LandmarkRecord lmRec = new LandmarkRecord("lm", "lm", new BlockPos(0, 64, 0), Rotation.NONE, Mirror.NONE, "z");
        final MapgenBudgets budgets = new MapgenBudgets();
        budgets.maxRooms = 3;
        budgets.maxBlocks = 10000;
        budgets.loopEdges = 0;
        budgets.maxRadius = 128;
        final MapPlan plan = MapPlanner.planCore(lib, List.of(lmRec), budgets, 123L,
                List.of(), List.of(), null, null, null, Boolean.TRUE);
        check(plan.connected, "s6 banDeadEnds=true with 1-socket terminator should converge (msg=" + plan.validationMessage + ")");
        check(plan.caps.isEmpty(), "s6 banDeadEnds=true must leave caps empty");
    }

    /**
     * S7: maxBlocks is fully exhausted by grow() (landmark + one grown hall reach the cap), the
     * landmark keeps an open socket that cannot be pruned (landmarks are never pruned), and the only
     * 1-socket closer is a GATE template (not growable, not DEAD_END). With banDeadEnds=true the
     * terminator placement must bypass the maxBlocks budget and close every socket.
     */
    private static void s7MaxBlocksExhaustedTerminatorCloses() throws Exception {
        final MapTemplate landmark = makeTemplate("lm", TemplateRole.LANDMARK, "z",
                new Vec3i(13, 4, 5),
                List.of(new TemplateConnector(0, 1, 2, Direction.WEST, "room_door", "z", 0, null),
                        new TemplateConnector(12, 1, 2, Direction.EAST, "room_door", "z", 0, null)));
        final MapTemplate hall = makeTemplate("hall", TemplateRole.ROOM, "z",
                new Vec3i(5, 4, 5),
                List.of(new TemplateConnector(0, 1, 2, Direction.WEST, "room_door", "z", 0, null)));
        final MapTemplate gate = makeTemplate("gate", TemplateRole.GATE, "z",
                new Vec3i(2, 4, 5),
                List.of(new TemplateConnector(0, 1, 2, Direction.WEST, "room_door", "z", 0, null)));
        setBlockCount(landmark, 10);
        setBlockCount(hall, 10);
        setBlockCount(gate, 2);
        final TemplateLibrary lib = mockLibrary(List.of(landmark, hall, gate));
        final LandmarkRecord lmRec = new LandmarkRecord("lm", "lm", new BlockPos(0, 64, 0), Rotation.NONE, Mirror.NONE, "z");
        final MapgenBudgets budgets = new MapgenBudgets();
        budgets.maxRooms = 4;
        budgets.maxBlocks = 20; // 10 (landmark) + 10 (one hall) => exhausted after grow()
        budgets.loopEdges = 0;
        budgets.maxRadius = 128;
        final MapPlan plan = MapPlanner.planCore(lib, List.of(lmRec), budgets, 7L,
                List.of(), List.of(), null, null, null, Boolean.TRUE);
        check(plan.connected, "s7 banDeadEnds=true must close sockets even with maxBlocks exhausted (msg="
                + plan.validationMessage + ", nodes=" + plan.nodes.size() + ")");
        check(plan.caps.isEmpty(), "s7 exhausted-budget terminator plan must emit no ordinary caps");
        check(plan.nodes.size() == 3, "s7 expected landmark + hall + GATE terminator, got " + plan.nodes.size());
    }

    /** Sets the structure NBT block list so {@link MapTemplate#blockCount()} returns {@code n}. */
    private static void setBlockCount(final MapTemplate t, final int n) {
        final CompoundTag tag = new CompoundTag();
        final ListTag palette = new ListTag();
        palette.add(new CompoundTag());
        final ListTag blocks = new ListTag();
        for (int i = 0; i < n; i++) {
            blocks.add(new CompoundTag());
        }
        tag.put("palette", palette);
        tag.put("blocks", blocks);
        t.structureTag(tag);
    }

    private static MapTemplate makeTemplate(final String id, final TemplateRole role, final String zone,
                                            final Vec3i size, final List<TemplateConnector> connectors) {
        final MapTemplate t = new MapTemplate(id).role(role).zoneGroup(zone);
        t.size(size);
        t.rootOffset(BlockPos.ZERO);
        t.addBoundsBox(new AABB(0, 0, 0, size.getX(), size.getY(), size.getZ()));
        for (final TemplateConnector c : connectors) {
            t.addConnector(c);
        }
        return t;
    }

    @SuppressWarnings("unchecked")
    private static TemplateLibrary mockLibrary(final List<MapTemplate> templates) throws Exception {
        final TemplateLibrary lib = new TemplateLibrary();
        final Field idxField = TemplateLibrary.class.getDeclaredField("index");
        idxField.setAccessible(true);
        final Map<String, TemplateLibrary.IndexEntry> idx = (Map<String, TemplateLibrary.IndexEntry>) idxField.get(lib);
        final Field cacheField = TemplateLibrary.class.getDeclaredField("payloadCache");
        cacheField.setAccessible(true);
        final Map<String, MapTemplate> cache = (Map<String, MapTemplate>) cacheField.get(lib);
        final Method of = TemplateLibrary.IndexEntry.class.getDeclaredMethod("of", MapTemplate.class);
        of.setAccessible(true);
        for (final MapTemplate t : templates) {
            idx.put(t.id(), (TemplateLibrary.IndexEntry) of.invoke(null, t));
            cache.put(t.id(), t);
        }
        return lib;
    }
}
