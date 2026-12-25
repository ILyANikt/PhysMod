package com.physmod.mapgen.gen;

import com.electronwill.nightconfig.core.CommentedConfig;
import com.electronwill.nightconfig.core.InMemoryCommentedFormat;
import com.electronwill.nightconfig.toml.TomlParser;
import com.electronwill.nightconfig.toml.TomlWriter;
import com.physmod.config.PhysModServerConfig;
import com.physmod.config.ServerConfigEditor;
import com.physmod.config.ServerConfigRegistry;
import com.physmod.mapgen.data.MapProject;
import com.physmod.mapgen.data.MapgenSavedData;
import com.physmod.mapgen.data.TemplateLibrary;
import com.physmod.mapgen.model.LandmarkRecord;
import com.physmod.mapgen.model.MapPlan;
import com.physmod.mapgen.model.MapTemplate;
import com.physmod.mapgen.model.MapgenBudgets;
import com.physmod.mapgen.model.PlacedNode;
import com.physmod.mapgen.model.TemplateConnector;
import com.physmod.mapgen.model.TemplateRole;
import com.physmod.mapgen.network.C2SMapgenGenerationPacket;
import com.physmod.mapgen.network.C2SMapgenLibraryPacket;
import com.physmod.mapgen.network.S2COpenMapgenGenerationPacket;
import com.physmod.mapgen.network.S2COpenMapgenGenerationPacket.BudgetInfo;
import com.physmod.mapgen.network.S2COpenMapgenGenerationPacket.GenTemplate;
import com.physmod.mapgen.network.S2COpenMapgenGenerationPacket.LandmarkInfo;
import com.physmod.mapgen.network.S2COpenMapgenGenerationPacket.PlanInfo;
import com.physmod.mapgen.network.S2COpenMapgenGenerationPacket.RoleQuota;
import com.physmod.mapgen.network.S2COpenMapgenGenerationPacket.ZoneAllow;
import com.physmod.mapgen.network.S2COpenMapgenGenerationPacket.ZoneClass;
import com.physmod.mapgen.network.S2COpenMapgenGenerationPacket.ZoneInfo;
import com.physmod.mapgen.network.S2COpenMapgenGenerationPacket.ZoneRoleQuota;
import com.physmod.mapgen.network.S2COpenMapgenGenerationPacket.ZoneTemplateQuota;
import com.physmod.mapgen.network.S2COpenMapgenGenerationPacket.ZoneWeight;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.DecoderException;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Vec3i;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.StringTag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.phys.AABB;
import net.minecraftforge.fml.loading.FMLPaths;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.StringWriter;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Standalone HEADLESS regression test for mapgen stage 13.6 (isolated additive generation layer:
 * variant groups, weight precedence, role/zone quotas, corridor-bridge counter rollback, persistence,
 * budgets AND quotas). Pure server-safe logic only — no Minecraft launch / ServerLevel.
 *
 * <p>Run: {@code java -cp <test runtime classpath> com.physmod.mapgen.gen.MapgenGenerationTest}.
 * Exits non-zero on any failed assertion.
 *
 * <ul>
 *   <li>G1: no-group libraries produce BYTE-IDENTICAL legacy plans (pinned SHA-256 of plan NBT captured
 *       BEFORE the 13.6 changes), twice-run deterministic, with/without coordinate zones. Protects
 *       MapgenZoneTest Z3 determinism.</li>
 *   <li>G2: variant-group nested weighted pick — deterministic same-seed, members filtered by
 *       compatibility/quota/whitelist, derived stream actually substitutes templates.</li>
 *   <li>G3: weight precedence zone &gt; per-map global &gt; template; override 0.0 excludes; base clamp.</li>
 *   <li>G4: role/zone-template/zone-role quotas enforced in pickTemplate AND addNode; landmarks exempt;
 *       corridor-bridge segments count; a failed bridge rolls back ALL counters.</li>
 *   <li>G5: NBT round-trip of new fields + legacy-absent-safe; setWeightQuota wiring (disk).</li>
 *   <li>G6: budgets AND quotas combine (tightest constraint wins).</li>
 *   <li>G7 (13.6 audit H-1): the applyBatch working-copy merge preserves EVERY key — including the
 *       unregistered [mapgen] defaultZone/commandBlockPolicy — plus comments, through a real
 *       TomlWriter→TomlParser rewrite; registered-key coercion semantics unchanged.</li>
 *   <li>G8 (13.6 audit M-1): rule-only zone creation capped at MAX_ZONES (setters + fromTag), snapshot
 *       wireBound truncation, and encode/decode bounds agree at every maximum.</li>
 *   <li>G9 (13.6 audit M-2): variantGroupDivergences pre-filters on the index — ZERO loadTemplate
 *       calls without groups, members-only loads with groups, RNG-free, bounded to 64.</li>
 * </ul>
 */
public final class MapgenGenerationTest {

    /** Updated after v0.1.58 Bug 1 fix: MapgenTransform.aabb & MapPlanner.socketOffset aligned with StructureTemplate.placeInWorld. */
    private static final String LEGACY_A = "3ea2e4a63edd1e9d04a0b4aa1ffb4d41d1702a3c5d435cdb3d97f618a53d3e6c";
    private static final String LEGACY_B = "b5ee5ea01ffd0e79860f217a8c2cad1e2f3f92769243f5b6aaa7a4ddf45d25da";
    private static final String LEGACY_C = "312edc3a8bcbd7fe9f13ea7ed83f362a9f50cc91fccb1990e7a6a520a0cd0449";

    private static int failures = 0;
    private static int checks = 0;

    public static void main(String[] args) throws Exception {
        g1LegacyDeterminism();
        g2VariantGroups();
        g3WeightPrecedence();
        g4QuotasAndRollback();
        g5Persistence();
        g6BudgetsAndQuotas();
        g7ConfigWorkingCopy();
        g8ZoneCapsAndWireBounds();
        g9DivergenceLoadSkip();
        g10Phase2Packets();
        System.out.println();
        System.out.println("MapgenGenerationTest: " + checks + " checks, " + failures + " failures");
        if (failures > 0) {
            System.out.println("RESULT: FAIL");
            System.exit(1);
        }
        System.out.println("RESULT: PASS");
    }

    // ------------------------------------------------------------------
    // G1 — legacy byte-identity (no variant groups)
    // ------------------------------------------------------------------

    private static void g1LegacyDeterminism() throws Exception {
        // (a) no-group library, project = null, seed 1337.
        final MapPlan a1 = MapPlanner.planCore(g1Library(), g1Landmarks(), new MapgenBudgets(), 1337L,
                List.of(), List.of(), null, null);
        final MapPlan a2 = MapPlanner.planCore(g1Library(), g1Landmarks(), new MapgenBudgets(), 1337L,
                List.of(), List.of(), null, null);
        check("G1a twice-run deterministic", a1.toTag().equals(a2.toTag()));
        check("G1a byte-identical to legacy (variant code present)", LEGACY_A.equals(sha(planBytes(a1))));

        // (b) same library + coordinate zone volume "sector" (no whitelist/weights/quotas/groups).
        final MapProject p = new MapProject();
        p.addZoneBox("sector", new AABB(-128, 0, -128, 256, 256, 256));
        final MapPlan b1 = MapPlanner.planCore(g1Library(), g1Landmarks(), new MapgenBudgets(), 1337L,
                List.of(), List.of(), p, null);
        check("G1b byte-identical to legacy (zone path, no new fields)", LEGACY_B.equals(sha(planBytes(b1))));

        // (c) exact MapgenZoneTest Z3 scenario (lm_core + corridor, 3 landmarks, seed 42).
        final MapTemplate lm = new MapTemplate("lm_core").role(TemplateRole.LANDMARK).zoneGroup("core");
        lm.size(new Vec3i(5, 5, 5));
        lm.rootOffset(new BlockPos(2, 2, 2));
        lm.addBoundsBox(new AABB(0, 0, 0, 5, 5, 5));
        lm.addConnector(new TemplateConnector(2, 0, 0, Direction.EAST, "corridor_small", "core", 0, null));
        lm.addConnector(new TemplateConnector(-2, 0, 0, Direction.WEST, "corridor_small", "core", 0, null));
        lm.addConnector(new TemplateConnector(0, 0, 2, Direction.SOUTH, "corridor_small", "core", 0, null));
        lm.addConnector(new TemplateConnector(0, 0, -2, Direction.NORTH, "corridor_small", "core", 0, null));
        final MapTemplate cor = new MapTemplate("corridor").role(TemplateRole.CORRIDOR).zoneGroup("core");
        cor.size(new Vec3i(5, 3, 3));
        cor.rootOffset(new BlockPos(2, 1, 1));
        cor.addBoundsBox(new AABB(0, 0, 0, 5, 3, 3));
        cor.addConnector(new TemplateConnector(-2, 0, 0, Direction.WEST, "corridor_small", "core", 0, null));
        cor.addConnector(new TemplateConnector(2, 0, 0, Direction.EAST, "corridor_small", "core", 0, null));
        final TemplateLibrary z3lib = memoryLibrary(List.of(lm, cor));
        final List<LandmarkRecord> z3lms = List.of(
                new LandmarkRecord("alpha", "lm_core", new BlockPos(0, 64, 0), Rotation.NONE, Mirror.NONE, "core"),
                new LandmarkRecord("bravo", "lm_core", new BlockPos(40, 64, 0), Rotation.NONE, Mirror.NONE, "core"),
                new LandmarkRecord("charlie", "lm_core", new BlockPos(0, 64, 40), Rotation.NONE, Mirror.NONE, "core"));
        final MapgenBudgets z3b = new MapgenBudgets();
        z3b.maxRadius = 256;
        final MapPlan c1 = MapPlanner.planCore(z3lib, z3lms, z3b, 42L, List.of(), List.of(), null, null);
        check("G1c Z3 plan byte-identical to legacy", LEGACY_C.equals(sha(planBytes(c1))));
        check("G1c Z3 still connected", c1.connected);
        System.out.println("G1 legacy byte-identity: no-group plans unchanged (a/b/c pinned hashes match)");
    }

