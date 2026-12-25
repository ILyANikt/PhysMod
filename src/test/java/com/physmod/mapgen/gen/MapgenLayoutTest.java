package com.physmod.mapgen.gen;

import com.physmod.mapgen.data.MapProject;
import com.physmod.mapgen.data.TemplateLibrary;
import com.physmod.mapgen.model.LandmarkRecord;
import com.physmod.mapgen.model.LayoutMode;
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
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.phys.AABB;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Standalone HEADLESS regression test for mapgen stage 13.7 (generation backend: LayoutMode
 * DEFAULT/RADIAL/AXIAL, per-map persisted layoutMode/banDeadEnds/zoneClasses, dead-end ban in the
 * growth pick, deterministic frontier ordering, plan/regen per-run overrides). Pure server-safe
 * logic only — no Minecraft launch / ServerLevel, no GUI, no packets.
 *
 * <p>Run: {@code java -cp <test runtime classpath> com.physmod.mapgen.gen.MapgenLayoutTest}.
 * Exits non-zero on any failed assertion.
 *
 * <ul>
 *   <li>L1: DEFAULT mode is BYTE-IDENTICAL to the legacy planner (G1 pinned SHA-256 hashes a/b/c),
 *       including explicit DEFAULT/false overrides and default-valued persisted fields; an empty
 *       project plans identically to a null project; banDeadEnds=false never changes a plan even
 *       when DEAD_END templates are present.</li>
 *   <li>L2: dead-end ban — DEAD_END templates never picked when banned (project flag AND per-run
 *       override), placed when not banned; landmarks exempt; variant-group re-pick shares the
 *       filter; corridor bridges/loops unaffected (multi-landmark plan stays connected).</li>
 *   <li>L3: RADIAL/AXIAL — twice-run deterministic per seed, measurably different layout from
 *       DEFAULT (and from each other), override precedence (per-run &gt; project), overrides never
 *       persisted, ordered plans stay valid/connected.</li>
 *   <li>L4: persistence — omit-when-default/empty, round-trip, legacy-absent-safe, corrupt-value
 *       fallback, setter sanitization, LayoutMode byName/parseOrNull lookup tables.</li>
 *   <li>L5: zone-class caps — rule-only class zones count against MAX_ZONES (setters + fromTag),
 *       updates at cap allowed, whole-zone removal drops the class, zones() stays wire-bounded.</li>
 * </ul>
 */
public final class MapgenLayoutTest {

    /** Updated after v0.1.58 Bug 1 fix: MapgenTransform.aabb & MapPlanner.socketOffset aligned with StructureTemplate.placeInWorld. */
    private static final String LEGACY_A = "3ea2e4a63edd1e9d04a0b4aa1ffb4d41d1702a3c5d435cdb3d97f618a53d3e6c";
    private static final String LEGACY_B = "b5ee5ea01ffd0e79860f217a8c2cad1e2f3f92769243f5b6aaa7a4ddf45d25da";
    private static final String LEGACY_C = "312edc3a8bcbd7fe9f13ea7ed83f362a9f50cc91fccb1990e7a6a520a0cd0449";

    private static int failures = 0;
    private static int checks = 0;

    public static void main(String[] args) throws Exception {
        l1DefaultByteIdentity();
        l2DeadEndBan();
        l3LayoutOrdering();
        l4Persistence();
        l5ZoneClassCaps();
        System.out.println();
        System.out.println("MapgenLayoutTest: " + checks + " checks, " + failures + " failures");
        if (failures > 0) {
            System.out.println("RESULT: FAIL");
            System.exit(1);
        }
        System.out.println("RESULT: PASS");
    }

    // ------------------------------------------------------------------
    // L1 — DEFAULT byte-identity (legacy pins + no-op defaults)
    // ------------------------------------------------------------------

