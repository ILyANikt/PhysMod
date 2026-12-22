package com.physmod.compat.vs2;

import com.physmod.mapgen.MapgenTransform;
import com.physmod.mapgen.model.MapTemplate;
import com.physmod.mapgen.transfer.SubsystemTransferHook;
import com.physmod.mapgen.transfer.TransferHooks;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.phys.AABB;

import java.util.List;
import java.util.Map;

/**
 * Standalone HEADLESS regression for mapgen 13.5 PART L3 (VS2 / Valkyrien Skies 2 ship transfer).
 *
 * <p>Run: {@code java -cp <test runtime classpath> com.physmod.compat.vs2.VsTransferTest}
 * (no Minecraft launch / ServerLevel; mirrors the MapgenFidelityTest / TransferSpiTest harness). Exits
 * non-zero on any failed assertion. Pure logic + NBT only — the VS2-importing {@code VsShipOps} is never
 * class-loaded because the headless guard ({@code ModList.get() == null}) keeps the lane inactive.
 *
 * <ul>
 *   <li>A: VS2-absent graceful skip — the hook is a no-op headless (no FML ModList), registers/dispatches
 *       safely in the SPI, produces no {@code vs2} sub-tag, and is never fail-once-disabled.</li>
 *   <li>B: shipId remap map correctness ({@code oldShipId → newShipId}) + invalid-pair rejection.</li>
 *   <li>C: double-precision shipyard↔world round-trip at ±20M (no float loss) + offset/yaw transform
 *       convention parity with {@code MapgenTransform}.</li>
 *   <li>D: SPI version-probe selection (2.4 Vsi markers vs 2.3 old-core class names) + real classpath probe.</li>
 *   <li>E: mirror-unsafe SKIP decision for VS2 mechanisms.</li>
 *   <li>F: snapshot NBT round-trip (legacy-absent-safe) through {@code MapTemplate.transferTag} persistence.</li>
 *   <li>G: VS2-free session registry holder (v0.1.55 C-2/M-5) — reset-on-start semantics,
 *       unloaded-id retention decision table, left-static block tracking.</li>
 * </ul>
 */
public final class VsTransferTest {

    private static int failures = 0;
    private static int checks = 0;

    public static void main(final String[] args) {
        partA();
        partB();
        partC();
        partD();
        partE();
        partF();
        partG();
        System.out.println();
        System.out.println("VsTransferTest: " + checks + " checks, " + failures + " failures");
        if (failures > 0) {
            System.out.println("RESULT: FAIL");
            System.exit(1);
        }
        System.out.println("RESULT: PASS");
    }

    // ------------------------------------------------------------------
    // Part A — VS2-absent graceful skip
    // ------------------------------------------------------------------

    private static void partA() {
        // Headless has no FML ModList -> the availability gate is false regardless of classpath.
        check("A guard unavailable headless", !VsTransferReflect.available());
        check("A hook isAvailable false", !VsTransferHook.isAvailable());

        final VsTransferHook hook = new VsTransferHook();
        check("A hook id", hook.id().equals("vs2"));

        // All three callbacks are safe no-ops without VS2 (null level tolerated by the guard).
        final CompoundTag out = new CompoundTag();
        hook.onCapture(null, List.of(new AABB(0, 0, 0, 1, 1, 1)), out);
        check("A onCapture no-op", out.isEmpty());
        hook.onPlace(null, BlockPos.ZERO, Rotation.NONE, Mirror.NONE, new CompoundTag(), "map");
        hook.onClear(null, List.of(new AABB(0, 0, 0, 1, 1, 1)), "map");
        check("A onPlace/onClear no-op survived", true);

        // Registering + dispatching through the SPI is safe and produces no vs2 sub-tag; the hook is
        // never fail-once-disabled (it returns normally, never throws).
        TransferHooks.reset();
        TransferHooks.register(hook);
        final CompoundTag transfer = new CompoundTag();
        TransferHooks.capture(null, List.of(new AABB(0, 0, 0, 1, 1, 1)), transfer);
        check("A SPI capture no vs2 sub-tag", !transfer.contains("vs2"));
        TransferHooks.place(null, BlockPos.ZERO, Rotation.NONE, Mirror.NONE, transfer, "map");
        TransferHooks.clear(null, List.of(new AABB(0, 0, 0, 1, 1, 1)), "map");
        check("A SPI dispatch hook stays active", TransferHooks.isActive("vs2"));
        TransferHooks.reset();
    }

