package com.physmod.mapgen.transfer;

import com.physmod.ambient.zone.AmbientZone;
import com.physmod.ambient.zone.ZoneSet;
import com.physmod.compat.decormod.DecorPropBridge;
import com.physmod.config.PhysModServerConfig.CommandBlockPolicy;
import com.physmod.lights.model.LightData;
import com.physmod.lights.model.LightKeyframe;
import com.physmod.mapgen.MapgenTransform;
import com.physmod.mapgen.model.MapTemplate;
import com.physmod.mapgen.transfer.hooks.DecorModHook;
import com.physmod.mapgen.transfer.hooks.FogHook;
import com.physmod.mapgen.transfer.hooks.LightHook;
import com.physmod.mapgen.transfer.hooks.LootHook;
import com.physmod.mapgen.transfer.hooks.TransferBounds;
import com.physmod.postfx.model.FogEmitterConfig;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;

/**
 * Standalone HEADLESS regression for mapgen 13.5 PART L1 (FrontMine module binding).
 *
 * <p>Run: {@code java -cp <test runtime classpath> com.physmod.mapgen.transfer.ModuleTransferTest}
 * (no Minecraft launch / ServerLevel; mirrors the MapgenFidelityTest harness). Exits non-zero on any
 * failed assertion. Pure logic + NBT only — no registry bootstrap required.
 *
 * <ul>
 *   <li>A: {@link ZoneTransform} rotates ALL CSG add/cut boxes for 4 rot × 3 mirror + translate
 *       (exact AABB assertions against an independent corner-transform implementation).</li>
 *   <li>B: {@link CommandBlockRewriter} absolute triples / volume selectors / ~ relative / quoted
 *       strings / NBT / zone names / text commands + SKIP/VERBATIM policies.</li>
 *   <li>C: loot yaw −rotDeg vs light +rotDeg (opposite conventions) + mirror branches; fog
 *       offset + yaw transform (H-4: LEFT_RIGHT 180−yaw / FRONT_BACK −yaw, then −rotDeg).</li>
 *   <li>D: SoundPlayer POINT-source sourcePoint transform.</li>
 *   <li>E: DecorMod-absent graceful skip + pure prop NBT transform (pos/quat/mirror-scale).</li>
 *   <li>F: caps — 256 entries/kind, 32 keyframes, 256 zone boxes.</li>
 *   <li>G: transferTag round-trip through {@link MapTemplate} persistence + per-kind toggles.</li>
 *   <li>H: create/vs2 compat-kind counts + toggles (13.5 completion), legacy counts unchanged,
 *       S2C binding packet 8-row encode/decode round-trip.</li>
 * </ul>
 */
