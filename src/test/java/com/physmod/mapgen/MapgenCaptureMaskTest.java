package com.physmod.mapgen;

import com.physmod.mapgen.data.TemplateLibrary;
import com.physmod.mapgen.model.MapTemplate;
import com.physmod.mapgen.model.SubsystemSnapshot;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.world.phys.AABB;
import net.minecraftforge.fml.loading.FMLPaths;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Standalone HEADLESS regression for 13.9d multi-box anchor capture masking.
 *
 * <p>No Minecraft launch / ServerLevel: it exercises the production anchor-bounds decision
 * ({@link MapgenCapture#effectiveAnchorBounds}), builds the same hull/palette/blocks shape the
 * capture pipeline produces (full probe blocks for EVERY hull cell, markers in BOTH disjoint
 * boxes, a REAL anchor BlockEntity NBT with LootBindings/LightBindings, subsystem snapshots),
 * runs the real {@link MapTemplate#applyVoidMask()}, and verifies the payload after a real
 * {@link TemplateLibrary} compressed-NBT write + fresh-instance reload from disk. Assertions
 * read the persisted blocks/palette/NBT/bounds/subsystems - never the void-masked counter alone.
 *
 * <ul>
 *   <li>inside: anchor cell covered by a box -> effective bounds identical to the anchor boxes
 *       (normal template untouched, including the 64-box maximum).</li>
 *   <li>outside gap / outside hull: anchor cell added as its own 1x1x1 box -> anchor block + BE
 *       NBT (bindings) survive, both boxes keep their markers, every gap cell is masked with its
 *       NBT dropped, and the gap is never filled.</li>
 *   <li>limit: 63 boxes + outside anchor -> 64 effective boxes (63 originals + anchor cell, the
 *       64th is not lost); 64 boxes + outside anchor -> explicit failure (null/non-ok Result with
 *       the existing bounds-cap translation key), no truncation, no payload written.</li>
 * </ul>
 */
public final class MapgenCaptureMaskTest {

    private static final String ANCHOR_BLOCK = "minecraft:structure_anchor";
    private static final String VOID_BLOCK = "minecraft:structure_void";
    private static final String LIMIT_KEY = "message.frontmine.structure.wand.cap";

    private static int checks = 0;
    private static int failures = 0;

    public static void main(final String[] args) throws Exception {
        final Path gameDir = Files.createTempDirectory("mapgen_capture_mask");
        FMLPaths.loadAbsolutePaths(gameDir);
        try {
            anchorInsideBoxesLeavesNormalTemplateUnchanged(gameDir);
            anchorOutsideInGapIsPreservedWithoutFillingGap(gameDir);
            anchorOutsideHullIsPreservedWithoutFillingGap(gameDir);
            maxBoxesAnchorInsideKeepsAll64Boxes(gameDir);
            maxBoxesAnchorOutsideFailsSafelyAndWritesNothing(gameDir);
            sixtyThreeBoxesOutsideAnchorKeeps64thBox(gameDir);
            helperEdgeCases();
        } finally {
            deleteRecursively(gameDir);
        }
        System.out.println();
        System.out.println("MapgenCaptureMaskTest: " + checks + " checks, " + failures + " failures");
        if (failures > 0) {
            System.out.println("RESULT: FAIL");
            System.exit(1);
        }
        System.out.println("RESULT: PASS");
    }

    // ------------------------------------------------------------------
    // Scenarios
    // ------------------------------------------------------------------

    /** Normal template: the anchor stands inside box A; bounds and mask stay byte-identical. */
    private static void anchorInsideBoxesLeavesNormalTemplateUnchanged(final Path gameDir) throws Exception {
        final String id = "capture_mask_inside";
        final AABB boxA = new AABB(0, 0, 0, 4, 4, 4);
        final AABB boxB = new AABB(8, 0, 0, 12, 4, 4);
        final List<AABB> boxes = List.of(boxA, boxB);
        final BlockPos anchor = new BlockPos(1, 1, 1);
        final List<AABB> effective = MapgenCapture.effectiveAnchorBounds(boxes, anchor);
        check(id + ": anchor inside a box -> bounds unchanged", effective != null
                && effective.size() == 2 && sameBox(effective.get(0), boxA) && sameBox(effective.get(1), boxB));
        final Map<BlockPos, Marker> markers = twoBoxMarkers();
        final CompoundTag anchorNbt = anchorBeNbt();
        final Built built = buildSaveLoad(id, boxes, anchor, effective, markers, anchorNbt,
                new BlockPos(5, 1, 1), gameDir);
        verifyTemplate(id, built, boxes, anchor, effective, markers, anchorNbt, new BlockPos(5, 1, 1));
        check(id + ": persisted bounds are exactly the 2 anchor boxes",
                built.template() != null && built.template().boundsBoxes().size() == 2
                        && sameBox(built.template().boundsBoxes().get(0), boxA)
                        && sameBox(built.template().boundsBoxes().get(1), boxB));
    }

    /** Anchor cell stands in the dry gap between two disjoint boxes (outside every box). */
    private static void anchorOutsideInGapIsPreservedWithoutFillingGap(final Path gameDir) throws Exception {
        final String id = "capture_mask_gap_anchor";
        final AABB boxA = new AABB(0, 0, 0, 4, 4, 4);
        final AABB boxB = new AABB(8, 0, 0, 12, 4, 4);
        final List<AABB> boxes = List.of(boxA, boxB);
        final BlockPos anchor = new BlockPos(6, 1, 1);
        final AABB anchorCell = new AABB(anchor);
        final List<AABB> effective = MapgenCapture.effectiveAnchorBounds(boxes, anchor);
        check(id + ": anchor outside boxes -> effective = 2 boxes + 1x1x1 anchor cell", effective != null
                && effective.size() == 3
                && sameBox(effective.get(0), boxA) && sameBox(effective.get(1), boxB)
                && sameBox(effective.get(2), anchorCell));
        final Map<BlockPos, Marker> markers = twoBoxMarkers();
        final CompoundTag anchorNbt = anchorBeNbt();
        final Built built = buildSaveLoad(id, boxes, anchor, effective, markers, anchorNbt,
                new BlockPos(5, 1, 1), gameDir);
        verifyTemplate(id, built, boxes, anchor, effective, markers, anchorNbt, new BlockPos(5, 1, 1));
        // Explicit dry-gap probes around the anchor cell (the synthetic box is exactly one cell).
        final MapTemplate loaded = built.template();
        if (loaded != null) {
            for (final BlockPos gap : List.of(new BlockPos(4, 1, 1), new BlockPos(5, 1, 1),
                    new BlockPos(7, 1, 1), new BlockPos(6, 2, 1))) {
                check(id + ": gap cell " + gap + " is void (gap not filled)",
                        isVoid(loaded.structureTag(), gap));
            }
        }
    }

    /** Anchor cell also expands the hull beyond the boxes' own hull. */
    private static void anchorOutsideHullIsPreservedWithoutFillingGap(final Path gameDir) throws Exception {
        final String id = "capture_mask_beyond_hull";
        final AABB boxA = new AABB(0, 0, 0, 4, 4, 4);
        final AABB boxB = new AABB(8, 0, 0, 12, 4, 4);
        final List<AABB> boxes = List.of(boxA, boxB);
        final BlockPos anchor = new BlockPos(14, 1, 1);
        final AABB anchorCell = new AABB(anchor);
        final List<AABB> effective = MapgenCapture.effectiveAnchorBounds(boxes, anchor);
        check(id + ": anchor beyond hull -> effective = 2 boxes + anchor cell", effective != null
                && effective.size() == 3 && sameBox(effective.get(2), anchorCell));
        final Map<BlockPos, Marker> markers = twoBoxMarkers();
        final CompoundTag anchorNbt = anchorBeNbt();
        final Built built = buildSaveLoad(id, boxes, anchor, effective, markers, anchorNbt,
                new BlockPos(5, 1, 1), gameDir);
        verifyTemplate(id, built, boxes, anchor, effective, markers, anchorNbt, new BlockPos(5, 1, 1));
        final MapTemplate loaded = built.template();
        if (loaded != null) {
            check(id + ": hull grew to include anchor x=14 (size 15)", loaded.size().getX() == 15);
            for (final BlockPos gap : List.of(new BlockPos(12, 1, 1), new BlockPos(13, 1, 1),
                    new BlockPos(14, 2, 1), new BlockPos(14, 1, 2))) {
                check(id + ": gap cell " + gap + " is void (1-cell anchor box only)",
                        isVoid(loaded.structureTag(), gap));
            }
        }
    }

    /** 64 boxes with an anchor inside box 0: all 64 boxes (including the last) are kept. */
    private static void maxBoxesAnchorInsideKeepsAll64Boxes(final Path gameDir) throws Exception {
        final String id = "capture_mask_64_inside";
        final List<AABB> boxes = spacedBoxes(64);
        final BlockPos anchor = new BlockPos(0, 0, 0);
        final List<AABB> effective = MapgenCapture.effectiveAnchorBounds(boxes, anchor);
        check(id + ": anchor covered -> 64 boxes unchanged", effective != null && effective.size() == 64
                && sameBox(effective.get(0), boxes.get(0)) && sameBox(effective.get(63), boxes.get(63)));
        final Map<BlockPos, Marker> markers = new LinkedHashMap<>();
        final BlockPos markerB = new BlockPos(126, 0, 0);
        markers.put(new BlockPos(2, 0, 0), new Marker("minecraft:chest", markerNbt("boxB", new BlockPos(2, 0, 0))));
        markers.put(markerB, new Marker("minecraft:barrel", markerNbt("box64", markerB)));
        final CompoundTag anchorNbt = anchorBeNbt();
        final Built built = buildSaveLoad(id, boxes, anchor, effective, markers, anchorNbt,
                new BlockPos(1, 0, 0), gameDir);
        verifyTemplate(id, built, boxes, anchor, effective, markers, anchorNbt, new BlockPos(1, 0, 0));
        check(id + ": persisted bounds keep all 64 boxes",
                built.template() != null && built.template().boundsBoxes().size() == 64
                        && sameBox(built.template().boundsBoxes().get(63), boxes.get(63)));
    }

    /** 64 boxes + outside anchor: explicit failure Result, no truncation, no file written. */
    private static void maxBoxesAnchorOutsideFailsSafelyAndWritesNothing(final Path gameDir) throws Exception {
        final String id = "capture_mask_overflow";
        final List<AABB> boxes = spacedBoxes(64);
        final BlockPos anchor = new BlockPos(1, 0, 0); // dry gap between box 0 and box 1
        check(id + ": precondition anchor outside every box",
                !MapgenCapture.anchorCellCovered(boxes, anchor));
        final List<AABB> snapshot = new ArrayList<>(boxes);
        final List<AABB> effective = MapgenCapture.effectiveAnchorBounds(boxes, anchor);
        check(id + ": exhausted box cap -> explicit null (no truncation)", effective == null);
        check(id + ": input box list untouched", boxes.size() == 64 && boxes.equals(snapshot));
        final MapgenCapture.Result failure = MapgenCapture.anchorBoundsLimitFailure();
        check(id + ": failure result not ok", !failure.ok());
        check(id + ": failure has null template", failure.template() == null);
        check(id + ": failure has 0 voidMasked", failure.voidMasked() == 0);
        final Component error = failure.error();
        check(id + ": failure carries a translatable error", error != null
                && error.getContents() instanceof TranslatableContents tc && LIMIT_KEY.equals(tc.getKey()));
        final Path file = TemplateLibrary.templateFile(id);
        check(id + ": no template payload written on limit failure", !Files.exists(file));
        check(id + ": fresh library has no index entry", new TemplateLibrary().entry(id) == null);
    }

    /** 63 boxes + outside anchor: anchor cell becomes the 64th box; the last original box survives. */
    private static void sixtyThreeBoxesOutsideAnchorKeeps64thBox(final Path gameDir) throws Exception {
        final String id = "capture_mask_63_plus_anchor";
        final List<AABB> boxes = spacedBoxes(63);
        final BlockPos anchor = new BlockPos(1, 0, 0);
        final AABB anchorCell = new AABB(anchor);
        final List<AABB> effective = MapgenCapture.effectiveAnchorBounds(boxes, anchor);
        check(id + ": 63 boxes + outside anchor -> 64 effective boxes, anchor last", effective != null
                && effective.size() == 64
                && sameBox(effective.get(62), boxes.get(62))
                && sameBox(effective.get(63), anchorCell));
        final Map<BlockPos, Marker> markers = new LinkedHashMap<>();
        final BlockPos markerB = new BlockPos(124, 0, 0); // last original box (index 62)
        markers.put(new BlockPos(0, 0, 0), new Marker("minecraft:chest", markerNbt("box1", new BlockPos(0, 0, 0))));
        markers.put(markerB, new Marker("minecraft:barrel", markerNbt("box63", markerB)));
        final CompoundTag anchorNbt = anchorBeNbt();
        final Built built = buildSaveLoad(id, boxes, anchor, effective, markers, anchorNbt,
                new BlockPos(3, 0, 0), gameDir);
        verifyTemplate(id, built, boxes, anchor, effective, markers, anchorNbt, new BlockPos(3, 0, 0));
        check(id + ": persisted bounds keep all 63 original boxes + anchor cell as 64th",
                built.template() != null && built.template().boundsBoxes().size() == 64
                        && sameBox(built.template().boundsBoxes().get(62), boxes.get(62))
                        && sameBox(built.template().boundsBoxes().get(63), anchorCell));
    }

    // ------------------------------------------------------------------
    // Helper edge cases
    // ------------------------------------------------------------------

    private static void helperEdgeCases() {
        final AABB box = new AABB(0, 0, 0, 4, 4, 4);
        final List<AABB> boxes = new ArrayList<>(List.of(box));
        // Anchor covered: returned copy equals the input, the input list is untouched.
        final BlockPos covered = new BlockPos(3, 3, 3);
        final List<AABB> same = MapgenCapture.effectiveAnchorBounds(boxes, covered);
        check("edge: covered anchor -> equal copy", same != null && same.size() == 1 && sameBox(same.get(0), box));
        check("edge: covered anchor does not mutate input", boxes.size() == 1);
        check("edge: covered anchor returns a distinct list", same != boxes);
        // Cell-center semantics: a box ending at x=4.4 covers cell 4's center (4.5)? No: 4.5 >= 4.4.
        final AABB fractional = new AABB(0.0d, 0.0d, 0.0d, 4.4d, 4.4d, 4.4d);
        check("edge: cell center outside fractional box",
                !MapgenCapture.anchorCellCovered(List.of(fractional), new BlockPos(4, 4, 4)));
        check("edge: cell center inside fractional box",
                MapgenCapture.anchorCellCovered(List.of(fractional), new BlockPos(3, 3, 3)));
        check("edge: null boxes -> null", MapgenCapture.effectiveAnchorBounds(null, covered) == null);
        check("edge: null anchor -> null",
                MapgenCapture.effectiveAnchorBounds(boxes, null) == null);
        // Cap boundary with the anchor uncovered: 64 boxes -> null, 63 -> 64 boxes.
        final List<AABB> sixtyFour = spacedBoxes(64);
        final BlockPos gap = new BlockPos(1, 0, 0);
        check("edge: 64 boxes + uncovered anchor -> null (no truncation)",
                MapgenCapture.effectiveAnchorBounds(sixtyFour, gap) == null);
        final List<AABB> sixtyThree = spacedBoxes(63);
        final List<AABB> plus = MapgenCapture.effectiveAnchorBounds(sixtyThree, gap);
        check("edge: 63 boxes + uncovered anchor -> 64 boxes, anchor cell last", plus != null
                && plus.size() == 64 && sameBox(plus.get(63), new AABB(gap)));
        check("edge: input list still 63 after resolution", sixtyThree.size() == 63);
    }

    // ------------------------------------------------------------------
    // Shared build / persistence / verification
    // ------------------------------------------------------------------

    private static Built buildSaveLoad(final String id, final List<AABB> worldBoxes, final BlockPos anchorPos,
                                       final List<AABB> effectiveBoxes, final Map<BlockPos, Marker> markers,
                                       final CompoundTag anchorNbt, final BlockPos gapSubPos,
                                       final Path gameDir) throws Exception {
        check(id + ": effective bounds available", effectiveBoxes != null);
        if (effectiveBoxes == null) {
            return new Built(null, 0, BlockPos.ZERO, BlockPos.ZERO);
        }
        double minX = Double.POSITIVE_INFINITY, minY = Double.POSITIVE_INFINITY, minZ = Double.POSITIVE_INFINITY;
        double maxX = Double.NEGATIVE_INFINITY, maxY = Double.NEGATIVE_INFINITY, maxZ = Double.NEGATIVE_INFINITY;
        for (final AABB box : effectiveBoxes) {
            minX = Math.min(minX, box.minX);
            minY = Math.min(minY, box.minY);
            minZ = Math.min(minZ, box.minZ);
            maxX = Math.max(maxX, box.maxX);
            maxY = Math.max(maxY, box.maxY);
            maxZ = Math.max(maxZ, box.maxZ);
        }
        minX = Math.min(minX, anchorPos.getX());
        minY = Math.min(minY, anchorPos.getY());
        minZ = Math.min(minZ, anchorPos.getZ());
        maxX = Math.max(maxX, anchorPos.getX() + 1.0d);
        maxY = Math.max(maxY, anchorPos.getY() + 1.0d);
        maxZ = Math.max(maxZ, anchorPos.getZ() + 1.0d);
        final BlockPos min = BlockPos.containing(minX, minY, minZ);
        final BlockPos max = new BlockPos((int) Math.ceil(maxX) - 1, (int) Math.ceil(maxY) - 1,
                (int) Math.ceil(maxZ) - 1);
        final BlockPos size = max.subtract(min).offset(1, 1, 1);

        final CompoundTag structure = new CompoundTag();
        final ListTag palette = new ListTag();
        final Map<String, Integer> paletteIdx = new HashMap<>();
        final ListTag blocks = new ListTag();
        for (int x = 0; x < size.getX(); x++) {
            for (int y = 0; y < size.getY(); y++) {
                for (int z = 0; z < size.getZ(); z++) {
                    final BlockPos world = min.offset(x, y, z);
                    String name = "minecraft:stone";
                    CompoundTag nbt = probeNbt(world);
                    if (world.equals(anchorPos)) {
                        name = ANCHOR_BLOCK;
                        nbt = anchorNbt.copy();
                    } else if (markers.containsKey(world)) {
                        final Marker marker = markers.get(world);
                        name = marker.name();
                        nbt = marker.nbt().copy();
                    }
                    final CompoundTag block = new CompoundTag();
                    final ListTag pos = new ListTag();
                    pos.add(IntTag.valueOf(x));
                    pos.add(IntTag.valueOf(y));
                    pos.add(IntTag.valueOf(z));
                    block.put("pos", pos);
                    block.putInt("state", paletteIndex(palette, paletteIdx, name));
                    block.put("nbt", nbt);
                    blocks.add(block);
                }
            }
        }
        structure.put("size", intList(size.getX(), size.getY(), size.getZ()));
        structure.put("palette", palette);
        structure.put("blocks", blocks);

        final MapTemplate tpl = new MapTemplate(id);
        tpl.size(size);
        tpl.rootOffset(anchorPos.subtract(min));
        for (final AABB box : effectiveBoxes) {
            check(id + ": addBoundsBox accepts " + box, tpl.addBoundsBox(shift(box, min)));
        }
        tpl.structureTag(structure);

        final List<BlockPos> markerPositions = new ArrayList<>(markers.keySet());
        tpl.addSubsystem(new SubsystemSnapshot(SubsystemSnapshot.Kind.LOOT_SPOT,
                markerPositions.get(0).subtract(min), subNbt("subA"), null));
        tpl.addSubsystem(new SubsystemSnapshot(SubsystemSnapshot.Kind.LOOT_SPOT,
                markerPositions.get(1).subtract(min), subNbt("subB"), null));
        tpl.addSubsystem(new SubsystemSnapshot(SubsystemSnapshot.Kind.LIGHT,
                anchorPos.subtract(min), subNbt("anchor-sub"), null));
        tpl.addSubsystem(new SubsystemSnapshot(SubsystemSnapshot.Kind.LIGHT,
                gapSubPos.subtract(min), subNbt("gap-sub"), null));

        final int masked = tpl.applyVoidMask();
        final MapTemplate loaded = saveLoad(id, tpl, gameDir);
        return new Built(loaded, masked, min, size);
    }

    /** Real TemplateLibrary payload write + fresh-instance read from the compressed NBT file. */
    private static MapTemplate saveLoad(final String id, final MapTemplate tpl, final Path gameDir) throws Exception {
        final TemplateLibrary writer = new TemplateLibrary();
        check(id + ": saveTemplate returns true", writer.saveTemplate(tpl));
        final Path file = TemplateLibrary.templateFile(id);
        check(id + ": payload file exists under the template dir",
                Files.isRegularFile(file) && file.startsWith(TemplateLibrary.templateDir()));
        final CompoundTag rawDisk = NbtIo.readCompressed(file.toFile());
        final MapTemplate rawTemplate = MapTemplate.fromTag(rawDisk);
        final MapTemplate loaded = new TemplateLibrary().loadTemplate(id); // fresh cache -> reads disk
        check(id + ": fresh library instance reloads the payload", loaded != null);
        check(id + ": raw disk NBT and library payload agree",
                loaded != null && rawTemplate.toTag().equals(loaded.toTag()));
        check(id + ": library index entry recorded with bounds count",
                writer.entry(id) != null && writer.entry(id).boundsCount == tpl.boundsBoxes().size());
        return loaded;
    }

    private static void verifyTemplate(final String tag, final Built built, final List<AABB> worldBoxes,
                                       final BlockPos anchorPos, final List<AABB> effectiveBoxes,
                                       final Map<BlockPos, Marker> markers, final CompoundTag anchorNbt,
                                       final BlockPos gapSubPos) {
        final MapTemplate loaded = built.template();
        check(tag + ": loaded template present", loaded != null);
        if (loaded == null) {
            return;
        }
        final BlockPos min = built.min();
        final BlockPos size = built.size();
        final List<AABB> persistedBounds = loaded.boundsBoxes();
        check(tag + ": persisted bounds count = effective boxes", persistedBounds.size() == effectiveBoxes.size());
        for (int i = 0; i < Math.min(persistedBounds.size(), effectiveBoxes.size()); i++) {
            check(tag + ": persisted bounds[" + i + "] = shifted effective box",
                    sameBox(persistedBounds.get(i), shift(effectiveBoxes.get(i), min)));
        }
        check(tag + ": root offset = anchor - min", loaded.rootOffset().equals(anchorPos.subtract(min)));

        final CompoundTag structure = loaded.structureTag();
        final ListTag blocks = structure.getList("blocks", Tag.TAG_COMPOUND);
        final int expectedCells = size.getX() * size.getY() * size.getZ();
        check(tag + ": block entries = hull volume", blocks.size() == expectedCells);

        int actualVoid = 0;
        int expectedMasked = 0;
        for (int x = 0; x < size.getX(); x++) {
            for (int y = 0; y < size.getY(); y++) {
                for (int z = 0; z < size.getZ(); z++) {
                    final BlockPos world = min.offset(x, y, z);
                    final CompoundTag block = blockAt(structure, x, y, z);
                    check(tag + ": block present " + world, block != null);
                    if (block == null) {
                        continue;
                    }
                    final String name = paletteName(structure, block.getInt("state"));
                    final boolean covered = coveredBy(worldBoxes, anchorPos, world);
                    if (VOID_BLOCK.equals(name)) {
                        actualVoid++;
                    }
                    if (!covered) {
                        expectedMasked++;
                        check(tag + ": dry cell masked " + world, VOID_BLOCK.equals(name));
                        check(tag + ": masked cell NBT dropped " + world, !block.contains("nbt"));
                    } else {
                        check(tag + ": covered cell kept " + world, !VOID_BLOCK.equals(name));
                        check(tag + ": covered cell NBT retained " + world, block.contains("nbt", Tag.TAG_COMPOUND));
                    }
                    if (world.equals(anchorPos)) {
                        check(tag + ": anchor block kept at " + world, ANCHOR_BLOCK.equals(name));
                        final CompoundTag be = block.getCompound("nbt");
                        check(tag + ": anchor BE NBT survives disk round-trip byte-equal", be.equals(anchorNbt));
                        checkBindings(tag, be);
                    } else if (markers.containsKey(world)) {
                        final Marker marker = markers.get(world);
                        check(tag + ": box marker state kept " + world, marker.name().equals(name));
                        check(tag + ": box marker NBT kept " + world,
                                marker.nbt().equals(block.getCompound("nbt")));
                    }
                }
            }
        }
        check(tag + ": applyVoidMask return matches real masked cells", built.voidMasked() == expectedMasked);
        check(tag + ": reloaded structure has expected void cells", actualVoid == expectedMasked);
        check(tag + ": gap sample is void without NBT", isVoid(structure, gapSubPos));

        final Set<BlockPos> expectedSubs = new HashSet<>();
        for (final BlockPos p : markers.keySet()) {
            expectedSubs.add(p.subtract(min));
        }
        expectedSubs.add(anchorPos.subtract(min));
        final Set<BlockPos> actualSubs = new HashSet<>();
        final Map<BlockPos, String> subLabels = new HashMap<>();
        for (final SubsystemSnapshot s : loaded.subsystems()) {
            actualSubs.add(s.relPos());
            subLabels.put(s.relPos(), s.config().getString("ProbeSub"));
        }
        check(tag + ": subsystems kept = both box markers + anchor cell", actualSubs.equals(expectedSubs));
        check(tag + ": gap subsystem dropped", !actualSubs.contains(gapSubPos.subtract(min)));
        check(tag + ": anchor subsystem kept with config",
                "anchor-sub".equals(subLabels.get(anchorPos.subtract(min))));
        for (final BlockPos p : markers.keySet()) {
            final String label = subLabels.get(p.subtract(min));
            check(tag + ": box subsystem kept at " + p, "subA".equals(label) || "subB".equals(label));
        }
    }

    private static void checkBindings(final String tag, final CompoundTag be) {
        final ListTag loot = be.getList("LootBindings", Tag.TAG_COMPOUND);
        check(tag + ": LootBindings count 2", loot.size() == 2);
        if (loot.size() == 2) {
            final CompoundTag l0 = loot.getCompound(0);
            check(tag + ": loot RelX", l0.getDouble("RelX") == 3.25d);
            check(tag + ": loot RelY", l0.getDouble("RelY") == -1.5d);
            check(tag + ": loot BoundUuid present", l0.hasUUID("BoundUuid"));
            check(tag + ": loot SpotNbt LootTable",
                    "minecraft:chests/simple_dungeon".equals(l0.getCompound("SpotNbt").getString("LootTable")));
            check(tag + ": loot SpotNbt Label", "loot-0".equals(l0.getCompound("SpotNbt").getString("Label")));
            check(tag + ": second loot label",
                    "loot-1".equals(loot.getCompound(1).getCompound("SpotNbt").getString("Label")));
        }
        final ListTag lights = be.getList("LightBindings", Tag.TAG_COMPOUND);
        check(tag + ": LightBindings count 2", lights.size() == 2);
        if (lights.size() == 2) {
            final CompoundTag li0 = lights.getCompound(0);
            check(tag + ": light BoundLightId", "light_a".equals(li0.getString("BoundLightId")));
            check(tag + ": light LightNbt Id", "light_a".equals(li0.getCompound("LightNbt").getString("Id")));
            check(tag + ": light RelZ", lights.getCompound(1).getDouble("RelZ") == 4.5d);
            check(tag + ": second light BoundLightId", "light_b".equals(lights.getCompound(1).getString("BoundLightId")));
        }
    }

    // ------------------------------------------------------------------
    // Fixtures / helpers
    // ------------------------------------------------------------------

    private record Marker(String name, CompoundTag nbt) {
    }

    private record Built(MapTemplate template, int voidMasked, BlockPos min, BlockPos size) {
    }

    private static Map<BlockPos, Marker> twoBoxMarkers() {
        final Map<BlockPos, Marker> markers = new LinkedHashMap<>();
        final BlockPos markerA = new BlockPos(2, 1, 1);
        final BlockPos markerB = new BlockPos(9, 1, 1);
        markers.put(markerA, new Marker("minecraft:chest", markerNbt("boxA", markerA)));
        markers.put(markerB, new Marker("minecraft:barrel", markerNbt("boxB", markerB)));
        return markers;
    }

    /** N disjoint 1x1x1 boxes at even X cells, one dry gap cell between neighbours. */
    private static List<AABB> spacedBoxes(final int count) {
        final List<AABB> out = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            out.add(new AABB(i * 2, 0, 0, i * 2 + 1.0d, 1, 1));
        }
        return out;
    }

    private static CompoundTag anchorBeNbt() {
        final CompoundTag tag = new CompoundTag();
        tag.putByte("Role", (byte) 1);
        tag.putString("TemplateRole", "room");
        tag.putInt("SavedFacing", 2);
        final ListTag loot = new ListTag();
        for (int i = 0; i < 2; i++) {
            final CompoundTag b = new CompoundTag();
            b.putDouble("RelX", 3.25d + i);
            b.putDouble("RelY", -1.5d);
            b.putDouble("RelZ", 2.75d - i);
            b.putFloat("RelYaw", 45.0f * i);
            b.putFloat("Pitch", 10.0f);
            b.putFloat("Roll", -5.0f);
            final CompoundTag spot = new CompoundTag();
            spot.putString("LootTable", "minecraft:chests/simple_dungeon");
            spot.putString("Label", "loot-" + i);
            spot.putBoolean("Locked", i == 0);
            b.put("SpotNbt", spot);
            b.putUUID("BoundUuid", new UUID(0x1000L + i, 0x2000L + i));
            loot.add(b);
        }
        tag.put("LootBindings", loot);
        final ListTag lights = new ListTag();
        for (int i = 0; i < 2; i++) {
            final CompoundTag b = new CompoundTag();
            b.putDouble("RelX", 1.5d + i);
            b.putDouble("RelY", 0.25d);
            b.putDouble("RelZ", 4.5d);
            b.putFloat("RelYaw", -30.0f);
            b.putFloat("Pitch", 5.0f);
            b.putFloat("Roll", 0.0f);
            final CompoundTag lt = new CompoundTag();
            lt.putString("Id", i == 0 ? "light_a" : "light_b");
            lt.putDouble("X", 100.0d + i);
            lt.putString("Color", "#ffcc00");
            b.put("LightNbt", lt);
            b.putString("BoundLightId", i == 0 ? "light_a" : "light_b");
            lights.add(b);
        }
        tag.put("LightBindings", lights);
        return tag;
    }

    private static CompoundTag markerNbt(final String marker, final BlockPos world) {
        final CompoundTag t = new CompoundTag();
        t.putString("Marker", marker);
        t.putInt("Wx", world.getX());
        t.putInt("Wy", world.getY());
        t.putInt("Wz", world.getZ());
        return t;
    }

    private static CompoundTag probeNbt(final BlockPos world) {
        final CompoundTag t = new CompoundTag();
        t.putString("Probe", world.getX() + "," + world.getY() + "," + world.getZ());
        return t;
    }

    private static CompoundTag subNbt(final String label) {
        final CompoundTag t = new CompoundTag();
        t.putString("ProbeSub", label);
        return t;
    }

    private static ListTag intList(final int a, final int b, final int c) {
        final ListTag list = new ListTag();
        list.add(IntTag.valueOf(a));
        list.add(IntTag.valueOf(b));
        list.add(IntTag.valueOf(c));
        return list;
    }

    private static int paletteIndex(final ListTag palette, final Map<String, Integer> idx, final String name) {
        final Integer existing = idx.get(name);
        if (existing != null) {
            return existing;
        }
        final CompoundTag entry = new CompoundTag();
        entry.putString("Name", name);
        palette.add(entry);
        final int index = palette.size() - 1;
        idx.put(name, index);
        return index;
    }

    private static AABB shift(final AABB box, final BlockPos min) {
        return box.move(-min.getX(), -min.getY(), -min.getZ());
    }

    private static boolean sameBox(final AABB a, final AABB b) {
        return Math.abs(a.minX - b.minX) < 1.0e-9 && Math.abs(a.minY - b.minY) < 1.0e-9
                && Math.abs(a.minZ - b.minZ) < 1.0e-9 && Math.abs(a.maxX - b.maxX) < 1.0e-9
                && Math.abs(a.maxY - b.maxY) < 1.0e-9 && Math.abs(a.maxZ - b.maxZ) < 1.0e-9;
    }

    /** Independent oracle: cell center in any original box OR the anchor cell itself. */
    private static boolean coveredBy(final List<AABB> worldBoxes, final BlockPos anchorPos, final BlockPos cell) {
        if (cell.equals(anchorPos)) {
            return true;
        }
        final double cx = cell.getX() + 0.5d;
        final double cy = cell.getY() + 0.5d;
        final double cz = cell.getZ() + 0.5d;
        for (final AABB box : worldBoxes) {
            if (box.contains(cx, cy, cz)) {
                return true;
            }
        }
        return false;
    }

    private static CompoundTag blockAt(final CompoundTag structure, final int x, final int y, final int z) {
        final ListTag blocks = structure.getList("blocks", Tag.TAG_COMPOUND);
        for (int i = 0; i < blocks.size(); i++) {
            final CompoundTag block = blocks.getCompound(i);
            final ListTag pos = block.getList("pos", Tag.TAG_INT);
            if (pos.size() >= 3 && pos.getInt(0) == x && pos.getInt(1) == y && pos.getInt(2) == z) {
                return block;
            }
        }
        return null;
    }

    private static String paletteName(final CompoundTag structure, final int state) {
        final ListTag palette = structure.getList("palette", Tag.TAG_COMPOUND);
        if (state < 0 || state >= palette.size()) {
            return "<out-of-range:" + state + ">";
        }
        return palette.getCompound(state).getString("Name");
    }

    private static boolean isVoid(final CompoundTag structure, final BlockPos localPos) {
        final CompoundTag block = blockAt(structure, localPos.getX(), localPos.getY(), localPos.getZ());
        return block != null && VOID_BLOCK.equals(paletteName(structure, block.getInt("state")))
                && !block.contains("nbt");
    }

    private static void deleteRecursively(final Path root) {
        try (Stream<Path> walk = Files.walk(root)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (final Exception ignored) {
                    // best-effort temp cleanup
                }
            });
        } catch (final Exception ignored) {
            // best-effort temp cleanup
        }
    }

    private static void check(final String name, final boolean ok) {
        checks++;
        if (!ok) {
            failures++;
            System.out.println("FAIL: " + name);
        }
    }

    private MapgenCaptureMaskTest() {
    }
}