    // ------------------------------------------------------------------
    // Part B — shipId remap correctness
    // ------------------------------------------------------------------

    private static void partB() {
        final Map<Long, Long> remap = VsShipMath.remap(42L, 100L);
        check("B remap size 1", remap.size() == 1);
        check("B remap 42->100", remap.get(42L) == 100L);
        check("B remapId applies", VsShipMath.remapId(remap, 42L) == 100L);
        check("B remapId passthrough", VsShipMath.remapId(remap, 7L) == 7L);

        // Invalid pairs yield an empty map (ship ids are >= 0; self-map is a no-op).
        check("B negative old rejected", VsShipMath.remap(-1L, 100L).isEmpty());
        check("B negative new rejected", VsShipMath.remap(42L, -5L).isEmpty());
        check("B self map rejected", VsShipMath.remap(42L, 42L).isEmpty());
        check("B zero ids valid", VsShipMath.remap(0L, 1L).get(0L) == 1L);
        check("B remapId empty passthrough", VsShipMath.remapId(VsShipMath.remap(-1L, 5L), 42L) == 42L);
    }

    // ------------------------------------------------------------------
    // Part C — double-precision shipyard math + transform convention parity
    // ------------------------------------------------------------------

    private static void partC() {
        // Round-trip fractional shipyard coords at the ±20M reserved region with DOUBLE math: exact.
        final double[] yards = {20_000_000.5d, -20_000_000.25d, 19_999_999.75d, -19_999_999.125d, 0.5d};
        final double[] offsets = {-20_000_000.0d, 20_000_000.0d, 123.456d, -0.001d};
        int exact = 0, total = 0;
        for (final double yard : yards) {
            for (final double off : offsets) {
                total++;
                if (VsShipMath.roundTripYard(yard, off) == yard) {
                    exact++;
                }
            }
        }
        check("C double round-trip exact at ±20M (" + exact + "/" + total + ")", exact == total);

        // A FLOAT pipeline loses the fractional part at 20M — demonstrates why double is mandated.
        final double yard = 20_000_000.5d;
        final double off = -20_000_000.0d;
        final float floatRoundTrip = (float) ((float) (yard + off) - off);
        check("C float round-trip loses precision", floatRoundTrip != yard);
        check("C double keeps fraction", VsShipMath.roundTripYard(yard, off) == yard);

        // Offset transform parity with MapgenTransform for all rot×mirror over an integer grid.
        int parity = 0, parityTotal = 0;
        for (final Rotation rot : Rotation.values()) {
            for (final Mirror mir : Mirror.values()) {
                for (int x = -3; x <= 3; x++) {
                    for (int y = 0; y <= 4; y++) {
                        for (int z = -3; z <= 3; z++) {
                            parityTotal++;
                            final double[] a = VsShipMath.transformOffset(x, y, z, rot, mir);
                            final double[] b = MapgenTransform.transformOffset(x, y, z, rot, mir);
                            if (a[0] == b[0] && a[1] == b[1] && a[2] == b[2]) {
                                parity++;
                            }
                        }
                    }
                }
            }
        }
        check("C offset parity with MapgenTransform (" + parity + "/" + parityTotal + ")", parity == parityTotal);

        // Light yaw parity (CW convention) with MapgenTransform.transformYaw.
        int yawParity = 0, yawTotal = 0;
        for (final Rotation rot : Rotation.values()) {
            for (final Mirror mir : Mirror.values()) {
                for (float yaw = -360f; yaw <= 360f; yaw += 45f) {
                    yawTotal++;
                    if (VsShipMath.transformYaw(yaw, rot, mir) == MapgenTransform.transformYaw(yaw, rot, mir)) {
                        yawParity++;
                    }
                }
            }
        }
        check("C light yaw parity (" + yawParity + "/" + yawTotal + ")", yawParity == yawTotal);

        // Loot yaw uses the OPPOSITE (CCW) rotation: NONE/LEFT_RIGHT 90 -> 180-90=90 ; subtract CW.
        check("C loot yaw NONE", VsShipMath.transformLootYaw(90f, Rotation.NONE, Mirror.NONE) == 90f);
        check("C loot yaw CW90 subtracts", VsShipMath.transformLootYaw(90f, Rotation.CLOCKWISE_90, Mirror.NONE) == 0f);
        check("C loot yaw LR mirror", VsShipMath.transformLootYaw(90f, Rotation.NONE, Mirror.LEFT_RIGHT) == 90f);
        check("C loot yaw FB mirror", VsShipMath.transformLootYaw(90f, Rotation.NONE, Mirror.FRONT_BACK) == -90f);
    }