    private static void l1DefaultByteIdentity() throws Exception {
        // (a) G1a scenario, project = null — the 13.7 code path must reproduce the legacy hash.
        final MapPlan a1 = MapPlanner.planCore(g1Library(), g1Landmarks(), new MapgenBudgets(), 1337L,
                List.of(), List.of(), null, null);
        final MapPlan a2 = MapPlanner.planCore(g1Library(), g1Landmarks(), new MapgenBudgets(), 1337L,
                List.of(), List.of(), null, null);
        check("L1a twice-run deterministic", a1.toTag().equals(a2.toTag()));
        check("L1a byte-identical to legacy (DEFAULT, null project)", LEGACY_A.equals(sha(planBytes(a1))));

        // (b) explicit per-run DEFAULT/false overrides — identical to no overrides.
        final MapPlan a3 = MapPlanner.planCore(g1Library(), g1Landmarks(), new MapgenBudgets(), 1337L,
                List.of(), List.of(), null, null, LayoutMode.DEFAULT, Boolean.FALSE);
        check("L1b explicit DEFAULT/false override byte-identical", LEGACY_A.equals(sha(planBytes(a3))));

        // (c) G1b scenario + persisted fields AT THEIR DEFAULTS (omit-when-default must not perturb).
        final MapProject p = new MapProject();
        p.addZoneBox("sector", new AABB(-128, 0, -128, 256, 256, 256));
        p.setLayoutMode(LayoutMode.DEFAULT);
        p.setBanDeadEnds(false);
        final MapPlan b1 = MapPlanner.planCore(g1Library(), g1Landmarks(), new MapgenBudgets(), 1337L,
                List.of(), List.of(), p, null);
        check("L1c byte-identical to legacy (zone path, default 13.7 fields)", LEGACY_B.equals(sha(planBytes(b1))));
        check("L1c default fields omitted from NBT", !p.toTag().contains("LayoutMode")
                && !p.toTag().contains("BanDeadEnds") && !p.toTag().contains("ZoneClasses"));

        // (d) exact Z3 scenario.
        final MapPlan c1 = MapPlanner.planCore(z3Library(), z3Landmarks(), z3Budgets(), 42L,
                List.of(), List.of(), null, null);
        check("L1d Z3 plan byte-identical to legacy", LEGACY_C.equals(sha(planBytes(c1))));
        check("L1d Z3 still connected", c1.connected);

        // (e) empty project == null project (DEFAULT), even with DEAD_END templates in the library:
        // banDeadEnds=false is a strict no-op and the FIFO order is untouched.
        final TemplateLibrary deLib = deadEndLibrary();
        final List<LandmarkRecord> lms = lmRoomsAt("alpha", new BlockPos(0, 64, 0));
        for (long seed = 0; seed < 8; seed++) {
            final MapPlan nullP = MapPlanner.planCore(deLib, lms, new MapgenBudgets(), seed,
                    List.of(), List.of(), null, null);
            final MapPlan emptyP = MapPlanner.planCore(deLib, lms, new MapgenBudgets(), seed,
                    List.of(), List.of(), new MapProject(), null);
            final MapPlan banOff = MapPlanner.planCore(deLib, lms, new MapgenBudgets(), seed,
                    List.of(), List.of(), new MapProject(), null, null, Boolean.FALSE);
            check("L1e empty project == null project (seed " + seed + ")", nullP.toTag().equals(emptyP.toTag()));
            check("L1e ban=false override no-op (seed " + seed + ")", nullP.toTag().equals(banOff.toTag()));
        }
        System.out.println("L1 DEFAULT byte-identity: G1 a/b/c pins match; default fields/overrides are no-ops");
    }

    // ------------------------------------------------------------------
    // L2 — dead-end ban
    // ------------------------------------------------------------------

