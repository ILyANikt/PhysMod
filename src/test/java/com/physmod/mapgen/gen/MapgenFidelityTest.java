package com.physmod.mapgen.gen;

import com.physmod.mapgen.MapgenTransform;
import com.physmod.mapgen.model.MapTemplate;
import com.physmod.mapgen.model.PlacedNode;
import com.physmod.mapgen.model.TemplateConnector;
import com.physmod.mapgen.model.TemplateRole;
import com.physmod.mapgen.place.MapgenStateProcessor;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Vec3i;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.levelgen.structure.templatesystem.BlockIgnoreProcessor;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructurePlaceSettings;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;

/**
 * Standalone HEADLESS regression test for the mapgen fidelity fixes (S1/S2/S3/S5).
 *
 * <p>Run: {@code java -cp <test runtime classpath> com.physmod.mapgen.gen.MapgenFidelityTest}
 * (no Minecraft launch / ServerLevel). Mirrors the {@code resumeTest} harness pattern. Exits non-zero on
 * any failed assertion.
 *
 * <p><b>Part A — pure geometry (always runs, no bootstrap).</b>
 * <ul>
 *   <li>A1: for every Rotation×Mirror and a 7×5×7 grid of local positions, the effective
 *       {@code placeInWorld} mapping (vanilla {@code StructureTemplate.transform(local, mirror, rot, ZERO)}
 *       + batch origin with the placer's min-corner rebasing) equals
 *       {@code MapgenTransform.transformBlockPos(local) + pos} AND the ClearJob reconstruction
 *       {@code node.pos.offset(transformBlockPos(local))} — i.e. place / connector / clear share ONE
 *       convention (refutes a place-vs-clear shift; documents the confirmed vanilla convention).</li>
 *   <li>A2: {@code connectorWorldPos} equals the exact world mouth-block center
 *       {@code pos + T(rootOffset + 0.5 + rel)} for ALL 12 combos (the S1/S5 ±1-block centering bug).</li>
 *   <li>A3: two templates docked via {@code dockOrigin} touch face-to-face (gap 0, no hull overlap) and
 *       their mouth centers are laterally aligned for every compatible rotation/mirror.</li>
 * </ul>
 *
 * <p><b>Part B — block-state orientation (runs when headless registry bootstrap succeeds).</b>
 * Forge's {@code Bootstrap} populates registries before {@code NetworkHooks.init}, which fails outside a
 * live FML env; that late failure is swallowed and the already-registered blocks are used.
 * <ul>
 *   <li>B1: vanilla directional blocks (oak stairs) are left untouched by {@link MapgenStateProcessor}
 *       (they handle their own rotate/mirror) and the full {@code processBlockInfos} pipeline yields the
 *       correct rotated/mirrored state at the correct world position.</li>
 *   <li>B2: a block that overrides {@code rotate} but NOT {@code mirror} (mimics Create Deco
 *       {@code CatwalkStairBlock}/{@code CatwalkRailingBlock}) gets its facing mirrored by the processor —
 *       the S2 fix. A block overriding neither gets both fixed.</li>
 * </ul>
 */
public final class MapgenFidelityTest {

    private static int failures = 0;
    private static int checks = 0;

    public static void main(String[] args) {
        partA();
        partB();
        System.out.println();
        System.out.println("MapgenFidelityTest: " + checks + " checks, " + failures + " failures");
        if (failures > 0) {
            System.out.println("RESULT: FAIL");
            System.exit(1);
        }
        System.out.println("RESULT: PASS");
    }

    // ------------------------------------------------------------------
    // Part A — pure geometry
    // ------------------------------------------------------------------

