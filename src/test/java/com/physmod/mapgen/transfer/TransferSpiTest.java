package com.physmod.mapgen.transfer;

import com.physmod.compat.create.CreateElevatorAssembler;
import com.physmod.compat.create.CreateReflect;
import com.physmod.compat.create.CreateTransferHook;
import com.physmod.elevator.ElevatorLogic;
import com.physmod.mapgen.model.MapTemplate;
import com.physmod.mapgen.model.PlacedNode;
import com.physmod.mapgen.model.TemplateConnector;
import com.physmod.mapgen.model.TemplateRole;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Vec3i;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.phys.AABB;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Standalone HEADLESS regression for the mapgen 13.5 PART L2 subsystem-transfer SPI + Create compat.
 *
 * <p>Run: {@code java -cp <test runtime classpath> com.physmod.mapgen.transfer.TransferSpiTest}
 * (no Minecraft launch / ServerLevel; mirrors the MapgenFidelityTest harness). Exits non-zero on any
 * failed assertion. Pure logic + NBT only — no registry bootstrap required.
 *
 * <ul>
 *   <li>A: SPI registry registration order, idempotent register, capture/place/clear dispatch order,
 *       per-hook sub-tag keying, empty-snapshot skip, and fail-once isolation.</li>
 *   <li>B: Create-absent graceful skip — the Create hook is a no-op without Create (headless has no FML,
 *       so {@code CreateCompat.isLoaded()} is false); no Create class is required on the classpath.</li>
 *   <li>C: Create shaft grouping + floor-derivation reuse ({@code ElevatorLogic.deriveFloors} semantics).</li>
 *   <li>D: mirror-skip decision for Create mechanisms (mirror-unsafe).</li>
 *   <li>E: NBT snapshot round-trip of kinetic keys through {@code MapTemplate.transferTag} persistence
 *       and {@code PlacedNode.createElevatorShaft} persistence; capture-origin/in-bounds helpers.</li>
 *   <li>F: captureComplete (M-7) dispatch order + fail-once isolation (throwing hook disabled, survivors run).</li>
 * </ul>
 */
public final class TransferSpiTest {

    private static int failures = 0;
    private static int checks = 0;

    public static void main(final String[] args) {
        partA();
        partB();
        partC();
        partD();
        partE();
        partF();
        System.out.println();
        System.out.println("TransferSpiTest: " + checks + " checks, " + failures + " failures");
        if (failures > 0) {
            System.out.println("RESULT: FAIL");
            System.exit(1);
        }
        System.out.println("RESULT: PASS");
    }

    // ------------------------------------------------------------------
    // Part A — SPI registry ordering + fail-once
    // ------------------------------------------------------------------

    /** Recording fake hook: appends its id to a shared order log on each callback; optionally throws. */
    private static final class FakeHook implements SubsystemTransferHook {
        final String id;
        final List<String> log;
        final boolean throwOnCapture;
        int captureCalls;

        FakeHook(final String id, final List<String> log, final boolean throwOnCapture) {
            this.id = id;
            this.log = log;
            this.throwOnCapture = throwOnCapture;
        }

        @Override
        public String id() {
            return this.id;
        }

        @Override
        public void onCapture(final ServerLevel level, final List<AABB> bounds, final CompoundTag outSnapshot) {
            this.captureCalls++;
            this.log.add("cap:" + this.id);
            if (this.throwOnCapture) {
                throw new IllegalStateException("boom-" + this.id);
            }
            outSnapshot.putString("marker", this.id);
        }

        @Override
        public void onPlace(final ServerLevel level, final BlockPos origin, final Rotation rotation, final Mirror mirror,
                            final CompoundTag snapshot, final String mapId) {
            this.log.add("place:" + this.id);
        }

        @Override
        public void onClear(final ServerLevel level, final List<AABB> clearedHulls, final String mapId) {
            this.log.add("clear:" + this.id);
        }
    }