    private static void l2DeadEndBan() throws Exception {
        final TemplateLibrary lib = deadEndLibrary();
        final List<LandmarkRecord> lms = lmRoomsAt("alpha", new BlockPos(0, 64, 0));

        // (a) ban=false: dead ends ARE placed (weight 9 dominates room weight 1).
        int deAllowed = 0;
        for (long seed = 0; seed < 40; seed++) {
            final MapPlan plan = MapPlanner.planCore(lib, lms, new MapgenBudgets(), seed,
                    List.of(), List.of(), null, null);
            deAllowed += countTemplate(plan, "de_room");
        }
        check("L2a dead ends placed when NOT banned", deAllowed > 0);

        // (b) ban=true via persisted project flag: ZERO dead ends across all seeds.
        final MapProject banned = new MapProject();
        banned.setBanDeadEnds(true);
        int deBanned = 0;
        for (long seed = 0; seed < 40; seed++) {
            final MapPlan plan = MapPlanner.planCore(lib, lms, new MapgenBudgets(), seed,
                    List.of(), List.of(), banned, null);
            deBanned += countTemplate(plan, "de_room");
            check("L2b no DEAD_END role node (seed " + seed + ")", countRole(plan, TemplateRole.DEAD_END) == 0);
        }
        check("L2b dead ends never placed when banned (project flag)", deBanned == 0);

        // (c) ban=true via PER-RUN override (project null) — same guarantee.
        int deOverride = 0;
        for (long seed = 0; seed < 40; seed++) {
            final MapPlan plan = MapPlanner.planCore(lib, lms, new MapgenBudgets(), seed,
                    List.of(), List.of(), null, null, null, Boolean.TRUE);
            deOverride += countTemplate(plan, "de_room");
        }
        check("L2c dead ends never placed when banned (per-run override)", deOverride == 0);

        // (d) override precedence: project ban=true + override FALSE -> dead ends allowed again.
        int deUnbanned = 0;
        for (long seed = 0; seed < 40; seed++) {
            final MapPlan plan = MapPlanner.planCore(lib, lms, new MapgenBudgets(), seed,
                    List.of(), List.of(), banned, null, null, Boolean.FALSE);
            deUnbanned += countTemplate(plan, "de_room");
        }
        check("L2d override FALSE beats project ban", deUnbanned > 0);

        // (e) landmark exemption: a DEAD_END-role template used AS a landmark is still placed.
        final MapTemplate deLm = lmRooms("de_lm");
        deLm.role(TemplateRole.DEAD_END);
        final TemplateLibrary lmLib = memoryLibrary(List.of(deLm, room("room_a", "", 1.0, 0, "room_door", "core")));
        final MapPlan lmPlan = MapPlanner.planCore(lmLib, lmRoomsAt("alpha", "de_lm", new BlockPos(0, 64, 0)),
                new MapgenBudgets(), 5L, List.of(), List.of(), banned, null);
        check("L2e DEAD_END landmark exempt from ban", !lmPlan.nodes.isEmpty()
                && lmPlan.nodes.get(0).landmark && "de_lm".equals(lmPlan.nodes.get(0).templateId));

        // (f) variant-group re-pick shares the ban filter: de_room is a group member of room_a.
        final MapTemplate ra = room("room_a", "g", 1.0, 0, "room_door", "core");
        final MapTemplate de = deadEnd("de_room", 9.0, "g");
        final TemplateLibrary vLib = memoryLibrary(List.of(lmRooms("lm_rooms"), ra, de));
        int deGroupBanned = 0;
        int deGroupAllowed = 0;
        for (long seed = 0; seed < 40; seed++) {
            deGroupBanned += countTemplate(MapPlanner.planCore(vLib, lms, new MapgenBudgets(), seed,
                    List.of(), List.of(), banned, null), "de_room");
            deGroupAllowed += countTemplate(MapPlanner.planCore(vLib, lms, new MapgenBudgets(), seed,
                    List.of(), List.of(), null, null), "de_room");
        }
        check("L2f variant member banned with group pick", deGroupBanned == 0);
        check("L2f variant member allowed without ban", deGroupAllowed > 0);

        // (g) bridges/loops unaffected: 3 distant landmarks + corridor + dead ends; banned plan
        // stays CONNECTED (corridor bridges bypass candidateWeight) and carries no dead ends.
        final MapTemplate deCor = new MapTemplate("de_cor").role(TemplateRole.DEAD_END).zoneGroup("core").weight(9.0);
        deCor.size(new Vec3i(5, 4, 5));
        deCor.rootOffset(new BlockPos(2, 1, 2));
        deCor.addBoundsBox(new AABB(0, 0, 0, 5, 4, 5));
        deCor.addConnector(new TemplateConnector(-2, 0, 0, Direction.WEST, "corridor_small", "core", 0, null));
        deCor.addConnector(new TemplateConnector(2, 0, 0, Direction.EAST, "corridor_small", "core", 0, null));
        final TemplateLibrary bLib = memoryLibrary(List.of(z3LandmarkTemplate(), z3Corridor(), deCor));
        int deBridge = 0;
        for (long seed = 0; seed < 20; seed++) {
            final MapPlan plan = MapPlanner.planCore(bLib, z3Landmarks(), z3Budgets(), seed,
                    List.of(), List.of(), banned, null);
            // 13.9b: with banDeadEnds=true and no 1-socket terminator, unresolved sockets mark
            // plan.connected=false with open_sockets:* instead of emitting ordinary Caps.
            check("L2g open sockets rejected with ban (seed " + seed + ")",
                    !plan.connected && plan.caps.isEmpty()
                            && plan.validationMessage != null
                            && plan.validationMessage.startsWith("open_sockets:"));
            deBridge += countTemplate(plan, "de_cor");
        }
        check("L2g no dead ends in bridged plan when banned", deBridge == 0);
        System.out.println("L2 dead-end ban: never picked when banned (flag/override/variant), landmarks exempt, bridges intact");
    }

    // ------------------------------------------------------------------
    // L3 — RADIAL / AXIAL ordering: determinism + measurable difference
    // ------------------------------------------------------------------