    /** EXACT reproduction of BaselineDriver.g1Library (insertion order matters for determinism). */
    private static TemplateLibrary g1Library() throws Exception {
        final MapTemplate lm = new MapTemplate("lm_core").role(TemplateRole.LANDMARK).zoneGroup("core");
        lm.size(new Vec3i(5, 5, 5));
        lm.rootOffset(new BlockPos(2, 2, 2));
        lm.addBoundsBox(new AABB(0, 0, 0, 5, 5, 5));
        lm.addConnector(new TemplateConnector(2, 0, 0, Direction.EAST, "corridor_small", "core", 0, null));
        lm.addConnector(new TemplateConnector(-2, 0, 0, Direction.WEST, "corridor_small", "core", 0, null));
        lm.addConnector(new TemplateConnector(0, 0, 2, Direction.SOUTH, "corridor_small", "core", 0, null));
        lm.addConnector(new TemplateConnector(0, 0, -2, Direction.NORTH, "corridor_small", "core", 0, null));
        final MapTemplate cor = new MapTemplate("corridor").role(TemplateRole.CORRIDOR).zoneGroup("core");
        cor.size(new Vec3i(5, 3, 3));
        cor.rootOffset(new BlockPos(2, 1, 1));
        cor.addBoundsBox(new AABB(0, 0, 0, 5, 3, 3));
        cor.addConnector(new TemplateConnector(-2, 0, 0, Direction.WEST, "corridor_small", "core", 0, null));
        cor.addConnector(new TemplateConnector(2, 0, 0, Direction.EAST, "corridor_small", "core", 0, null));
        final MapTemplate ra = g1Room("room_a", 1.0);
        final MapTemplate rb = g1Room("room_b", 2.0);
        return memoryLibrary(List.of(lm, cor, ra, rb));
    }

    private static MapTemplate g1Room(final String id, final double weight) {
        final MapTemplate r = new MapTemplate(id).role(TemplateRole.ROOM).zoneGroup("core").weight(weight);
        r.size(new Vec3i(5, 4, 5));
        r.rootOffset(new BlockPos(2, 1, 2));
        r.addBoundsBox(new AABB(0, 0, 0, 5, 4, 5));
        r.addConnector(new TemplateConnector(2, 0, 0, Direction.EAST, "room_door", "core", 0, null));
        r.addConnector(new TemplateConnector(-2, 0, 0, Direction.WEST, "room_door", "core", 0, null));
        return r;
    }

    private static List<LandmarkRecord> g1Landmarks() {
        return List.of(
                new LandmarkRecord("alpha", "lm_core", new BlockPos(0, 64, 0), Rotation.NONE, Mirror.NONE, "core"),
                new LandmarkRecord("bravo", "lm_core", new BlockPos(40, 64, 0), Rotation.NONE, Mirror.NONE, "core"));
    }

    // ------------------------------------------------------------------
    // G2 — variant groups
    // ------------------------------------------------------------------

    private static void g2VariantGroups() throws Exception {
        final MapTemplate lm = lmRooms("lm_rooms");
        final MapTemplate ra = room("room_a", "rooms", 1.0, 0, "room_door", "core");
        final MapTemplate rb = room("room_b", "rooms", 9.0, 0, "room_door", "core");
        final MapTemplate rq = room("room_q", "rooms", 1.0, 1, "room_door", "core");
        // room_x: group member, eligible (non-vertical) but INCOMPATIBLE (cross-zone room_door).
        final MapTemplate rx = room("room_x", "rooms", 1.0, 0, "room_door", "other");
        final TemplateLibrary lib = memoryLibrary(List.of(lm, ra, rb, rq, rx));
        final List<LandmarkRecord> lms = List.of(
                new LandmarkRecord("alpha", "lm_rooms", new BlockPos(0, 64, 0), Rotation.NONE, Mirror.NONE, "core"));

        // Determinism: same seed twice -> identical plan NBT.
        final MapPlan p1 = MapPlanner.planCore(lib, lms, new MapgenBudgets(), 7L, List.of(), List.of(), null, null);
        final MapPlan p2 = MapPlanner.planCore(lib, lms, new MapgenBudgets(), 7L, List.of(), List.of(), null, null);
        check("G2 same-seed deterministic", p1.toTag().equals(p2.toTag()));

        // Aggregate over many seeds: weighted group pick favors room_b (w9) over room_a (w1);
        // room_q quota 1; room_x never (incompatible).
        int sumA = 0, sumB = 0, sumQ = 0, sumX = 0, maxQ = 0;
        boolean anyDiffFromNoGroup = false;
        for (long seed = 0; seed < 60; seed++) {
            final MapPlan plan = MapPlanner.planCore(lib, lms, new MapgenBudgets(), seed, List.of(), List.of(), null, null);
            int qa = 0;
            for (final PlacedNode n : plan.nodes) {
                switch (n.templateId) {
                    case "room_a" -> sumA++;
                    case "room_b" -> sumB++;
                    case "room_q" -> { sumQ++; qa++; }
                    case "room_x" -> sumX++;
                    default -> { }
                }
            }
            maxQ = Math.max(maxQ, qa);
            // Control: same library with groups cleared -> base roulette only.
            final TemplateLibrary noGroup = memoryLibrary(List.of(lmRooms("lm_rooms"),
                    room("room_a", "", 1.0, 0, "room_door", "core"),
                    room("room_b", "", 9.0, 0, "room_door", "core"),
                    room("room_q", "", 1.0, 1, "room_door", "core"),
                    room("room_x", "", 1.0, 0, "room_door", "other")));
            final MapPlan control = MapPlanner.planCore(noGroup, lms, new MapgenBudgets(), seed, List.of(), List.of(), null, null);
            if (!plan.toTag().equals(control.toTag())) {
                anyDiffFromNoGroup = true;
            }
        }
        check("G2 weighted group pick favors room_b over room_a", sumB > sumA);
        check("G2 room_b actually placed", sumB > 0);
        check("G2 room_q quota respected (<=1 per plan)", maxQ <= 1);
        check("G2 incompatible room_x never placed", sumX == 0);
        check("G2 variant stream substitutes templates (differs from no-group control)", anyDiffFromNoGroup);

        // Whitelist filter: only room_a allowed in the dock zone -> group pick restricted to room_a.
        final MapProject wp = new MapProject();
        wp.addZoneBox("z", new AABB(-256, 0, -256, 512, 256, 512));
        wp.allowTemplate("z", "room_a");
        int nonA = 0;
        for (long seed = 0; seed < 20; seed++) {
            final MapPlan plan = MapPlanner.planCore(lib, lms, new MapgenBudgets(), seed, List.of(), List.of(), wp, null);
            for (final PlacedNode n : plan.nodes) {
                if (!n.landmark && !"room_a".equals(n.templateId)) {
                    nonA++;
                }
            }
        }
        check("G2 whitelist filters group members (only room_a)", nonA == 0);

        // Vertical exclusion: a vertical BASE with a group is NEVER variant-substituted (variantEligible
        // false) and consumes ZERO variant-stream draws -> plan byte-identical to the no-group control.
        final MapTemplate lmStair = new MapTemplate("lm_stair").role(TemplateRole.LANDMARK).zoneGroup("core");
        lmStair.size(new Vec3i(3, 4, 3));
        lmStair.rootOffset(new BlockPos(1, 0, 1));
        lmStair.addBoundsBox(new AABB(0, 0, 0, 3, 4, 3));
        lmStair.addConnector(new TemplateConnector(0, 3, 0, Direction.UP, "stairwell", "core", 0, null));
        final MapTemplate stairA = stair("stair_a", "v", 1.0);
        final MapTemplate stairB = stair("stair_b", "v", 9.0);
        final TemplateLibrary vlib = memoryLibrary(List.of(lmStair, stairA, stairB));
        final TemplateLibrary vlibNoGroup = memoryLibrary(List.of(lmStair, stair("stair_a", "", 1.0), stair("stair_b", "", 9.0)));
        final List<LandmarkRecord> vlms = List.of(
                new LandmarkRecord("alpha", "lm_stair", new BlockPos(0, 64, 0), Rotation.NONE, Mirror.NONE, "core"));
        boolean verticalIdentical = true;
        for (long seed = 0; seed < 20; seed++) {
            final MapPlan withGroup = MapPlanner.planCore(vlib, vlms, new MapgenBudgets(), seed, List.of(), List.of(), null, null);
            final MapPlan noGroup = MapPlanner.planCore(vlibNoGroup, vlms, new MapgenBudgets(), seed, List.of(), List.of(), null, null);
            if (!withGroup.toTag().equals(noGroup.toTag())) {
                verticalIdentical = false;
            }
        }
        check("G2 vertical base never variant-substituted (byte-identical to no-group)", verticalIdentical);
        System.out.println("G2 variant groups: weighted/deterministic, compatibility+quota+whitelist filtered, verticals excluded");
    }