    private static void partA() {
        TransferHooks.reset();
        final List<String> log = new ArrayList<>();
        final FakeHook a = new FakeHook("a", log, false);
        final FakeHook b = new FakeHook("b", log, false);
        final FakeHook c = new FakeHook("c", log, false);
        TransferHooks.register(a);
        TransferHooks.register(b);
        TransferHooks.register(c);

        // Registration order preserved.
        final List<SubsystemTransferHook> active = TransferHooks.activeHooks();
        check("A order size 3", active.size() == 3);
        check("A order a,b,c", active.get(0).id().equals("a") && active.get(1).id().equals("b") && active.get(2).id().equals("c"));

        // Idempotent register (duplicate id ignored, order unchanged).
        TransferHooks.register(new FakeHook("a", log, false));
        check("A duplicate id ignored", TransferHooks.activeHooks().size() == 3);
        // Null / blank rejected.
        TransferHooks.register(null);
        check("A null rejected", TransferHooks.activeHooks().size() == 3);

        // Capture dispatch order + per-hook sub-tag keying.
        final CompoundTag transfer = new CompoundTag();
        TransferHooks.capture(null, List.of(new AABB(0, 0, 0, 1, 1, 1)), transfer);
        check("A capture order", log.equals(List.of("cap:a", "cap:b", "cap:c")));
        check("A capture sub-tag a", transfer.getCompound("a").getString("marker").equals("a"));
        check("A capture sub-tag c", transfer.getCompound("c").getString("marker").equals("c"));

        // Place dispatch order (each hook receives its own sub-tag).
        log.clear();
        TransferHooks.place(null, BlockPos.ZERO, Rotation.NONE, Mirror.NONE, transfer, "map");
        check("A place order", log.equals(List.of("place:a", "place:b", "place:c")));

        // Clear dispatch order.
        log.clear();
        TransferHooks.clear(null, List.of(new AABB(0, 0, 0, 1, 1, 1)), "map");
        check("A clear order", log.equals(List.of("clear:a", "clear:b", "clear:c")));

        // Empty-snapshot hook produces NO sub-tag.
        TransferHooks.reset();
        final List<String> log2 = new ArrayList<>();
        TransferHooks.register(new SubsystemTransferHook() {
            @Override
            public String id() {
                return "empty";
            }

            @Override
            public void onCapture(final ServerLevel level, final List<AABB> bounds, final CompoundTag outSnapshot) {
                // writes nothing
            }

            @Override
            public void onPlace(final ServerLevel level, final BlockPos origin, final Rotation rotation, final Mirror mirror,
                                final CompoundTag snapshot, final String mapId) {
            }

            @Override
            public void onClear(final ServerLevel level, final List<AABB> clearedHulls, final String mapId) {
            }
        });
        final CompoundTag t2 = new CompoundTag();
        TransferHooks.capture(null, List.of(new AABB(0, 0, 0, 1, 1, 1)), t2);
        check("A empty snapshot skipped", !t2.contains("empty"));

        // Fail-once: a throwing hook is disabled after its first failure; others keep running.
        TransferHooks.reset();
        final List<String> log3 = new ArrayList<>();
        final FakeHook good1 = new FakeHook("g1", log3, false);
        final FakeHook bad = new FakeHook("bad", log3, true);
        final FakeHook good2 = new FakeHook("g2", log3, false);
        TransferHooks.register(good1);
        TransferHooks.register(bad);
        TransferHooks.register(good2);
        final CompoundTag t3 = new CompoundTag();
        TransferHooks.capture(null, List.of(new AABB(0, 0, 0, 1, 1, 1)), t3);
        check("A fail-once bad disabled", !TransferHooks.isActive("bad"));
        check("A fail-once others active", TransferHooks.isActive("g1") && TransferHooks.isActive("g2"));
        check("A fail-once bad called once", bad.captureCalls == 1);
        check("A fail-once survivors ran", log3.contains("cap:g1") && log3.contains("cap:g2"));
        check("A fail-once good sub-tags present", t3.contains("g1") && t3.contains("g2") && !t3.contains("bad"));
        // Second dispatch: bad is never retried.
        TransferHooks.capture(null, List.of(new AABB(0, 0, 0, 1, 1, 1)), new CompoundTag());
        check("A fail-once no retry", bad.captureCalls == 1);
        // Re-registering a disabled id stays disabled.
        TransferHooks.register(new FakeHook("bad", log3, false));
        check("A fail-once re-register blocked", !TransferHooks.isActive("bad"));

        TransferHooks.reset();
        check("A reset clears", TransferHooks.activeHooks().isEmpty());
    }

    // ------------------------------------------------------------------
    // Part B — Create-absent graceful skip
    // ------------------------------------------------------------------