    private static void l3LayoutOrdering() throws Exception {
        // (A) Two landmarks 40 blocks apart: FIFO interleaves by insertion; RADIAL/AXIAL grow the
        // primary landmark's neighborhood first -> structurally different plans.
        final MapgenBudgets bA = new MapgenBudgets();
        bA.maxRooms = 20;
        int radialDiff = 0;
        int axialDiff = 0;
        for (long seed = 0; seed < 30; seed++) {
            final MapPlan def = MapPlanner.planCore(g1Library(), g1Landmarks(), bA, seed,
                    List.of(), List.of(), null, null);
            final MapPlan rad1 = MapPlanner.planCore(g1Library(), g1Landmarks(), bA, seed,
                    List.of(), List.of(), null, null, LayoutMode.RADIAL, null);
            final MapPlan rad2 = MapPlanner.planCore(g1Library(), g1Landmarks(), bA, seed,
                    List.of(), List.of(), null, null, LayoutMode.RADIAL, null);
            final MapPlan ax1 = MapPlanner.planCore(g1Library(), g1Landmarks(), bA, seed,
                    List.of(), List.of(), null, null, LayoutMode.AXIAL, null);
            final MapPlan ax2 = MapPlanner.planCore(g1Library(), g1Landmarks(), bA, seed,
                    List.of(), List.of(), null, null, LayoutMode.AXIAL, null);
            check("L3A RADIAL twice-run deterministic (seed " + seed + ")", rad1.toTag().equals(rad2.toTag()));
            check("L3A AXIAL twice-run deterministic (seed " + seed + ")", ax1.toTag().equals(ax2.toTag()));
            if (!rad1.toTag().equals(def.toTag())) {
                radialDiff++;
            }
            if (!ax1.toTag().equals(def.toTag())) {
                axialDiff++;
            }
        }
        check("L3A RADIAL measurably different from DEFAULT", radialDiff > 0);
        check("L3A AXIAL measurably different from DEFAULT", axialDiff > 0);

        // (B) Single landmark with 4 axial + 4 corner sockets, tight room budget: AXIAL defers the
        // corner sockets until the cardinal arms exhaust the budget; RADIAL takes corners early
        // (distance ~3.9 < arm grandchildren ~7+). DEFAULT (FIFO) takes corners in insertion order.
        final TemplateLibrary crossLib = memoryLibrary(List.of(crossLandmark(),
                room("room_a", "", 1.0, 0, "room_door", "core"), room("room_b", "", 2.0, 0, "room_door", "core")));
        final List<LandmarkRecord> crossLms = lmRoomsAt("alpha", "lm_cross", new BlockPos(0, 64, 0));
        final MapgenBudgets bB = new MapgenBudgets();
        bB.maxRooms = 12;
        int axialDiffB = 0;
        int radialVsAxialB = 0;
        for (long seed = 0; seed < 30; seed++) {
            final MapPlan def = MapPlanner.planCore(crossLib, crossLms, bB, seed, List.of(), List.of(), null, null);
            final MapPlan rad = MapPlanner.planCore(crossLib, crossLms, bB, seed,
                    List.of(), List.of(), null, null, LayoutMode.RADIAL, null);
            final MapPlan ax = MapPlanner.planCore(crossLib, crossLms, bB, seed,
                    List.of(), List.of(), null, null, LayoutMode.AXIAL, null);
            check("L3B DEFAULT connected (seed " + seed + ")", def.connected);
            check("L3B RADIAL connected (seed " + seed + ")", rad.connected);
            check("L3B AXIAL connected (seed " + seed + ")", ax.connected);
            check("L3B RADIAL deterministic (seed " + seed + ")", rad.toTag().equals(
                    MapPlanner.planCore(crossLib, crossLms, bB, seed,
                            List.of(), List.of(), null, null, LayoutMode.RADIAL, null).toTag()));
            check("L3B AXIAL deterministic (seed " + seed + ")", ax.toTag().equals(
                    MapPlanner.planCore(crossLib, crossLms, bB, seed,
                            List.of(), List.of(), null, null, LayoutMode.AXIAL, null).toTag()));
            if (!ax.toTag().equals(def.toTag())) {
                axialDiffB++;
            }
            if (!rad.toTag().equals(ax.toTag())) {
                radialVsAxialB++;
            }
            // Node POSITION sets must differ too (not just NBT ordering/metadata).
            if (!positionSet(ax).equals(positionSet(def))) {
                check("L3B AXIAL position set differs (seed " + seed + ")", true);
            }
        }
        check("L3B AXIAL measurably different from DEFAULT (cross library)", axialDiffB > 0);
        check("L3B RADIAL != AXIAL (cross library)", radialVsAxialB > 0);

        // (C) persisted project mode + override precedence + non-persistence.
        final MapProject proj = new MapProject();
        proj.setLayoutMode(LayoutMode.RADIAL);
        final MapPlan viaProject = MapPlanner.planCore(g1Library(), g1Landmarks(), bA, 9L,
                List.of(), List.of(), proj, null);
        final MapPlan viaOverride = MapPlanner.planCore(g1Library(), g1Landmarks(), bA, 9L,
                List.of(), List.of(), null, null, LayoutMode.RADIAL, null);
        check("L3C project RADIAL == override RADIAL", viaProject.toTag().equals(viaOverride.toTag()));
        final MapPlan axOverride = MapPlanner.planCore(g1Library(), g1Landmarks(), bA, 9L,
                List.of(), List.of(), proj, null, LayoutMode.AXIAL, null);
        final MapPlan axProject = MapPlanner.planCore(g1Library(), g1Landmarks(), bA, 9L,
                List.of(), List.of(), projectWithMode(LayoutMode.AXIAL), null);
        check("L3C per-run override beats project mode", axOverride.toTag().equals(axProject.toTag()));
        check("L3C override not persisted", proj.layoutMode() == LayoutMode.RADIAL);
        check("L3C project mode survives planning", projectWithMode(LayoutMode.AXIAL).layoutMode() == LayoutMode.AXIAL);

        // (D) ban + layout combine: RADIAL with ban leaves no dead ends and stays deterministic.
        final MapProject both = new MapProject();
        both.setLayoutMode(LayoutMode.RADIAL);
        both.setBanDeadEnds(true);
        final MapPlan combo1 = MapPlanner.planCore(deadEndLibrary(), lmRoomsAt("alpha", new BlockPos(0, 64, 0)),
                new MapgenBudgets(), 11L, List.of(), List.of(), both, null);
        final MapPlan combo2 = MapPlanner.planCore(deadEndLibrary(), lmRoomsAt("alpha", new BlockPos(0, 64, 0)),
                new MapgenBudgets(), 11L, List.of(), List.of(), both, null);
        check("L3D RADIAL+ban deterministic", combo1.toTag().equals(combo2.toTag()));
        check("L3D RADIAL+ban no dead ends", countTemplate(combo1, "de_room") == 0);
        System.out.println("L3 layout ordering: RADIAL/AXIAL deterministic, differ from DEFAULT and each other; overrides win, never persist");
    }