    // ------------------------------------------------------------------
    // Part D — SPI version-probe selection (old-core vs Vsi class names)
    // ------------------------------------------------------------------

    private static void partD() {
        // Pure decision table (mirrors VsCompatProvider): 2.4 needs BOTH Vsi markers; else 2.3 old-core.
        check("D 24 both markers", VsShipMath.selectGeneration(true, true, false).equals(VsShipMath.GEN_24));
        check("D 24 wins over 23", VsShipMath.selectGeneration(true, true, true).equals(VsShipMath.GEN_24));
        check("D 23 old-core only", VsShipMath.selectGeneration(false, false, true).equals(VsShipMath.GEN_23));
        check("D 23 needs both 24 absent", VsShipMath.selectGeneration(true, false, true).equals(VsShipMath.GEN_23));
        check("D 23 facade-only not 24", VsShipMath.selectGeneration(false, true, true).equals(VsShipMath.GEN_23));
        check("D absent none", VsShipMath.selectGeneration(false, false, false).equals(VsShipMath.GEN_ABSENT));
        check("D listener-only absent", VsShipMath.selectGeneration(true, false, false).equals(VsShipMath.GEN_ABSENT));

        // Real classpath probe: VS2 may or may not be on the test runtime classpath (optional dep).
        // Assert CONSISTENCY between the probe and the actual marker presence, not a fixed generation.
        final String gen = VsTransferReflect.probeGeneration();
        check("D real probe is a valid generation",
                gen.equals(VsShipMath.GEN_24) || gen.equals(VsShipMath.GEN_23) || gen.equals(VsShipMath.GEN_ABSENT));
        final boolean has24 = VsTransferReflect.classPresent(VsTransferReflect.MARKER_24_LISTENER)
                && VsTransferReflect.classPresent(VsTransferReflect.MARKER_24_FACADE);
        check("D probe consistent with 2.4 markers", has24 == gen.equals(VsShipMath.GEN_24));
        check("D absent probe when no markers", has24 || !gen.equals(VsShipMath.GEN_24));
        // A name that cannot exist probes absent without throwing (fail-once class presence).
        check("D bogus marker absent", !VsTransferReflect.classPresent("org.valkyrienskies.DoesNotExist"));
    }

    // ------------------------------------------------------------------
    // Part E — mirror-unsafe SKIP decision
    // ------------------------------------------------------------------

    private static void partE() {
        check("E NONE safe", !VsShipMath.isMirrorUnsafe(Mirror.NONE));
        check("E null safe", !VsShipMath.isMirrorUnsafe(null));
        check("E LEFT_RIGHT unsafe", VsShipMath.isMirrorUnsafe(Mirror.LEFT_RIGHT));
        check("E FRONT_BACK unsafe", VsShipMath.isMirrorUnsafe(Mirror.FRONT_BACK));
    }

    // ------------------------------------------------------------------
    // Part F — snapshot NBT round-trip (legacy-absent-safe)
    // ------------------------------------------------------------------