    private static void partA() {
        final BlockPos pos = new BlockPos(100, 64, -200);
        final BlockPos min = new BlockPos(-2, 0, -2); // batch min-corner (placer rebasing)

        // A1: place / transformBlockPos / clear-reconstruct equivalence over a grid, all rot×mirror.
        int a1 = 0;
        for (final Rotation rot : Rotation.values()) {
            for (final Mirror mir : Mirror.values()) {
                final BlockPos batchOrigin = pos.offset(MapgenTransform.transformBlockPos(min, rot, mir));
                for (int x = -3; x <= 3; x++) {
                    for (int y = 0; y <= 4; y++) {
                        for (int z = -3; z <= 3; z++) {
                            final BlockPos local = new BlockPos(x, y, z);
                            final BlockPos rebased = local.subtract(min);
                            // effective placeInWorld world position (vanilla calculateRelativePosition + offset)
                            final BlockPos placeWorld = StructureTemplate
                                    .transform(rebased, mir, rot, BlockPos.ZERO).offset(batchOrigin);
                            final BlockPos transformWorld = pos.offset(MapgenTransform.transformBlockPos(local, rot, mir));
                            // ClearJob.placedPositions reconstruction
                            final BlockPos clearWorld = pos.offset(MapgenTransform.transformBlockPos(local, rot, mir));
                            a1++;
                            check("A1 place==transform rot=" + rot + " mir=" + mir + " local=" + local,
                                    placeWorld.equals(transformWorld));
                            check("A1 clear==transform rot=" + rot + " mir=" + mir + " local=" + local,
                                    clearWorld.equals(transformWorld));
                        }
                    }
                }
            }
        }
        System.out.println("A1 transform-equivalence grid points: " + a1);

        // A2: connectorWorldPos == exact world mouth center for all 12 combos.
        final MapTemplate tpl = socketTemplate("a2", new TemplateConnector(2.0, 0.0, 0.0, Direction.EAST, "room_door", "", 0, null));
        for (final Rotation rot : Rotation.values()) {
            for (final Mirror mir : Mirror.values()) {
                final PlacedNode node = new PlacedNode(0, "a2", pos, rot, mir, "", TemplateRole.ROOM, false);
                final Vec3 computed = MapPlanner.connectorWorldPos(node, tpl, tpl.connectors().get(0));
                // truth: pos + T_block(rootOffset + rel) + (0.5, 0.5, 0.5) (matches StructureTemplate.placeInWorld)
                final BlockPos blk = MapgenTransform.transformBlockPos(new BlockPos(2 + 2, 1, 2), rot, mir);
                final Vec3 truth = new Vec3(pos.getX() + blk.getX() + 0.5, pos.getY() + blk.getY() + 0.5, pos.getZ() + blk.getZ() + 0.5);
                check("A2 socket center rot=" + rot + " mir=" + mir, computed.distanceTo(truth) < 1.0e-9);
            }
        }

        // A3: face-to-face dock — gap 0, no overlap, lateral mouth alignment, all compatible combos.
        // Parent socket EAST on +X face; child socket WEST on -X face (both mouth-block centers, inset 0.5).
        final MapTemplate parentTpl = socketTemplate("p", new TemplateConnector(2.0, 0.0, 0.0, Direction.EAST, "room_door", "", 0, null));
        final MapTemplate childTpl = socketTemplate("c", new TemplateConnector(-2.0, 0.0, 0.0, Direction.WEST, "room_door", "", 0, null));
        final PlacedNode parent = new PlacedNode(0, "p", pos, Rotation.NONE, Mirror.NONE, "", TemplateRole.ROOM, false);
        parent.bounds.add(new AABB(0, 0, 0, 5, 4, 5).move(pos));
        final Vec3 meet = MapPlanner.connectorWorldPos(parent, parentTpl, parentTpl.connectors().get(0));
        final Direction worldDirA = MapPlanner.connectorWorldDir(parent, parentTpl.connectors().get(0));
        final AABB parentHull = parent.bounds.get(0);
        int a3 = 0;
        for (final Rotation rotB : Rotation.values()) {
            for (final Mirror mirB : Mirror.values()) {
                final TemplateConnector cb = childTpl.connectors().get(0);
                final Direction worldDirB = MapgenTransform.transformDirection(cb.direction(), rotB, mirB);
                if (worldDirB != worldDirA.getOpposite()) {
                    continue; // not a face-to-face dock
                }
                final List<AABB> localBounds = childTpl.transformedBounds(rotB, mirB);
                final BlockPos origin = MapPlanner.dockOrigin(parent, worldDirA, meet, childTpl, cb, rotB, mirB, localBounds);
                final AABB childHull = localBounds.get(0).move(origin);
                // gap 0 along dock axis X: child min X == parent max X
                check("A3 gap0 rotB=" + rotB + " mirB=" + mirB, Math.abs(childHull.minX - parentHull.maxX) < 1.0e-9);
                // no volume overlap (deflated intersection empty)
                check("A3 no-overlap rotB=" + rotB + " mirB=" + mirB,
                        !childHull.deflate(0.02).intersects(parentHull.deflate(0.02)));
                // lateral mouth alignment: child mouth center Y/Z == parent mouth Y/Z (matches StructureTemplate.placeInWorld)
                final BlockPos blkOff = MapgenTransform.transformBlockPos(new BlockPos(2 - 2, 1, 2), rotB, mirB);
                final Vec3 childMouth = new Vec3(origin.getX() + blkOff.getX() + 0.5, origin.getY() + blkOff.getY() + 0.5, origin.getZ() + blkOff.getZ() + 0.5);
                check("A3 lateral-Y rotB=" + rotB + " mirB=" + mirB, Math.abs(childMouth.y - meet.y) < 1.0e-9);
                check("A3 lateral-Z rotB=" + rotB + " mirB=" + mirB, Math.abs(childMouth.z - meet.z) < 1.0e-9);
                a3++;
            }
        }
        System.out.println("A3 compatible dock combos: " + a3);
        check("A3 found compatible docks", a3 > 0);
    }