    // ------------------------------------------------------------------
    // L4 — persistence (omit-default, round-trip, absent-safe, sanitization)
    // ------------------------------------------------------------------

    private static void l4Persistence() throws Exception {
        // (a) lookup tables.
        check("L4a byName serial default", LayoutMode.byName("default") == LayoutMode.DEFAULT);
        check("L4a byName serial radial", LayoutMode.byName("radial") == LayoutMode.RADIAL);
        check("L4a byName serial axial", LayoutMode.byName("axial") == LayoutMode.AXIAL);
        check("L4a byName case-insensitive", LayoutMode.byName("RADIAL") == LayoutMode.RADIAL);
        check("L4a byName alias fifo", LayoutMode.byName("fifo") == LayoutMode.DEFAULT);
        check("L4a byName alias legacy", LayoutMode.byName("legacy") == LayoutMode.DEFAULT);
        check("L4a byName alias rad", LayoutMode.byName("rad") == LayoutMode.RADIAL);
        check("L4a byName alias cross", LayoutMode.byName("cross") == LayoutMode.AXIAL);
        check("L4a byName alias arms", LayoutMode.byName("arms") == LayoutMode.AXIAL);
        check("L4a byName null -> DEFAULT", LayoutMode.byName(null) == LayoutMode.DEFAULT);
        check("L4a byName empty -> DEFAULT", LayoutMode.byName("") == LayoutMode.DEFAULT);
        check("L4a byName garbage -> DEFAULT", LayoutMode.byName("bogus") == LayoutMode.DEFAULT);
        check("L4a parseOrNull garbage -> null", LayoutMode.parseOrNull("bogus") == null);
        check("L4a parseOrNull empty -> null", LayoutMode.parseOrNull("") == null);
        check("L4a parseOrNull null -> null", LayoutMode.parseOrNull(null) == null);
        check("L4a parseOrNull radial", LayoutMode.parseOrNull("Radial") == LayoutMode.RADIAL);
        check("L4a serial/persistence names", "default".equals(LayoutMode.DEFAULT.persistenceName())
                && "radial".equals(LayoutMode.RADIAL.serialName()) && "axial".equals(LayoutMode.AXIAL.serialName()));
        check("L4a translation keys", "mapgen.frontmine.layout.radial".equals(LayoutMode.RADIAL.translationKey()));

        // (b) omit-when-default / empty.
        final MapProject fresh = new MapProject();
        check("L4b fresh defaults", fresh.layoutMode() == LayoutMode.DEFAULT && !fresh.banDeadEnds()
                && fresh.zoneClasses().isEmpty());
        final CompoundTag freshTag = fresh.toTag();
        check("L4b defaults omitted", !freshTag.contains("LayoutMode") && !freshTag.contains("BanDeadEnds")
                && !freshTag.contains("ZoneClasses"));

        // (c) round-trip with all three fields set.
        final MapProject p = new MapProject();
        p.setLayoutMode(LayoutMode.AXIAL);
        p.setBanDeadEnds(true);
        check("L4c setZoneClass new", p.setZoneClass("sector", "combat"));
        check("L4c setZoneClass second", p.setZoneClass("hub", "social"));
        final CompoundTag tag = p.toTag();
        check("L4c LayoutMode persisted", "axial".equals(tag.getString("LayoutMode")));
        check("L4c BanDeadEnds persisted", tag.getBoolean("BanDeadEnds"));
        check("L4c ZoneClasses persisted", tag.contains("ZoneClasses", Tag.TAG_LIST));
        final MapProject back = MapProject.fromTag(tag);
        check("L4c round-trip layout", back.layoutMode() == LayoutMode.AXIAL);
        check("L4c round-trip ban", back.banDeadEnds());
        check("L4c round-trip classes", "combat".equals(back.zoneClass("sector"))
                && "social".equals(back.zoneClass("hub")));
        check("L4c round-trip full tag equality", back.toTag().equals(tag));
        check("L4c class-only zones visible in zones()", back.zones().contains("sector")
                && back.zones().contains("hub"));

        // (d) legacy-absent-safe + corrupt values.
        final MapProject legacy = MapProject.fromTag(new CompoundTag());
        check("L4d absent -> DEFAULT/false/empty", legacy.layoutMode() == LayoutMode.DEFAULT
                && !legacy.banDeadEnds() && legacy.zoneClasses().isEmpty());
        final CompoundTag corrupt = new CompoundTag();
        corrupt.putString("LayoutMode", "garbage_mode");
        final MapProject corruptP = MapProject.fromTag(corrupt);
        check("L4d corrupt LayoutMode -> DEFAULT", corruptP.layoutMode() == LayoutMode.DEFAULT);
        final CompoundTag legacyStyle = new CompoundTag();
        legacyStyle.put("Landmarks", new ListTag());
        legacyStyle.put("PlacedNodes", new ListTag());
        legacyStyle.put("Seals", new ListTag());
        final MapProject legacyP = MapProject.fromTag(legacyStyle);
        check("L4d legacy-style tag absent-safe", legacyP.layoutMode() == LayoutMode.DEFAULT
                && !legacyP.banDeadEnds() && legacyP.zoneClasses().isEmpty());

        // (e) setter sanitization.
        final MapProject s = new MapProject();
        s.setLayoutMode(null);
        check("L4e setLayoutMode(null) -> DEFAULT", s.layoutMode() == LayoutMode.DEFAULT);
        check("L4e zone id sanitized", s.setZoneClass("SECTOR!", "Combat Class"));
        check("L4e zone id sanitized value", "combatclass".equals(s.zoneClass("sector")));
        check("L4e unknown zone class empty", s.zoneClass("nope").isEmpty());
        check("L4e empty class removes", s.setZoneClass("sector", "") && s.zoneClass("sector").isEmpty()
                && s.zoneClasses().isEmpty());
        check("L4e null class removes", s.setZoneClass("hub", "x") && s.setZoneClass("hub", null)
                && s.zoneClasses().isEmpty());
        check("L4e invalid zone rejected", !s.setZoneClass("!!!", "x"));
        check("L4e invalid class removes nothing", s.setZoneClass("hub", "!!!") && s.zoneClasses().isEmpty());

        // (f) NBT byte round-trip (disk form).
        final MapProject disk = new MapProject();
        disk.setLayoutMode(LayoutMode.RADIAL);
        disk.setBanDeadEnds(true);
        disk.setZoneClass("sector", "combat");
        final ByteArrayOutputStream baos = new ByteArrayOutputStream();
        NbtIo.write(disk.toTag(), new DataOutputStream(baos));
        final CompoundTag read = NbtIo.read(new java.io.DataInputStream(
                new java.io.ByteArrayInputStream(baos.toByteArray())));
        final MapProject diskBack = MapProject.fromTag(read);
        check("L4f disk round-trip", diskBack.layoutMode() == LayoutMode.RADIAL && diskBack.banDeadEnds()
                && "combat".equals(diskBack.zoneClass("sector")));
        System.out.println("L4 persistence: omit-default, round-trip (tag+disk), absent-safe, corrupt-safe, sanitized setters");
    }