    private static VsShipSnapshot sampleSnapshot() {
        final VsShipSnapshot s = new VsShipSnapshot();
        s.oldShipId = 42L;
        s.slug = "test_ship";
        s.scale = 1.0d;
        s.worldMinRelX = 10.5d;
        s.worldMinRelY = 64.0d;
        s.worldMinRelZ = -200.25d;
        s.yardMinX = 20_000_000;
        s.yardMinY = 64;
        s.yardMinZ = -20_000_000;
        final CompoundTag state = new CompoundTag();
        state.putString("Name", "minecraft:stone");
        final CompoundTag be = new CompoundTag();
        be.putString("foo", "bar");
        s.blocks.add(new VsShipSnapshot.BlockEntry(1, 2, 3, state, be));
        s.blocks.add(new VsShipSnapshot.BlockEntry(0, 0, 0, state, null));
        final CompoundTag light = new CompoundTag();
        light.putString("id", "l1");
        s.lights.add(new VsShipSnapshot.LightEntry(0.5d, 1.5d, 2.5d, light));
        final CompoundTag lootNbt = new CompoundTag();
        lootNbt.putString("SpotId", "s1");
        s.loot.add(new VsShipSnapshot.LootEntry(1.25d, 0.0d, 2.75d, 90f, 0f, 0f, lootNbt));
        return s;
    }

    private static void partF() {
        final VsShipSnapshot s = sampleSnapshot();
        final VsShipSnapshot r = VsShipSnapshot.fromTag(s.toTag());
        check("F oldShipId survived", r.oldShipId == 42L);
        check("F slug survived", r.slug.equals("test_ship"));
        check("F scale survived", r.scale == 1.0d);
        check("F worldMinRelX survived", r.worldMinRelX == 10.5d);
        check("F worldMinRelZ survived", r.worldMinRelZ == -200.25d);
        check("F yardMinX survived", r.yardMinX == 20_000_000);
        check("F yardMinZ survived", r.yardMinZ == -20_000_000);
        check("F block count survived", r.blocks.size() == 2);
        check("F block offset survived", r.blocks.get(0).x == 1 && r.blocks.get(0).y == 2 && r.blocks.get(0).z == 3);
        check("F block state survived", r.blocks.get(0).state.getString("Name").equals("minecraft:stone"));
        check("F block BE survived", r.blocks.get(0).be != null && r.blocks.get(0).be.getString("foo").equals("bar"));
        check("F null BE stays null", r.blocks.get(1).be == null);
        check("F light count survived", r.lights.size() == 1);
        check("F light offset survived", r.lights.get(0).x == 0.5d && r.lights.get(0).z == 2.5d);
        check("F loot count survived", r.loot.size() == 1);
        check("F loot pose survived", r.loot.get(0).yaw == 90f && r.loot.get(0).x == 1.25d);

        // Round-trip through MapTemplate.transferTag persistence (the "vs2" hook sub-tag).
        final CompoundTag sub = new CompoundTag();
        final ListTag ships = new ListTag();
        ships.add(s.toTag());
        sub.put(VsShipOps.KEY_SHIPS, ships);
        final CompoundTag transfer = new CompoundTag();
        transfer.put(VsTransferHook.ID, sub);
        final MapTemplate tpl = new MapTemplate("vsrt");
        tpl.transferTag(transfer);
        final MapTemplate loaded = MapTemplate.fromTag(tpl.toTag());
        final CompoundTag gotSub = loaded.transferTag().getCompound(VsTransferHook.ID);
        check("F transfer sub-tag survived", gotSub.contains(VsShipOps.KEY_SHIPS, Tag.TAG_LIST));
        final VsShipSnapshot got = VsShipSnapshot.fromTag(
                gotSub.getList(VsShipOps.KEY_SHIPS, Tag.TAG_COMPOUND).getCompound(0));
        check("F persisted oldShipId", got.oldShipId == 42L);
        check("F persisted blocks", got.blocks.size() == 2);
        check("F persisted yardMin", got.yardMinX == 20_000_000);

        // Legacy-absent-safe: an empty tag yields defaults; a legacy template has no vs2 sub-tag.
        final VsShipSnapshot empty = VsShipSnapshot.fromTag(new CompoundTag());
        check("F legacy default oldShipId", empty.oldShipId == -1L);
        check("F legacy default scale", empty.scale == 1.0d);
        check("F legacy empty lists", empty.blocks.isEmpty() && empty.lights.isEmpty() && empty.loot.isEmpty());
        final MapTemplate legacy = new MapTemplate("legacy");
        final MapTemplate legacyLoaded = MapTemplate.fromTag(legacy.toTag());
        check("F legacy empty transfer", legacyLoaded.transferTag().isEmpty());
        check("F legacy no vs2 sub-tag", !legacyLoaded.transferTag().contains(VsTransferHook.ID));
    }