    // ------------------------------------------------------------------
    // G3 — weight precedence
    // ------------------------------------------------------------------

    private static void g3WeightPrecedence() throws Exception {
        final TemplateConnector a = lmRooms("lm_rooms").connectors().get(0); // room_door@core EAST
        final MapTemplate ra = room("room_a", "", 1.0, 0, "room_door", "core");
        final MapTemplate rb = room("room_b", "", 1.0, 0, "room_door", "core");

        // Base: no overrides -> both picked.
        Map<String, Integer> c = countPicks(memoryLibrary(List.of(ra, rb)), new MapProject(), 11L, a, "z", 3000);
        check("G3 base both picked", c.getOrDefault("room_a", 0) > 0 && c.getOrDefault("room_b", 0) > 0);

        // Per-map global override 9 on room_b -> dominant.
        final MapProject gp = new MapProject();
        gp.setGlobalWeight("room_b", 9.0);
        c = countPicks(memoryLibrary(List.of(ra, rb)), gp, 11L, a, "z", 3000);
        check("G3 global override dominates", c.getOrDefault("room_b", 0) > c.getOrDefault("room_a", 0) * 3);

        // Global override 0.0 EXCLUDES room_b.
        final MapProject g0 = new MapProject();
        g0.setGlobalWeight("room_b", 0.0);
        c = countPicks(memoryLibrary(List.of(ra, rb)), g0, 11L, a, "z", 3000);
        check("G3 global override 0 excludes", c.getOrDefault("room_b", 0) == 0 && c.getOrDefault("room_a", 0) == 3000);

        // Zone override 0 beats global 9 -> room_b excluded.
        final MapProject z0 = new MapProject();
        z0.setGlobalWeight("room_b", 9.0);
        z0.setZoneWeight("z", "room_b", 0.0);
        c = countPicks(memoryLibrary(List.of(ra, rb)), z0, 11L, a, "z", 3000);
        check("G3 zone override 0 beats global 9 (excludes)", c.getOrDefault("room_b", 0) == 0);

        // Zone override 5 beats global 0 on room_a -> room_a included and dominant over room_b (base 1).
        final MapProject zp = new MapProject();
        zp.setGlobalWeight("room_a", 0.0);
        zp.setZoneWeight("z", "room_a", 5.0);
        c = countPicks(memoryLibrary(List.of(ra, rb)), zp, 11L, a, "z", 3000);
        check("G3 zone override beats global 0 (includes)", c.getOrDefault("room_a", 0) > 0);
        check("G3 zone weight 5 dominates base 1", c.getOrDefault("room_a", 0) > c.getOrDefault("room_b", 0));

        // Base clamp: template weight 0 (no override) stays pickable (clamped 0.0001).
        final MapTemplate za = room("room_a", "", 0.0, 0, "room_door", "core");
        final MapTemplate zb = room("room_b", "", 0.0, 0, "room_door", "core");
        c = countPicks(memoryLibrary(List.of(za, zb)), new MapProject(), 11L, a, "z", 3000);
        check("G3 base weight 0 clamped (both pickable)", c.getOrDefault("room_a", 0) > 0 && c.getOrDefault("room_b", 0) > 0);
        System.out.println("G3 weight precedence: zone > map > template, override 0 excludes, base clamp intact");
    }

    private static Map<String, Integer> countPicks(final TemplateLibrary lib, final MapProject project, final long seed,
                                                  final TemplateConnector a, final String dockZone, final int n) {
        final MapPlanner.Ctx ctx = new MapPlanner.Ctx(lib, new MapgenBudgets(), seed, project, List.of(), List.of());
        final Map<String, Integer> counts = new java.util.HashMap<>();
        for (int i = 0; i < n; i++) {
            final MapTemplate pick = ctx.pickTemplate(a, dockZone);
            if (pick != null) {
                counts.merge(pick.id(), 1, Integer::sum);
            }
        }
        return counts;
    }

    // ------------------------------------------------------------------
    // G4 — quotas + corridor-bridge counter rollback
    // ------------------------------------------------------------------

    private static void g4QuotasAndRollback() throws Exception {
        // (a) addNode authoritative re-check: role quota ROOM=1.
        final MapProject rp = new MapProject();
        rp.setRoleQuota(TemplateRole.ROOM, 1);
        final MapTemplate ra = room("room_a", "", 1.0, 0, "room_door", "core");
        final MapTemplate rb = room("room_b", "", 1.0, 0, "room_door", "core");
        final TemplateLibrary lib = memoryLibrary(List.of(ra, rb));
        final MapPlanner.Ctx ctx = new MapPlanner.Ctx(lib, new MapgenBudgets(), 5L, rp, List.of(), List.of());
        final int i1 = ctx.addNode(ra, new BlockPos(0, 64, 0), Rotation.NONE, Mirror.NONE, "core", false, -1, -1);
        check("G4 first ROOM added", i1 >= 0);
        final int i2 = ctx.addNode(rb, new BlockPos(100, 64, 0), Rotation.NONE, Mirror.NONE, "core", false, -1, -1);
        check("G4 addNode re-check rejects spent role quota", i2 < 0);
        check("G4 quota rejection counted", ctx.stats.quota > 0);
        check("G4 roleCount incremented", ctx.roleCount.getOrDefault(TemplateRole.ROOM, 0) == 1);

        // (b) landmarks exempt: LANDMARK role quota 1, two landmarks both placed, not counted.
        final MapProject lp = new MapProject();
        lp.setRoleQuota(TemplateRole.LANDMARK, 1);
        final MapTemplate lm = lmRooms("lm_rooms");
        final MapPlanner.Ctx lctx = new MapPlanner.Ctx(memoryLibrary(List.of(lm)), new MapgenBudgets(), 5L, lp, List.of(), List.of());
        final int l1 = lctx.addNode(lm, new BlockPos(0, 64, 0), Rotation.NONE, Mirror.NONE, "core", true, -1, -1);
        final int l2 = lctx.addNode(lm, new BlockPos(200, 64, 0), Rotation.NONE, Mirror.NONE, "core", true, -1, -1);
        check("G4 landmarks exempt from role quota", l1 >= 0 && l2 >= 0);
        check("G4 landmarks not counted in roleCount", lctx.roleCount.getOrDefault(TemplateRole.LANDMARK, 0) == 0);

        // (c) zone-template + zone-role quotas via planCore.
        final MapTemplate lmr = lmRooms("lm_rooms");
        final MapTemplate zra = room("room_a", "", 1.0, 0, "room_door", "core");
        final MapTemplate zrb = room("room_b", "", 1.0, 0, "room_door", "core");
        final TemplateLibrary zlib = memoryLibrary(List.of(lmr, zra, zrb));
        final List<LandmarkRecord> lms = List.of(
                new LandmarkRecord("alpha", "lm_rooms", new BlockPos(0, 64, 0), Rotation.NONE, Mirror.NONE, "core"));
        final MapProject zp = new MapProject();
        zp.addZoneBox("z", new AABB(-256, 0, -256, 512, 256, 512));
        zp.setZoneTemplateQuota("z", "room_a", 1);
        int maxA = 0;
        for (long seed = 0; seed < 20; seed++) {
            final MapPlan plan = MapPlanner.planCore(zlib, lms, new MapgenBudgets(), seed, List.of(), List.of(), zp, null);
            int ca = 0;
            for (final PlacedNode n : plan.nodes) {
                if ("room_a".equals(n.templateId)) {
                    ca++;
                }
            }
            maxA = Math.max(maxA, ca);
        }
        check("G4 zone-template quota enforced (room_a <=1)", maxA <= 1);

        final MapProject zrp = new MapProject();
        zrp.addZoneBox("z", new AABB(-256, 0, -256, 512, 256, 512));
        zrp.setZoneRoleQuota("z", TemplateRole.ROOM, 1);
        int maxRooms = 0;
        for (long seed = 0; seed < 20; seed++) {
            final MapPlan plan = MapPlanner.planCore(zlib, lms, new MapgenBudgets(), seed, List.of(), List.of(), zrp, null);
            int cr = 0;
            for (final PlacedNode n : plan.nodes) {
                if (!n.landmark && n.role == TemplateRole.ROOM) {
                    cr++;
                }
            }
            maxRooms = Math.max(maxRooms, cr);
        }
        check("G4 zone-role quota enforced (ROOM <=1)", maxRooms <= 1);

        // (d) corridor-bridge segments COUNT; a failed bridge (quota 1) rolls back ALL counters.
        final MapTemplate lmc = lmCor("lm_cor");
        final MapTemplate corQuota = corridor("corridor", 5, 1);
        final TemplateLibrary blib = memoryLibrary(List.of(lmc, corQuota));
        final MapPlanner.Ctx bctx = new MapPlanner.Ctx(blib, new MapgenBudgets(), 9L, null, List.of(), List.of());
        bctx.addNode(lmc, new BlockPos(0, 64, 0), Rotation.NONE, Mirror.NONE, "core", true, -1, -1);
        bctx.addNode(lmc, new BlockPos(40, 64, 0), Rotation.NONE, Mirror.NONE, "core", true, -1, -1);
        bctx.connectLandmarks();
        check("G4 failed bridge rolls back nodes (only landmarks remain)", bctx.plan.nodes.size() == 2);
        check("G4 failed bridge rolls back placedCount", bctx.placedCount.getOrDefault("corridor", 0) == 0);
        check("G4 failed bridge rolls back roleCount", bctx.roleCount.getOrDefault(TemplateRole.CORRIDOR, 0) == 0);
        check("G4 failed bridge rolls back zoneTemplateCount", bctx.zoneTemplateCount.isEmpty());
        check("G4 failed bridge rolls back zoneRoleCount", bctx.zoneRoleCount.isEmpty());
        check("G4 failed bridge quota rejection counted", bctx.stats.quota > 0);

        // (e) successful bridge (unlimited quota) COUNTS segments in roleCount + placedCount.
        final MapTemplate corFree = corridor("corridor", 5, 0);
        final TemplateLibrary slib = memoryLibrary(List.of(lmCor("lm_cor"), corFree));
        final MapPlanner.Ctx sctx = new MapPlanner.Ctx(slib, new MapgenBudgets(), 9L, null, List.of(), List.of());
        sctx.addNode(lmc, new BlockPos(0, 64, 0), Rotation.NONE, Mirror.NONE, "core", true, -1, -1);
        sctx.addNode(lmc, new BlockPos(40, 64, 0), Rotation.NONE, Mirror.NONE, "core", true, -1, -1);
        sctx.connectLandmarks();
        sctx.validate();
        final int segs = sctx.placedCount.getOrDefault("corridor", 0);
        check("G4 successful bridge placed segments", segs > 0);
        check("G4 bridge segments counted in roleCount", sctx.roleCount.getOrDefault(TemplateRole.CORRIDOR, 0) == segs);
        check("G4 successful bridge connected", sctx.plan.connected);
        System.out.println("G4 quotas: pickTemplate+addNode enforced, landmarks exempt, bridge counts + rollback restores all counters");
    }