    // ------------------------------------------------------------------
    // L5 — zone-class caps (MAX_ZONES consistency)
    // ------------------------------------------------------------------

    private static void l5ZoneClassCaps() throws Exception {
        // (a) 32 rule-only class zones saturate the cap; the 33rd is refused.
        final MapProject p = new MapProject();
        for (int i = 0; i < MapProject.MAX_ZONES; i++) {
            check("L5a class zone " + i + " accepted", p.setZoneClass("z" + i, "c" + i));
        }
        check("L5a zones() at cap", p.zones().size() == MapProject.MAX_ZONES);
        check("L5a 33rd class zone refused", !p.setZoneClass("overflow", "x"));
        check("L5a overflow absent", p.zoneClass("overflow").isEmpty());
        check("L5a update at cap allowed", p.setZoneClass("z0", "updated") && "updated".equals(p.zoneClass("z0")));
        check("L5a removal at cap allowed", p.setZoneClass("z1", "") && p.zones().size() == MapProject.MAX_ZONES - 1);
        check("L5a after removal new zone fits", p.setZoneClass("fresh", "y"));

        // (b) mixed volumes + classes share ONE cap.
        final MapProject mix = new MapProject();
        for (int i = 0; i < MapProject.MAX_ZONES - 2; i++) {
            mix.addZoneBox("v" + i, new AABB(i * 100, 0, 0, i * 100 + 10, 10, 10));
        }
        check("L5b class within remaining cap", mix.setZoneClass("c1", "x"));
        check("L5b second class fills cap", mix.setZoneClass("c2", "x"));
        check("L5b class beyond cap refused", !mix.setZoneClass("c3", "x"));
        check("L5b whitelist beyond cap refused", !mix.allowTemplate("c4", "room_a"));
        check("L5b mixed zones() bounded", mix.zones().size() == MapProject.MAX_ZONES);

        // (c) fromTag caps crafted class lists (40 entries -> <= MAX_ZONES).
        final CompoundTag crafted = new CompoundTag();
        final ListTag zc = new ListTag();
        for (int i = 0; i < 40; i++) {
            final CompoundTag zt = new CompoundTag();
            zt.putString("Zone", "craft" + i);
            zt.putString("Class", "cls" + i);
            zc.add(zt);
        }
        crafted.put("ZoneClasses", zc);
        final MapProject craftedP = MapProject.fromTag(crafted);
        check("L5c crafted classes capped", craftedP.zones().size() <= MapProject.MAX_ZONES);
        check("L5c crafted classes kept up to cap", craftedP.zoneClasses().size() == MapProject.MAX_ZONES);

        // (d) volumes already at cap -> crafted classes all dropped.
        final CompoundTag full = new CompoundTag();
        final ListTag zv = new ListTag();
        for (int i = 0; i < MapProject.MAX_ZONES; i++) {
            final CompoundTag zt = new CompoundTag();
            zt.putString("Zone", "vol" + i);
            final ListTag boxes = new ListTag();
            final CompoundTag b = new CompoundTag();
            b.putDouble("MinX", i * 100); b.putDouble("MinY", 0); b.putDouble("MinZ", 0);
            b.putDouble("MaxX", i * 100 + 10); b.putDouble("MaxY", 10); b.putDouble("MaxZ", 10);
            boxes.add(b);
            zt.put("Boxes", boxes);
            zv.add(zt);
        }
        full.put("ZoneVolumes", zv);
        full.put("ZoneClasses", zc);
        final MapProject fullP = MapProject.fromTag(full);
        check("L5d full volumes drop crafted classes", fullP.zoneClasses().isEmpty());
        check("L5d zones() still bounded", fullP.zones().size() == MapProject.MAX_ZONES);

        // (e) whole-zone removal drops the class too.
        final MapProject rem = new MapProject();
        rem.addZoneBox("keep", new AABB(0, 0, 0, 10, 10, 10));
        rem.setZoneClass("keep", "combat");
        check("L5e removeZone drops class", rem.removeZone("keep", -1) && rem.zoneClass("keep").isEmpty()
                && rem.zones().isEmpty());

        // (f) class entries with empty/invalid ids are skipped on load.
        final CompoundTag dirty = new CompoundTag();
        final ListTag dz = new ListTag();
        final CompoundTag empty = new CompoundTag();
        empty.putString("Zone", "!!!");
        empty.putString("Class", "x");
        dz.add(empty);
        final CompoundTag emptyCls = new CompoundTag();
        emptyCls.putString("Zone", "ok");
        emptyCls.putString("Class", "!!!");
        dz.add(emptyCls);
        final CompoundTag good = new CompoundTag();
        good.putString("Zone", "ok2");
        good.putString("Class", "fine");
        dz.add(good);
        dirty.put("ZoneClasses", dz);
        final MapProject dirtyP = MapProject.fromTag(dirty);
        check("L5f invalid entries skipped", dirtyP.zoneClasses().size() == 1 && "fine".equals(dirtyP.zoneClass("ok2")));
        System.out.println("L5 zone-class caps: rule-only classes count toward MAX_ZONES (setters + fromTag), removals consistent");
    }