    // ------------------------------------------------------------------
    // Part G — VS2-free session registry holder (C-2 reset + M-5 retention)
    // ------------------------------------------------------------------

    private static void partG() {
        // The holder imports NO VS2 type — this test running headless (no FML, VS2 lane inactive)
        // proves common lifecycle events can call reset() without NoClassDefFoundError.
        VsShipRegistry.reset();
        check("G holder starts empty", VsShipRegistry.shipKeyCount() == 0 && VsShipRegistry.staticKeyCount() == 0);

        VsShipRegistry.registerShip("minecraft:overworld|map", 42L);
        VsShipRegistry.registerShip("minecraft:overworld|map", 43L);
        check("G ships tracked", VsShipRegistry.ships("minecraft:overworld|map").contains(42L)
                && VsShipRegistry.ships("minecraft:overworld|map").contains(43L));
        check("G other key untracked", VsShipRegistry.ships("minecraft:the_nether|map") == null);

        // M-5 decision table: drop ONLY on confirmed deletion (unloaded AND not existing).
        check("G unloaded+exists retained", !VsShipRegistry.dropOnAbsent(false, true));
        check("G unloaded+gone dropped", VsShipRegistry.dropOnAbsent(false, false));
        check("G loaded never dropped by scan", !VsShipRegistry.dropOnAbsent(true, true));
        check("G loaded+gone not a scan drop", !VsShipRegistry.dropOnAbsent(true, false));

        // Retention semantics on the live set: an unloaded-but-existing id stays tracked.
        final java.util.Set<Long> ids = VsShipRegistry.ships("minecraft:overworld|map");
        if (!VsShipRegistry.dropOnAbsent(false, true)) {
            // simulate the clear() scan keeping the unloaded id
        } else {
            ids.remove(42L);
        }
        check("G unloaded id retained in registry", ids.contains(42L));
        if (VsShipRegistry.dropOnAbsent(false, false)) {
            ids.remove(43L); // confirmed deleted
        }
        check("G confirmed-deleted id dropped", !ids.contains(43L));

        // Left-static tracking (assembly failure) — regen can find the blocks.
        VsShipRegistry.registerStatic("minecraft:overworld|map",
                List.of(new BlockPos(1, 2, 3), new BlockPos(4, 5, 6)));
        check("G static blocks tracked", VsShipRegistry.staticBlocks("minecraft:overworld|map").size() == 2);
        check("G static key counted", VsShipRegistry.staticKeyCount() == 1);

        // C-2: reset-on-start (ServerAboutToStart/ServerStopped route through the holder).
        VsShipRegistry.reset();
        check("G reset clears ships", VsShipRegistry.ships("minecraft:overworld|map") == null
                && VsShipRegistry.shipKeyCount() == 0);
        check("G reset clears statics", VsShipRegistry.staticBlocks("minecraft:overworld|map") == null
                && VsShipRegistry.staticKeyCount() == 0);

        // Cross-world aliasing guard: after reset, a re-registered id in a NEW world key is independent.
        VsShipRegistry.registerShip("minecraft:the_nether|map", 42L);
        check("G new-world key independent", VsShipRegistry.ships("minecraft:overworld|map") == null
                && VsShipRegistry.ships("minecraft:the_nether|map").contains(42L));
        VsShipRegistry.reset();
    }

    // ------------------------------------------------------------------

    private static void check(final String name, final boolean ok) {
        checks++;
        if (!ok) {
            failures++;
            System.out.println("FAIL: " + name);
        }
    }

    private VsTransferTest() {
    }
}