    // ------------------------------------------------------------------
    // G5 — persistence round-trip + legacy-absent-safe + setWeightQuota wiring
    // ------------------------------------------------------------------

    private static void g5Persistence() throws Exception {
        // MapTemplate.variantGroup round-trip + absent-safe.
        final MapTemplate tpl = new MapTemplate("t1").variantGroup("rooms");
        check("G5 variantGroup round-trip", "rooms".equals(MapTemplate.fromTag(tpl.toTag()).variantGroup()));
        check("G5 variantGroup omitted when empty", !new MapTemplate("t2").toTag().contains("VariantGroup"));
        check("G5 variantGroup absent-safe (legacy)", MapTemplate.fromTag(new CompoundTag()).variantGroup().isEmpty());

        // MapProject new fields round-trip.
        final MapProject p = new MapProject();
        p.setGlobalWeight("room_a", 2.5);
        p.setRoleQuota(TemplateRole.ROOM, 3);
        p.setZoneTemplateQuota("z", "room_a", 2);
        p.setZoneRoleQuota("z", TemplateRole.CORRIDOR, 4);
        final MapProject q = MapProject.fromTag(p.toTag());
        check("G5 globalWeights round-trip", q.globalWeight("room_a") != null && q.globalWeight("room_a") == 2.5);
        check("G5 roleQuotas round-trip", q.roleQuota(TemplateRole.ROOM) == 3);
        check("G5 zoneTemplateQuotas round-trip", q.zoneTemplateQuota("z", "room_a") == 2);
        check("G5 zoneRoleQuotas round-trip", q.zoneRoleQuota("z", TemplateRole.CORRIDOR) == 4);

        // Empty project omits the new keys; legacy empty tag loads clean.
        final CompoundTag emptyTag = new MapProject().toTag();
        check("G5 empty omits GlobalWeights", !emptyTag.contains("GlobalWeights"));
        check("G5 empty omits RoleQuotas", !emptyTag.contains("RoleQuotas"));
        check("G5 empty omits ZoneTemplateQuotas", !emptyTag.contains("ZoneTemplateQuotas"));
        check("G5 empty omits ZoneRoleQuotas", !emptyTag.contains("ZoneRoleQuotas"));
        final MapProject legacy = MapProject.fromTag(new CompoundTag());
        check("G5 legacy globalWeights empty", legacy.globalWeights().isEmpty());
        check("G5 legacy roleQuotas empty", legacy.roleQuotas().isEmpty());
        check("G5 legacy zoneTemplateQuotas empty", legacy.zoneTemplateQuotas().isEmpty());
        check("G5 legacy zoneRoleQuotas empty", legacy.zoneRoleQuotas().isEmpty());

        // Negative weight removes; 0 quota removes.
        p.setGlobalWeight("room_a", -1);
        check("G5 negative global weight removes", p.globalWeight("room_a") == null);
        p.setRoleQuota(TemplateRole.ROOM, 0);
        check("G5 zero role quota removes", p.roleQuota(TemplateRole.ROOM) == 0);

        // IndexEntry.variantGroup round-trip (reflection over package-private toTag/fromTag).
        final TemplateLibrary lib = memoryLibrary(List.of(tpl));
        final TemplateLibrary.IndexEntry e = lib.entry("t1");
        check("G5 IndexEntry carries variantGroup", "rooms".equals(e.variantGroup));
        final Method toTag = TemplateLibrary.IndexEntry.class.getDeclaredMethod("toTag");
        toTag.setAccessible(true);
        final Method fromTag = TemplateLibrary.IndexEntry.class.getDeclaredMethod("fromTag", CompoundTag.class);
        fromTag.setAccessible(true);
        final CompoundTag et = (CompoundTag) toTag.invoke(e);
        final TemplateLibrary.IndexEntry e2 = (TemplateLibrary.IndexEntry) fromTag.invoke(null, et);
        check("G5 IndexEntry variantGroup round-trip", "rooms".equals(e2.variantGroup));

        // MapgenSavedData delegates persist via save/load.
        final MapgenSavedData data = new MapgenSavedData();
        data.createMap("m1");
        data.setGlobalWeight("m1", "room_a", 7.0);
        data.setRoleQuota("m1", TemplateRole.ROOM, 5);
        data.setZoneTemplateQuota("m1", "z", "room_a", 2);
        data.setZoneRoleQuota("m1", "z", TemplateRole.GATE, 1);
        final MapgenSavedData loaded = MapgenSavedData.load(data.save(new CompoundTag()));
        final MapProject mp = loaded.project("m1");
        check("G5 SavedData globalWeight persisted", mp.globalWeight("room_a") != null && mp.globalWeight("room_a") == 7.0);
        check("G5 SavedData roleQuota persisted", mp.roleQuota(TemplateRole.ROOM) == 5);
        check("G5 SavedData zoneTemplateQuota persisted", mp.zoneTemplateQuota("z", "room_a") == 2);
        check("G5 SavedData zoneRoleQuota persisted", mp.zoneRoleQuota("z", TemplateRole.GATE) == 1);

        // setWeightQuota wiring (real disk path via a temp game dir).
        Path temp = null;
        try {
            temp = Files.createTempDirectory("mapgengen136");
            FMLPaths.loadAbsolutePaths(temp);
            final TemplateLibrary diskLib = new TemplateLibrary();
            final MapTemplate dt = new MapTemplate("dw").role(TemplateRole.ROOM).weight(1.0).quota(0);
            check("G5 saveTemplate writes disk", diskLib.saveTemplate(dt));
            check("G5 setWeightQuota updates weight+quota", diskLib.setWeightQuota("dw", 5.0, 3));
            final MapTemplate reloaded = diskLib.loadTemplate("dw");
            check("G5 setWeightQuota weight persisted", reloaded != null && reloaded.weight() == 5.0);
            check("G5 setWeightQuota quota persisted", reloaded != null && reloaded.quota() == 3);
            check("G5 setWeightQuota index updated", diskLib.entry("dw").weight == 5.0 && diskLib.entry("dw").quota == 3);
        } finally {
            if (temp != null) {
                deleteRecursively(temp);
            }
        }
        System.out.println("G5 persistence: new fields round-trip, legacy-absent-safe, setWeightQuota wired");
    }

    // ------------------------------------------------------------------
    // G6 — budgets AND quotas
    // ------------------------------------------------------------------

    private static void g6BudgetsAndQuotas() throws Exception {
        final MapTemplate lm = lmRooms("lm_rooms");
        final MapTemplate ra = room("room_a", "", 1.0, 0, "room_door", "core");
        final MapTemplate rb = room("room_b", "", 1.0, 0, "room_door", "core");
        final TemplateLibrary lib = memoryLibrary(List.of(lm, ra, rb));
        final List<LandmarkRecord> lms = List.of(
                new LandmarkRecord("alpha", "lm_rooms", new BlockPos(0, 64, 0), Rotation.NONE, Mirror.NONE, "core"));

        // Role quota 2 tighter than maxRooms 10 -> <=2 ROOM.
        final MapProject rp = new MapProject();
        rp.setRoleQuota(TemplateRole.ROOM, 2);
        final MapgenBudgets b10 = new MapgenBudgets();
        b10.maxRooms = 10;
        int maxRoom = 0;
        for (long seed = 0; seed < 20; seed++) {
            final MapPlan plan = MapPlanner.planCore(lib, lms, b10, seed, List.of(), List.of(), rp, null);
            int cr = 0;
            for (final PlacedNode n : plan.nodes) {
                if (!n.landmark && n.role == TemplateRole.ROOM) {
                    cr++;
                }
            }
            maxRoom = Math.max(maxRoom, cr);
        }
        check("G6 role quota binds tighter than maxRooms", maxRoom <= 2);

        // Zone budget rooms 1 tighter than role quota 2 -> <=1 ROOM in zone.
        final MapProject zp = new MapProject();
        zp.addZoneBox("z", new AABB(-256, 0, -256, 512, 256, 512));
        zp.setRoleQuota(TemplateRole.ROOM, 2);
        final MapgenBudgets b20 = new MapgenBudgets();
        b20.maxRooms = 20;
        b20.perZoneBudgets.put("z", new MapgenBudgets.ZoneBudget(1, -1));
        int maxZoneRoom = 0;
        for (long seed = 0; seed < 20; seed++) {
            final MapPlan plan = MapPlanner.planCore(lib, lms, b20, seed, List.of(), List.of(), zp, null);
            int cr = 0;
            for (final PlacedNode n : plan.nodes) {
                if (!n.landmark && n.role == TemplateRole.ROOM) {
                    cr++;
                }
            }
            maxZoneRoom = Math.max(maxZoneRoom, cr);
        }
        check("G6 zone budget binds tighter than role quota", maxZoneRoom <= 1);

        // Landmarks exempt from budgets: maxRooms 0 still places the landmark.
        final MapgenBudgets b0 = new MapgenBudgets();
        b0.maxRooms = 0;
        final MapPlan plan0 = MapPlanner.planCore(lib, lms, b0, 3L, List.of(), List.of(), null, null);
        check("G6 landmark exempt from maxRooms 0", plan0.landmarkCount() == 1);
        System.out.println("G6 budgets AND quotas: tightest constraint wins, landmarks exempt");
    }