public final class ModuleTransferTest {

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
        partH();
        partI();
        System.out.println();
        System.out.println("ModuleTransferTest: " + checks + " checks, " + failures + " failures");
        if (failures > 0) {
            System.out.println("RESULT: FAIL");
            System.exit(1);
        }
        System.out.println("RESULT: PASS");
    }

    // ------------------------------------------------------------------
    // Part A — ZoneTransform: ALL CSG add/cut boxes, 4 rot × 3 mirror + translate
    // ------------------------------------------------------------------

    private static void partA() {
        // Composite zone: union add minus a CSG cut (6-box decomposition).
        final ZoneSet src = new ZoneSet();
        src.add(new AmbientZone(0, 0, 0, 10, 4, 10));
        src.add(new AmbientZone(12, 0, 0, 16, 4, 6));
        src.cut(new AmbientZone(2, 1, 2, 5, 3, 5));
        final int pieceCount = src.size();
        check("A CSG decomposition produced pieces", pieceCount > 2);

        final Vec3 center = new Vec3(1, 2, 3);
        final Vec3 offset = new Vec3(100, 64, -200);
        int combos = 0;
        for (final Rotation rot : Rotation.values()) {
            for (final Mirror mir : Mirror.values()) {
                final ZoneSet out = ZoneTransform.rotateTranslate(src, center, rot.ordinal(), mir, offset);
                check("A piece count preserved rot=" + rot + " mir=" + mir, out.size() == pieceCount);
                for (int i = 0; i < pieceCount; i++) {
                    final AABB expected = expectedBox(src.zones().get(i).box(), center, rot.ordinal(), mir, offset);
                    final AABB actual = out.zones().get(i).box();
                    check("A exact AABB rot=" + rot + " mir=" + mir + " box=" + i, expected.equals(actual));
                }
                // Membership equivalence on a sample grid: p in src ⇔ T(p) in out.
                for (int x = -1; x <= 17; x += 2) {
                    for (int y = 0; y <= 4; y += 2) {
                        for (int z = -1; z <= 11; z += 2) {
                            final Vec3 p = new Vec3(x + 0.5, y + 0.5, z + 0.5);
                            final Vec3 tp = expectedPoint(p, center, rot.ordinal(), mir, offset);
                            check("A membership rot=" + rot + " mir=" + mir + " p=" + p,
                                    src.contains(p) == out.contains(tp));
                        }
                    }
                }
                combos++;
            }
        }
        check("A all 12 combos ran", combos == 12);

        // Rebase helper: world → template-local.
        final ZoneSet world = new ZoneSet();
        world.add(new AmbientZone(100, 64, -200, 110, 68, -190));
        final ZoneSet local = ZoneTransform.rebase(world, new Vec3(100, 64, -200));
        check("A rebase exact", local.zones().get(0).box().equals(new AABB(0, 0, 0, 10, 4, 10)));

        // Rotation-enum overload parity.
        final ZoneSet viaEnum = ZoneTransform.rotateTranslate(src, center, Rotation.CLOCKWISE_90, Mirror.LEFT_RIGHT, offset);
        final ZoneSet viaSteps = ZoneTransform.rotateTranslate(src, center, 1, Mirror.LEFT_RIGHT, offset);
        check("A enum overload parity", viaEnum.sameZones(viaSteps));
    }

    /** Independent corner-transform implementation (mirror first, then CW steps) — the test oracle. */
    private static AABB expectedBox(final AABB box, final Vec3 center, final int steps, final Mirror mirror, final Vec3 offset) {
        double minX = Double.POSITIVE_INFINITY, minY = Double.POSITIVE_INFINITY, minZ = Double.POSITIVE_INFINITY;
        double maxX = Double.NEGATIVE_INFINITY, maxY = Double.NEGATIVE_INFINITY, maxZ = Double.NEGATIVE_INFINITY;
        for (int i = 0; i < 8; i++) {
            final double cx = (i & 1) == 0 ? box.minX : box.maxX;
            final double cy = (i & 2) == 0 ? box.minY : box.maxY;
            final double cz = (i & 4) == 0 ? box.minZ : box.maxZ;
            final Vec3 t = expectedPoint(new Vec3(cx, cy, cz), center, steps, mirror, offset);
            minX = Math.min(minX, t.x);
            minY = Math.min(minY, t.y);
            minZ = Math.min(minZ, t.z);
            maxX = Math.max(maxX, t.x);
            maxY = Math.max(maxY, t.y);
            maxZ = Math.max(maxZ, t.z);
        }
        return new AABB(minX, minY, minZ, maxX, maxY, maxZ);
    }

    private static Vec3 expectedPoint(final Vec3 p, final Vec3 center, final int steps, final Mirror mirror, final Vec3 offset) {
        double x = p.x - center.x, y = p.y - center.y, z = p.z - center.z;
        if (mirror == Mirror.LEFT_RIGHT) {
            z = -z;
        } else if (mirror == Mirror.FRONT_BACK) {
            x = -x;
        }
        final double rx;
        final double rz;
        switch (steps & 3) {
            case 1 -> {
                rx = -z;
                rz = x;
            }
            case 2 -> {
                rx = -x;
                rz = -z;
            }
            case 3 -> {
                rx = z;
                rz = -x;
            }
            default -> {
                rx = x;
                rz = z;
            }
        }
        return new Vec3(center.x + offset.x + rx, center.y + offset.y + y, center.z + offset.z + rz);
    }

    // ------------------------------------------------------------------
    // Part B — CommandBlockRewriter
    // ------------------------------------------------------------------

    private static void partB() {
        final BlockPos zero = BlockPos.ZERO;
        final BlockPos dest = new BlockPos(100, 64, -200);

        // Pure translation.
        check("B translate setblock",
                CommandBlockRewriter.rewrite("/setblock 10 64 -200 minecraft:stone", zero, dest,
                        Rotation.NONE, Mirror.NONE, CommandBlockPolicy.REWRITE)
                        .equals("/setblock 110 128 -400 minecraft:stone"));
        // CW90 rotation around the origin: (10,64,-200) -> (200,64,10).
        check("B rot90 setblock",
                CommandBlockRewriter.rewrite("/setblock 10 64 -200 minecraft:stone", zero, zero,
                        Rotation.CLOCKWISE_90, Mirror.NONE, CommandBlockPolicy.REWRITE)
                        .equals("/setblock 200 64 10 minecraft:stone"));
        // LEFT_RIGHT mirror (vanilla Z-flip): (10,64,-200) -> (10,64,200).
        check("B mirror setblock",
                CommandBlockRewriter.rewrite("/setblock 10 64 -200 minecraft:stone", zero, zero,
                        Rotation.NONE, Mirror.LEFT_RIGHT, CommandBlockPolicy.REWRITE)
                        .equals("/setblock 10 64 200 minecraft:stone"));
        // FRONT_BACK mirror (vanilla X-flip).
        check("B mirror front_back",
                CommandBlockRewriter.rewrite("/setblock 10 64 -200 minecraft:stone", zero, zero,
                        Rotation.NONE, Mirror.FRONT_BACK, CommandBlockPolicy.REWRITE)
                        .equals("/setblock -10 64 -200 minecraft:stone"));
        // Two triples (fill): rot180 negates X and Z.
        check("B fill two triples",
                CommandBlockRewriter.rewrite("/fill 0 0 0 10 4 10 stone", zero, zero,
                        Rotation.CLOCKWISE_180, Mirror.NONE, CommandBlockPolicy.REWRITE)
                        .equals("/fill 0 0 0 -10 4 -10 stone"));
        // Three triples (clone).
        check("B clone three triples",
                CommandBlockRewriter.rewrite("/clone 1 2 3 4 5 6 7 8 9", zero, dest,
                        Rotation.NONE, Mirror.NONE, CommandBlockPolicy.REWRITE)
                        .equals("/clone 101 66 -197 104 69 -194 107 72 -191"));
        // Relative ~ untouched (pure and offset).
        check("B relative untouched",
                CommandBlockRewriter.rewrite("/setblock ~ ~1 ~-2 stone", zero, dest,
                        Rotation.CLOCKWISE_90, Mirror.LEFT_RIGHT, CommandBlockPolicy.REWRITE)
                        .equals("/setblock ~ ~1 ~-2 stone"));
        // Mixed triple untouched (executor-relative semantics cannot be transformed).
        check("B mixed untouched",
                CommandBlockRewriter.rewrite("/setblock 10 ~ -200 stone", zero, dest,
                        Rotation.CLOCKWISE_90, Mirror.NONE, CommandBlockPolicy.REWRITE)
                        .equals("/setblock 10 ~ -200 stone"));
        // Local ^ untouched.
        check("B local untouched",
                CommandBlockRewriter.rewrite("/tp @s ^1 ^ ^-1", zero, dest,
                        Rotation.CLOCKWISE_90, Mirror.NONE, CommandBlockPolicy.REWRITE)
                        .equals("/tp @s ^1 ^ ^-1"));
        // Volume selector: full absolute six-arg volume under CW90.
        check("B selector volume rot90",
                CommandBlockRewriter.rewrite("/tp @e[x=10,y=64,z=-200,dx=4,dy=2,dz=6] @s", zero, zero,
                        Rotation.CLOCKWISE_90, Mirror.NONE, CommandBlockPolicy.REWRITE)
                        .equals("/tp @e[x=194,y=64,z=10,dx=6,dy=2,dz=4] @s"));
        // Volume selector translation + other args preserved.
        check("B selector volume translate + distance kept",
                CommandBlockRewriter.rewrite("/kill @e[x=0,y=0,z=0,dx=2,dy=2,dz=2,distance=..5,type=cow]", zero, dest,
                        Rotation.NONE, Mirror.NONE, CommandBlockPolicy.REWRITE)
                        .equals("/kill @e[x=100,y=64,z=-200,dx=2,dy=2,dz=2,distance=..5,type=cow]"));
        // Partial volume untouched.
        check("B selector partial untouched",
                CommandBlockRewriter.rewrite("/kill @e[x=10,dx=4]", zero, dest,
                        Rotation.CLOCKWISE_90, Mirror.NONE, CommandBlockPolicy.REWRITE)
                        .equals("/kill @e[x=10,dx=4]"));
        // Relative volume untouched.
        check("B selector relative untouched",
                CommandBlockRewriter.rewrite("/kill @e[x=~1,y=64,z=-200,dx=4,dy=2,dz=6]", zero, dest,
                        Rotation.CLOCKWISE_90, Mirror.NONE, CommandBlockPolicy.REWRITE)
                        .equals("/kill @e[x=~1,y=64,z=-200,dx=4,dy=2,dz=6]"));
        // Zone names (word args) kept; coords in the same command rewritten.
        check("B zone names kept",
                CommandBlockRewriter.rewrite("/fm mapgen zone add core 0 0 0 10 4 10", zero, dest,
                        Rotation.NONE, Mirror.NONE, CommandBlockPolicy.REWRITE)
                        .equals("/fm mapgen zone add core 100 64 -200 110 68 -190"));
        // execute ... run subcommand coordinates rewritten.
        check("B execute run",
                CommandBlockRewriter.rewrite("/execute as @a at @s run setblock 5 6 7 stone", zero, dest,
                        Rotation.NONE, Mirror.NONE, CommandBlockPolicy.REWRITE)
                        .equals("/execute as @a at @s run setblock 105 70 -193 stone"));
        // Free-text messages never rewritten.
        check("B say protected",
                CommandBlockRewriter.rewrite("/say 1 2 3", zero, dest,
                        Rotation.NONE, Mirror.NONE, CommandBlockPolicy.REWRITE)
                        .equals("/say 1 2 3"));
        check("B run say protected",
                CommandBlockRewriter.rewrite("/execute as @a run say 1 2 3", zero, dest,
                        Rotation.NONE, Mirror.NONE, CommandBlockPolicy.REWRITE)
                        .equals("/execute as @a run say 1 2 3"));
        // NBT compound untouched (numbers inside are data, not coordinates).
        check("B nbt untouched",
                CommandBlockRewriter.rewrite("/summon cow 1 2 3 {Health:20,Pos:[10,64,-200]}", zero, dest,
                        Rotation.NONE, Mirror.NONE, CommandBlockPolicy.REWRITE)
                        .equals("/summon cow 101 66 -197 {Health:20,Pos:[10,64,-200]}"));
        // Quoted string untouched.
        check("B quoted untouched",
                CommandBlockRewriter.rewrite("/tellraw @p {\"text\":\"10 64 -200\"}", zero, dest,
                        Rotation.NONE, Mirror.NONE, CommandBlockPolicy.REWRITE)
                        .equals("/tellraw @p {\"text\":\"10 64 -200\"}"));
        // Non-coordinate numeric commands skipped (particle colors).
        check("B particle colors skipped",
                CommandBlockRewriter.rewrite("/particle dust 1 0 0 1 ~ ~ ~ 1 0 1 100", zero, dest,
                        Rotation.NONE, Mirror.NONE, CommandBlockPolicy.REWRITE)
                        .equals("/particle dust 1 0 0 1 ~ ~ ~ 1 0 1 100"));
        // M-6 (v0.1.55): playsound volume/pitch/minVolume triple is NOT coordinates — skipped whole.
        check("B playsound volume/pitch skipped",
                CommandBlockRewriter.rewrite("/playsound minecraft:entity.ender_dragon.growl ambient @a 10 64 -200 1 1 1",
                        zero, dest, Rotation.NONE, Mirror.NONE, CommandBlockPolicy.REWRITE)
                        .equals("/playsound minecraft:entity.ender_dragon.growl ambient @a 10 64 -200 1 1 1"));
        check("B playsound no-position skipped",
                CommandBlockRewriter.rewrite("/playsound minecraft:block.note_block.harp ambient @a 1 0.5 1", zero, dest,
                        Rotation.CLOCKWISE_90, Mirror.LEFT_RIGHT, CommandBlockPolicy.REWRITE)
                        .equals("/playsound minecraft:block.note_block.harp ambient @a 1 0.5 1"));
        check("B execute run playsound skipped",
                CommandBlockRewriter.rewrite("/execute as @a at @s run playsound minecraft:ui.button.click ambient @a 1 1 1",
                        zero, dest, Rotation.NONE, Mirror.NONE, CommandBlockPolicy.REWRITE)
                        .equals("/execute as @a at @s run playsound minecraft:ui.button.click ambient @a 1 1 1"));
        // Decimal absolute coordinates.
        check("B decimal coords",
                CommandBlockRewriter.rewrite("/tp @s 1.5 64.25 -200.5", zero, dest,
                        Rotation.NONE, Mirror.NONE, CommandBlockPolicy.REWRITE)
                        .equals("/tp @s 101.5 128.25 -400.5"));
        // tp with rotation: only the first triple is coordinates.
        check("B tp rotation args kept",
                CommandBlockRewriter.rewrite("/tp @p 1 2 3 90 0", zero, dest,
                        Rotation.NONE, Mirror.NONE, CommandBlockPolicy.REWRITE)
                        .equals("/tp @p 101 66 -197 90 0"));
        // Policies.
        check("B policy SKIP",
                CommandBlockRewriter.rewrite("/setblock 1 2 3 stone", zero, dest,
                        Rotation.NONE, Mirror.NONE, CommandBlockPolicy.SKIP).isEmpty());
        check("B policy VERBATIM",
                CommandBlockRewriter.rewrite("/setblock 1 2 3 stone", zero, dest,
                        Rotation.CLOCKWISE_90, Mirror.LEFT_RIGHT, CommandBlockPolicy.VERBATIM)
                        .equals("/setblock 1 2 3 stone"));
        // Identity transform is a no-op.
        check("B identity no-op",
                CommandBlockRewriter.rewrite("/setblock 1 2 3 stone", zero, zero,
                        Rotation.NONE, Mirror.NONE, CommandBlockPolicy.REWRITE)
                        .equals("/setblock 1 2 3 stone"));
        // All 12 combos: selector volume matches the independent box oracle.
        for (final Rotation rot : Rotation.values()) {
            for (final Mirror mir : Mirror.values()) {
                final String cmd = "/kill @e[x=10,y=64,z=-200,dx=4,dy=2,dz=6]";
                final String out = CommandBlockRewriter.rewrite(cmd, zero, dest, rot, mir, CommandBlockPolicy.REWRITE);
                final AABB expected = expectedBox(new AABB(10, 64, -200, 14, 66, -194), Vec3.ZERO,
                        rot.ordinal(), mir, new Vec3(dest.getX(), dest.getY(), dest.getZ()));
                final String want = "/kill @e[x=" + (long) expected.minX + ",y=" + (long) expected.minY
                        + ",z=" + (long) expected.minZ + ",dx=" + (long) expected.getXsize()
                        + ",dy=" + (long) expected.getYsize() + ",dz=" + (long) expected.getZsize() + "]";
                check("B selector oracle rot=" + rot + " mir=" + mir, out.equals(want));
            }
        }
    }

    // ------------------------------------------------------------------
    // Part C — yaw conventions: loot −rotDeg vs light +rotDeg; fog offset+yaw
    // ------------------------------------------------------------------

    private static void partC() {
        for (final Rotation rot : Rotation.values()) {
            final float base = 30.0f;
            final float loot = LootHook.transformLootYaw(base, rot, Mirror.NONE);
            final float light = MapgenTransform.transformYaw(base, rot, Mirror.NONE);
            final float expectedLoot = net.minecraft.util.Mth.wrapDegrees(base - rot.ordinal() * 90.0f);
            final float expectedLight = net.minecraft.util.Mth.wrapDegrees(base + rot.ordinal() * 90.0f);
            check("C loot yaw -rotDeg rot=" + rot, Math.abs(loot - expectedLoot) < 1.0e-4);
            check("C light yaw +rotDeg rot=" + rot, Math.abs(light - expectedLight) < 1.0e-4);
            // Mirror flips the yaw sign first (LEFT_RIGHT: 180-y, FRONT_BACK: -y), then rotation.
            final float lootMir = LootHook.transformLootYaw(base, rot, Mirror.LEFT_RIGHT);
            final float lightMir = MapgenTransform.transformYaw(base, rot, Mirror.LEFT_RIGHT);
            check("C loot mirror LEFT_RIGHT rot=" + rot,
                    Math.abs(lootMir - net.minecraft.util.Mth.wrapDegrees(180.0f - base - rot.ordinal() * 90.0f)) < 1.0e-4);
            check("C light mirror LEFT_RIGHT rot=" + rot,
                    Math.abs(lightMir - net.minecraft.util.Mth.wrapDegrees(180.0f - base + rot.ordinal() * 90.0f)) < 1.0e-4);
            final float lootFb = LootHook.transformLootYaw(base, rot, Mirror.FRONT_BACK);
            check("C loot mirror FRONT_BACK rot=" + rot,
                    Math.abs(lootFb - net.minecraft.util.Mth.wrapDegrees(-base - rot.ordinal() * 90.0f)) < 1.0e-4);
        }
        // Fog: offset follows the structure transform; yaw subtracts rotDeg (CCW-positive shader frame).
        final FogEmitterConfig cfg = FogEmitterConfig.builder()
                .offsetX(1.0f).offsetY(2.0f).offsetZ(3.0f).yawDeg(30.0f).pitchDeg(22.0f).density(0.7f).build();
        final FogEmitterConfig rotated = FogHook.transformConfig(cfg, Rotation.CLOCKWISE_90, Mirror.NONE);
        check("C fog offset rot90", Math.abs(rotated.offsetX() - (-3.0f)) < 1.0e-4
                && Math.abs(rotated.offsetY() - 2.0f) < 1.0e-4 && Math.abs(rotated.offsetZ() - 1.0f) < 1.0e-4);
        check("C fog yaw rot90", Math.abs(rotated.yawDeg() - (-60.0f)) < 1.0e-4);
        check("C fog pitch unchanged", Math.abs(rotated.pitchDeg() - 22.0f) < 1.0e-4);
        check("C fog density preserved", Math.abs(rotated.density() - 0.7f) < 1.0e-4);
        final FogEmitterConfig mirrored = FogHook.transformConfig(cfg, Rotation.NONE, Mirror.LEFT_RIGHT);
        // H-4 (v0.1.55): LEFT_RIGHT is a Z-flip -> 180-yaw (NOT -yaw); matches MapgenTransform.transformYaw's
        // mirror branch. The old oracle (-30) encoded the bug.
        check("C fog mirror LEFT_RIGHT yaw 180-y", Math.abs(mirrored.yawDeg() - 150.0f) < 1.0e-4);
        check("C fog mirror offset Z", Math.abs(mirrored.offsetZ() - (-3.0f)) < 1.0e-4);
        check("C fog mirror offset X", Math.abs(mirrored.offsetX() - 1.0f) < 1.0e-4);
        final FogEmitterConfig mirroredFb = FogHook.transformConfig(cfg, Rotation.NONE, Mirror.FRONT_BACK);
        check("C fog mirror FRONT_BACK yaw -y", Math.abs(mirroredFb.yawDeg() - (-30.0f)) < 1.0e-4);
        // All 12 combos against the independent oracle: MapgenTransform.transformYaw mirror branch,
        // then SUBTRACT 90*steps (CCW-positive shader frame).
        int fogCombos = 0;
        for (final Rotation rot : Rotation.values()) {
            for (final Mirror mir : Mirror.values()) {
                float want = 30.0f;
                if (mir == Mirror.LEFT_RIGHT) {
                    want = 180.0f - want;
                } else if (mir == Mirror.FRONT_BACK) {
                    want = -want;
                }
                want = net.minecraft.util.Mth.wrapDegrees(want - rot.ordinal() * 90.0f);
                final float got = FogHook.transformFogYaw(30.0f, rot, mir);
                check("C fog yaw oracle rot=" + rot + " mir=" + mir, Math.abs(got - want) < 1.0e-4);
                fogCombos++;
            }
        }
        check("C fog all 12 combos ran", fogCombos == 12);
    }

    // ------------------------------------------------------------------
    // Part D — SoundPlayer POINT-source transform
    // ------------------------------------------------------------------

    private static void partD() {
        final Vec3 point = new Vec3(5, 6, 7);
        final Vec3 offset = new Vec3(100, 64, -200);
        final Vec3 out = ZoneTransform.transformPoint(point, Vec3.ZERO, Rotation.CLOCKWISE_90, Mirror.NONE, offset);
        // CW90: (5,7) -> (-7,5); + offset.
        check("D sourcePoint rot90", Math.abs(out.x - 93) < 1.0e-9
                && Math.abs(out.y - 70) < 1.0e-9 && Math.abs(out.z - (-195)) < 1.0e-9);
        final Vec3 mirrored = ZoneTransform.transformPoint(point, Vec3.ZERO, Rotation.NONE, Mirror.LEFT_RIGHT, offset);
        check("D sourcePoint mirror", Math.abs(mirrored.x - 105) < 1.0e-9
                && Math.abs(mirrored.y - 70) < 1.0e-9 && Math.abs(mirrored.z - (-207)) < 1.0e-9);
        // All 12 combos against the independent oracle.
        for (final Rotation rot : Rotation.values()) {
            for (final Mirror mir : Mirror.values()) {
                final Vec3 got = ZoneTransform.transformPoint(point, Vec3.ZERO, rot, mir, offset);
                final Vec3 want = expectedPoint(point, Vec3.ZERO, rot.ordinal(), mir, offset);
                check("D sourcePoint oracle rot=" + rot + " mir=" + mir, got.distanceTo(want) < 1.0e-9);
            }
        }
    }

    // ------------------------------------------------------------------
    // Part E — DecorMod-absent graceful skip + pure prop NBT transform
    // ------------------------------------------------------------------

    private static void partE() {
        // Headless has no FML ModList -> bridge unavailable regardless of classpath.
        check("E DecorMod unavailable headless", !DecorPropBridge.available());
        final DecorModHook hook = new DecorModHook();
        check("E hook id", hook.id().equals("decormod"));
        final CompoundTag out = new CompoundTag();
        hook.onCapture(null, List.of(new AABB(0, 0, 0, 1, 1, 1)), out);
        check("E onCapture no-op", out.isEmpty());
        hook.onPlace(null, BlockPos.ZERO, Rotation.NONE, Mirror.NONE, new CompoundTag(), "map");
        hook.onClear(null, List.of(new AABB(0, 0, 0, 1, 1, 1)), "map");
        check("E onPlace/onClear no-op survived", true);
        check("E collect empty headless", DecorPropBridge.collect(null, List.of()).isEmpty());
        check("E placeOne refuses headless", !DecorPropBridge.placeOne(null, new CompoundTag(), BlockPos.ZERO));
        check("E deleteOne refuses headless", !DecorPropBridge.deleteOne(null, java.util.UUID.randomUUID(),
                new net.minecraft.world.level.ChunkPos(0, 0), BlockPos.ZERO));

        // Pure NBT transform: position rebase + rotate + shift.
        final CompoundTag nbt = new CompoundTag();
        nbt.putUUID("id", java.util.UUID.randomUUID());
        nbt.putDouble("px", 10);
        nbt.putDouble("py", 64);
        nbt.putDouble("pz", -200);
        nbt.putDouble("rx", 0);
        nbt.putDouble("ry", 0);
        nbt.putDouble("rz", 0);
        nbt.putDouble("rw", 1);
        nbt.putDouble("sx", 1);
        nbt.putDouble("sy", 1);
        nbt.putDouble("sz", 1);
        nbt.putString("asset", "decormod:chair");
        final ListTag triggers = new ListTag();
        final CompoundTag trigger = new CompoundTag();
        trigger.putString("type", "interact");
        triggers.add(trigger);
        nbt.put("triggers", triggers);

        final BlockPos dest = new BlockPos(100, 64, -200);
        final CompoundTag rotated = DecorPropBridge.transformPropNbt(nbt, BlockPos.ZERO, dest,
                Rotation.CLOCKWISE_90, Mirror.NONE);
        check("E prop pos rot90", Math.abs(rotated.getDouble("px") - 300) < 1.0e-9
                && Math.abs(rotated.getDouble("py") - 128) < 1.0e-9
                && Math.abs(rotated.getDouble("pz") - (-190)) < 1.0e-9);
        check("E prop fresh UUID", !rotated.getUUID("id").equals(nbt.getUUID("id")));
        check("E prop asset kept", rotated.getString("asset").equals("decormod:chair"));
        check("E prop triggers kept (full NBT)", rotated.getList("triggers", Tag.TAG_COMPOUND).size() == 1);
        // Quaternion: identity rotated CW90 == Ry(-90deg) = (0, -sqrt(2)/2, 0, sqrt(2)/2).
        final double s = Math.sqrt(0.5);
        check("E prop quat rot90", Math.abs(rotated.getDouble("rx")) < 1.0e-9
                && Math.abs(rotated.getDouble("ry") - (-s)) < 1.0e-9
                && Math.abs(rotated.getDouble("rz")) < 1.0e-9
                && Math.abs(rotated.getDouble("rw") - s) < 1.0e-9);
        // The rotated quaternion maps prop-forward +Z to world -X (MC CW90 of +Z).
        final double[] fwd = quatTransform(rotated.getDouble("rx"), rotated.getDouble("ry"),
                rotated.getDouble("rz"), rotated.getDouble("rw"), 0, 0, 1);
        check("E prop forward +Z -> -X", Math.abs(fwd[0] - (-1)) < 1.0e-9
                && Math.abs(fwd[1]) < 1.0e-9 && Math.abs(fwd[2]) < 1.0e-9);
        // steps=0 keeps the quaternion.
        final double[] q0 = DecorPropBridge.rotateQuat(0.1, 0.2, 0.3, 0.9, 0);
        check("E quat steps0 identity", Math.abs(q0[0] - 0.1) < 1.0e-12 && Math.abs(q0[1] - 0.2) < 1.0e-12
                && Math.abs(q0[2] - 0.3) < 1.0e-12 && Math.abs(q0[3] - 0.9) < 1.0e-12);
        // Mirror negates ONE scale axis (sign-preserving clamp).
        final CompoundTag mirLr = DecorPropBridge.transformPropNbt(nbt, BlockPos.ZERO, dest, Rotation.NONE, Mirror.LEFT_RIGHT);
        check("E mirror LEFT_RIGHT sz negated", Math.abs(mirLr.getDouble("sz") - (-1)) < 1.0e-9
                && Math.abs(mirLr.getDouble("sx") - 1) < 1.0e-9);
        final CompoundTag mirFb = DecorPropBridge.transformPropNbt(nbt, BlockPos.ZERO, dest, Rotation.NONE, Mirror.FRONT_BACK);
        check("E mirror FRONT_BACK sx negated", Math.abs(mirFb.getDouble("sx") - (-1)) < 1.0e-9
                && Math.abs(mirFb.getDouble("sz") - 1) < 1.0e-9);
        nbt.putDouble("sz", 0.01);
        final CompoundTag clamped = DecorPropBridge.transformPropNbt(nbt, BlockPos.ZERO, dest, Rotation.NONE, Mirror.LEFT_RIGHT);
        check("E mirror clamp sign-preserving", Math.abs(clamped.getDouble("sz") - (-0.05)) < 1.0e-9);
        nbt.putDouble("sz", -0.01);
        final CompoundTag clampedNeg = DecorPropBridge.transformPropNbt(nbt, BlockPos.ZERO, dest, Rotation.NONE, Mirror.LEFT_RIGHT);
        check("E mirror clamp negative stays positive-flipped", Math.abs(clampedNeg.getDouble("sz") - 0.05) < 1.0e-9);
    }

    /** Hamilton quaternion vector rotation v' = q ⊗ (v,0) ⊗ q⁻¹ (unit q) — test oracle. */
    private static double[] quatTransform(final double qx, final double qy, final double qz, final double qw,
                                          final double vx, final double vy, final double vz) {
        // t = 2 * cross(q.xyz, v)
        final double tx = 2 * (qy * vz - qz * vy);
        final double ty = 2 * (qz * vx - qx * vz);
        final double tz = 2 * (qx * vy - qy * vx);
        // v' = v + qw*t + cross(q.xyz, t)
        return new double[]{
                vx + qw * tx + (qy * tz - qz * ty),
                vy + qw * ty + (qz * tx - qx * tz),
                vz + qw * tz + (qx * ty - qy * tx)
        };
    }

    // ------------------------------------------------------------------
    // Part F — caps
    // ------------------------------------------------------------------

    private static void partF() {
        check("F transfer cap 256/kind", TransferBounds.MAX_TRANSFER_ENTRIES == 256);
        check("F anchor cap stays 16/kind", com.physmod.structure.StructureAnchorBlockEntity.MAX_ENTRIES_PER_KIND == 16);
        check("F anchor radius stays 64", com.physmod.structure.StructureAnchorBlockEntity.MAX_BIND_RADIUS == 64.0d);
        // Keyframe cap 32 under rotation.
        final List<LightKeyframe> many = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            many.add(new LightKeyframe(40, "smooth", i, 64, i, 0, 0, 0, "white",
                    1.5f, 1.5f, 2.0f, 3.0f, 0.0f, 1, 1, 1, 0));
        }
        final List<LightKeyframe> rotated = LightHook.rotateKeyframes(many, Vec3.ZERO, new Vec3(100, 64, -200),
                Rotation.CLOCKWISE_90, Mirror.NONE);
        check("F keyframes capped at 32", rotated.size() == LightKeyframe.MAX_KEYFRAMES && rotated.size() == 32);
        check("F keyframe rot90 position", Math.abs(rotated.get(0).x() - 100) < 1.0e-9
                && Math.abs(rotated.get(0).z() - (-200)) < 1.0e-9);
        // ZoneSet cap 256 through the transform.
        final ZoneSet big = new ZoneSet();
        for (int i = 0; i < 300; i++) {
            big.add(new AmbientZone(i, 0, 0, i + 1, 1, 1));
        }
        check("F ZoneSet capped at 256", big.size() == ZoneSet.MAX_ZONES);
        final ZoneSet transformed = ZoneTransform.rotateTranslate(big, Vec3.ZERO, Rotation.CLOCKWISE_90, Mirror.NONE, Vec3.ZERO);
        check("F transformed zones capped at 256", transformed.size() == ZoneSet.MAX_ZONES);
    }

    // ------------------------------------------------------------------
    // Part G — transferTag round-trip + per-kind toggles
    // ------------------------------------------------------------------

    private static void partG() {
        final CompoundTag transfer = new CompoundTag();
        final CompoundTag loot = new CompoundTag();
        loot.put("Spots", entryList(3));
        transfer.put("loot", loot);
        final CompoundTag lights = new CompoundTag();
        lights.put("Lights", entryList(2));
        lights.putBoolean("Enabled", false);
        transfer.put("lights", lights);
        final CompoundTag zones = new CompoundTag();
        zones.put("Fields", entryList(1));
        zones.put("Players", entryList(2));
        transfer.put("zones", zones);
        final CompoundTag fog = new CompoundTag();
        fog.put("Emitters", entryList(4));
        transfer.put("fog", fog);
        final CompoundTag props = new CompoundTag();
        props.put("Props", entryList(5));
        transfer.put("decormod", props);
        final CompoundTag cmds = new CompoundTag();
        cmds.put("Commands", entryList(6));
        transfer.put("cmdblock", cmds);

        // Round-trip through MapTemplate persistence.
        final MapTemplate tpl = new MapTemplate("l1rt");
        tpl.transferTag(transfer);
        final MapTemplate loaded = MapTemplate.fromTag(tpl.toTag());
        final CompoundTag got = loaded.transferTag();
        check("G loot count survived", TransferBinding.count(got, "loot") == 3);
        check("G lights count survived", TransferBinding.count(got, "lights") == 2);
        check("G fog count survived", TransferBinding.count(got, "fog") == 4);
        check("G zones count = fields+players", TransferBinding.count(got, "zones") == 3);
        check("G decormod count survived", TransferBinding.count(got, "decormod") == 5);
        check("G cmdblock count survived", TransferBinding.count(got, "cmdblock") == 6);
        check("G total count", TransferBinding.totalCount(got) == 23);
        check("G hasAny", TransferBinding.hasAny(got));

        // Toggles: default enabled, explicit disabled survives the round-trip.
        check("G loot default enabled", TransferBinding.isEnabled(got, "loot"));
        check("G lights disabled survived", !TransferBinding.isEnabled(got, "lights"));
        check("G unknown kind enabled default", TransferBinding.isEnabled(got, "nonexistent"));
        check("G subTagEnabled default", TransferBinding.subTagEnabled(new CompoundTag()));
        check("G subTagEnabled false", !TransferBinding.subTagEnabled(lights));

        // Toggle edit persists through another round-trip.
        TransferBinding.setEnabled(got, "fog", false);
        TransferBinding.setEnabled(got, "loot", false);
        TransferBinding.setEnabled(got, "lights", true);
        final MapTemplate edited = MapTemplate.fromTag(new MapTemplate("l1rt2").transferTag(got).toTag());
        check("G fog toggle persisted", !TransferBinding.isEnabled(edited.transferTag(), "fog"));
        check("G loot toggle persisted", !TransferBinding.isEnabled(edited.transferTag(), "loot"));
        check("G lights re-enabled persisted", TransferBinding.isEnabled(edited.transferTag(), "lights"));
        check("G zones still enabled", TransferBinding.isEnabled(edited.transferTag(), "zones"));

        // Legacy template (no Transfer) loads empty and fully enabled.
        final MapTemplate legacy = MapTemplate.fromTag(new MapTemplate("legacy").toTag());
        check("G legacy empty transfer", legacy.transferTag().isEmpty());
        check("G legacy counts zero", TransferBinding.totalCount(legacy.transferTag()) == 0);
        check("G legacy all enabled", TransferBinding.isEnabled(legacy.transferTag(), "loot"));
        check("G kinds list complete", TransferBinding.kinds().size() == 8
                && TransferBinding.isKind("loot") && TransferBinding.isKind("cmdblock")
                && TransferBinding.isKind("create") && TransferBinding.isKind("vs2"));
    }

    // ------------------------------------------------------------------
    // Part H — create/vs2 compat-kind binding (13.5 completion)
    // ------------------------------------------------------------------

    private static void partH() {
        // Synthetic transferTag: the 6 legacy kinds (same counts as part G) + create/vs2 payloads
        // exactly as written by CreateTransferHook.onCapture ("Contraptions") / VsShipOps.capture ("Ships").
        final CompoundTag transfer = new CompoundTag();
        final CompoundTag loot = new CompoundTag();
        loot.put("Spots", entryList(3));
        transfer.put("loot", loot);
        final CompoundTag lights = new CompoundTag();
        lights.put("Lights", entryList(2));
        transfer.put("lights", lights);
        final CompoundTag fog = new CompoundTag();
        fog.put("Emitters", entryList(4));
        transfer.put("fog", fog);
        final CompoundTag zones = new CompoundTag();
        zones.put("Fields", entryList(1));
        zones.put("Players", entryList(2));
        transfer.put("zones", zones);
        final CompoundTag props = new CompoundTag();
        props.put("Props", entryList(5));
        transfer.put("decormod", props);
        final CompoundTag cmds = new CompoundTag();
        cmds.put("Commands", entryList(6));
        transfer.put("cmdblock", cmds);
        final CompoundTag create = new CompoundTag();
        create.put("Contraptions", entryList(2));
        transfer.put("create", create);
        final CompoundTag vs2 = new CompoundTag();
        vs2.put("Ships", entryList(3));
        transfer.put("vs2", vs2);

        // (a) compat counts read from the snapshot sub-tags.
        check("H create count = Contraptions", TransferBinding.count(transfer, "create") == 2);
        check("H vs2 count = Ships", TransferBinding.count(transfer, "vs2") == 3);
        // (c) legacy counts byte-identical with the compat kinds present.
        check("H legacy loot unchanged", TransferBinding.count(transfer, "loot") == 3);
        check("H legacy lights unchanged", TransferBinding.count(transfer, "lights") == 2);
        check("H legacy fog unchanged", TransferBinding.count(transfer, "fog") == 4);
        check("H legacy zones unchanged", TransferBinding.count(transfer, "zones") == 3);
        check("H legacy decormod unchanged", TransferBinding.count(transfer, "decormod") == 5);
        check("H legacy cmdblock unchanged", TransferBinding.count(transfer, "cmdblock") == 6);
        check("H total = legacy 23 + create 2 + vs2 3", TransferBinding.totalCount(transfer) == 28);
        check("H hasAny", TransferBinding.hasAny(transfer));

        // Absent sub-tags / absent payload lists -> 0 (mod-absent + headless safe).
        check("H create absent tag -> 0", TransferBinding.count(null, "create") == 0);
        check("H vs2 absent tag -> 0", TransferBinding.count(null, "vs2") == 0);
        final CompoundTag legacyOnly = new CompoundTag();
        legacyOnly.put("loot", loot);
        check("H create absent sub-tag -> 0", TransferBinding.count(legacyOnly, "create") == 0);
        check("H vs2 absent sub-tag -> 0", TransferBinding.count(legacyOnly, "vs2") == 0);
        final CompoundTag toggleOnly = new CompoundTag();
        toggleOnly.putBoolean("Enabled", false);
        final CompoundTag markerTag = new CompoundTag();
        markerTag.put("create", toggleOnly);
        check("H create toggle-only marker -> 0", TransferBinding.count(markerTag, "create") == 0);
        // Wrong NBT types never throw and count 0.
        final CompoundTag wrongType = new CompoundTag();
        final CompoundTag createWrong = new CompoundTag();
        createWrong.putString("Contraptions", "not-a-list");
        wrongType.put("create", createWrong);
        check("H create non-list payload -> 0", TransferBinding.count(wrongType, "create") == 0);
        final CompoundTag stringList = new CompoundTag();
        final ListTag strs = new ListTag();
        strs.add(net.minecraft.nbt.StringTag.valueOf("x"));
        stringList.put("Ships", strs);
        final CompoundTag vsWrong = new CompoundTag();
        vsWrong.put("vs2", stringList);
        check("H vs2 non-compound list -> 0", TransferBinding.count(vsWrong, "vs2") == 0);

        // (b) toggles: absent = enabled, explicit false honored, setEnabled persists + round-trips.
        check("H create default enabled", TransferBinding.isEnabled(transfer, "create"));
        check("H vs2 default enabled", TransferBinding.isEnabled(transfer, "vs2"));
        check("H create absent enabled", TransferBinding.isEnabled(legacyOnly, "create"));
        check("H subTagEnabled null", TransferBinding.subTagEnabled(null));
        check("H subTagEnabled empty", TransferBinding.subTagEnabled(new CompoundTag()));
        TransferBinding.setEnabled(transfer, "create", false);
        TransferBinding.setEnabled(transfer, "vs2", false);
        check("H create disabled honored", !TransferBinding.isEnabled(transfer, "create"));
        check("H vs2 disabled honored", !TransferBinding.isEnabled(transfer, "vs2"));
        check("H create subTagEnabled false", !TransferBinding.subTagEnabled(transfer.getCompound("create")));
        check("H vs2 subTagEnabled false", !TransferBinding.subTagEnabled(transfer.getCompound("vs2")));
        check("H disabling keeps counts", TransferBinding.count(transfer, "create") == 2
                && TransferBinding.count(transfer, "vs2") == 3);
        // setEnabled on an absent kind creates a harmless marker (count stays 0).
        final CompoundTag fresh = new CompoundTag();
        TransferBinding.setEnabled(fresh, "create", false);
        check("H marker created", fresh.contains("create", Tag.TAG_COMPOUND));
        check("H marker count 0", TransferBinding.count(fresh, "create") == 0);
        check("H marker disabled", !TransferBinding.isEnabled(fresh, "create"));
        TransferBinding.setEnabled(fresh, "vs2", true);
        check("H marker re-enabled", TransferBinding.isEnabled(fresh, "vs2"));
        final CompoundTag markerRt = MapTemplate.fromTag(new MapTemplate("marker").transferTag(fresh).toTag()).transferTag();
        check("H marker toggle round-trip", !TransferBinding.isEnabled(markerRt, "create")
                && TransferBinding.isEnabled(markerRt, "vs2"));
        // Toggling a present kind preserves its payload list identity/content.
        TransferBinding.setEnabled(transfer, "create", true);
        check("H re-enable keeps payload", TransferBinding.count(transfer, "create") == 2
                && TransferBinding.isEnabled(transfer, "create"));
        TransferBinding.setEnabled(transfer, "create", false);

        // Round-trip through MapTemplate persistence (counts + toggles survive).
        final MapTemplate tpl = new MapTemplate("l2l3rt");
        tpl.transferTag(transfer);
        final CompoundTag got = MapTemplate.fromTag(tpl.toTag()).transferTag();
        check("H create count round-trip", TransferBinding.count(got, "create") == 2);
        check("H vs2 count round-trip", TransferBinding.count(got, "vs2") == 3);
        check("H create toggle round-trip", !TransferBinding.isEnabled(got, "create"));
        check("H vs2 toggle round-trip", !TransferBinding.isEnabled(got, "vs2"));
        check("H legacy total round-trip", TransferBinding.totalCount(got) == 28);
        TransferBinding.setEnabled(got, "create", true);
        final CompoundTag got2 = MapTemplate.fromTag(new MapTemplate("l2l3rt2").transferTag(got).toTag()).transferTag();
        check("H create re-enabled round-trip", TransferBinding.isEnabled(got2, "create"));
        check("H vs2 still disabled round-trip", !TransferBinding.isEnabled(got2, "vs2"));

        // Kinds display order: 6 legacy first, then the compat lanes; all fit the S2C bounds.
        final List<String> kinds = TransferBinding.kinds();
        check("H kinds order", kinds.equals(List.of("loot", "lights", "fog", "zones", "decormod",
                "cmdblock", "create", "vs2")));
        check("H kinds fit MAX_KINDS=8", kinds.size() <= 8);
        boolean lenOk = true;
        for (final String k : kinds) {
            lenOk &= k.length() <= 16; // S2C/C2S MAX_KIND_LEN
        }
        check("H kind ids fit MAX_KIND_LEN=16", lenOk);

        // S2C transport: encode/decode the full 8-row snapshot headlessly (no client classes touched).
        final com.physmod.mapgen.network.S2COpenMapgenBindingPacket packet =
                com.physmod.mapgen.network.S2COpenMapgenBindingPacket.fromTemplate(tpl);
        check("H S2C rows = 8", packet.kinds().size() == 8);
        final io.netty.buffer.ByteBuf raw = io.netty.buffer.Unpooled.buffer();
        try {
            final net.minecraft.network.FriendlyByteBuf buf = new net.minecraft.network.FriendlyByteBuf(raw);
            com.physmod.mapgen.network.S2COpenMapgenBindingPacket.encode(packet, buf);
            final com.physmod.mapgen.network.S2COpenMapgenBindingPacket back =
                    com.physmod.mapgen.network.S2COpenMapgenBindingPacket.decode(buf);
            check("H S2C decode rows = 8", back.kinds().size() == 8);
            check("H S2C template id", back.templateId().equals("l2l3rt"));
            boolean rowsOk = true;
            for (int i = 0; i < kinds.size(); i++) {
                final var e = back.kinds().get(i);
                rowsOk &= e.kind().equals(kinds.get(i))
                        && e.count() == TransferBinding.count(transfer, kinds.get(i))
                        && e.enabled() == TransferBinding.isEnabled(transfer, kinds.get(i));
            }
            check("H S2C rows kind/count/enabled parity", rowsOk);
            check("H S2C create row disabled", !back.kinds().get(6).enabled() && back.kinds().get(6).count() == 2);
            check("H S2C vs2 row disabled", !back.kinds().get(7).enabled() && back.kinds().get(7).count() == 3);
            check("H S2C buffer fully consumed", buf.readerIndex() == buf.writerIndex());
        } finally {
            raw.release();
        }
    }

    // ------------------------------------------------------------------
    // Part I — absolute keyframe rebase through the real capture -> place path (13.9d D1)
    // ------------------------------------------------------------------

    private static void partI() {
        final BlockPos captureOrigin = new BlockPos(100, 64, 100);
        final BlockPos placeOrigin = new BlockPos(500, 70, -200);
        final LightKeyframe k0 = new LightKeyframe(40, "linear", 110, 65, 102, 30.0f, -12.0f, 5.0f,
                "warm", 2.5f, 12.0f, 3.5f, 0.75f, 4.0f, 1.25f, 2.0f, 0.5f, 60.0f);
        final List<LightKeyframe> sourceKfs = new ArrayList<>(List.of(k0));
        final LightData light = LightData.builder("l1", "minecraft:overworld")
                .anchorType(com.physmod.lights.model.LightAnchorType.STATIC)
                .pos(105, 65, 102)
                .group("grp")
                .color("cyan").radius(2.0f).distance(16.0f).intensity(3.0f)
                .atmosphere(0.9f).luminosity(2.0f)
                .fade(8, 9).rotation(25.0f, 10.0f, -5.0f)
                .stretch(1.5f, 2.0f, 0.8f).angle(75.0f)
                .unloadWithChunk(false).ignoreFog(true).keyframeLoop(false)
                .keyframes(sourceKfs)
                .build();

        // Real capture encoding: RelX/Y/Z relative to the capture origin + full Light tag.
        final CompoundTag entry = LightHook.captureEntry(light, captureOrigin);
        check("I capture RelX", entry.getDouble(LightHook.KEY_REL_X) == 5.0d);
        check("I capture RelY", entry.getDouble(LightHook.KEY_REL_Y) == 1.0d);
        check("I capture RelZ", entry.getDouble(LightHook.KEY_REL_Z) == 2.0d);
        final CompoundTag lightTag = entry.getCompound(LightHook.KEY_LIGHT);
        check("I captured Light X/Y/Z = capture center",
                lightTag.getDouble("X") == 105.0d && lightTag.getDouble("Y") == 65.0d
                        && lightTag.getDouble("Z") == 102.0d);
        check("I captured keyframe stored absolute",
                lightTag.getList("Keyframes", Tag.TAG_COMPOUND).getCompound(0).getDouble("X") == 110.0d
                        && lightTag.getList("Keyframes", Tag.TAG_COMPOUND).getCompound(0).getDouble("Z") == 102.0d);
        final CompoundTag frozenEntry = entry.copy();

        // Headline expectations for the real place path (oldCenter = captured light XYZ, NOT placeOrigin+rel).
        final LightData none = LightHook.materializeEntry(entry, placeOrigin, Rotation.NONE, Mirror.NONE,
                "l1", "minecraft:overworld");
        check("I NONE center", vec(none.x(), none.y(), none.z()).equals(new Vec3(505, 71, -198)));
        check("I NONE keyframe (510,71,-198)",
                vec(none.keyframes().get(0).x(), none.keyframes().get(0).y(), none.keyframes().get(0).z())
                        .equals(new Vec3(510, 71, -198)));
        final LightData cw90 = LightHook.materializeEntry(entry, placeOrigin, Rotation.CLOCKWISE_90, Mirror.NONE,
                "l1", "minecraft:overworld");
        check("I CW90 center", vec(cw90.x(), cw90.y(), cw90.z()).equals(new Vec3(498, 71, -195)));
        check("I CW90 keyframe (498,71,-190)",
                vec(cw90.keyframes().get(0).x(), cw90.keyframes().get(0).y(), cw90.keyframes().get(0).z())
                        .equals(new Vec3(498, 71, -190)));

        // All 12 rot x mirror combos against the independent oracle.
        final Vec3 oldCenter = new Vec3(105, 65, 102);
        final Vec3 kCenter = new Vec3(110, 65, 102);
        int combos = 0;
        for (final Rotation rot : Rotation.values()) {
            for (final Mirror mir : Mirror.values()) {
                final LightData got = LightHook.materializeEntry(entry, placeOrigin, rot, mir,
                        "l1", "minecraft:overworld");
                final Vec3 wantCenter = expectedPoint(new Vec3(5, 1, 2), Vec3.ZERO, rot.ordinal(), mir,
                        new Vec3(placeOrigin.getX(), placeOrigin.getY(), placeOrigin.getZ()));
                final Vec3 wantK = wantCenter.add(expectedPoint(kCenter, oldCenter, rot.ordinal(), mir, Vec3.ZERO)
                        .subtract(oldCenter));
                final LightKeyframe k = got.keyframes().get(0);
                final Vec3 gotCenter = vec(got.x(), got.y(), got.z());
                final Vec3 gotK = vec(k.x(), k.y(), k.z());
                check("I combo center rot=" + rot + " mir=" + mir, close(gotCenter, wantCenter));
                check("I combo keyframe rot=" + rot + " mir=" + mir, close(gotK, wantK));
                // Light yaw convention: mirror flip first, then ADD CW rotation (keyframe yaw is absolute too).
                float wantYaw = 25.0f;
                float wantKfYaw = 30.0f;
                if (mir == Mirror.LEFT_RIGHT) {
                    wantYaw = 180.0f - wantYaw;
                    wantKfYaw = 180.0f - wantKfYaw;
                } else if (mir == Mirror.FRONT_BACK) {
                    wantYaw = -wantYaw;
                    wantKfYaw = -wantKfYaw;
                }
                wantYaw = net.minecraft.util.Mth.wrapDegrees(wantYaw + rot.ordinal() * 90.0f);
                wantKfYaw = net.minecraft.util.Mth.wrapDegrees(wantKfYaw + rot.ordinal() * 90.0f);
                check("I combo yaw rot=" + rot + " mir=" + mir, Math.abs(got.yaw() - wantYaw) < 1.0e-4);
                check("I combo keyframe yaw rot=" + rot + " mir=" + mir, Math.abs(k.yaw() - wantKfYaw) < 1.0e-4);
                check("I combo other params preserved rot=" + rot + " mir=" + mir,
                        got.id().equals("l1") && got.dimension().equals("minecraft:overworld")
                                && got.anchorType() == com.physmod.lights.model.LightAnchorType.STATIC
                                && got.shipId() == -1L && got.group().equals("grp")
                                && got.pitch() == 10.0f && got.roll() == -5.0f
                                && k.durationTicks() == 40 && k.easing().equals("linear")
                                && k.color().equals("warm") && k.radius() == 2.5f && k.distance() == 12.0f
                                && k.intensity() == 3.5f && k.atmosphere() == 0.75f && k.luminosity() == 4.0f
                                && k.pitch() == -12.0f && k.roll() == 5.0f
                                && k.stretchX() == 1.25f && k.stretchY() == 2.0f && k.stretchZ() == 0.5f
                                && k.angle() == 60.0f
                                && !got.unloadWithChunk() && got.ignoreFog() && !got.keyframeLoop());
                combos++;
            }
        }
        check("I all 12 combos ran", combos == 12);

        // Non-mutation: resolved LightData, source keyframe list, and the snapshot tag stay untouched.
        check("I entry unchanged", entry.equals(frozenEntry));
        check("I source keyframes unchanged",
                sourceKfs.size() == 1 && sourceKfs.get(0) == k0 && k0.x() == 110.0d);
        check("I resolved output independent", none.keyframes().get(0) != k0);

        // Legacy snapshot compatibility: Light tag without X/Y/Z falls back to captureOrigin + rel.
        final CompoundTag legacyEntry = frozenEntry.copy();
        final CompoundTag legacyLight = legacyEntry.getCompound(LightHook.KEY_LIGHT);
        legacyLight.remove("X");
        legacyLight.remove("Y");
        legacyLight.remove("Z");
        final LightData legacy = LightHook.materializeEntry(legacyEntry, placeOrigin, Rotation.CLOCKWISE_90,
                Mirror.NONE, "l1", "minecraft:overworld");
        final LightKeyframe lk = legacy.keyframes().get(0);
        // Legacy fallback equals the pre-fix center (place origin + rel) -> old placement-relative rebase.
        check("I legacy fallback CW90 keyframe (198,65,-590)",
                close(vec(lk.x(), lk.y(), lk.z()), new Vec3(198, 65, -590)));
        check("I legacy center", close(vec(legacy.x(), legacy.y(), legacy.z()), new Vec3(498, 71, -195)));

        // End-to-end through MapTemplate persistence: snapshot survives transferTag round-trip.
        final CompoundTag lightsSub = new CompoundTag();
        final ListTag entries = new ListTag();
        entries.add(entry);
        lightsSub.put(LightHook.KEY_LIGHTS, entries);
        final MapTemplate tpl = new MapTemplate("d1rebase");
        tpl.transferTag(new CompoundTag());
        tpl.transferTag().put("lights", lightsSub);
        final CompoundTag persisted = MapTemplate.fromTag(tpl.toTag()).transferTag()
                .getCompound("lights").getList(LightHook.KEY_LIGHTS, Tag.TAG_COMPOUND).getCompound(0);
        final LightData fromTpl = LightHook.materializeEntry(persisted, placeOrigin, Rotation.CLOCKWISE_90,
                Mirror.NONE, "l1", "minecraft:overworld");
        check("I persisted snapshot CW90 keyframe (498,71,-190)",
                close(vec(fromTpl.keyframes().get(0).x(), fromTpl.keyframes().get(0).y(), fromTpl.keyframes().get(0).z()),
                        new Vec3(498, 71, -190)));
    }

    private static Vec3 vec(final double x, final double y, final double z) {
        return new Vec3(x, y, z);
    }

    private static boolean close(final Vec3 a, final Vec3 b) {
        return Math.abs(a.x - b.x) < 1.0e-9 && Math.abs(a.y - b.y) < 1.0e-9 && Math.abs(a.z - b.z) < 1.0e-9;
    }

    private static ListTag entryList(final int n) {
        final ListTag list = new ListTag();
        for (int i = 0; i < n; i++) {
            final CompoundTag e = new CompoundTag();
            e.putInt("i", i);
            list.add(e);
        }
        return list;
    }

    // ------------------------------------------------------------------

    private static void check(final String name, final boolean ok) {
        checks++;
        if (!ok) {
            failures++;
            System.out.println("FAIL: " + name);
        }
    }

    private ModuleTransferTest() {
    }
}