    private static void partB() {
        // Headless has no FML ModList -> CreateCompat guard is false regardless of classpath.
        check("B Create unavailable headless", !CreateReflect.available());

        final CreateTransferHook hook = new CreateTransferHook();
        check("B hook id", hook.id().equals("create"));

        // All three callbacks must be safe no-ops without Create (null level tolerated by the guard).
        final CompoundTag out = new CompoundTag();
        hook.onCapture(null, List.of(new AABB(0, 0, 0, 1, 1, 1)), out);
        check("B onCapture no-op", out.isEmpty());
        hook.onPlace(null, BlockPos.ZERO, Rotation.NONE, Mirror.NONE, new CompoundTag(), "map");
        hook.onClear(null, List.of(new AABB(0, 0, 0, 1, 1, 1)), "map");
        check("B onPlace/onClear no-op survived", true);

        // Auto-bind entry refuses without Create.
        check("B enqueueElevatorBind refuses", !CreateTransferHook.enqueueElevatorBind(null, "map", List.of()));

        // Registering the Create hook in the SPI is safe and it no-ops on dispatch without Create.
        TransferHooks.reset();
        TransferHooks.register(hook);
        final CompoundTag transfer = new CompoundTag();
        TransferHooks.capture(null, List.of(new AABB(0, 0, 0, 1, 1, 1)), transfer);
        check("B SPI capture no Create sub-tag", !transfer.contains("create"));
        TransferHooks.place(null, BlockPos.ZERO, Rotation.NONE, Mirror.NONE, transfer, "map");
        TransferHooks.clear(null, List.of(new AABB(0, 0, 0, 1, 1, 1)), "map");
        check("B SPI dispatch Create no-op survived", TransferHooks.isActive("create"));
        TransferHooks.reset();
    }

    // ------------------------------------------------------------------
    // Part C — Create shaft grouping + floor-derivation reuse
    // ------------------------------------------------------------------

    private static MapTemplate createShaftTemplate(final String id, final boolean withExit) {
        final MapTemplate tpl = new MapTemplate(id).role(TemplateRole.SHAFT).zoneGroup("core");
        tpl.size(new Vec3i(3, 5, 3));
        tpl.rootOffset(new BlockPos(1, 0, 1));
        tpl.addBoundsBox(new AABB(0, 0, 0, 3, 5, 3));
        tpl.addConnector(new TemplateConnector(0.0, -0.5, 0.0, Direction.DOWN, "create_elevator_shaft", "core", 0, null));
        tpl.addConnector(new TemplateConnector(0.0, 4.5, 0.0, Direction.UP, "create_elevator_shaft", "core", 0, null));
        if (withExit) {
            tpl.addConnector(new TemplateConnector(1.5, 1.0, 0.0, Direction.EAST, "room_door", "core", 0, null));
        }
        return tpl;
    }

    private static PlacedNode createShaftNode(final int index, final String id, final BlockPos pos, final boolean exitUsed) {
        final PlacedNode node = new PlacedNode(index, id, pos, Rotation.NONE, Mirror.NONE, "core", TemplateRole.SHAFT, false);
        node.bounds.add(new AABB(0, 0, 0, 3, 5, 3).move(pos));
        node.createElevatorShaft = true;
        node.connectorUsed.add(true);
        node.connectorUsed.add(true);
        node.connectorUsed.add(exitUsed);
        return node;
    }

    private static Map<String, MapTemplate> templates(final MapTemplate... tpls) {
        final Map<String, MapTemplate> map = new HashMap<>();
        for (final MapTemplate tpl : tpls) {
            map.put(tpl.id(), tpl);
        }
        return map;
    }

    private static void partC() {
        final MapTemplate createTpl = createShaftTemplate("cshaft", true);
        final Map<String, MapTemplate> tpls = templates(createTpl);
        final BlockPos base = new BlockPos(100, 64, -200);
        final List<PlacedNode> stack = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            stack.add(createShaftNode(i, "cshaft", base.offset(0, 5 * i, 0), true));
        }

        // Subtype predicate.
        check("C create template recognized", CreateElevatorAssembler.isCreateShaftTemplate(createTpl));
        check("C null template rejected", !CreateElevatorAssembler.isCreateShaftTemplate(null));
        final MapTemplate nativeTpl = new MapTemplate("nshaft").role(TemplateRole.SHAFT);
        nativeTpl.addConnector(new TemplateConnector(0, -0.5, 0, Direction.DOWN, "elevator_shaft", "core", 0, null));
        check("C native subtype NOT create", !CreateElevatorAssembler.isCreateShaftTemplate(nativeTpl));

        // Grouping: same column stacks together; a different XZ separates.
        final List<PlacedNode> twoStacks = new ArrayList<>(stack);
        twoStacks.add(createShaftNode(9, "cshaft", new BlockPos(200, 64, -200), true));
        final Map<ElevatorLogic.Column, List<PlacedNode>> groups = CreateElevatorAssembler.groupCreateStacks(twoStacks, tpls);
        check("C two columns grouped", groups.size() == 2);
        check("C first column 3 nodes", groups.values().iterator().next().size() == 3);