    // ------------------------------------------------------------------
    // G7 — 13.6 audit H-1: config batch working copy preserves UNREGISTERED keys
    // ------------------------------------------------------------------

    private static void g7ConfigWorkingCopy() throws Exception {
        // Authoritative-style data: registered keys + UNREGISTERED mapgen String/Enum keys + comments.
        final CommentedConfig data = InMemoryCommentedFormat.defaultInstance().createConfig(LinkedHashMap::new);
        data.setComment(List.of("physics"), "Physics section comment");
        data.set(List.of("physics", "maxAssembleBlocks"), 4096);
        data.setComment(List.of("physics", "maxAssembleBlocks"), "leaf comment A");
        data.set(List.of("rope", "stiffness"), 75.0);
        data.set(List.of("push", "enabled"), true);
        data.setComment(List.of("mapgen"), "Mapgen section comment");
        data.set(List.of("mapgen", "blocksPerTick"), 256);
        data.setComment(List.of("mapgen", "blocksPerTick"), "pacing comment");
        data.set(List.of("mapgen", "defaultZone"), "sector_x");      // String — NOT registerable
        data.setComment(List.of("mapgen", "defaultZone"), "default zone comment");
        data.set(List.of("mapgen", "commandBlockPolicy"), "SKIP");   // Enum-as-string after TOML load
        data.setComment(List.of("mapgen", "commandBlockPolicy"), "policy comment");
        data.set(List.of("mapgen", "futureUnregisteredKey"), 42);    // any future unregistered key

        // Simulate applyBatch: full-tree working copy + ONE registered edit (the pacing Apply batch).
        final CommentedConfig working = InMemoryCommentedFormat.defaultInstance().createConfig(LinkedHashMap::new);
        ServerConfigEditor.copyConfigTree(data, working);
        final ServerConfigRegistry.ConfigEntry entry = ServerConfigRegistry.get("mapgen.blocksPerTick");
        check("G7 registry has mapgen.blocksPerTick", entry != null);
        working.set(entry.pathList(), entry.coerce(512));

        // NOTE: the registry derives ValueType from ValueSpec.getClazz(), which Forge reports as
        // Object.class for ranged values -> numeric keys coerce to Double (EXISTING semantics,
        // unchanged by the H-1 fix). Forge's spec correction converts Double->Integer on reload
        // (proven below), so the edit survives end-to-end.
        check("G7 edited key applied", numEq(working.get(List.of("mapgen", "blocksPerTick")), 512.0));
        check("G7 unregistered defaultZone survives", "sector_x".equals(working.get(List.of("mapgen", "defaultZone"))));
        check("G7 unregistered commandBlockPolicy survives", "SKIP".equals(working.get(List.of("mapgen", "commandBlockPolicy"))));
        check("G7 arbitrary unregistered key survives", Integer.valueOf(42).equals(working.get(List.of("mapgen", "futureUnregisteredKey"))));
        check("G7 other registered keys untouched",
                Integer.valueOf(4096).equals(working.get(List.of("physics", "maxAssembleBlocks")))
                        && Double.valueOf(75.0).equals(working.get(List.of("rope", "stiffness")))
                        && Boolean.TRUE.equals(working.get(List.of("push", "enabled"))));
        check("G7 section comments preserved",
                "Mapgen section comment".equals(working.getComment(List.of("mapgen")))
                        && "Physics section comment".equals(working.getComment(List.of("physics"))));
        check("G7 leaf comments preserved",
                "default zone comment".equals(working.getComment(List.of("mapgen", "defaultZone")))
                        && "policy comment".equals(working.getComment(List.of("mapgen", "commandBlockPolicy")))
                        && "leaf comment A".equals(working.getComment(List.of("physics", "maxAssembleBlocks"))));

        // Deep-copy isolation: mutating working must NOT touch the authoritative data.
        working.set(List.of("physics", "maxAssembleBlocks"), 999);
        check("G7 working copy is deep (no shared subconfigs)",
                Integer.valueOf(4096).equals(data.get(List.of("physics", "maxAssembleBlocks"))));
        working.set(List.of("physics", "maxAssembleBlocks"), 4096);

        // Atomic-rewrite simulation: TomlWriter bytes -> TomlParser (what the FileWatcher reload sees).
        final StringWriter sw = new StringWriter();
        new TomlWriter().write(working, sw);
        final CommentedConfig reparsed = new TomlParser().parse(sw.toString());
        check("G7 TOML rewrite keeps defaultZone", "sector_x".equals(reparsed.get(List.of("mapgen", "defaultZone"))));
        check("G7 TOML rewrite keeps commandBlockPolicy", "SKIP".equals(reparsed.get(List.of("mapgen", "commandBlockPolicy"))));
        check("G7 TOML rewrite keeps future key", Integer.valueOf(42).equals(reparsed.get(List.of("mapgen", "futureUnregisteredKey"))));
        check("G7 TOML rewrite keeps edited pacing", numEq(reparsed.get(List.of("mapgen", "blocksPerTick")), 512.0));

        // Forge reload proof (fresh spec, NOT the live one): the Double the registry coerce writes
        // for an int-range key is corrected to the exact Integer on acceptConfig — no value loss.
        final net.minecraftforge.common.ForgeConfigSpec.Builder pb = new net.minecraftforge.common.ForgeConfigSpec.Builder();
        pb.push("mapgen");
        final net.minecraftforge.common.ForgeConfigSpec.IntValue pacing = pb.defineInRange("blocksPerTick", 256, 16, 4096);
        pb.pop();
        final net.minecraftforge.common.ForgeConfigSpec proofSpec = pb.build();
        proofSpec.acceptConfig(reparsed);
        check("G7 Forge reload keeps edited pacing (Double->Integer correction)", pacing.get() == 512);

        // A real Enum instance (possible post-correct() state) also survives copy + write.
        final CommentedConfig enumData = InMemoryCommentedFormat.defaultInstance().createConfig(LinkedHashMap::new);
        enumData.set(List.of("mapgen", "commandBlockPolicy"), PhysModServerConfig.CommandBlockPolicy.SKIP);
        final CommentedConfig enumWorking = InMemoryCommentedFormat.defaultInstance().createConfig(LinkedHashMap::new);
        ServerConfigEditor.copyConfigTree(enumData, enumWorking);
        final StringWriter esw = new StringWriter();
        new TomlWriter().write(enumWorking, esw);
        check("G7 enum instance writable + preserved", esw.toString().contains("SKIP"));

        // Registered-key coercion semantics UNCHANGED.
        check("G7 coerce NaN rejected", entry.coerce(Double.NaN) == null);
        check("G7 coerce clamps to spec range",
                numEq(entry.coerce(1.0e9), 4096.0) && numEq(entry.coerce(0), 16.0));
        System.out.println("G7 config working copy: unregistered keys + comments survive batch rewrite, coercion unchanged");
    }

    /** Numeric equality tolerant of the Integer/Double boxing NightConfig/Forge use interchangeably. */
    private static boolean numEq(final Object o, final double expected) {
        return o instanceof Number n && n.doubleValue() == expected;
    }

    // ------------------------------------------------------------------
    // G8 — 13.6 audit M-1: zone caps + snapshot wire bounds == decode bounds
    // ------------------------------------------------------------------