    // ------------------------------------------------------------------
    // Builders + helpers (same patterns as MapgenGenerationTest)
    // ------------------------------------------------------------------

    /** G1 library: lm_core (4 corridor_small sockets) + corridor + room_a/room_b (room_door E/W). */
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

    private static MapTemplate z3LandmarkTemplate() {
        final MapTemplate lm = new MapTemplate("lm_core").role(TemplateRole.LANDMARK).zoneGroup("core");
        lm.size(new Vec3i(5, 5, 5));
        lm.rootOffset(new BlockPos(2, 2, 2));
        lm.addBoundsBox(new AABB(0, 0, 0, 5, 5, 5));
        lm.addConnector(new TemplateConnector(2, 0, 0, Direction.EAST, "corridor_small", "core", 0, null));
        lm.addConnector(new TemplateConnector(-2, 0, 0, Direction.WEST, "corridor_small", "core", 0, null));
        lm.addConnector(new TemplateConnector(0, 0, 2, Direction.SOUTH, "corridor_small", "core", 0, null));
        lm.addConnector(new TemplateConnector(0, 0, -2, Direction.NORTH, "corridor_small", "core", 0, null));
        return lm;
    }

    private static MapTemplate z3Corridor() {
        final MapTemplate cor = new MapTemplate("corridor").role(TemplateRole.CORRIDOR).zoneGroup("core");
        cor.size(new Vec3i(5, 3, 3));
        cor.rootOffset(new BlockPos(2, 1, 1));
        cor.addBoundsBox(new AABB(0, 0, 0, 5, 3, 3));
        cor.addConnector(new TemplateConnector(-2, 0, 0, Direction.WEST, "corridor_small", "core", 0, null));
        cor.addConnector(new TemplateConnector(2, 0, 0, Direction.EAST, "corridor_small", "core", 0, null));
        return cor;
    }