        // Native shaft nodes are ignored by Create grouping.
        final PlacedNode nativeNode = new PlacedNode(50, "nshaft", base, Rotation.NONE, Mirror.NONE, "core", TemplateRole.SHAFT, false);
        nativeNode.bounds.add(new AABB(0, 0, 0, 3, 5, 3).move(base));
        nativeNode.elevatorShaft = true;
        check("C native node ignored by create grouping",
                CreateElevatorAssembler.groupCreateStacks(List.of(nativeNode), templates(nativeTpl)).isEmpty());

        // Floor derivation reuses the canonical native semantics verbatim.
        final List<Integer> floors = CreateElevatorAssembler.deriveFloors(stack, tpls);
        check("C three floors derived", floors.size() == 3);
        check("C floors ascending [65,70,75]", floors.equals(List.of(65, 70, 75)));
        check("C reuse == ElevatorLogic.deriveFloors", floors.equals(ElevatorLogic.deriveFloors(stack, tpls)));

        // Sealed exits -> no elevator (fewer than 2 stops).
        final List<PlacedNode> sealed = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            sealed.add(createShaftNode(i, "cshaft", base.offset(0, 5 * i, 0), false));
        }
        check("C sealed exits no elevator", CreateElevatorAssembler.deriveFloors(sealed, tpls).isEmpty());
    }

    // ------------------------------------------------------------------
    // Part D — mirror-skip decision
    // ------------------------------------------------------------------

    private static void partD() {
        check("D NONE safe", !CreateTransferHook.isMirrorUnsafe(Mirror.NONE));
        check("D null safe", !CreateTransferHook.isMirrorUnsafe(null));
        check("D LEFT_RIGHT unsafe", CreateTransferHook.isMirrorUnsafe(Mirror.LEFT_RIGHT));
        check("D FRONT_BACK unsafe", CreateTransferHook.isMirrorUnsafe(Mirror.FRONT_BACK));
    }

    // ------------------------------------------------------------------
    // Part E — NBT snapshot round-trip + helpers
    // ------------------------------------------------------------------

    private static void partE() {
        // Build a Create kinetic snapshot sub-tag.
        final CompoundTag entry = new CompoundTag();
        entry.putInt(CreateTransferHook.KEY_REL_X, 1);
        entry.putInt(CreateTransferHook.KEY_REL_Y, 2);
        entry.putInt(CreateTransferHook.KEY_REL_Z, 3);
        entry.putString(CreateTransferHook.KEY_TYPE, "bearing");
        entry.putFloat(CreateTransferHook.KEY_SPEED, 32.5f);
        final CompoundTag kinetic = new CompoundTag();
        kinetic.putFloat("Speed", 32.5f);
        entry.put(CreateTransferHook.KEY_KINETIC, kinetic);
        final ListTag entries = new ListTag();
        entries.add(entry);
        final CompoundTag createSub = new CompoundTag();
        createSub.put(CreateTransferHook.KEY_CONTRAPTIONS, entries);
        final CompoundTag transfer = new CompoundTag();
        transfer.put(CreateTransferHook.ID, createSub);

        // Round-trip through MapTemplate persistence.
        final MapTemplate tpl = new MapTemplate("rt");
        tpl.transferTag(transfer);
        final MapTemplate loaded = MapTemplate.fromTag(tpl.toTag());
        final CompoundTag gotSub = loaded.transferTag().getCompound(CreateTransferHook.ID);
        check("E transfer sub-tag survived", gotSub.contains(CreateTransferHook.KEY_CONTRAPTIONS, Tag.TAG_LIST));
        final CompoundTag gotEntry = gotSub.getList(CreateTransferHook.KEY_CONTRAPTIONS, Tag.TAG_COMPOUND).getCompound(0);
        check("E RelX survived", gotEntry.getInt(CreateTransferHook.KEY_REL_X) == 1);
        check("E RelY survived", gotEntry.getInt(CreateTransferHook.KEY_REL_Y) == 2);
        check("E RelZ survived", gotEntry.getInt(CreateTransferHook.KEY_REL_Z) == 3);
        check("E Type survived", gotEntry.getString(CreateTransferHook.KEY_TYPE).equals("bearing"));
        check("E Speed survived", Math.abs(gotEntry.getFloat(CreateTransferHook.KEY_SPEED) - 32.5f) < 1.0e-6);
        check("E Kinetic survived", Math.abs(gotEntry.getCompound(CreateTransferHook.KEY_KINETIC).getFloat("Speed") - 32.5f) < 1.0e-6);

        // Legacy template (no Transfer) loads with an empty transfer tag.
        final MapTemplate legacy = new MapTemplate("legacy");
        final MapTemplate legacyLoaded = MapTemplate.fromTag(legacy.toTag());
        check("E legacy empty transfer", legacyLoaded.transferTag().isEmpty());

        // PlacedNode.createElevatorShaft persistence.
        final PlacedNode node = new PlacedNode(0, "cshaft", BlockPos.ZERO, Rotation.NONE, Mirror.NONE, "core", TemplateRole.SHAFT, false);
        node.createElevatorShaft = true;
        check("E node createShaft round-trip", PlacedNode.fromTag(node.toTag()).createElevatorShaft);
        final PlacedNode legacyNode = new PlacedNode();
        check("E legacy node createShaft false", !PlacedNode.fromTag(legacyNode.toTag()).createElevatorShaft);

        // Capture-origin / in-bounds helpers.
        final AABB box = new AABB(10, 64, -200, 13, 69, -197);
        check("E captureOrigin hull min", CreateTransferHook.captureOrigin(List.of(box)).equals(new BlockPos(10, 64, -200)));
        check("E inBounds center inside", CreateTransferHook.inBounds(List.of(box), new BlockPos(11, 65, -199)));
        check("E inBounds outside", !CreateTransferHook.inBounds(List.of(box), new BlockPos(20, 65, -199)));
        check("E captureOrigin empty -> ZERO", CreateTransferHook.captureOrigin(List.of()).equals(BlockPos.ZERO));
    }

    // ------------------------------------------------------------------
    // Part F — captureComplete (M-7) dispatch order + fail-once isolation
    // ------------------------------------------------------------------

    private static void partF() {
        TransferHooks.reset();
        final List<String> log = new ArrayList<>();
        TransferHooks.register(new SubsystemTransferHook() {
            @Override
            public String id() {
                return "ok";
            }

            @Override
            public void onCapture(final ServerLevel level, final List<AABB> bounds, final CompoundTag out) {
            }

            @Override
            public void onPlace(final ServerLevel level, final BlockPos origin, final Rotation r, final Mirror m,
                                final CompoundTag snap, final String mapId) {
            }

            @Override
            public void onClear(final ServerLevel level, final List<AABB> hulls, final String mapId) {
            }

            @Override
            public void onCaptureComplete(final ServerLevel level, final List<AABB> bounds) {
                log.add("done:ok");
            }
        });
        TransferHooks.register(new SubsystemTransferHook() {
            @Override
            public String id() {
                return "boom";
            }

            @Override
            public void onCapture(final ServerLevel level, final List<AABB> bounds, final CompoundTag out) {
            }

            @Override
            public void onPlace(final ServerLevel level, final BlockPos origin, final Rotation r, final Mirror m,
                                final CompoundTag snap, final String mapId) {
            }

            @Override
            public void onClear(final ServerLevel level, final List<AABB> hulls, final String mapId) {
            }

            @Override
            public void onCaptureComplete(final ServerLevel level, final List<AABB> bounds) {
                log.add("done:boom");
                throw new IllegalStateException("boom-complete");
            }
        });
        TransferHooks.register(new SubsystemTransferHook() {
            @Override
            public String id() {
                return "ok2";
            }

            @Override
            public void onCapture(final ServerLevel level, final List<AABB> bounds, final CompoundTag out) {
            }

            @Override
            public void onPlace(final ServerLevel level, final BlockPos origin, final Rotation r, final Mirror m,
                                final CompoundTag snap, final String mapId) {
            }

            @Override
            public void onClear(final ServerLevel level, final List<AABB> hulls, final String mapId) {
            }

            @Override
            public void onCaptureComplete(final ServerLevel level, final List<AABB> bounds) {
                log.add("done:ok2");
            }
        });
        final List<AABB> bounds = List.of(new AABB(0, 0, 0, 1, 1, 1));
        TransferHooks.captureComplete(null, bounds);
        check("F captureComplete order + survivor", log.equals(List.of("done:ok", "done:boom", "done:ok2")));
        // Fail-once: the throwing hook is disabled; a second dispatch skips it, survivors still run.
        log.clear();
        TransferHooks.captureComplete(null, bounds);
        check("F fail-once no retry", log.equals(List.of("done:ok", "done:ok2")));
        TransferHooks.reset();
    }

    // ------------------------------------------------------------------

    private static void check(final String name, final boolean ok) {
        checks++;
        if (!ok) {
            failures++;
            System.out.println("FAIL: " + name);
        }
    }

    private TransferSpiTest() {
    }
}