    private static void g8ZoneCapsAndWireBounds() throws Exception {
        // (a) rule-only zone creation capped at MAX_ZONES on EVERY creation path.
        final MapProject p = new MapProject();
        int ok = 0;
        for (int i = 0; i < 40; i++) {
            if (p.allowTemplate("rz" + i, "tpl")) {
                ok++;
            }
        }
        check("G8 allowTemplate capped at MAX_ZONES", ok == MapProject.MAX_ZONES && p.zones().size() == MapProject.MAX_ZONES);
        check("G8 beyond-cap whitelist refused", !p.allowTemplate("rz99", "tpl"));
        check("G8 beyond-cap weight refused", !p.setZoneWeight("rz99", "tpl", 1.0));
        check("G8 beyond-cap template quota refused", !p.setZoneTemplateQuota("rz99", "tpl", 1));
        check("G8 beyond-cap role quota refused", !p.setZoneRoleQuota("rz99", TemplateRole.ROOM, 1));
        check("G8 beyond-cap zone box refused", !p.addZoneBox("rz99", new AABB(0, 0, 0, 1, 1, 1)));
        check("G8 existing-zone edits still allowed",
                p.allowTemplate("rz0", "tpl2") && p.setZoneWeight("rz0", "tpl", 2.0)
                        && p.setZoneTemplateQuota("rz0", "tpl", 3) && p.setZoneRoleQuota("rz0", TemplateRole.ROOM, 4)
                        && p.addZoneBox("rz0", new AABB(0, 0, 0, 1, 1, 1)));
        check("G8 removal frees a slot", p.removeZone("rz1", -1) && p.allowTemplate("rzNew", "tpl"));
        check("G8 removals never capped",
                p.setZoneWeight("rzUnknown", "tpl", -1.0) && p.setZoneTemplateQuota("rzUnknown", "tpl", 0)
                        && p.setZoneRoleQuota("rzUnknown", TemplateRole.ROOM, 0) && p.allowTemplate("rzUnknown", "*"));

        // (b) mixed volumes + rules share ONE total cap.
        final MapProject mv = new MapProject();
        for (int i = 0; i < 30; i++) {
            mv.addZoneBox("v" + i, new AABB(0, 0, 0, 1, 1, 1));
        }
        check("G8 mixed: 2 more rule zones fit",
                mv.setZoneWeight("r1", "tpl", 1.0) && mv.setZoneRoleQuota("r2", TemplateRole.ROOM, 1));
        check("G8 mixed: 33rd zone refused", !mv.allowTemplate("r3", "tpl") && mv.zones().size() == MapProject.MAX_ZONES);

        // (c) MAX_QUOTA_ENTRIES rejection leaves no phantom zone behind.
        final MapProject fq = new MapProject();
        for (int i = 0; i < MapProject.MAX_QUOTA_ENTRIES; i++) {
            fq.setZoneTemplateQuota("full", "t" + i, 1);
        }
        check("G8 entry cap reached", !fq.setZoneTemplateQuota("full", "extra", 1));
        check("G8 entry-cap refusal creates no phantom zone",
                !fq.setZoneTemplateQuota("newz", "t", 1) && !fq.zones().contains("newz"));

        // (d) fromTag caps crafted/corrupt saves (rule-only AND mixed).
        final CompoundTag craft = new CompoundTag();
        final ListTag za = new ListTag();
        for (int i = 0; i < 40; i++) {
            final CompoundTag zt = new CompoundTag();
            zt.putString("Zone", "rz" + i);
            final ListTag tpls = new ListTag();
            tpls.add(StringTag.valueOf("tpl"));
            zt.put("Templates", tpls);
            za.add(zt);
        }
        craft.put("ZoneAllowed", za);
        check("G8 fromTag rule zones capped", MapProject.fromTag(craft).zones().size() == MapProject.MAX_ZONES);
        final CompoundTag mixed = new CompoundTag();
        final ListTag zv = new ListTag();
        for (int i = 0; i < MapProject.MAX_ZONES; i++) {
            final CompoundTag zt = new CompoundTag();
            zt.putString("Zone", "v" + i);
            final ListTag boxes = new ListTag();
            final CompoundTag bt = new CompoundTag();
            bt.putDouble("MinX", 0); bt.putDouble("MinY", 0); bt.putDouble("MinZ", 0);
            bt.putDouble("MaxX", 1); bt.putDouble("MaxY", 1); bt.putDouble("MaxZ", 1);
            boxes.add(bt);
            zt.put("Boxes", boxes);
            zv.add(zt);
        }
        mixed.put("ZoneVolumes", zv);
        mixed.put("ZoneAllowed", za);
        check("G8 fromTag mixed volumes+rules capped", MapProject.fromTag(mixed).zones().size() == MapProject.MAX_ZONES);

        // (e) wireBound truncation (the defensive fromServer bound).
        final List<ZoneInfo> over = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            over.add(new ZoneInfo("z" + i, 0, 0, 0, -1, -1, 0, 0));
        }
        check("G8 wireBound truncates to MAX_ZONES",
                S2COpenMapgenGenerationPacket.wireBound(over, MapProject.MAX_ZONES).size() == MapProject.MAX_ZONES);
        final List<ZoneInfo> small = List.of(new ZoneInfo("z", 0, 0, 0, -1, -1, 0, 0));
        check("G8 wireBound keeps within-bound list identity",
                S2COpenMapgenGenerationPacket.wireBound(small, MapProject.MAX_ZONES) == small);

        // (f) encode/decode agree at EVERY maximum (512 templates, 64 maps, 32 zones, 64 landmarks,
        //     8 role quotas, 256 zone-role quotas, 4096 zone-template quotas, plan present).
        final List<GenTemplate> tpls = new ArrayList<>();
        for (int i = 0; i < TemplateLibrary.MAX_TEMPLATES; i++) {
            tpls.add(new GenTemplate("t" + i, "core", "room", 1.0, 0, "", Double.NaN, 1, 1, 1, 0, ""));
        }
        final List<String> mapIds = new ArrayList<>();
        for (int i = 0; i < MapgenSavedData.MAX_MAPS; i++) {
            mapIds.add("m" + i);
        }
        final List<ZoneInfo> zones = new ArrayList<>();
        for (int i = 0; i < MapProject.MAX_ZONES; i++) {
            zones.add(new ZoneInfo("z" + i, 1, 2, 3, -1, -1, 4, 5));
        }
        final List<LandmarkInfo> lms = new ArrayList<>();
        for (int i = 0; i < MapProject.MAX_LANDMARKS; i++) {
            lms.add(new LandmarkInfo("lm" + i, "t0", i, 64, 0, 90, "none"));
        }
        final List<RoleQuota> rqs = new ArrayList<>();
        for (final TemplateRole role : TemplateRole.values()) {
            rqs.add(new RoleQuota(role.serialName(), 5));
        }
        final List<ZoneRoleQuota> zrqs = new ArrayList<>();
        for (int zi = 0; zi < MapProject.MAX_ZONES; zi++) {
            for (final TemplateRole role : TemplateRole.values()) {
                zrqs.add(new ZoneRoleQuota("z" + zi, role.serialName(), 7));
            }
        }
        final List<ZoneTemplateQuota> ztqs = new ArrayList<>();
        for (int i = 0; i < MapProject.MAX_QUOTA_ENTRIES; i++) {
            ztqs.add(new ZoneTemplateQuota("z" + (i / 128), "t" + (i % 128), 9));
        }
        // 13.8: layout / dead-end ban / zone class+whitelist+weight detail at EVERY maximum.
        final List<ZoneClass> zcs = new ArrayList<>();
        final List<ZoneAllow> zas = new ArrayList<>();
        final List<ZoneWeight> zws = new ArrayList<>();
        for (int zi = 0; zi < MapProject.MAX_ZONES; zi++) {
            zcs.add(new ZoneClass("z" + zi, "cls" + zi));
            for (int ai = 0; ai < MapProject.MAX_ZONE_ALLOWED; ai++) {
                zas.add(new ZoneAllow("z" + zi, "t" + ai));
            }
            for (int wi = 0; wi < TemplateLibrary.MAX_TEMPLATES; wi++) {
                zws.add(new ZoneWeight("z" + zi, "t" + wi, wi / 10.0));
            }
        }
        final PlanInfo planInfo = new PlanInfo(42L, 10, 2, 5, 1, 100, true, true, 0, 0, 0, 10, 10, 10, "msg", false);
        final S2COpenMapgenGenerationPacket max = new S2COpenMapgenGenerationPacket(tpls, mapIds, "m0", "m0",
                new BudgetInfo(64, 200000, 256, 4, false), zones, lms, rqs, zrqs, ztqs, planInfo, 256, 0, List.of(),
                "axial", true, zcs, zas, zws);
        final FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
        S2COpenMapgenGenerationPacket.encode(max, buf);
        final S2COpenMapgenGenerationPacket back = S2COpenMapgenGenerationPacket.decode(buf);
        check("G8 max-bounds encode/decode round-trip", max.equals(back) && buf.readableBytes() == 0);
        check("G8 zone-role bound == MAX_ZONES * roles", zrqs.size() == MapProject.MAX_ZONES * TemplateRole.values().length);
        check("G8 13.8 layout/ban round-trip", "axial".equals(back.layoutMode()) && back.banDeadEnds());
        check("G8 13.8 zone detail round-trip",
                back.zoneClasses().size() == MapProject.MAX_ZONES
                        && back.zoneAllows().size() == MapProject.MAX_ZONES * MapProject.MAX_ZONE_ALLOWED
                        && back.zoneWeights().size() == MapProject.MAX_ZONES * TemplateLibrary.MAX_TEMPLATES);
        buf.release();