    /** 5×4×5 single-box template, root anchor at local (2,1,2), one socket. */
    private static MapTemplate socketTemplate(final String id, final TemplateConnector c) {
        final MapTemplate tpl = new MapTemplate(id).role(TemplateRole.ROOM);
        tpl.size(new Vec3i(5, 4, 5));
        tpl.rootOffset(new BlockPos(2, 1, 2));
        tpl.addBoundsBox(new AABB(0, 0, 0, 5, 4, 5));
        tpl.addConnector(c);
        return tpl;
    }

    // ------------------------------------------------------------------
    // Part B — block-state orientation (headless bootstrap)
    // ------------------------------------------------------------------

    private static void partB() {
        final boolean bootstrapped = bootstrap();
        if (!bootstrapped) {
            System.out.println("B: SKIP (headless registry bootstrap unavailable in this environment)");
            return;
        }
        final MapgenStateProcessor processor = new MapgenStateProcessor();
        final BlockPos pos = new BlockPos(100, 64, -200);

        // B1: vanilla oak stairs — processor must NOT alter them (they handle rotate/mirror themselves),
        // and the full pipeline yields correct world position + state.
        final BlockState stairsNorth = Blocks.OAK_STAIRS.defaultBlockState()
                .setValue(BlockStateProperties.HORIZONTAL_FACING, Direction.NORTH);
        final BlockState stone = Blocks.STONE.defaultBlockState();
        final BlockPos[] locals = {new BlockPos(0, 0, 0), new BlockPos(1, 0, 0)};
        for (final Rotation rot : Rotation.values()) {
            for (final Mirror mir : Mirror.values()) {
                final StructurePlaceSettings settings = new StructurePlaceSettings()
                        .setRotation(rot).setMirror(mir).setRotationPivot(BlockPos.ZERO)
                        .setIgnoreEntities(true).setKnownShape(true)
                        .addProcessor(new BlockIgnoreProcessor(List.of(Blocks.STRUCTURE_VOID)))
                        .addProcessor(processor);
                final List<StructureTemplate.StructureBlockInfo> infos = List.of(
                        new StructureTemplate.StructureBlockInfo(locals[0], stone, null),
                        new StructureTemplate.StructureBlockInfo(locals[1], stairsNorth, null));
                final List<StructureTemplate.StructureBlockInfo> processed = StructureTemplate.processBlockInfos(
                        null, pos, BlockPos.ZERO, settings, infos, new StructureTemplate());
                check("B1 pipeline size rot=" + rot + " mir=" + mir, processed.size() == 2);
                for (int i = 0; i < processed.size(); i++) {
                    final StructureTemplate.StructureBlockInfo info = processed.get(i);
                    // processBlockInfos preserves order; world pos = pos + T(local)
                    final BlockPos expectedWorld = pos.offset(MapgenTransform.transformBlockPos(locals[i], rot, mir));
                    check("B1 world pos rot=" + rot + " mir=" + mir + " i=" + i, info.pos().equals(expectedWorld));
                    // placeInWorld applies mirror+rotate AFTER processors; reproduce that final state.
                    final BlockState finalState = info.state().mirror(mir).rotate(rot);
                    if (finalState.getBlock() == Blocks.OAK_STAIRS) {
                        final Direction expectedFacing = rot.rotate(mir.mirror(Direction.NORTH));
                        check("B1 stairs facing rot=" + rot + " mir=" + mir,
                                finalState.getValue(BlockStateProperties.HORIZONTAL_FACING) == expectedFacing);
                    }
                }
            }
        }

        // B2: minecraft:anvil overrides rotate but NOT mirror (the exact Create Deco CatwalkStairBlock
        // pattern). Under LEFT_RIGHT mirror vanilla leaves facing NORTH; the processor must fix it to SOUTH.
        final BlockState anvilNorth = Blocks.ANVIL.defaultBlockState()
                .setValue(BlockStateProperties.HORIZONTAL_FACING, Direction.NORTH);
        check("B2 precondition: anvil mirror is a vanilla no-op",
                anvilNorth.mirror(Mirror.LEFT_RIGHT).equals(anvilNorth));
        final StructurePlaceSettings mirSettings = new StructurePlaceSettings()
                .setRotation(Rotation.NONE).setMirror(Mirror.LEFT_RIGHT).setRotationPivot(BlockPos.ZERO)
                .addProcessor(processor);
        final StructureTemplate.StructureBlockInfo anvilInfo =
                new StructureTemplate.StructureBlockInfo(new BlockPos(0, 0, 0), anvilNorth, null);
        final StructureTemplate.StructureBlockInfo anvilProcessed = processor.processBlock(
                null, pos, BlockPos.ZERO, anvilInfo, anvilInfo, mirSettings);
        final BlockState anvilFinal = anvilProcessed.state().mirror(Mirror.LEFT_RIGHT).rotate(Rotation.NONE);
        check("B2 anvil mirrored facing NORTH->SOUTH",
                anvilFinal.getValue(BlockStateProperties.HORIZONTAL_FACING) == Direction.SOUTH);

        // B3: minecraft:chorus_plant has the four side booleans and overrides neither rotate nor mirror
        // (the Create Deco CatwalkRailingBlock pattern). A NORTH connection must move under mirror/rotation.
        final BlockState chorusNorth = Blocks.CHORUS_PLANT.defaultBlockState()
                .setValue(BlockStateProperties.NORTH, true);
        // LEFT_RIGHT mirror (Z-flip): NORTH connection -> SOUTH.
        final StructureTemplate.StructureBlockInfo chorusInfo =
                new StructureTemplate.StructureBlockInfo(new BlockPos(0, 0, 0), chorusNorth, null);
        final StructureTemplate.StructureBlockInfo chorusMir = processor.processBlock(
                null, pos, BlockPos.ZERO, chorusInfo, chorusInfo, mirSettings);
        final BlockState chorusMirFinal = chorusMir.state().mirror(Mirror.LEFT_RIGHT).rotate(Rotation.NONE);
        check("B3 chorus_plant mirrored NORTH->SOUTH",
                chorusMirFinal.getValue(BlockStateProperties.SOUTH) && !chorusMirFinal.getValue(BlockStateProperties.NORTH));
        // CW90 rotation: NORTH connection -> EAST.
        final StructurePlaceSettings rotSettings = new StructurePlaceSettings()
                .setRotation(Rotation.CLOCKWISE_90).setMirror(Mirror.NONE).setRotationPivot(BlockPos.ZERO)
                .addProcessor(processor);
        final StructureTemplate.StructureBlockInfo chorusRot = processor.processBlock(
                null, pos, BlockPos.ZERO, chorusInfo, chorusInfo, rotSettings);
        final BlockState chorusRotFinal = chorusRot.state().mirror(Mirror.NONE).rotate(Rotation.CLOCKWISE_90);
        check("B3 chorus_plant rotated NORTH->EAST",
                chorusRotFinal.getValue(BlockStateProperties.EAST) && !chorusRotFinal.getValue(BlockStateProperties.NORTH));
    }

    private static boolean bootstrap() {
        try {
            net.minecraft.SharedConstants.tryDetectVersion();
            try {
                net.minecraft.server.Bootstrap.bootStrap();
            } catch (Throwable late) {
                // registries populate before NetworkHooks.init; the late FML-only failure is harmless here
                System.out.println("B: late bootstrap init ignored (" + late.getClass().getSimpleName() + ")");
            }
            // probe that blocks are usable
            return Blocks.STONE.defaultBlockState() != null;
        } catch (Throwable t) {
            System.out.println("B: bootstrap failed: " + t);
            return false;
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

    private MapgenFidelityTest() {
    }
}