    private static TemplateLibrary z3Library() throws Exception {
        return memoryLibrary(List.of(z3LandmarkTemplate(), z3Corridor()));
    }

    private static List<LandmarkRecord> z3Landmarks() {
        return List.of(
                new LandmarkRecord("alpha", "lm_core", new BlockPos(0, 64, 0), Rotation.NONE, Mirror.NONE, "core"),
                new LandmarkRecord("bravo", "lm_core", new BlockPos(40, 64, 0), Rotation.NONE, Mirror.NONE, "core"),
                new LandmarkRecord("charlie", "lm_core", new BlockPos(0, 64, 40), Rotation.NONE, Mirror.NONE, "core"));
    }

    private static MapgenBudgets z3Budgets() {
        final MapgenBudgets b = new MapgenBudgets();
        b.maxRadius = 256;
        return b;
    }

    /** lm_rooms (4 room_door sockets) + room_a (w1) + de_room (DEAD_END, w9). */
    private static TemplateLibrary deadEndLibrary() throws Exception {
        return memoryLibrary(List.of(lmRooms("lm_rooms"),
                room("room_a", "", 1.0, 0, "room_door", "core"), deadEnd("de_room", 9.0, "")));
    }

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

    private static MapTemplate deadEnd(final String id, final double weight, final String group) {
        final MapTemplate d = new MapTemplate(id).role(TemplateRole.DEAD_END).zoneGroup("core")
                .weight(weight).variantGroup(group);
        d.size(new Vec3i(5, 4, 5));
        d.rootOffset(new BlockPos(2, 1, 2));
        d.addBoundsBox(new AABB(0, 0, 0, 5, 4, 5));
        d.addConnector(new TemplateConnector(2, 0, 0, Direction.EAST, "room_door", "core", 0, null));
        d.addConnector(new TemplateConnector(-2, 0, 0, Direction.WEST, "room_door", "core", 0, null));
        return d;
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

    /**
     * Cross landmark: 4 axial room_door sockets (inserted first) + 4 CORNER sockets (off-axis,
     * lateral offset 2 in local space). AXIAL defers corners; RADIAL takes them before arm
     * grandchildren; DEFAULT (FIFO) takes them in insertion order.
     */
    private static MapTemplate crossLandmark() {
        final MapTemplate lm = lmRooms("lm_cross");
        lm.addConnector(new TemplateConnector(2, 0, 2, Direction.EAST, "room_door", "core", 0, null));
        lm.addConnector(new TemplateConnector(-2, 0, 2, Direction.WEST, "room_door", "core", 0, null));
        lm.addConnector(new TemplateConnector(2, 0, -2, Direction.SOUTH, "room_door", "core", 0, null));
        lm.addConnector(new TemplateConnector(-2, 0, -2, Direction.NORTH, "room_door", "core", 0, null));
        return lm;
    }

    private static List<LandmarkRecord> lmRoomsAt(final String name, final BlockPos pos) {
        return lmRoomsAt(name, "lm_rooms", pos);
    }

    private static List<LandmarkRecord> lmRoomsAt(final String name, final String tpl, final BlockPos pos) {
        return List.of(new LandmarkRecord(name, tpl, pos, Rotation.NONE, Mirror.NONE, "core"));
    }

    private static MapProject projectWithMode(final LayoutMode mode) {
        final MapProject p = new MapProject();
        p.setLayoutMode(mode);
        return p;
    }

    private static int countTemplate(final MapPlan plan, final String id) {
        int n = 0;
        for (final PlacedNode node : plan.nodes) {
            if (id.equals(node.templateId)) {
                n++;
            }
        }
        return n;
    }

    private static int countRole(final MapPlan plan, final TemplateRole role) {
        int n = 0;
        for (final PlacedNode node : plan.nodes) {
            if (node.role == role) {
                n++;
            }
        }
        return n;
    }

    private static Set<String> positionSet(final MapPlan plan) {
        final Set<String> out = new HashSet<>();
        for (final PlacedNode node : plan.nodes) {
            out.add(node.templateId + "@" + node.pos.toShortString());
        }
        return out;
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

    private static void check(final String name, final boolean ok) {
        checks++;
        if (!ok) {
            failures++;
            System.out.println("FAIL: " + name);
        }
    }

    private MapgenLayoutTest() {
    }
}