        // (g) decode REJECTS over-cap counts (the old client-kick path).
        check("G8 decode rejects 33 zones", rejectsDecode(b -> {
            b.writeVarInt(33); // zone count, right after budgets
        }));
        check("G8 decode rejects 257 zone-role quotas", rejectsDecode(b -> {
            b.writeVarInt(0); // zones
            b.writeVarInt(0); // landmarks
            b.writeVarInt(0); // role quotas
            b.writeVarInt(257);
        }));
        check("G8 decode rejects 4097 zone-template quotas", rejectsDecode(b -> {
            b.writeVarInt(0); // zones
            b.writeVarInt(0); // landmarks
            b.writeVarInt(0); // role quotas
            b.writeVarInt(0); // zone-role quotas
            b.writeVarInt(MapProject.MAX_QUOTA_ENTRIES + 1);
        }));
        check("G8 decode rejects 65 warnings", rejectsDecode(b -> {
            b.writeVarInt(0); // zones
            b.writeVarInt(0); // landmarks
            b.writeVarInt(0); // role quotas
            b.writeVarInt(0); // zone-role quotas
            b.writeVarInt(0); // zone-template quotas
            b.writeBoolean(false); // no plan
            b.writeVarInt(256); // blocksPerTick
            b.writeVarInt(0); // pendingJobs
            b.writeVarInt(65);
        }));
        // 13.8: appended layout/zone-rule section bounds (+ non-finite weight rejection).
        check("G8 decode rejects 33 zone classes", rejectsAppended(b -> b.writeVarInt(33)));
        check("G8 decode rejects MAX_ZONE_ALLOWS+1 whitelists",
                rejectsAppended(b -> b.writeVarInt(0).writeVarInt(MapProject.MAX_ZONES * MapProject.MAX_ZONE_ALLOWED + 1)));
        check("G8 decode rejects MAX_ZONE_WEIGHTS+1 weights",
                rejectsAppended(b -> b.writeVarInt(0).writeVarInt(0)
                        .writeVarInt(MapProject.MAX_ZONES * TemplateLibrary.MAX_TEMPLATES + 1)));
        check("G8 decode rejects non-finite zone weight", rejectsAppended(b -> b.writeVarInt(0).writeVarInt(0)
                .writeVarInt(1).writeUtf("z", MapTemplate.MAX_ID_LEN).writeUtf("t", MapTemplate.MAX_ID_LEN)
                .writeDouble(Double.NaN)));
        System.out.println("G8 zone caps: rule-only creation + fromTag capped, wireBound truncates, encode/decode bounds agree");
    }

    /**
     * Minimal valid snapshot prefix up to (not including) the 13.8 appended section (layoutMode /
     * banDeadEnds / zoneClasses / zoneAllows / zoneWeights); the consumer appends the field under test.
     */
    private static boolean rejectsAppended(final java.util.function.Consumer<FriendlyByteBuf> append) {
        return rejectsDecode(b -> {
            b.writeVarInt(0); // zones
            b.writeVarInt(0); // landmarks
            b.writeVarInt(0); // role quotas
            b.writeVarInt(0); // zone-role quotas
            b.writeVarInt(0); // zone-template quotas
            b.writeBoolean(false); // no plan
            b.writeVarInt(256); // blocksPerTick
            b.writeVarInt(0); // pendingJobs
            b.writeVarInt(0); // no warnings
            b.writeUtf("default", 16); // layoutMode
            b.writeBoolean(false); // banDeadEnds
            append.accept(b);
        });
    }

    /** Empty snapshot prefix up to (not including) the zone count; the consumer appends the field under test. */
    private static boolean rejectsDecode(final java.util.function.Consumer<FriendlyByteBuf> append) {
        final FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
        buf.writeVarInt(0); // templates
        buf.writeVarInt(0); // mapIds
        buf.writeUtf("", MapTemplate.MAX_ID_LEN); // activeMapId
        buf.writeUtf("", MapTemplate.MAX_ID_LEN); // mapId
        buf.writeVarInt(64); buf.writeVarInt(200000); buf.writeVarInt(256); buf.writeVarInt(4); buf.writeBoolean(false);
        append.accept(buf);
        try {
            S2COpenMapgenGenerationPacket.decode(buf);
            return false;
        } catch (final DecoderException expected) {
            return true;
        } finally {
            buf.release();
        }
    }

    // ------------------------------------------------------------------
    // G9 — 13.6 audit M-2: divergence diagnostic skips loads without groups
    // ------------------------------------------------------------------

    // ------------------------------------------------------------------
    // G10 — 13.8 Phase 2: C2S packet round-trips + decode bounds
    // ------------------------------------------------------------------

    private static void g10Phase2Packets() throws Exception {
        // (a) generation packet: every action 0..21 (including the 13.8 actions 12..21) round-trips.
        for (int action = 0; action <= 21; action++) {
            final C2SMapgenGenerationPacket msg = new C2SMapgenGenerationPacket(action, "m0", "tpl1", "z0",
                    "room", "grp", 2.5, 1, 2, 3, 4, 42L);
            final FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
            C2SMapgenGenerationPacket.encode(msg, buf);
            final C2SMapgenGenerationPacket back = C2SMapgenGenerationPacket.decode(buf);
            check("G10 gen action " + action + " round-trip", msg.equals(back) && buf.readableBytes() == 0);
            buf.release();
        }
        check("G10 gen action range 0..21",
                C2SMapgenGenerationPacket.ACTION_SET_BUDGETS == 0
                        && C2SMapgenGenerationPacket.ACTION_SET_LAYOUT == 12
                        && C2SMapgenGenerationPacket.ACTION_SET_DEADEND_BAN == 13
                        && C2SMapgenGenerationPacket.ACTION_LANDMARK_ADD == 14
                        && C2SMapgenGenerationPacket.ACTION_LANDMARK_REMOVE == 15
                        && C2SMapgenGenerationPacket.ACTION_MAP_CREATE == 16
                        && C2SMapgenGenerationPacket.ACTION_MAP_USE == 17
                        && C2SMapgenGenerationPacket.ACTION_MAP_DELETE == 18
                        && C2SMapgenGenerationPacket.ACTION_ZONE_ALLOW == 19
                        && C2SMapgenGenerationPacket.ACTION_ZONE_WEIGHT == 20
                        && C2SMapgenGenerationPacket.ACTION_ZONE_CLASS == 21);
        // (b) decode REJECTS action 22 and negative action.
        check("G10 gen decode rejects action 22", rejectsGenAction(22));
        check("G10 gen decode rejects action -1", rejectsGenAction(-1));
        // (c) decode REJECTS non-finite weight and out-of-range bounded ints.
        check("G10 gen decode rejects NaN weight", rejectsGenField(b -> b.writeDouble(Double.NaN)));
        check("G10 gen decode rejects infinite weight", rejectsGenField(b -> b.writeDouble(Double.POSITIVE_INFINITY)));
        check("G10 gen decode rejects n1 > 4_000_000", rejectsGenField(b -> {
            b.writeDouble(1.0);
            b.writeInt(5_000_000);
        }));
        check("G10 gen decode rejects n1 < -1", rejectsGenField(b -> {
            b.writeDouble(1.0);
            b.writeInt(-2);
        }));

        // (d) library packet: actions 0..5 round-trip including the new value field.
        for (int action = 0; action <= 5; action++) {
            final C2SMapgenLibraryPacket msg = new C2SMapgenLibraryPacket(action, "tpl1", 2, 1,
                    action == C2SMapgenLibraryPacket.ACTION_SET_ZONE ? "z0" : "landmark");
            final FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
            C2SMapgenLibraryPacket.encode(msg, buf);
            final C2SMapgenLibraryPacket back = C2SMapgenLibraryPacket.decode(buf);
            check("G10 lib action " + action + " round-trip", msg.equals(back) && buf.readableBytes() == 0);
            buf.release();
        }
        check("G10 lib action constants", C2SMapgenLibraryPacket.ACTION_SET_ROLE == 4
                && C2SMapgenLibraryPacket.ACTION_SET_ZONE == 5);
        final C2SMapgenLibraryPacket legacy = new C2SMapgenLibraryPacket(C2SMapgenLibraryPacket.ACTION_REFRESH, "x", 0, 0);
        check("G10 lib legacy 4-arg ctor defaults value empty", "".equals(legacy.value()));
        // (e) library decode rejects action 6 / negative / bad rot / bad mirror.
        check("G10 lib decode rejects action 6", rejectsLibAction(6));
        check("G10 lib decode rejects action -1", rejectsLibAction(-1));
        check("G10 lib decode rejects rot 4", rejectsLib(b -> {
            b.writeByte(0);
            b.writeUtf("t", MapTemplate.MAX_ID_LEN);
            b.writeByte(4);
        }));
        check("G10 lib decode rejects mirror 3", rejectsLib(b -> {
            b.writeByte(0);
            b.writeUtf("t", MapTemplate.MAX_ID_LEN);
            b.writeByte(0);
            b.writeByte(3);
        }));
        System.out.println("G10 Phase 2 packets: 22 gen actions + 6 lib actions round-trip, decode bounds reject");
    }

    private static boolean rejectsGenAction(final int action) {
        final FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
        buf.writeByte(action);
        try {
            C2SMapgenGenerationPacket.decode(buf);
            return false;
        } catch (final DecoderException expected) {
            return true;
        } finally {
            buf.release();
        }
    }

    /** Writes a valid generation header, then appends the field(s) from {@code afterHeader}. */
    private static boolean rejectsGenField(final java.util.function.Consumer<FriendlyByteBuf> afterHeader) {
        final FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
        buf.writeByte(0);
        buf.writeUtf("m", MapTemplate.MAX_ID_LEN);
        buf.writeUtf("i", MapTemplate.MAX_ID_LEN);
        buf.writeUtf("z", MapTemplate.MAX_ID_LEN);
        buf.writeUtf("r", 16);
        buf.writeUtf("g", MapTemplate.MAX_ID_LEN);
        afterHeader.accept(buf);
        try {
            C2SMapgenGenerationPacket.decode(buf);
            return false;
        } catch (final DecoderException expected) {
            return true;
        } finally {
            buf.release();
        }
    }

    private static boolean rejectsLibAction(final int action) {
        final FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
        buf.writeByte(action);
        try {
            C2SMapgenLibraryPacket.decode(buf);
            return false;
        } catch (final DecoderException expected) {
            return true;
        } finally {
            buf.release();
        }
    }

    private static boolean rejectsLib(final java.util.function.Consumer<FriendlyByteBuf> prefix) {
        final FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
        prefix.accept(buf);
        try {
            C2SMapgenLibraryPacket.decode(buf);
            return false;
        } catch (final DecoderException expected) {
            return true;
        } finally {
            buf.release();
        }
    }

    private static void g9DivergenceLoadSkip() throws Exception {
        Path temp = null;
        try {
            temp = Files.createTempDirectory("mapgen136audit");
            FMLPaths.loadAbsolutePaths(temp);
            // 10 no-group templates + 2 group members (base + divergent member), all ON DISK.
            final TemplateLibrary disk = new TemplateLibrary();
            for (int i = 0; i < 10; i++) {
                disk.saveTemplate(room("ng" + i, "", 1.0, 0, "room_door", "core"));
            }
            disk.saveTemplate(room("gb", "g", 1.0, 0, "room_door", "core"));
            disk.saveTemplate(room("gm", "g", 1.0, 0, "room_door", "other")); // divergent signature
            final CompoundTag indexTag = disk.save(new CompoundTag());

            // Fresh index-only library (EMPTY payload cache) — like a GUI open after a restart.
            final TemplateLibrary lib = TemplateLibrary.load(indexTag);
            final List<MapPlanner.VariantDivergence> div = MapPlanner.variantGroupDivergences(lib);
            check("G9 divergent member reported",
                    div.size() == 1 && "gm".equals(div.get(0).memberId()) && "gb".equals(div.get(0).baseId()));
            final Map<String, MapTemplate> cache = payloadCache(lib);
            check("G9 ONLY group members loaded (2 of 12)",
                    cache.size() == 2 && cache.containsKey("gb") && cache.containsKey("gm"));
            check("G9 RNG-free deterministic", div.equals(MapPlanner.variantGroupDivergences(lib)));

            // No-group library: ZERO loadTemplate calls (payload files exist, so ANY load would cache).
            final TemplateLibrary diskNg = new TemplateLibrary();
            for (int i = 0; i < 10; i++) {
                diskNg.saveTemplate(room("ng" + i, "", 1.0, 0, "room_door", "core"));
            }
            final TemplateLibrary ngLib = TemplateLibrary.load(diskNg.save(new CompoundTag()));
            check("G9 no-group result empty", MapPlanner.variantGroupDivergences(ngLib).isEmpty());
            check("G9 no-group => ZERO payload loads", payloadCache(ngLib).isEmpty());

            // Bound: 66 divergent members + base -> exactly 64 entries.
            final TemplateLibrary diskBig = new TemplateLibrary();
            diskBig.saveTemplate(room("base", "big", 1.0, 0, "room_door", "core"));
            for (int i = 0; i < 66; i++) {
                diskBig.saveTemplate(room("m" + i, "big", 1.0, 0, "room_door", "z" + i));
            }
            final TemplateLibrary bigLib = TemplateLibrary.load(diskBig.save(new CompoundTag()));
            check("G9 bounded to 64", MapPlanner.variantGroupDivergences(bigLib).size() == 64);
        } finally {
            if (temp != null) {
                deleteRecursively(temp);
            }
        }
        System.out.println("G9 divergences: index pre-filter, zero loads without groups, members-only loads, bounded 64");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, MapTemplate> payloadCache(final TemplateLibrary lib) throws Exception {
        final Field f = TemplateLibrary.class.getDeclaredField("payloadCache");
        f.setAccessible(true);
        return (Map<String, MapTemplate>) f.get(lib);
    }

    // ------------------------------------------------------------------
    // Builders + helpers
    // ------------------------------------------------------------------

    private static MapTemplate room(final String id, final String group, final double weight, final int quota,
                                    final String connType, final String connZone) {
        final MapTemplate r = new MapTemplate(id).role(TemplateRole.ROOM).zoneGroup("core")
                .weight(weight).quota(quota).variantGroup(group);
        r.size(new Vec3i(5, 4, 5));
        r.rootOffset(new BlockPos(2, 1, 2));
        r.addBoundsBox(new AABB(0, 0, 0, 5, 4, 5));
        r.addConnector(new TemplateConnector(2, 0, 0, Direction.EAST, connType, connZone, 0, null));
        r.addConnector(new TemplateConnector(-2, 0, 0, Direction.WEST, connType, connZone, 0, null));
        return r;
    }

    private static MapTemplate lmRooms(final String id) {
        final MapTemplate lm = new MapTemplate(id).role(TemplateRole.LANDMARK).zoneGroup("core");
        lm.size(new Vec3i(5, 5, 5));
        lm.rootOffset(new BlockPos(2, 2, 2));
        lm.addBoundsBox(new AABB(0, 0, 0, 5, 5, 5));
        lm.addConnector(new TemplateConnector(2, 0, 0, Direction.EAST, "room_door", "core", 0, null));
        lm.addConnector(new TemplateConnector(-2, 0, 0, Direction.WEST, "room_door", "core", 0, null));
        lm.addConnector(new TemplateConnector(0, 0, 2, Direction.SOUTH, "room_door", "core", 0, null));
        lm.addConnector(new TemplateConnector(0, 0, -2, Direction.NORTH, "room_door", "core", 0, null));
        return lm;
    }

    private static MapTemplate lmCor(final String id) {
        final MapTemplate lm = new MapTemplate(id).role(TemplateRole.LANDMARK).zoneGroup("core");
        lm.size(new Vec3i(5, 5, 5));
        lm.rootOffset(new BlockPos(2, 2, 2));
        lm.addBoundsBox(new AABB(0, 0, 0, 5, 5, 5));
        lm.addConnector(new TemplateConnector(2, 0, 0, Direction.EAST, "corridor_small", "core", 0, null));
        lm.addConnector(new TemplateConnector(-2, 0, 0, Direction.WEST, "corridor_small", "core", 0, null));
        return lm;
    }

    private static MapTemplate corridor(final String id, final int len, final int quota) {
        final MapTemplate c = new MapTemplate(id).role(TemplateRole.CORRIDOR).zoneGroup("core").quota(quota);
        c.size(new Vec3i(len, 3, 3));
        c.rootOffset(new BlockPos(len / 2, 1, 1));
        c.addBoundsBox(new AABB(0, 0, 0, len, 3, 3));
        c.addConnector(new TemplateConnector(-(len / 2), 0, 0, Direction.WEST, "corridor_small", "core", 0, null));
        c.addConnector(new TemplateConnector(len / 2, 0, 0, Direction.EAST, "corridor_small", "core", 0, null));
        return c;
    }

    private static MapTemplate stair(final String id, final String group, final double weight) {
        final MapTemplate s = new MapTemplate(id).role(TemplateRole.STAIR).zoneGroup("core")
                .weight(weight).variantGroup(group);
        s.size(new Vec3i(3, 4, 3));
        s.rootOffset(new BlockPos(1, 0, 1));
        s.addBoundsBox(new AABB(0, 0, 0, 3, 4, 3));
        s.addConnector(new TemplateConnector(0, 0, 0, Direction.DOWN, "stairwell", "core", 0, null));
        return s;
    }

    private static byte[] planBytes(final MapPlan plan) throws Exception {
        final ByteArrayOutputStream baos = new ByteArrayOutputStream();
        NbtIo.write(plan.toTag(), new DataOutputStream(baos));
        return baos.toByteArray();
    }

    private static String sha(final byte[] data) throws Exception {
        final byte[] d = MessageDigest.getInstance("SHA-256").digest(data);
        final StringBuilder sb = new StringBuilder();
        for (final byte x : d) {
            sb.append(String.format("%02x", x));
        }
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    private static TemplateLibrary memoryLibrary(final List<MapTemplate> tpls) throws Exception {
        final TemplateLibrary lib = new TemplateLibrary();
        final Field indexF = TemplateLibrary.class.getDeclaredField("index");
        indexF.setAccessible(true);
        final Map<String, TemplateLibrary.IndexEntry> index = (Map<String, TemplateLibrary.IndexEntry>) indexF.get(lib);
        final Field cacheF = TemplateLibrary.class.getDeclaredField("payloadCache");
        cacheF.setAccessible(true);
        final Map<String, MapTemplate> cache = (Map<String, MapTemplate>) cacheF.get(lib);
        final Method of = TemplateLibrary.IndexEntry.class.getDeclaredMethod("of", MapTemplate.class);
        of.setAccessible(true);
        for (final MapTemplate tpl : tpls) {
            index.put(tpl.id(), (TemplateLibrary.IndexEntry) of.invoke(null, tpl));
            cache.put(tpl.id(), tpl);
        }
        return lib;
    }

    private static void deleteRecursively(final Path path) {
        try (var stream = Files.walk(path)) {
            stream.sorted(Comparator.reverseOrder()).forEach(pp -> {
                try {
                    Files.deleteIfExists(pp);
                } catch (final Exception ignored) {
                }
            });
        } catch (final Exception ignored) {
        }
    }

    private static void check(final String name, final boolean ok) {
        checks++;
        if (!ok) {
            failures++;
            System.out.println("FAIL: " + name);
        }
    }

    private MapgenGenerationTest() {
    }
}
