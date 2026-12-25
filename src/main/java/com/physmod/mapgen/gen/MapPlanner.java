package com.physmod.mapgen.gen;

import com.physmod.PhysMod;
import com.physmod.mapgen.MapgenTransform;
import com.physmod.mapgen.data.MapProject;
import com.physmod.mapgen.data.MapgenSavedData;
import com.physmod.mapgen.data.TemplateLibrary;
import com.physmod.mapgen.model.LandmarkRecord;
import com.physmod.mapgen.model.LayoutMode;
import com.physmod.mapgen.model.MapPlan;
import com.physmod.mapgen.model.MapTemplate;
import com.physmod.mapgen.model.MapgenBudgets;
import com.physmod.mapgen.model.PlacedNode;
import com.physmod.mapgen.model.TemplateConnector;
import com.physmod.mapgen.model.TemplateRole;
import com.physmod.structure.AnchorRole;
import com.physmod.structure.StructureAnchorBlockEntity;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/**
 * Seed-deterministic graph planner (mapgen 13.3).
 *
 * <p>Pipeline: place LANDMARK templates first at fixed coordinates → connect ALL landmarks into one
 * component via an explicit inter-landmark MST-style pass routed through the A* corridor-bridge
 * machinery (A1, batch-2; retried after growth) → grow rooms/corridors/stairs/shafts as graph nodes by
 * docking compatible connectors (a spanning tree rooted at the landmarks) → add {@code loopEdges} extra
 * compatible cycle edges (optionally routed through corridors via 3D A*) → cap dead-end open connectors
 * → flood-fill validate connectivity from EVERY landmark. All random choices are driven by a single
 * {@code Random(seed)} in fixed iteration order, so one seed yields an identical plan (NFR-2); the
 * inter-landmark pass itself consumes NO RNG (fixed distance-sorted candidate order). Global + per-zone
 * budgets, weights and quotas are enforced throughout; {@code maxRadius} is measured from the NEAREST
 * landmark. Coordinate zone volumes (A2, batch-2) override the docking zone of nodes whose hull lies
 * inside a zone and apply per-zone template whitelists/weights in {@code pickTemplate}.
 *
 * <p><b>Growth layout &amp; dead-end ban (13.7).</b> {@link LayoutMode} selects the frontier expansion
 * ORDER only — docking, compatibility, budgets, quotas, weights, variant groups, vertical-lock and
 * landmark protection are untouched. DEFAULT = legacy FIFO (BYTE-IDENTICAL plans, zero extra RNG
 * draws). RADIAL = ascending squared 3D distance of the socket's world position from the primary
 * (first placed) landmark center. AXIAL = cardinal-axis arms: smallest lateral offset
 * {@code min(|dx|,|dz|)} first, then axial reach {@code max(|dx|,|dz|)}, then {@code |dy|}. Ordered
 * modes are RNG-free with a STRICT total order (key, then node index, then connector index), so
 * repeated runs are identical and insertion-order-independent. The dead-end ban excludes terminal
 * {@code DEAD_END} templates in {@code candidateWeight} (shared by the variant re-pick); landmarks
 * are exempt and corridor bridges/loops bypass the filter.
 *
 * <p><b>Connector placement convention.</b> A connector is a socket mouth: it should sit ON the
 * template's bounds boundary (the outer face) with {@code direction} = the outward face normal, and
 * docks against an opposite-facing, type/zone-compatible socket (see {@link ConnectorMatcher}).
 * Inset connectors (placed inside the body, e.g. within a corridor end) are tolerated: docking aligns
 * the bounds FACE planes along the dock axis instead of coinciding the connector points, shifting the
 * child outward by the total inset depth so the hulls touch without overlapping (see
 * {@link #dockOrigin(PlacedNode, Direction, Vec3, MapTemplate, TemplateConnector, Rotation, Mirror, List)}).
 * Sockets already on their faces keep the exact legacy point-coincidence placement. On-face placement
 * is still recommended: inset sockets shift the child outward and can leave seams between hulls.
 *
 * <p><b>Growth feedback &amp; diagnostics.</b> When placed templates have connectors but the plan grew
 * zero edges, {@link MapPlan#validationMessage} carries an actionable diagnosis instead of a bare
 * connectivity verdict. Format (persisted, so {@code /fm mapgen info}/{@code preview} can render it
 * without re-planning):
 * <pre>
 *   &lt;langKey&gt;|pairs=N|attempts=N|docked=N|canDock=N|collision=N|budget=N|zone=N|noCand=N|rooms=N|quota=N
 * </pre>
 * {@code langKey} is {@link #MSG_NO_COMPATIBLE_PAIRS} when the library has zero compatible connector
 * pairs (type/zone mismatch blocker), else {@link #MSG_NO_EDGES_HINT} (placement/direction blocker).
 * The {@code k=v} fields are {@link DockStats} counters plus the library compatible-pair count;
 * renderers split on {@code '|'}, translate the key via {@code Component.translatable} and format the
 * counters with the {@code command.frontmine.mapgen.diag.*} lang keys. A high {@code collision} count
 * with {@code canDock=0} is the inset-connector signature; a high {@code canDock}/{@code noCand} count
 * is the type/zone/direction signature.
 *
 * <p>Live diagnostics for {@code /fm mapgen plan}/{@code regen}: use the
 * {@link #plan(ServerLevel, TemplateLibrary, MapgenSavedData, String, MapgenBudgets, long, DockStats)}
 * overload to capture {@link DockStats}, and {@link #diagnoseLibrary(TemplateLibrary)} for per-template
 * connector listings (type/zone/direction/aligned) + compatible-candidate counts. Both are pure and
 * deterministic (no RNG consumption). Per-template socket offsets are also inspectable via
 * {@code /fm mapgen template info <id>}.
 *
 * <p><b>Cross-map disjointness (M-5, v0.1.49 audit).</b> Growth of one map never intersects another
 * map's placed-node hulls: {@code collides()} also tests the union of other maps' registry hulls
 * ({@code Ctx.foreignBounds}), so overlapping candidates are rejected (counted as {@code collision})
 * rather than silently interleaved. Landmark protection on clear/regen is likewise the union across
 * all maps (see {@code MapgenSavedData#allLandmarkHulls()}), including the dimension-level graveyard
 * of deleted maps' abandoned landmark hulls whose blocks still stand (L-3, v0.1.50 audit).
 *
 * <p>Server-thread only; planning is bounded by {@code maxRooms}/{@code maxBlocks} so it never spikes.
 */
public final class MapPlanner {

    private static final double TOUCH_EPSILON = 0.02;
    private static final int MAX_ASTAR_EXPANSIONS = 4096;
    /**
     * A1 (batch-2): bound on A* routing calls per {@code connectLandmarks()} invocation — keeps the
     * inter-landmark pass bounded even with many distant landmarks (64 max) and failed routes.
     */
    private static final int MAX_LANDMARK_ASTAR_CALLS = 256;
    /**
     * M-4 (v0.1.49 audit): max distance between the last corridor segment's far socket and node B's
     * socket for the bridge edge to be sealed. Matches the direct-dock near-coincidence tolerance in
     * {@code findLoopPair} (2.0); a chain that fell short beyond this is rolled back, never sealed
     * across a physical gap.
     */
    private static final double BRIDGE_DOCK_TOLERANCE = 2.0;

    /**
     * 13.6 F1: salt for the DERIVED variant-group RNG stream ({@code new Random(seed ^ SALT)}). The
     * variant stream is consumed ONLY when a group pick happens, so libraries without variant groups
     * draw ZERO extra randoms and legacy plans stay byte-identical (protects MapgenZoneTest Z3).
     */
    private static final long VARIANT_RNG_SALT = 0x56415249414E54L; // "VARIANT"

    /**
     * Lang key set as {@link MapPlan#validationMessage} when the plan grew no edges despite templates
     * having connectors. Renderers ({@code /fm mapgen info}/{@code preview}) should display it via
     * {@code Component.translatable}: it tells the user that connectors must sit on outer faces
     * pointing outward, with matching type/zone and opposite directions.
     */
    public static final String MSG_NO_EDGES_HINT = "command.frontmine.mapgen.hint.no_edges";

    /**
     * Lang key used instead of {@link #MSG_NO_EDGES_HINT} when the library contains ZERO compatible
     * connector pairs: no dock could ever succeed regardless of placement. Tells the user to check
     * type (empty type never matches; default {@code room_door}), zone equality, opposite outward
     * directions and on-face connector placement.
     */
    public static final String MSG_NO_COMPATIBLE_PAIRS = "command.frontmine.mapgen.hint.no_compatible_pairs";

    /**
     * Transient dock-attempt counters collected during one {@link #plan} run (never persisted by the
     * planner itself; the zero-edge diagnosis encodes them into {@link MapPlan#validationMessage}).
     * Candidate-level counters ({@code canDock}/{@code collision}/{@code budget}/{@code zone}) count
     * rejected (connector × rotation × mirror) candidates in {@code findPlacement}; node-level
     * {@code rooms}/{@code quota} count {@code addNode} rejections after a placement was found (also
     * covers corridor-bridge segments). No RNG is consumed by counting.
     */
    public static final class DockStats {
        /** Frontier entries processed by grow(). */
        public int attempts;
        /** Successful grow docks (edges added by grow()). */
        public int docked;
        /** Candidates rejected by canDock: wrong direction opposition or type/zone incompatibility. */
        public int canDock;
        /** Candidates (or nodes) rejected by exact multi-box collision — the inset-connector signature. */
        public int collision;
        /** Candidates (or nodes) rejected by the maxBlocks budget. */
        public int budget;
        /** Candidates (or nodes) rejected by global radius or zone bounds. */
        public int zone;
        /** Frontier entries with no compatible growable template in the library (or all quota-spent). */
        public int noCand;
        /** addNode rejections: maxRooms reached. */
        public int rooms;
        /** addNode rejections: per-template quota reached. */
        public int quota;

        void copyFrom(final DockStats o) {
            this.attempts = o.attempts; this.docked = o.docked; this.canDock = o.canDock;
            this.collision = o.collision; this.budget = o.budget; this.zone = o.zone;
            this.noCand = o.noCand; this.rooms = o.rooms; this.quota = o.quota;
        }
    }

    /**
     * One connector socket of a library template, for diagnostics rendering. {@code verticalLocked}
     * (A4, batch-2): stairwell/shaft sockets are implicitly ALIGNED and locked to
     * {@code Rotation.NONE}/{@code Mirror.NONE} regardless of the user joint flag.
     */
    public record ConnectorInfo(String templateId, int index, String type, String zone,
                                String direction, boolean aligned, boolean verticalLocked) {
    }

    /** Per-template diagnostics: connector listing + count of compatible sockets in OTHER templates. */
    public record TemplateReport(String id, String role, String zone,
                                 List<ConnectorInfo> connectors, int compatibleCandidates) {
    }

    /** Library-wide diagnostics: per-template reports + number of compatible unordered template pairs. */
    public record LibraryReport(List<TemplateReport> templates, int compatiblePairs) {
    }

    /**
     * 13.6 F1: a variant-group member whose connector type/zone/direction signature diverges from its
     * group's reference (first eligible member in library order). Diagnostic only — the planner still
     * filters members by {@code ConnectorMatcher.compatible}, so a divergent member simply never docks
     * where the base would. Rendered via {@code command.frontmine.mapgen.variant.divergence}.
     */
    public record VariantDivergence(String memberId, String baseId, String memberSignature, String baseSignature) {
    }

    private MapPlanner() {
    }

    /** Computes a plan for {@code mapId} (its landmarks seed the graph). Never null; an empty/invalid plan carries a {@code validationMessage}. */
    public static MapPlan plan(final ServerLevel level, final TemplateLibrary lib,
                               final MapgenSavedData data, final String mapId,
                               final MapgenBudgets budgets, final long seed) {
        return plan(level, lib, data, mapId, budgets, seed, null);
    }

    /**
     * Plan overload capturing {@link DockStats} into {@code outStats} (nullable) for command
     * diagnostics. Identical plan output and RNG consumption as the 6-arg overload.
     */
    public static MapPlan plan(final ServerLevel level, final TemplateLibrary lib,
                               final MapgenSavedData data, final String mapId,
                               final MapgenBudgets budgets, final long seed,
                               @Nullable final DockStats outStats) {
        return plan(level, lib, data, mapId, budgets, seed, outStats, null, null);
    }

    /**
     * 13.7 overload: PER-RUN layout / dead-end-ban overrides (null = use the persisted project
     * values). Overrides are never written back to the project; DEFAULT + no ban reproduces the
     * legacy plan BYTE-IDENTICALLY (zero extra RNG draws).
     */
    public static MapPlan plan(final ServerLevel level, final TemplateLibrary lib,
                               final MapgenSavedData data, final String mapId,
                               final MapgenBudgets budgets, final long seed,
                               @Nullable final DockStats outStats,
                               @Nullable final LayoutMode layoutOverride, @Nullable final Boolean banDeadEndsOverride) {
        // M-5 (v0.1.49 audit): other maps' placed-node hulls are persistent physical content — new
        // growth of THIS map must not intersect them (maps are spatially disjoint). Collected once in
        // deterministic order (map insertion order, then registry order); consumes no RNG.
        final String thisMap = MapgenSavedData.sanitizeMapId(mapId);
        final List<AABB> foreignBounds = new ArrayList<>();
        for (final String otherId : data.mapIds()) {
            if (otherId.equals(thisMap)) {
                continue;
            }
            for (final PlacedNode node : data.placedNodes(otherId)) {
                foreignBounds.add(node.hull());
            }
        }
        // L-3 (v0.1.50 audit): abandoned landmark hulls of DELETED maps are dimension-level physical
        // content too (their blocks stay in the world) — growth of ANY map must not intersect them,
        // including a new map reusing a deleted id. Deterministic insertion order; consumes no RNG.
        foreignBounds.addAll(data.abandonedLandmarkHulls());
        // A3 (batch-2): THIS map's registered landmark hulls (physical builds that may not be plan
        // nodes, e.g. their template failed to load) also block growth — landmarks are never buried.
        final List<AABB> landmarkHulls = new ArrayList<>();
        for (final PlacedNode node : data.placedNodes(thisMap)) {
            if (node.landmark) {
                landmarkHulls.add(node.hull());
            }
        }
        final List<LandmarkRecord> landmarks = collectLandmarks(level, lib, data, mapId);
        return planCore(lib, landmarks, budgets, seed, foreignBounds, landmarkHulls, data.project(thisMap), outStats,
                layoutOverride, banDeadEndsOverride);
    }

    /**
     * Pure, server-safe planning core (A1/A2, batch-2): no {@code ServerLevel} access — landmarks,
     * foreign/landmark hulls and the zone project are passed in. Headless-testable and deterministic.
     * {@code project} may be null (no coordinate zones / whitelist / per-zone rules).
     */
    public static MapPlan planCore(final TemplateLibrary lib, final List<LandmarkRecord> landmarks,
                                   final MapgenBudgets budgets, final long seed,
                                   final List<AABB> foreignBounds, final List<AABB> sameMapLandmarkHulls,
                                   @Nullable final MapProject project, @Nullable final DockStats outStats) {
        return planCore(lib, landmarks, budgets, seed, foreignBounds, sameMapLandmarkHulls, project, outStats, null, null);
    }

    /**
     * 13.7 overload: PER-RUN layout / dead-end-ban overrides (null = persisted project values, or
     * DEFAULT / false when the project is null). Never persisted; DEFAULT + no ban is byte-identical
     * to the legacy 8-arg core.
     */
    public static MapPlan planCore(final TemplateLibrary lib, final List<LandmarkRecord> landmarks,
                                   final MapgenBudgets budgets, final long seed,
                                   final List<AABB> foreignBounds, final List<AABB> sameMapLandmarkHulls,
                                   @Nullable final MapProject project, @Nullable final DockStats outStats,
                                   @Nullable final LayoutMode layoutOverride, @Nullable final Boolean banDeadEndsOverride) {
        final Ctx ctx = new Ctx(lib, budgets, seed, project, foreignBounds, sameMapLandmarkHulls,
                layoutOverride, banDeadEndsOverride);
        final MapPlan plan = ctx.plan;

        // 1) Landmarks first (fixed coordinates, never cleared by regen). A3 (batch-2): overlapping
        // landmark-landmark placements are refused with a warning inside addNode.
        for (final LandmarkRecord lm : landmarks) {
            final MapTemplate tpl = ctx.loadTpl(lm.templateId());
            if (tpl == null) {
                continue;
            }
            final BlockPos origin = lm.pos().subtract(
                    MapgenTransform.transformBlockPos(tpl.rootOffset(), lm.rotation(), lm.mirror()));
            final String zone = lm.zone().isEmpty() ? tpl.zoneGroup() : lm.zone();
            final int idx = ctx.addNode(tpl, origin, lm.rotation(), lm.mirror(), zone, true, -1, -1);
            if (idx >= 0) {
                ctx.landmarkCenters.add(lm.pos());
            }
        }
        if (plan.nodes.isEmpty()) {
            plan.validationMessage = "no_landmarks";
            plan.connected = false;
            if (outStats != null) {
                outStats.copyFrom(ctx.stats);
            }
            return plan;
        }

        // 2) A1 (batch-2): explicit inter-landmark connection pass BEFORE growth — Prim-style greedy
        // nearest-landmark bridging via the existing A* corridor machinery, so distant landmarks end
        // up in ONE component even when room growth would never reach them. No RNG consumed.
        ctx.connectLandmarks();

        // 3) Grow the spanning tree from open connectors.
        ctx.grow();

        // 4) Extra loop edges (cycles) + A* corridor bridges.
        ctx.addLoops();

        // 5) A1 retry: growth/loops may have opened new routes — bridge any landmarks still disconnected.
        ctx.connectLandmarks();

        // 6) Cap remaining dead-end open connectors.
        ctx.capDeadEnds();

        // 7) Flood-fill connectivity validation from EVERY landmark.
        ctx.validate();

        // 8) Growth guidance: sockets exist but nothing ever docked -> actionable diagnosis. The
        // persisted validationMessage carries the lang key + compact counters so info/preview can
        // explain WHY (type/zone mismatch vs inset collision vs budgets) without re-planning.
        if (plan.edges.isEmpty() && ctx.anyConnectors()
                && !(ctx.banDeadEnds && ctx.unresolvedOpenSockets > 0)) {
            final LibraryReport report = ctx.diagnoseLibrary();
            final String key = report.compatiblePairs() == 0 ? MSG_NO_COMPATIBLE_PAIRS : MSG_NO_EDGES_HINT;
            plan.validationMessage = encodeDiagnostics(key, ctx.stats, report.compatiblePairs());
        }
        if (outStats != null) {
            outStats.copyFrom(ctx.stats);
        }

        plan.recomputeBounds();
        return plan;
    }

    /**
     * Pure, deterministic library diagnostics for {@code /fm mapgen plan}/{@code info}/{@code preview}:
     * per-template connector listings (type/zone/direction/aligned), per-template compatible-candidate
     * counts across the library, and the total number of compatible unordered template pairs.
     * Consumes no RNG and mutates nothing.
     */
    public static LibraryReport diagnoseLibrary(final TemplateLibrary lib) {
        final List<MapTemplate> tpls = new ArrayList<>();
        for (final TemplateLibrary.IndexEntry entry : lib.entries()) {
            final MapTemplate tpl = lib.loadTemplate(entry.id);
            if (tpl != null) {
                tpls.add(tpl);
            }
        }
        return buildLibraryReport(tpls);
    }

    /** Encodes the zero-edge diagnosis: {@code <langKey>|pairs=N|attempts=N|...} (see class javadoc). */
    private static String encodeDiagnostics(final String langKey, final DockStats s, final int compatiblePairs) {
        return langKey
                + "|pairs=" + compatiblePairs
                + "|attempts=" + s.attempts
                + "|docked=" + s.docked
                + "|canDock=" + s.canDock
                + "|collision=" + s.collision
                + "|budget=" + s.budget
                + "|zone=" + s.zone
                + "|noCand=" + s.noCand
                + "|rooms=" + s.rooms
                + "|quota=" + s.quota;
    }

    /** Builds the library report in fixed library/connector order (deterministic, no RNG). */
    private static LibraryReport buildLibraryReport(final List<MapTemplate> tpls) {
        final List<TemplateReport> reports = new ArrayList<>(tpls.size());
        for (int i = 0; i < tpls.size(); i++) {
            final MapTemplate tpl = tpls.get(i);
            final List<ConnectorInfo> conns = new ArrayList<>(tpl.connectors().size());
            int candidates = 0;
            for (int ci = 0; ci < tpl.connectors().size(); ci++) {
                final TemplateConnector c = tpl.connectors().get(ci);
                conns.add(new ConnectorInfo(tpl.id(), ci, c.type(), c.zone(),
                        c.direction().getName(), c.isAligned(), ConnectorMatcher.isVerticalType(c.type())));
                for (int j = 0; j < tpls.size(); j++) {
                    if (j == i) {
                        continue;
                    }
                    for (final TemplateConnector other : tpls.get(j).connectors()) {
                        if (ConnectorMatcher.compatible(c, other)) {
                            candidates++;
                        }
                    }
                }
            }
            reports.add(new TemplateReport(tpl.id(), tpl.role().serialName(), tpl.zoneGroup(), conns, candidates));
        }
        int pairs = 0;
        for (int i = 0; i < tpls.size(); i++) {
            for (int j = i + 1; j < tpls.size(); j++) {
                if (anyCompatible(tpls.get(i), tpls.get(j))) {
                    pairs++;
                }
            }
        }
        return new LibraryReport(reports, pairs);
    }

    private static boolean anyCompatible(final MapTemplate a, final MapTemplate b) {
        for (final TemplateConnector ca : a.connectors()) {
            for (final TemplateConnector cb : b.connectors()) {
                if (ConnectorMatcher.compatible(ca, cb)) {
                    return true;
                }
            }
        }
        return false;
    }

    // ------------------------------------------------------------------
    // Landmark collection
    // ------------------------------------------------------------------

    private static List<LandmarkRecord> collectLandmarks(final ServerLevel level, final TemplateLibrary lib,
                                                         final MapgenSavedData data, final String mapId) {
        final Map<String, LandmarkRecord> out = new LinkedHashMap<>();
        for (final LandmarkRecord rec : data.landmarks(mapId)) {
            out.put(rec.name(), rec);
        }
        // In-world LANDMARK anchors whose landmarkName matches a library template id.
        final BlockPos spawn = level.getSharedSpawnPos();
        final int radius = 512;
        final int minCx = (spawn.getX() - radius) >> 4;
        final int maxCx = (spawn.getX() + radius) >> 4;
        final int minCz = (spawn.getZ() - radius) >> 4;
        final int maxCz = (spawn.getZ() + radius) >> 4;
        final List<LandmarkRecord> discovered = new ArrayList<>();
        for (int cx = minCx; cx <= maxCx; cx++) {
            for (int cz = minCz; cz <= maxCz; cz++) {
                final LevelChunk chunk = level.getChunkSource().getChunkNow(cx, cz);
                if (chunk == null) {
                    continue;
                }
                for (final var be : chunk.getBlockEntities().values()) {
                    if (!(be instanceof StructureAnchorBlockEntity anchor)
                            || anchor.getRole() != AnchorRole.LANDMARK) {
                        continue;
                    }
                    final String name = anchor.getLandmarkName();
                    if (name.isEmpty() || out.containsKey(name)) {
                        continue;
                    }
                    // L-4 (v0.1.49 audit): skip an anchor already registered under ANY name — a
                    // registered record's sourceAnchor pins this exact anchor, so discovering it again
                    // (e.g. it was registered with an explicit name != its landmarkName) would add a
                    // Rotation.NONE duplicate and double-place the build.
                    final BlockPos anchorPos = anchor.getBlockPos();
                    boolean registeredHere = false;
                    for (final LandmarkRecord rec : out.values()) {
                        if (anchorPos.equals(rec.sourceAnchor())) {
                            registeredHere = true;
                            break;
                        }
                    }
                    if (registeredHere) {
                        continue;
                    }
                    // M-4: read the lightweight index (id + zone) instead of a full template disk load per
                    // anchor; the full payload is only needed later and is served from the planner cache.
                    final TemplateLibrary.IndexEntry entry = lib.entry(name);
                    if (entry == null) {
                        continue;
                    }
                    discovered.add(new LandmarkRecord(name, entry.id, anchorPos,
                            Rotation.NONE, Mirror.NONE, entry.zone, anchorPos));
                }
            }
        }
        // Sort by name, then by position (L-2) so chunk block-entity iteration order — and same-named
        // anchors discovered in different chunks — never affect the plan (NFR-2).
        discovered.sort(Comparator.comparing(LandmarkRecord::name).thenComparing(LandmarkRecord::pos));
        for (final LandmarkRecord rec : discovered) {
            out.putIfAbsent(rec.name(), rec);
        }
        return new ArrayList<>(out.values());
    }

    // ------------------------------------------------------------------
    // Planning context (mutable, single-threaded)
    // ------------------------------------------------------------------

    /** Planning context (mutable, single-threaded). Package-private for headless regression tests. */
    static final class Ctx {
        final TemplateLibrary lib;
        final MapgenBudgets budgets;
        final Random rng;
        final MapPlan plan = new MapPlan();
        final OccupancyGrid grid = new OccupancyGrid();
        /**
         * M-5 (v0.1.49 audit): hulls of OTHER maps' placed nodes (persistent physical content). New
         * growth of this map must not intersect them — maps are spatially disjoint. Empty for a
         * single-map dimension; collected once per plan in fixed order (no RNG).
         */
        final List<AABB> foreignBounds;
        /**
         * A3 (batch-2): THIS map's registered landmark hulls (physical builds). Growth must never
         * intersect them even when the landmark is not a plan node (e.g. its template failed to load).
         */
        final List<AABB> sameMapLandmarkHulls;
        /** A2 (batch-2): coordinate zones / whitelist / weights of this map; null = legacy (no zones). */
        @Nullable
        final MapProject project;
        final List<MapTemplate> nodeTpls = new ArrayList<>();
        final Map<String, Integer> placedCount = new HashMap<>();
        /** A2 (batch-2): per-zone growable-node / block counters for {@code perZoneBudgets}. */
        final Map<String, Integer> zoneRooms = new HashMap<>();
        final Map<String, Integer> zoneBlocks = new HashMap<>();
        /**
         * 13.6 F1: DERIVED variant-group RNG ({@code seed ^ VARIANT_RNG_SALT}). Consumed ONLY when a
         * variant-group pick happens in {@link #pickTemplate}; never touches the main {@link #rng}
         * stream, so no-group libraries produce byte-identical legacy plans.
         */
        final Random variantRng;
        /** 13.6 F3: per-role generated-node counters (landmarks exempt); quota enforcement. */
        final Map<TemplateRole, Integer> roleCount = new HashMap<>();
        /** 13.6 F3: per-zone per-template generated-node counters (zone -> template id -> count). */
        final Map<String, Map<String, Integer>> zoneTemplateCount = new HashMap<>();
        /** 13.6 F3: per-zone per-role generated-node counters (zone -> role -> count). */
        final Map<String, Map<TemplateRole, Integer>> zoneRoleCount = new HashMap<>();
        final Map<String, MapTemplate> tplCache = new HashMap<>();
        final Deque<int[]> frontier = new ArrayDeque<>(); // {nodeIndex, connectorIndex} — DEFAULT (FIFO) mode
        /**
         * 13.7: RADIAL/AXIAL frontier storage. Pushes APPEND (so the corridor-bridge rollback keeps
         * its "truncate the tail" semantics); {@link #pollOrdered()} selects the minimum-priority
         * entry by a deterministic, RNG-free key (see {@link #orderedKey}). Empty in DEFAULT mode.
         */
        final List<int[]> orderedFrontier = new ArrayList<>();
        /**
         * 13.7: effective growth layout — per-run override &gt; project &gt; {@link LayoutMode#DEFAULT}.
         * DEFAULT keeps the legacy FIFO {@link #frontier} BYTE-IDENTICAL (zero extra RNG draws).
         */
        final LayoutMode layout;
        /** 13.7: effective dead-end ban — per-run override &gt; project &gt; false (legacy). */
        final boolean banDeadEnds;
        /** 13.9: per-map socket docking rules (null or EMPTY = legacy zero-allocation path). */
        @Nullable
        final com.physmod.mapgen.model.SocketRuleSet socketRules;
        /** 13.9: per-map opt-in ban on adjacent docked pairs with identical template id. */
        final boolean banSameTemplate;
        final DockStats stats = new DockStats();
        /** 13.9b: open sockets left unresolved when banDeadEnds=true (marks plan.connected=false). */
        int unresolvedOpenSockets;
        /** A1 (batch-2): radius centers — EVERY successfully placed landmark (nearest-landmark rule). */
        final List<BlockPos> landmarkCenters = new ArrayList<>();
        int growableCount;

        Ctx(final TemplateLibrary lib, final MapgenBudgets budgets, final long seed,
            @Nullable final MapProject project, final List<AABB> foreignBounds, final List<AABB> sameMapLandmarkHulls) {
            this(lib, budgets, seed, project, foreignBounds, sameMapLandmarkHulls, null, null);
        }

        /**
         * 13.7 overload: {@code layoutOverride}/{@code banOverride} are PER-RUN command overrides
         * (null = use the persisted project value; project null = DEFAULT / false). They are never
         * written back to the project.
         */
        Ctx(final TemplateLibrary lib, final MapgenBudgets budgets, final long seed,
            @Nullable final MapProject project, final List<AABB> foreignBounds, final List<AABB> sameMapLandmarkHulls,
            @Nullable final LayoutMode layoutOverride, @Nullable final Boolean banOverride) {
            this.lib = lib;
            this.budgets = budgets;
            this.rng = new Random(seed);
            this.variantRng = new Random(seed ^ VARIANT_RNG_SALT);
            this.project = project;
            this.foreignBounds = foreignBounds;
            this.sameMapLandmarkHulls = sameMapLandmarkHulls;
            this.layout = layoutOverride != null ? layoutOverride
                    : project != null ? project.layoutMode() : LayoutMode.DEFAULT;
            this.banDeadEnds = banOverride != null ? banOverride : project != null && project.banDeadEnds();
            this.socketRules = project == null ? null : project.socketRules();
            this.banSameTemplate = project != null && project.banSameTemplate();
            this.plan.seed = seed;
            this.plan.budgets = budgets;
        }

        // --- 13.7: layout-aware frontier (DEFAULT = legacy FIFO, byte-identical) ---

        /**
         * Pushes an open socket {nodeIndex, connectorIndex}. DEFAULT appends to the legacy FIFO
         * deque (unchanged); RADIAL/AXIAL append to {@link #orderedFrontier} — priority selection
         * happens at POLL time, so appends stay tail-ordered for the corridor-bridge rollback.
         */
        void frontierPush(final int[] entry) {
            if (this.layout == LayoutMode.DEFAULT) {
                this.frontier.add(entry);
            } else {
                this.orderedFrontier.add(entry);
            }
        }

        boolean frontierEmpty() {
            return this.layout == LayoutMode.DEFAULT ? this.frontier.isEmpty() : this.orderedFrontier.isEmpty();
        }

        /**
         * Pops the next socket to expand. DEFAULT: legacy FIFO poll (unchanged). RADIAL/AXIAL:
         * deterministic minimum-key scan (no RNG, no reordering of the RNG streams).
         */
        @Nullable
        int[] frontierPoll() {
            return this.layout == LayoutMode.DEFAULT ? this.frontier.poll() : pollOrdered();
        }

        /**
         * 13.7 layout center: the PRIMARY (first successfully placed) landmark; falls back to the
         * world origin when no landmark center exists (defensive — planCore aborts before grow()
         * without landmarks). Read at poll time, when all landmarks are already placed.
         */
        BlockPos layoutCenter() {
            return this.landmarkCenters.isEmpty() ? BlockPos.ZERO : this.landmarkCenters.get(0);
        }

        /**
         * Deterministic, RNG-free priority key of a frontier socket (computed from its WORLD socket
         * position relative to {@link #layoutCenter()}), lower = expand sooner:
         * <ul>
         *   <li>RADIAL: {@code k1 = dx²+dy²+dz²} (squared 3D distance — same order as distance,
         *       exact for block-scale coordinates); k2/k3 unused.</li>
         *   <li>AXIAL: {@code k1 = min(|dx|,|dz|)} (lateral offset from the nearest cardinal axis —
         *       sockets ON an axis expand first), {@code k2 = max(|dx|,|dz|)} (axial reach outward
         *       along the arm), {@code k3 = |dy|} (vertical last).</li>
         * </ul>
         * Ties break by (node index, connector index) — a STRICT total order, so repeated runs with
         * the same seed/library produce identical expansion order (stable, insertion-independent).
         */
        private double[] orderedKey(final int[] entry, final BlockPos center) {
            final MapTemplate tpl = this.nodeTpls.get(entry[0]);
            final Vec3 socket = connectorWorldPos(this.plan.nodes.get(entry[0]), tpl, tpl.connectors().get(entry[1]));
            if (this.layout == LayoutMode.RADIAL) {
                final double dx = socket.x - center.getX();
                final double dy = socket.y - center.getY();
                final double dz = socket.z - center.getZ();
                return new double[]{dx * dx + dy * dy + dz * dz, 0.0, 0.0};
            }
            final double dx = Math.abs(socket.x - center.getX());
            final double dz = Math.abs(socket.z - center.getZ());
            return new double[]{Math.min(dx, dz), Math.max(dx, dz), Math.abs(socket.y - center.getY())};
        }

        /** Minimum-key selection over {@link #orderedFrontier}; O(n) scan, n bounded by placed sockets. */
        @Nullable
        private int[] pollOrdered() {
            final BlockPos center = layoutCenter();
            int bestIdx = -1;
            double k1 = 0.0, k2 = 0.0, k3 = 0.0;
            int bestNode = 0, bestConn = 0;
            for (int i = 0; i < this.orderedFrontier.size(); i++) {
                final int[] e = this.orderedFrontier.get(i);
                final double[] key = orderedKey(e, center);
                if (bestIdx < 0 || key[0] < k1 || (key[0] == k1 && (key[1] < k2 || (key[1] == k2
                        && (key[2] < k3 || (key[2] == k3 && (e[0] < bestNode
                        || (e[0] == bestNode && e[1] < bestConn)))))))) {
                    bestIdx = i;
                    k1 = key[0]; k2 = key[1]; k3 = key[2];
                    bestNode = e[0]; bestConn = e[1];
                }
            }
            return bestIdx < 0 ? null : this.orderedFrontier.remove(bestIdx);
        }

        /** True when any placed template has connectors (growth was expected to produce edges). */
        boolean anyConnectors() {
            for (final MapTemplate tpl : this.nodeTpls) {
                if (!tpl.connectors().isEmpty()) {
                    return true;
                }
            }
            return false;
        }

        /** Library diagnostics served from the planner's template cache (no extra disk reads). */
        LibraryReport diagnoseLibrary() {
            final List<MapTemplate> tpls = new ArrayList<>();
            for (final TemplateLibrary.IndexEntry entry : this.lib.entries()) {
                final MapTemplate tpl = loadTpl(entry.id);
                if (tpl != null) {
                    tpls.add(tpl);
                }
            }
            return buildLibraryReport(tpls);
        }

        /** Cached template load (avoids repeated disk reads during planning). */
        @Nullable
        MapTemplate loadTpl(final String id) {
            if (this.tplCache.containsKey(id)) {
                return this.tplCache.get(id);
            }
            final MapTemplate tpl = this.lib.loadTemplate(id);
            this.tplCache.put(id, tpl);
            return tpl;
        }

        // --- node creation ---

        /** Adds a node if budgets/collision allow; returns its index or -1. {@code parent} edges are added by callers. */
        int addNode(final MapTemplate tpl, final BlockPos origin, final Rotation rot, final Mirror mirror,
                    final String zone, final boolean landmark, final int parentNode, final int parentConn) {
            return addNode(tpl, origin, rot, mirror, zone, landmark, parentNode, parentConn, false);
        }

        /**
         * 13.9b: full addNode. {@code isTerminator} lets dead-end terminators bypass the
         * maxRooms/maxBlocks (global + per-zone) budgets while still enforcing collision,
         * maxRadius/zone extents and quotas.
         */
        int addNode(final MapTemplate tpl, final BlockPos origin, final Rotation rot, final Mirror mirror,
                    final String zone, final boolean landmark, final int parentNode, final int parentConn,
                    final boolean isTerminator) {
            final List<AABB> worldBounds = new ArrayList<>();
            for (final AABB b : tpl.transformedBounds(rot, mirror)) {
                worldBounds.add(b.move(origin));
            }
            final AABB hull = hullOf(worldBounds, origin);
            // A2 (batch-2): a node whose hull lies inside a coordinate zone volume gets that zone for
            // docking/budgets; otherwise the declared connector/template zone is kept. Cross-zone
            // CONNECTOR compatibility is unchanged (airlock-only, see ConnectorMatcher — TZ note).
            final String effZone = resolveZone(zone, hull);
            if (landmark) {
                // A3 (batch-2): refuse landmark-landmark overlap at registration/planning time — two
                // fixed builds must never occupy the same space (warn instead of silent interleaving).
                for (final PlacedNode other : this.plan.nodes) {
                    if (other.landmark && boxesIntersect(worldBounds, other.bounds)) {
                        this.stats.collision++;
                        PhysMod.LOGGER.warn("[Mapgen] Landmark '{}' at {} overlaps landmark '{}' at {} — refused "
                                        + "(landmarks must be spatially disjoint)",
                                tpl.id(), origin.toShortString(), other.templateId, other.pos.toShortString());
                        return -1;
                    }
                }
            } else {
                if (!isTerminator && this.growableCount >= this.budgets.maxRooms) {
                    this.stats.rooms++;
                    return -1;
                }
                if (!isTerminator && this.plan.totalBlocks + tpl.blockCount() > this.budgets.maxBlocks) {
                    this.stats.budget++;
                    return -1;
                }
                if (!this.budgets.withinGlobal(hull, this.landmarkCenters) || !this.budgets.withinZone(effZone, hull)) {
                    this.stats.zone++;
                    return -1;
                }
                // A2 (batch-2): per-zone maxRooms/maxBlocks budgets (landmarks never count).
                final MapgenBudgets.ZoneBudget zb = this.budgets.perZoneBudgets.get(effZone);
                if (zb != null) {
                    if (!isTerminator && zb.maxRooms >= 0 && tpl.role().isGrowable()
                            && this.zoneRooms.getOrDefault(effZone, 0) >= zb.maxRooms) {
                        this.stats.rooms++;
                        return -1;
                    }
                    if (!isTerminator && zb.maxBlocks >= 0
                            && this.zoneBlocks.getOrDefault(effZone, 0) + tpl.blockCount() > zb.maxBlocks) {
                        this.stats.budget++;
                        return -1;
                    }
                }
                if (collides(worldBounds, parentNode)) {
                    this.stats.collision++;
                    return -1;
                }
                final int quota = tpl.quota();
                if (quota > 0 && this.placedCount.getOrDefault(tpl.id(), 0) >= quota) {
                    this.stats.quota++;
                    return -1;
                }
                // 13.6 F3: authoritative role / zone-template / zone-role quota re-check (covers
                // corridor-bridge segments that call addNode directly, bypassing pickTemplate).
                // AND-ed with the budgets above; landmarks never reach this branch (exempt).
                if (this.project != null && quotaSpent(tpl, effZone)) {
                    this.stats.quota++;
                    return -1;
                }
            }
            final int index = this.plan.nodes.size();
            final PlacedNode node = new PlacedNode(index, tpl.id(), origin, rot, mirror, effZone, tpl.role(), landmark);
            node.bounds.addAll(worldBounds);
            node.blockCount = tpl.blockCount();
            for (int i = 0; i < tpl.connectors().size(); i++) {
                node.connectorUsed.add(Boolean.FALSE);
            }
            this.plan.nodes.add(node);
            this.nodeTpls.add(tpl);
            this.grid.occupyAll(worldBounds);
            this.placedCount.merge(tpl.id(), 1, Integer::sum);
            this.plan.totalBlocks += tpl.blockCount();
            if (!landmark) {
                this.zoneBlocks.merge(effZone, tpl.blockCount(), Integer::sum);
                if (tpl.role().isGrowable()) {
                    this.growableCount++;
                    this.zoneRooms.merge(effZone, 1, Integer::sum);
                }
                // 13.6 F3: quota counters (landmarks exempt — never counted, never restricted).
                this.roleCount.merge(tpl.role(), 1, Integer::sum);
                this.zoneTemplateCount.computeIfAbsent(effZone, k -> new HashMap<>()).merge(tpl.id(), 1, Integer::sum);
                this.zoneRoleCount.computeIfAbsent(effZone, k -> new HashMap<>()).merge(tpl.role(), 1, Integer::sum);
            }
            // Push all open connectors onto the growth frontier — except terminal (DEAD_END) nodes, which
            // are graph leaves: they dock to a parent but never grow children (S4).
            if (!tpl.role().isTerminal()) {
                for (int i = 0; i < tpl.connectors().size(); i++) {
                    frontierPush(new int[]{index, i});
                }
            }
            return index;
        }

        /** A2 (batch-2): coordinate zone for a hull, falling back to the declared zone. */
        String resolveZone(final String declared, final AABB hull) {
            if (this.project == null) {
                return declared;
            }
            final String z = this.project.zoneForHull(hull);
            return z.isEmpty() ? declared : z;
        }

        // --- growth (spanning tree) ---

        void grow() {
            int guard = this.budgets.maxRooms * 8 + 64;
            while (!frontierEmpty() && guard-- > 0
                    && this.growableCount < this.budgets.maxRooms
                    && this.plan.totalBlocks < this.budgets.maxBlocks) {
                final int[] front = frontierPoll();
                final int nodeIdx = front[0];
                final int connIdx = front[1];
                final PlacedNode node = this.plan.nodes.get(nodeIdx);
                if (connIdx >= node.connectorUsed.size() || node.connectorUsed.get(connIdx)) {
                    continue;
                }
                this.stats.attempts++;
                final MapTemplate tplA = this.nodeTpls.get(nodeIdx);
                final TemplateConnector a = tplA.connectors().get(connIdx);
                final Direction worldDirA = connectorWorldDir(node, a);
                final Vec3 meet = connectorWorldPos(node, tplA, a);

                // A2 (batch-2): resolve the candidate dock position's coordinate zone and apply its
                // template whitelist/weight overrides ("" = no zone -> whole-library behavior).
                final String dockZone = this.project == null ? "" : this.project.zoneAt(BlockPos.containing(meet));
                final MapTemplate chosen = pickTemplate(a, dockZone, node, tplA.id());
                if (chosen == null) {
                    this.stats.noCand++;
                    continue;
                }
                final int[] placement = findPlacement(node, tplA, a, worldDirA, meet, chosen);
                if (placement == null) {
                    continue;
                }
                final int connBIdx = placement[0];
                final Rotation rotB = MapgenTransform.rotationFromSteps(placement[1]);
                final Mirror mirB = mirrorFromOrdinal(placement[2]);
                final BlockPos originB = new BlockPos(placement[3], placement[4], placement[5]);
                final TemplateConnector b = chosen.connectors().get(connBIdx);
                final String zoneB = b.zone().isEmpty() ? chosen.zoneGroup() : b.zone();
                final int newIdx = addNode(chosen, originB, rotB, mirB, zoneB, false, nodeIdx, connIdx);
                if (newIdx < 0) {
                    continue;
                }
                node.connectorUsed.set(connIdx, Boolean.TRUE);
                this.plan.nodes.get(newIdx).connectorUsed.set(connBIdx, Boolean.TRUE);
                this.plan.edges.add(new MapPlan.Edge(nodeIdx, connIdx, newIdx, connBIdx, "dock"));
                this.stats.docked++;
            }
        }

        /**
         * Weighted, quota-aware candidate pick (deterministic shuffle). A2 (batch-2): when the dock
         * position resolves to a coordinate zone, that zone's template whitelist filters candidates
         * (empty whitelist = all allowed) and its weight overrides replace template weights.
         *
         * <p>13.6 F2: weight precedence is REPLACEMENT — zone override &gt; per-map global override
         * &gt; {@code template.weight()}; an override of {@code 0.0} EXCLUDES the candidate (overrides
         * only — the base weight keeps the legacy {@code 0.0001} clamp). F3: role/zone-template/
         * zone-role quotas filter spent candidates BEFORE the roulette. F1: after the base roulette,
         * a non-empty {@code variantGroup} triggers a nested weighted re-pick among the group's
         * compatible members on the DERIVED {@link #variantRng} stream (consumed only here).
         */
        @Nullable
        MapTemplate pickTemplate(final TemplateConnector a, final String dockZone) {
            return pickTemplate(a, dockZone, null, null);
        }

        /**
         * Source-aware overload (13.9f): {@code templateIdA} is the already-placed source template id
         * (for {@code banSameTemplate}); {@code nodeA} is accepted for symmetry/diagnostics and may
         * be {@code null} in legacy callers. The 2-arg wrapper keeps the legacy no-source behavior.
         */
        @Nullable
        MapTemplate pickTemplate(final TemplateConnector a, final String dockZone,
                                 @Nullable final PlacedNode nodeA, @Nullable final String templateIdA) {
            final List<MapTemplate> candidates = new ArrayList<>();
            final List<Double> weights = new ArrayList<>();
            double total = 0.0;
            final Set<String> allowed = this.project == null || dockZone.isEmpty()
                    ? Set.of() : this.project.allowedTemplates(dockZone);
            for (final TemplateLibrary.IndexEntry entry : this.lib.entries()) {
                final MapTemplate tpl = loadTpl(entry.id);
                if (tpl == null) {
                    continue;
                }
                final Double w = candidateWeight(tpl, a, dockZone, allowed, templateIdA);
                if (w == null) {
                    continue;
                }
                candidates.add(tpl);
                weights.add(w);
                total += w;
            }
            if (candidates.isEmpty()) {
                return null;
            }
            // Deterministic weighted roulette (iteration order + RNG consumption unchanged).
            double roll = this.rng.nextDouble() * total;
            for (int i = 0; i < candidates.size(); i++) {
                roll -= weights.get(i);
                if (roll <= 0.0) {
                    return pickVariant(candidates.get(i), a, dockZone, allowed, templateIdA);
                }
            }
            return pickVariant(candidates.get(candidates.size() - 1), a, dockZone, allowed, templateIdA);
        }

        /**
         * Effective roulette weight of a candidate, or null when filtered out (role/growable, quota,
         * whitelist, F3 quotas, connector compatibility, F2 weight precedence/0-exclude). Shared by
         * the base roulette and the variant-group re-pick so both apply the SAME filters.
         */
        @Nullable
        private Double candidateWeight(final MapTemplate tpl, final TemplateConnector a,
                                       final String dockZone, final Set<String> allowed,
                                       @Nullable final String templateIdA) {
            if (!tpl.role().isGrowable()) {
                return null;
            }
            // 13.9f: banSameTemplate applies to the directly docked pair (established source id vs candidate).
            if (this.banSameTemplate && SocketRuleEngine.isSameTemplate(templateIdA, tpl.id())) {
                return null;
            }
            // 13.7: dead-end ban — terminal DEAD_END templates are never picked during growth.
            // Landmarks are exempt (they bypass pickTemplate entirely); corridor bridges/loops call
            // addNode directly and never reach this filter. banDeadEnds=false keeps legacy behavior.
            if (this.banDeadEnds && tpl.role().isTerminal()) {
                return null;
            }
            final int quota = tpl.quota();
            if (quota > 0 && this.placedCount.getOrDefault(tpl.id(), 0) >= quota) {
                return null;
            }
            // A2: per-zone whitelist at the candidate dock position.
            if (!allowed.isEmpty() && !allowed.contains(tpl.id())) {
                return null;
            }
            // 13.6 F3: role / zone-template / zone-role quotas (filter spent candidates pre-roulette).
            if (quotaSpent(tpl, dockZone)) {
                return null;
            }
            boolean hasCompatible = false;
            final boolean hasSocketPolicy = (this.socketRules != null && !this.socketRules.isEmpty())
                    || this.banSameTemplate;
            for (final TemplateConnector b : tpl.connectors()) {
                final boolean ok = hasSocketPolicy
                        ? SocketRuleEngine.compatibleConservative(this.socketRules, this.banSameTemplate,
                        templateIdA, tpl.id(), a, b, dockZone,
                        b.zone().isEmpty() ? tpl.zoneGroup() : b.zone())
                        : ConnectorMatcher.compatible(a, b);
                if (ok) {
                    hasCompatible = true;
                    break;
                }
            }
            if (!hasCompatible) {
                return null;
            }
            // 13.6 F2: REPLACEMENT precedence — zone override > per-map global override > base weight.
            double w = tpl.weight();
            Double override = null;
            if (this.project != null) {
                override = this.project.globalWeight(tpl.id());
                if (!dockZone.isEmpty()) {
                    final Double zw = this.project.zoneWeight(dockZone, tpl.id());
                    if (zw != null) {
                        override = zw;
                    }
                }
            }
            if (override != null) {
                if (override <= 0.0) {
                    return null; // an override of 0.0 EXCLUDES the candidate (overrides only)
                }
                w = override;
            } else {
                w = Math.max(0.0001, w); // legacy base clamp (no override)
            }
            return w;
        }

        /**
         * 13.6 F3: true when a role / zone-template / zone-role quota is already spent for this
         * template in {@code zone}. No-op (false) when the project is null or no quotas are set.
         */
        private boolean quotaSpent(final MapTemplate tpl, final String zone) {
            if (this.project == null) {
                return false;
            }
            final int rq = this.project.roleQuota(tpl.role());
            if (rq > 0 && this.roleCount.getOrDefault(tpl.role(), 0) >= rq) {
                return true;
            }
            final int ztq = this.project.zoneTemplateQuota(zone, tpl.id());
            if (ztq > 0 && this.zoneTemplateCount.getOrDefault(zone, Map.of()).getOrDefault(tpl.id(), 0) >= ztq) {
                return true;
            }
            final int zrq = this.project.zoneRoleQuota(zone, tpl.role());
            return zrq > 0 && this.zoneRoleCount.getOrDefault(zone, Map.of()).getOrDefault(tpl.role(), 0) >= zrq;
        }

        /**
         * 13.6 F1: nested variant-group re-pick. When {@code base} carries a non-empty variant group
         * and is variant-eligible (non-vertical), collect ALL library members of that group passing
         * the SAME filters (fixed library insertion order) and weighted-pick among them on the DERIVED
         * {@link #variantRng} stream. No group / ineligible base → return {@code base} unchanged with
         * ZERO variant-stream draws (legacy byte-identity). Bridge corridors and verticals never reach
         * here (they bypass pickTemplate / are ineligible), preserving connector types for auto-bind.
         */
        private MapTemplate pickVariant(final MapTemplate base, final TemplateConnector a,
                                        final String dockZone, final Set<String> allowed,
                                        @Nullable final String templateIdA) {
            final String group = base.variantGroup();
            if (group.isEmpty() || !variantEligible(base)) {
                return base;
            }
            final List<MapTemplate> members = new ArrayList<>();
            final List<Double> weights = new ArrayList<>();
            double total = 0.0;
            for (final TemplateLibrary.IndexEntry entry : this.lib.entries()) {
                final MapTemplate tpl = loadTpl(entry.id);
                if (tpl == null || !group.equals(tpl.variantGroup()) || !variantEligible(tpl)) {
                    continue;
                }
                final Double w = candidateWeight(tpl, a, dockZone, allowed, templateIdA);
                if (w == null) {
                    continue;
                }
                members.add(tpl);
                weights.add(w);
                total += w;
            }
            if (members.isEmpty()) {
                return base; // base already passed the filters; keep it
            }
            // Weighted pick on the DERIVED variant stream — consumed ONLY when a group pick happens.
            double roll = this.variantRng.nextDouble() * total;
            for (int i = 0; i < members.size(); i++) {
                roll -= weights.get(i);
                if (roll <= 0.0) {
                    return members.get(i);
                }
            }
            return members.get(members.size() - 1);
        }

        /**
         * Finds a collision-free, budget-valid dock for {@code chosen} onto connector {@code a}.
         * Returns {connBIdx, rotSteps, mirrorOrdinal, originX, originY, originZ} or null.
         *
         * <p>A4 (batch-2): vertical connector types (stairwell / create_elevator_shaft) are implicitly
         * ALIGNED and locked to {@code Rotation.NONE} + {@code Mirror.NONE} (axis-aligned per TZ),
         * regardless of the user joint flag — only ONE rotation candidate (NONE) is tried. Horizontal
         * aligned/rollable behavior is unchanged (aligned locks to the parent orientation, rollable
         * tries all 4 rotations × mirrors).
         */
        @Nullable
        int[] findPlacement(final PlacedNode nodeA, final MapTemplate tplA, final TemplateConnector a,
                            final Direction worldDirA, final Vec3 meet, final MapTemplate chosen) {
            return findPlacement(nodeA, tplA, a, worldDirA, meet, chosen, false);
        }

        /**
         * 13.9b: terminator-aware placement. When {@code isTerminator} is true the global maxBlocks
         * budget is skipped (matching {@link #addNode(..., boolean)}), so dead-end sealing still
         * works when the room/block budget is already exhausted.
         */
        @Nullable
        int[] findPlacement(final PlacedNode nodeA, final MapTemplate tplA, final TemplateConnector a,
                            final Direction worldDirA, final Vec3 meet, final MapTemplate chosen,
                            final boolean isTerminator) {
            final boolean verticalLock = ConnectorMatcher.isVerticalType(a.type());
            final boolean aligned = a.isAligned();
            final List<Integer> connOrder = new ArrayList<>();
            final boolean hasSocketPolicy = (this.socketRules != null && !this.socketRules.isEmpty())
                    || this.banSameTemplate;
            if (this.banSameTemplate && SocketRuleEngine.isSameTemplate(nodeA.templateId, chosen.id())) {
                return null;
            }
            final int idxA = tplA.connectors().indexOf(a);
            for (int i = 0; i < chosen.connectors().size(); i++) {
                final TemplateConnector cb = chosen.connectors().get(i);
                // 13.9f (F5): conservative prefilter over the declared zone AND every map zone (the
                // authoritative check below uses the ACTUAL resolved placement zone of the hull).
                final String declaredB = cb.zone().isEmpty() ? chosen.zoneGroup() : cb.zone();
                boolean ok = hasSocketPolicy
                        ? SocketRuleEngine.compatibleConservative(this.socketRules, this.banSameTemplate,
                        nodeA.templateId, chosen.id(), a, cb, nodeA.zone, declaredB, idxA, i)
                        : ConnectorMatcher.compatible(a, cb);
                if (!ok && hasSocketPolicy && this.project != null) {
                    for (final String z : this.project.zones()) {
                        if (SocketRuleEngine.compatibleConservative(this.socketRules, this.banSameTemplate,
                                nodeA.templateId, chosen.id(), a, cb, nodeA.zone, z, idxA, i)) {
                            ok = true;
                            break;
                        }
                    }
                }
                if (ok) {
                    connOrder.add(i);
                }
            }
            Collections.shuffle(connOrder, this.rng);
            final Mirror[] mirrors = verticalLock ? new Mirror[]{Mirror.NONE}
                    : aligned ? new Mirror[]{nodeA.mirror} : Mirror.values();
            for (final int connBIdx : connOrder) {
                final TemplateConnector b = chosen.connectors().get(connBIdx);
                final boolean lockedRot = verticalLock || aligned || b.isAligned();
                for (int steps = 0; steps < 4; steps++) {
                    final Rotation rotB = verticalLock ? Rotation.NONE
                            : lockedRot ? nodeA.rotation : MapgenTransform.rotationFromSteps(steps);
                    if (lockedRot && steps > 0) {
                        break; // aligned/vertical: only one rotation candidate
                    }
                    for (final Mirror mirB : mirrors) {
                        final Direction worldDirB = MapgenTransform.transformDirection(b.direction(), rotB, mirB);
                        final String trialZoneB = b.zone().isEmpty() ? chosen.zoneGroup() : b.zone();
                        if (!hasSocketPolicy) {
                            if (!ConnectorMatcher.canDock(worldDirA, worldDirB, a, b)) {
                                this.stats.canDock++;
                                continue;
                            }
                        } else if (!dockGeometryOk(worldDirA, worldDirB, a, b)) {
                            // Geometry rejection is position-independent: keep the cheap fast reject.
                            this.stats.canDock++;
                            continue;
                        }
                        final List<AABB> localBounds = chosen.transformedBounds(rotB, mirB);
                        final BlockPos origin = dockOrigin(nodeA, worldDirA, meet, chosen, b, rotB, mirB, localBounds);
                        if (origin == null) {
                            this.stats.collision++;
                            continue;
                        }
                        final List<AABB> worldBounds = new ArrayList<>(localBounds.size());
                        for (final AABB box : localBounds) {
                            worldBounds.add(box.move(origin));
                        }
                        final AABB hull = hullOf(worldBounds, origin);
                        if (!isTerminator && this.plan.totalBlocks + chosen.blockCount() > this.budgets.maxBlocks) {
                            this.stats.budget++;
                            continue;
                        }
                        final String zoneB = resolveZone(trialZoneB, hull);
                        if (!this.budgets.withinGlobal(hull, this.landmarkCenters)
                                || !this.budgets.withinZone(zoneB, hull)) {
                            this.stats.zone++;
                            continue;
                        }
                        if (collides(worldBounds, nodeA.index)) {
                            this.stats.collision++;
                            continue;
                        }
                        // 13.9f (F5): authoritative rule verdict with the ACTUAL resolved placement zone.
                        if (hasSocketPolicy && !SocketRuleEngine.canDock(this.socketRules, this.banSameTemplate,
                                nodeA.templateId, chosen.id(), worldDirA, worldDirB, a, b,
                                nodeA.zone, zoneB, idxA, connBIdx)) {
                            this.stats.canDock++;
                            continue;
                        }
                        return new int[]{connBIdx, rotB.ordinal(), mirB.ordinal(),
                                origin.getX(), origin.getY(), origin.getZ()};
                    }
                }
            }
            return null;
        }

        /** Position-independent dock geometry: opposite world directions + vertical types only on Y. */
        private static boolean dockGeometryOk(@Nullable final Direction worldDirA, @Nullable final Direction worldDirB,
                                              final TemplateConnector a, final TemplateConnector b) {
            if (worldDirA == null || worldDirB == null || worldDirA != worldDirB.getOpposite()) {
                return false;
            }
            if (ConnectorMatcher.isVerticalType(a.type()) || ConnectorMatcher.isVerticalType(b.type())) {
                return worldDirA.getAxis() == Direction.Axis.Y;
            }
            return true;
        }

        // --- inter-landmark connection (A1, batch-2) ---

        /**
         * Explicit inter-landmark connection pass: Prim-style greedy nearest-landmark bridging over
         * landmark socket pairs, routed via the EXISTING A* corridor-bridge machinery
         * ({@link #placeStraightCorridor}). Runs before growth and again after loops so ALL registered
         * landmarks end up in ONE connected component even when distant.
         *
         * <p>Deterministic and RNG-free: candidate socket pairs are sorted by (distance, nodeA, connA,
         * nodeB, connB); component ids come from a fixed-order BFS. Each successful bridge strictly
         * reduces the landmark component count, so at most {@code landmarks-1} bridges are placed;
         * A* calls are bounded by {@value #MAX_LANDMARK_ASTAR_CALLS} per invocation. Pairs must be
         * corridor-type compatible (same zone — cross-zone stays airlock-only per the TZ, see
         * {@link ConnectorMatcher}); landmarks without bridgeable sockets rely on growth/loops and are
         * reported by {@link #validate()} when still disconnected.
         */
        void connectLandmarks() {
            final List<Integer> lms = new ArrayList<>();
            for (int i = 0; i < this.plan.nodes.size(); i++) {
                if (this.plan.nodes.get(i).landmark) {
                    lms.add(i);
                }
            }
            if (lms.size() < 2) {
                return;
            }
            final MapTemplate corridor = findCorridorTemplate();
            if (corridor == null) {
                return;
            }
            int astarCalls = MAX_LANDMARK_ASTAR_CALLS;
            int successes = 0;
            while (successes < lms.size() - 1 && astarCalls > 0) {
                final int[] comp = components();
                boolean allConnected = true;
                for (final int lm : lms) {
                    if (comp[lm] != comp[lms.get(0)]) {
                        allConnected = false;
                        break;
                    }
                }
                if (allConnected) {
                    return;
                }
                // Candidate pairs: open corridor-type sockets on landmarks in DIFFERENT components.
                final List<double[]> candidates = new ArrayList<>(); // {dist, niA, ciA, niB, ciB}
                for (final int niA : lms) {
                    final PlacedNode nodeA = this.plan.nodes.get(niA);
                    final MapTemplate tplA = this.nodeTpls.get(niA);
                    for (int ciA = 0; ciA < nodeA.connectorUsed.size(); ciA++) {
                        if (nodeA.connectorUsed.get(ciA)) {
                            continue;
                        }
                        final TemplateConnector a = tplA.connectors().get(ciA);
                        if (!ConnectorMatcher.isCorridor(a.type())) {
                            continue;
                        }
                        final Vec3 pa = connectorWorldPos(nodeA, tplA, a);
                        for (final int niB : lms) {
                            if (niB == niA || comp[niB] == comp[niA]) {
                                continue;
                            }
                            final PlacedNode nodeB = this.plan.nodes.get(niB);
                            final MapTemplate tplB = this.nodeTpls.get(niB);
                            for (int ciB = 0; ciB < nodeB.connectorUsed.size(); ciB++) {
                                if (nodeB.connectorUsed.get(ciB)) {
                                    continue;
                                }
                                final TemplateConnector b = tplB.connectors().get(ciB);
                                // 13.9f: banSameTemplate is NOT applied to the non-adjacent bridge ends
                                // (the intermediate corridor sits between them) — only to directly docked pairs.
                                if (!SocketRuleEngine.compatible(this.socketRules, false,
                                        nodeA.templateId, nodeB.templateId, a, b, nodeA.zone, nodeB.zone,
                                        ciA, ciB)) {
                                    continue;
                                }
                                final Vec3 pb = connectorWorldPos(nodeB, tplB, b);
                                candidates.add(new double[]{pa.distanceTo(pb), niA, ciA, niB, ciB});
                            }
                        }
                    }
                }
                if (candidates.isEmpty()) {
                    return;
                }
                candidates.sort(Comparator.comparingDouble((final double[] c) -> c[0])
                        .thenComparingInt(c -> (int) c[1]).thenComparingInt(c -> (int) c[2])
                        .thenComparingInt(c -> (int) c[3]).thenComparingInt(c -> (int) c[4]));
                boolean progressed = false;
                for (final double[] cand : candidates) {
                    if (astarCalls <= 0) {
                        break;
                    }
                    final int niA = (int) cand[1], ciA = (int) cand[2], niB = (int) cand[3], ciB = (int) cand[4];
                    if (comp[niA] == comp[niB]) {
                        continue; // connected by an earlier bridge this pass
                    }
                    final PlacedNode nodeA = this.plan.nodes.get(niA);
                    final PlacedNode nodeB = this.plan.nodes.get(niB);
                    if (nodeA.connectorUsed.get(ciA) || nodeB.connectorUsed.get(ciB)) {
                        continue;
                    }
                    final TemplateConnector a = this.nodeTpls.get(niA).connectors().get(ciA);
                    final TemplateConnector b = this.nodeTpls.get(niB).connectors().get(ciB);
                    final Vec3 pa = connectorWorldPos(nodeA, this.nodeTpls.get(niA), a);
                    final Vec3 pb = connectorWorldPos(nodeB, this.nodeTpls.get(niB), b);
                    final List<BlockPos> path = this.grid.findPath(
                            BlockPos.containing(pa), BlockPos.containing(pb), MAX_ASTAR_EXPANSIONS);
                    astarCalls--;
                    if (path == null || path.size() < 2) {
                        continue;
                    }
                    if (placeStraightCorridor(corridor, path, new int[]{niA, ciA}, new int[]{niB, ciB}, a, b)) {
                        successes++;
                        progressed = true;
                        break; // recompute components after the new chain
                    }
                }
                if (!progressed) {
                    return; // no bridgeable pair left this pass
                }
            }
        }

        /** Component id per node via fixed-order BFS over plan edges (nodes without edges get own id). */
        int[] components() {
            final int n = this.plan.nodes.size();
            final int[] comp = new int[n];
            java.util.Arrays.fill(comp, -1);
            final List<List<Integer>> adj = new ArrayList<>(n);
            for (int i = 0; i < n; i++) {
                adj.add(new ArrayList<>());
            }
            for (final MapPlan.Edge e : this.plan.edges) {
                if (e.fromNode() >= 0 && e.fromNode() < n && e.toNode() >= 0 && e.toNode() < n) {
                    adj.get(e.fromNode()).add(e.toNode());
                    adj.get(e.toNode()).add(e.fromNode());
                }
            }
            int next = 0;
            final Deque<Integer> queue = new ArrayDeque<>();
            for (int i = 0; i < n; i++) {
                if (comp[i] >= 0) {
                    continue;
                }
                comp[i] = next;
                queue.add(i);
                while (!queue.isEmpty()) {
                    final int cur = queue.poll();
                    for (final int nb : adj.get(cur)) {
                        if (comp[nb] < 0) {
                            comp[nb] = next;
                            queue.add(nb);
                        }
                    }
                }
                next++;
            }
            return comp;
        }

        // --- loop edges + corridor bridges ---

        void addLoops() {
            int added = 0;
            int guard = this.plan.nodes.size() * 4 + 16;
            while (added < this.budgets.loopEdges && guard-- > 0) {
                final int[] pair = findLoopPair();
                if (pair == null) {
                    break;
                }
                final int nA = pair[0], cA = pair[1], nB = pair[2], cB = pair[3];
                this.plan.nodes.get(nA).connectorUsed.set(cA, Boolean.TRUE);
                this.plan.nodes.get(nB).connectorUsed.set(cB, Boolean.TRUE);
                this.plan.edges.add(new MapPlan.Edge(nA, cA, nB, cB, "loop"));
                added++;
            }
            // Best-effort A* corridor bridges for still-open compatible pairs that are not adjacent.
            if (added < this.budgets.loopEdges) {
                added += corridorBridges(this.budgets.loopEdges - added);
            }
        }

        /** Finds two open, dockable connectors on different nodes (deterministic random order). */
        @Nullable
        int[] findLoopPair() {
            final List<int[]> open = openConnectors();
            Collections.shuffle(open, this.rng);
            for (int i = 0; i < open.size(); i++) {
                final int[] x = open.get(i);
                final PlacedNode nodeA = this.plan.nodes.get(x[0]);
                final TemplateConnector a = this.nodeTpls.get(x[0]).connectors().get(x[1]);
                final Direction dirA = connectorWorldDir(nodeA, a);
                for (int j = i + 1; j < open.size(); j++) {
                    final int[] y = open.get(j);
                    if (y[0] == x[0]) {
                        continue;
                    }
                    final PlacedNode nodeB = this.plan.nodes.get(y[0]);
                    final TemplateConnector b = this.nodeTpls.get(y[0]).connectors().get(y[1]);
                    final Direction dirB = connectorWorldDir(nodeB, b);
                    if (!SocketRuleEngine.canDock(this.socketRules, this.banSameTemplate,
                            nodeA.templateId, nodeB.templateId, dirA, dirB, a, b,
                            nodeA.zone, nodeB.zone, x[1], y[1])) {
                        continue;
                    }
                    // Require the sockets to be near-coincident AND physically touch face-to-face.
                    final Vec3 pa = connectorWorldPos(nodeA, this.nodeTpls.get(x[0]), a);
                    final Vec3 pb = connectorWorldPos(nodeB, this.nodeTpls.get(y[0]), b);
                    if (pa.distanceTo(pb) <= 2.0 && socketsTouchPhysically(nodeA, pa, dirA, nodeB, pb, dirB)) {
                        return new int[]{x[0], x[1], y[0], y[1]};
                    }
                }
            }
            return null;
        }

        /**
         * Routes corridors between distant compatible open connectors using 3D A* on the occupancy
         * grid. Places straight corridor runs of a matching corridor template; returns edges added.
         */
        int corridorBridges(final int want) {
            final MapTemplate corridor = findCorridorTemplate();
            if (corridor == null) {
                return 0;
            }
            int added = 0;
            final List<int[]> open = openConnectors();
            Collections.shuffle(open, this.rng);
            for (int i = 0; i < open.size() && added < want; i++) {
                final int[] x = open.get(i);
                final PlacedNode nodeA = this.plan.nodes.get(x[0]);
                if (nodeA.connectorUsed.get(x[1])) {
                    continue;
                }
                final TemplateConnector a = this.nodeTpls.get(x[0]).connectors().get(x[1]);
                final Vec3 pa = connectorWorldPos(nodeA, this.nodeTpls.get(x[0]), a);
                for (int j = i + 1; j < open.size() && added < want; j++) {
                    final int[] y = open.get(j);
                    if (y[0] == x[0]) {
                        continue;
                    }
                    final PlacedNode nodeB = this.plan.nodes.get(y[0]);
                    if (nodeB.connectorUsed.get(y[1])) {
                        continue;
                    }
                    final TemplateConnector b = this.nodeTpls.get(y[0]).connectors().get(y[1]);
                    // 13.9f: banSameTemplate applies to the DIRECT pairs only (corridor<->nodeA and
                    // corridor<->nodeB, checked in placeStraightCorridor), NOT to the bridge ends.
                    if (!SocketRuleEngine.compatible(this.socketRules, false,
                            nodeA.templateId, nodeB.templateId, a, b, nodeA.zone, nodeB.zone,
                            x[1], y[1])
                            || !ConnectorMatcher.isCorridor(a.type())) {
                        continue;
                    }
                    final Vec3 pb = connectorWorldPos(nodeB, this.nodeTpls.get(y[0]), b);
                    final List<BlockPos> path = this.grid.findPath(
                            BlockPos.containing(pa), BlockPos.containing(pb), MAX_ASTAR_EXPANSIONS);
                    if (path == null || path.size() < 2) {
                        continue;
                    }
                    if (placeStraightCorridor(corridor, path, x, y, a, b)) {
                        added++;
                        break;
                    }
                }
            }
            return added;
        }

        @Nullable
        MapTemplate findCorridorTemplate() {
            for (final TemplateLibrary.IndexEntry entry : this.lib.entries()) {
                if (entry.role != TemplateRole.CORRIDOR) {
                    continue;
                }
                final MapTemplate tpl = loadTpl(entry.id);
                if (tpl != null && tpl.connectors().size() >= 2) {
                    return tpl;
                }
            }
            return null;
        }

        /**
         * Places a straight corridor run along an axis-aligned A* path, docking end connectors to the
         * two source nodes. Returns true when a connected bridge was created.
         */
        boolean placeStraightCorridor(final MapTemplate corridor, final List<BlockPos> path,
                                      final int[] x, final int[] y,
                                      final TemplateConnector a, final TemplateConnector b) {
            // Determine the dominant axis; require a straight, axis-aligned path.
            final BlockPos first = path.get(0);
            final BlockPos last = path.get(path.size() - 1);
            final int dx = Integer.signum(last.getX() - first.getX());
            final int dy = Integer.signum(last.getY() - first.getY());
            final int dz = Integer.signum(last.getZ() - first.getZ());
            final int axes = (dx != 0 ? 1 : 0) + (dy != 0 ? 1 : 0) + (dz != 0 ? 1 : 0);
            if (axes != 1) {
                return false; // only straight runs supported; turns fall back to capping
            }
            final Direction axisDir = Direction.fromDelta(dx, dy, dz);
            if (axisDir == null) {
                return false;
            }
            // Find a corridor connector pair aligned with the run axis.
            final List<TemplateConnector> conns = corridor.connectors();
            int endA = -1, endB = -1;
            for (int i = 0; i < conns.size(); i++) {
                if (conns.get(i).direction() == axisDir.getOpposite()) {
                    endA = i;
                } else if (conns.get(i).direction() == axisDir) {
                    endB = i;
                }
            }
            if (endA < 0 || endB < 0) {
                // A1 (batch-2): no axis-aligned pair (e.g. a WEST/EAST corridor bridging a Z run) —
                // fall back to the first opposite-facing pair; rotationForAxis below rotates it onto
                // the run axis. Vertical runs still fail the far-dock pre-check for horizontal pairs.
                endA = -1;
                endB = -1;
                for (int i = 0; i < conns.size() && endA < 0; i++) {
                    for (int j = i + 1; j < conns.size(); j++) {
                        if (conns.get(j).direction() == conns.get(i).direction().getOpposite()) {
                            endA = i;
                            endB = j;
                            break;
                        }
                    }
                }
            }
            if (endA < 0 || endB < 0) {
                return false;
            }
            final Rotation rot = rotationForAxis(corridor, endA, axisDir);
            final PlacedNode nodeB = this.plan.nodes.get(y[0]);
            // M-2: the far dock depends only on direction/type (position-independent), so pre-check it
            // BEFORE placing anything. A chain that cannot dock to node B would be a false loop edge / a
            // dead-end stub sticking out of node A — refuse it outright instead of placing then returning
            // a bogus success.
            final Direction farDir = MapgenTransform.transformDirection(conns.get(endB).direction(), rot, Mirror.NONE);
            final Direction dirB = connectorWorldDir(nodeB, b);
            if (!SocketRuleEngine.canDock(this.socketRules, this.banSameTemplate,
                    corridor.id(), nodeB.templateId, farDir, dirB, conns.get(endB), b,
                    corridor.zoneGroup(), nodeB.zone, endB, y[1])) {
                return false;
            }
            // M-4 (v0.1.49 audit): per-segment advance = the corridor's bounds FACE extent along the run
            // axis AFTER rotation (same facePlane math as dockOrigin), NOT the connector socket pitch —
            // inset sockets make the socket pitch shorter than the true face-to-face advance, which
            // mis-counts segments and leaves the chain short of node B.
            final List<AABB> corridorLocalBounds = corridor.transformedBounds(rot, Mirror.NONE);
            final int corridorLen = corridorPitch(corridor, endA, endB, rot, axisDir, corridorLocalBounds);
            // L-2 (v0.1.50 audit): count segments in BLOCK space from the two source sockets. The old
            // path.size() / (corridorLen / cellSize) double-truncated (integer cells-per-segment, then
            // integer division), under-counting segments whenever corridorLen is not a multiple of the
            // grid cell size — the chain fell short of node B and the proximity check rolled back a
            // bridge that actually fit (conservative false-negative). round(distance / pitch) is the
            // nearest whole-chain fit; the far-socket proximity check + full rollback below stay
            // authoritative, so an overshoot is still refused, never sealed across a gap.
            final PlacedNode nodeA = this.plan.nodes.get(x[0]);
            final Vec3 socketA = connectorWorldPos(nodeA, this.nodeTpls.get(x[0]), a);
            final Vec3 socketB = connectorWorldPos(nodeB, this.nodeTpls.get(y[0]), b);
            final double distanceBlocks = Math.abs(
                    vecComponent(socketB, axisDir.getAxis()) - vecComponent(socketA, axisDir.getAxis()));
            final int segments = Math.max(1, (int) Math.round(distanceBlocks / (double) corridorLen));
            // 13.9: banSameTemplate forbids adjacent segments of the same corridor template (segments > 1),
            // as well as docking the corridor directly to nodeA if nodeA uses the same template id.
            if (this.banSameTemplate) {
                if (segments > 1
                        || SocketRuleEngine.isSameTemplate(nodeA.templateId, corridor.id())
                        || SocketRuleEngine.isSameTemplate(corridor.id(), nodeB.templateId)) {
                    return false;
                }
            }
            // Refuse up front if the whole chain cannot fit the budgets (avoids a partial dead-end stub).
            if (this.growableCount + segments > this.budgets.maxRooms) {
                return false;
            }
            if (this.plan.totalBlocks + (long) segments * corridor.blockCount() > this.budgets.maxBlocks) {
                return false;
            }
            // Snapshot for rollback if a segment is rejected mid-chain (collision/quota/zone) or the far
            // socket never reaches node B (M-4). A1 (batch-2): the inter-landmark pass runs BEFORE
            // grow(), so the frontier entries pushed for chain segments must be rolled back too —
            // otherwise grow() would process indices of removed nodes.
            final int nodesBefore = this.plan.nodes.size();
            final int edgesBefore = this.plan.edges.size();
            final int growableBefore = this.growableCount;
            final int totalBefore = this.plan.totalBlocks;
            final int frontierBefore = this.frontier.size();
            // 13.7: RADIAL/AXIAL pushes append to orderedFrontier (priority is applied at poll time),
            // so the same tail-truncation rollback semantics hold for the ordered storage.
            final int orderedBefore = this.orderedFrontier.size();
            final Map<String, Integer> placedBefore = new HashMap<>(this.placedCount);
            final Map<String, Integer> zoneRoomsBefore = new HashMap<>(this.zoneRooms);
            final Map<String, Integer> zoneBlocksBefore = new HashMap<>(this.zoneBlocks);
            // 13.6 F3: snapshot the quota counters too, else a failed bridge leaks role/zone quotas.
            final Map<TemplateRole, Integer> roleBefore = new HashMap<>(this.roleCount);
            final Map<String, Map<String, Integer>> zoneTplBefore = copyNested(this.zoneTemplateCount);
            final Map<String, Map<TemplateRole, Integer>> zoneRoleBefore = copyNestedRoles(this.zoneRoleCount);
            final boolean nodeAConnBefore = this.plan.nodes.get(x[0]).connectorUsed.get(x[1]);
            final List<AABB> addedBounds = new ArrayList<>();
            // Place segments end-to-end starting at the first path cell. Face-aligned docking keeps
            // inset-connector corridors from overlapping the previous segment (same rule as grow()).
            int prevNode = x[0];
            int prevConn = x[1];
            boolean chainOk = true;
            for (int s = 0; s < segments; s++) {
                final TemplateConnector dockConn = conns.get(endA);
                final PlacedNode prevPlaced = this.plan.nodes.get(prevNode);
                final MapTemplate prevTpl = this.nodeTpls.get(prevNode);
                final TemplateConnector prevConnC = prevTpl.connectors().get(prevConn);
                final Vec3 meet = connectorWorldPos(prevPlaced, prevTpl, prevConnC);
                final BlockPos origin = dockOrigin(prevPlaced, connectorWorldDir(prevPlaced, prevConnC),
                        meet, corridor, dockConn, rot, Mirror.NONE, corridorLocalBounds);
                if (origin == null) {
                    chainOk = false;
                    break;
                }
                final int idx = addNode(corridor, origin, rot, Mirror.NONE, corridor.zoneGroup(), false, prevNode, prevConn);
                if (idx < 0) {
                    chainOk = false;
                    break;
                }
                addedBounds.addAll(this.plan.nodes.get(idx).bounds);
                this.plan.nodes.get(prevNode).connectorUsed.set(prevConn, Boolean.TRUE);
                this.plan.nodes.get(idx).connectorUsed.set(endA, Boolean.TRUE);
                this.plan.edges.add(new MapPlan.Edge(prevNode, prevConn, idx, endA, "corridor"));
                prevNode = idx;
                prevConn = endB;
            }
            // M-4 (v0.1.49 audit): the direction/type pre-check is position-independent — verify the last
            // segment's far socket actually REACHED node B's socket (<= tolerance) before sealing, so we
            // never add a bridge edge across a physical gap. A chain that fell short rolls back entirely.
            if (chainOk) {
                final PlacedNode chainLast = this.plan.nodes.get(prevNode);
                final Vec3 farSocket = connectorWorldPos(chainLast, corridor, conns.get(endB));
                final Vec3 targetSocket = connectorWorldPos(nodeB, this.nodeTpls.get(y[0]), b);
                chainOk = farSocket.distanceTo(targetSocket) <= BRIDGE_DOCK_TOLERANCE
                        && socketsTouchPhysically(chainLast, farSocket, farDir, nodeB, targetSocket, dirB);
            }
            if (!chainOk) {
                // Roll back the partial chain so no dead-end stub sticks out of node A (M-2/M-4).
                // Frontier entries pushed for the removed nodes are truncated (A1: the inter-landmark
                // pass runs before grow(), which WOULD consume them). Node A's socket is restored to
                // open so capDeadEnds() seals it; node B's socket was never marked.
                while (this.plan.nodes.size() > nodesBefore) {
                    this.plan.nodes.remove(this.plan.nodes.size() - 1);
                    this.nodeTpls.remove(this.nodeTpls.size() - 1);
                }
                while (this.plan.edges.size() > edgesBefore) {
                    this.plan.edges.remove(this.plan.edges.size() - 1);
                }
                while (this.frontier.size() > frontierBefore) {
                    this.frontier.pollLast();
                }
                while (this.orderedFrontier.size() > orderedBefore) {
                    this.orderedFrontier.remove(this.orderedFrontier.size() - 1);
                }
                this.growableCount = growableBefore;
                this.plan.totalBlocks = totalBefore;
                this.placedCount.clear();
                this.placedCount.putAll(placedBefore);
                this.zoneRooms.clear();
                this.zoneRooms.putAll(zoneRoomsBefore);
                this.zoneBlocks.clear();
                this.zoneBlocks.putAll(zoneBlocksBefore);
                // 13.6 F3: restore the quota counters (failed bridges must not leak quota).
                this.roleCount.clear();
                this.roleCount.putAll(roleBefore);
                this.zoneTemplateCount.clear();
                this.zoneTemplateCount.putAll(zoneTplBefore);
                this.zoneRoleCount.clear();
                this.zoneRoleCount.putAll(zoneRoleBefore);
                this.plan.nodes.get(x[0]).connectorUsed.set(x[1], nodeAConnBefore);
                this.grid.release(addedBounds);
                return false;
            }
            // Far socket reached node B; seal the bridge.
            final PlacedNode lastNode = this.plan.nodes.get(prevNode);
            lastNode.connectorUsed.set(endB, Boolean.TRUE);
            nodeB.connectorUsed.set(y[1], Boolean.TRUE);
            this.plan.edges.add(new MapPlan.Edge(prevNode, endB, y[0], y[1], "corridor"));
            return true;
        }

        // --- dead-end capping ---

        private static final int MAX_PRUNE_PASSES = 128;

        void capDeadEnds() {
            if (!this.banDeadEnds) {
                for (final int[] oc : openConnectors()) {
                    final PlacedNode node = this.plan.nodes.get(oc[0]);
                    final MapTemplate tpl = this.nodeTpls.get(oc[0]);
                    // S4: a DEAD_END node is intentionally closed — its open connectors get NO seal plug.
                    if (tpl.role().isTerminal()) {
                        node.connectorUsed.set(oc[1], Boolean.TRUE); // mark handled (closed by design)
                        continue;
                    }
                    final TemplateConnector c = tpl.connectors().get(oc[1]);
                    final Vec3 p = connectorWorldPos(node, tpl, c);
                    final Direction dir = connectorWorldDir(node, c);
                    final BlockPos base = BlockPos.containing(p);
                    BlockPos capPos = base;
                    // 13.9e: inset sockets (socket point recessed deeper than the boundary block on the
                    // outer face along its normal) get the cap on the outer face so it does not land
                    // inside the hull; on-face sockets (block-center on the face, depth <= 0.5) keep
                    // the legacy BlockPos.containing(p) placement byte-for-byte.
                    if (dir != null && node.hull().contains(p)) {
                        final double face = facePlane(node.bounds, dir, p);
                        if (!Double.isNaN(face)) {
                            final double along = dir.getAxis() == Direction.Axis.X ? p.x
                                    : dir.getAxis() == Direction.Axis.Y ? p.y : p.z;
                            final double depth = dir.getAxisDirection() == Direction.AxisDirection.POSITIVE
                                    ? face - along : along - face;
                            if (depth > 0.5 + TOUCH_EPSILON) {
                                capPos = capOuterBlockPos(node.bounds, p, dir);
                            }
                        }
                    }
                    this.plan.caps.add(new MapPlan.Cap(capPos, dir));
                    node.connectorUsed.set(oc[1], Boolean.TRUE); // mark handled (capped)
                }
                return;
            }
            // banDeadEnds=true: bounded leaf-pruning loop. Try closing all open sockets with
            // 1-socket terminators; if any stay open, prune a non-landmark leaf node with an
            // unresolved socket so the parent's freed socket can be closed on the next pass.
            int remaining = 0;
            for (int pass = 0; pass <= MAX_PRUNE_PASSES; pass++) {
                final List<int[]> unresolved = new ArrayList<>();
                for (final int[] oc : openConnectors()) {
                    final PlacedNode node = this.plan.nodes.get(oc[0]);
                    final MapTemplate tpl = this.nodeTpls.get(oc[0]);
                    if (tpl.role().isTerminal()) {
                        node.connectorUsed.set(oc[1], Boolean.TRUE);
                        continue;
                    }
                    final TemplateConnector c = tpl.connectors().get(oc[1]);
                    final Vec3 p = connectorWorldPos(node, tpl, c);
                    final Direction dir = connectorWorldDir(node, c);
                    if (tryCloseWithTerminator(node, tpl, c, oc[1], dir, p)) {
                        continue;
                    }
                    unresolved.add(oc);
                }
                remaining = unresolved.size();
                if (remaining == 0 || pass == MAX_PRUNE_PASSES) {
                    break;
                }
                if (!pruneOneUnresolvedLeaf(unresolved)) {
                    break;
                }
            }
            this.unresolvedOpenSockets = remaining;
        }

        private boolean pruneOneUnresolvedLeaf(final List<int[]> unresolved) {
            final int n = this.plan.nodes.size();
            final int[] degree = new int[n];
            final MapPlan.Edge[] incident = new MapPlan.Edge[n];
            for (final MapPlan.Edge e : this.plan.edges) {
                degree[e.fromNode()]++;
                incident[e.fromNode()] = e;
                degree[e.toNode()]++;
                incident[e.toNode()] = e;
            }
            int victim = -1;
            for (final int[] oc : unresolved) {
                final int idx = oc[0];
                if (!this.plan.nodes.get(idx).landmark && degree[idx] == 1) {
                    victim = idx;
                    break;
                }
            }
            if (victim < 0) {
                return false;
            }
            final PlacedNode vNode = this.plan.nodes.get(victim);
            final MapPlan.Edge edge = incident[victim];
            final int parentIdx = edge.fromNode() == victim ? edge.toNode() : edge.fromNode();
            final int parentConn = edge.fromNode() == victim ? edge.toConnector() : edge.fromConnector();
            this.plan.nodes.get(parentIdx).connectorUsed.set(parentConn, Boolean.FALSE);
            this.plan.edges.remove(edge);
            this.grid.release(vNode.bounds);
            final int count = this.placedCount.getOrDefault(vNode.templateId, 0);
            if (count <= 1) {
                this.placedCount.remove(vNode.templateId);
            } else {
                this.placedCount.put(vNode.templateId, count - 1);
            }
            // Reviewer fix (v0.1.59): a pruned leaf was added through addNode() and is non-landmark, so
            // every budget / quota counter it incremented must be rolled back too — otherwise pruned
            // leaves leak rooms, blocks and role/zone quotas for the rest of the run.
            final int blocks = Math.max(0, vNode.blockCount);
            this.plan.totalBlocks = Math.max(0, this.plan.totalBlocks - blocks);
            decMap(this.zoneBlocks, vNode.zone, blocks);
            if (vNode.role.isGrowable()) {
                this.growableCount = Math.max(0, this.growableCount - 1);
                decMap(this.zoneRooms, vNode.zone, 1);
            }
            decMap(this.roleCount, vNode.role, 1);
            decNested(this.zoneTemplateCount, vNode.zone, vNode.templateId);
            decNested(this.zoneRoleCount, vNode.zone, vNode.role);
            this.plan.nodes.remove(victim);
            this.nodeTpls.remove(victim);
            for (int i = victim; i < this.plan.nodes.size(); i++) {
                this.plan.nodes.get(i).index = i;
            }
            for (int i = 0; i < this.plan.edges.size(); i++) {
                final MapPlan.Edge e = this.plan.edges.get(i);
                final int na = e.fromNode() > victim ? e.fromNode() - 1 : e.fromNode();
                final int nb = e.toNode() > victim ? e.toNode() - 1 : e.toNode();
                if (na != e.fromNode() || nb != e.toNode()) {
                    this.plan.edges.set(i, new MapPlan.Edge(na, e.fromConnector(), nb, e.toConnector(), e.kind()));
                }
            }
            return true;
        }

        /**
         * 13.9b: when {@code banDeadEnds=true}, try closing an open socket with a compatible 1-socket
         * terminator template (including {@code DEAD_END} role). Returns true when docked and closed.
         */
        private boolean tryCloseWithTerminator(final PlacedNode node, final MapTemplate tplA,
                                               final TemplateConnector a, final int connIdx,
                                               final Direction worldDirA, final Vec3 meet) {
            final String dockZone = this.project == null ? "" : this.project.zoneAt(BlockPos.containing(meet));
            final Set<String> allowed = this.project == null || dockZone.isEmpty()
                    ? Set.of() : this.project.allowedTemplates(dockZone);
            for (final TemplateLibrary.IndexEntry entry : this.lib.entries()) {
                final MapTemplate cand = loadTpl(entry.id);
                if (cand == null || cand.connectors().size() != 1) {
                    continue;
                }
                // 1-socket terminators: any role except LANDMARK (DEAD_END, GATE, UNKNOWN, growable rooms).
                if (cand.role() == TemplateRole.LANDMARK) {
                    continue;
                }
                final int quota = cand.quota();
                if (quota > 0 && this.placedCount.getOrDefault(cand.id(), 0) >= quota) {
                    continue;
                }
                if (!allowed.isEmpty() && !allowed.contains(cand.id())) {
                    continue;
                }
                if (quotaSpent(cand, dockZone)) {
                    continue;
                }
                final TemplateConnector candConn = cand.connectors().get(0);
                final String candZone = candConn.zone().isEmpty() ? cand.zoneGroup() : candConn.zone();
                if (!SocketRuleEngine.compatibleConservative(this.socketRules, this.banSameTemplate,
                        node.templateId, cand.id(), a, candConn,
                        node.zone, candZone, connIdx, 0)) {
                    continue;
                }
                final int[] placement = findPlacement(node, tplA, a, worldDirA, meet, cand, true);
                if (placement == null) {
                    continue;
                }
                final int connBIdx = placement[0];
                final Rotation rotB = MapgenTransform.rotationFromSteps(placement[1]);
                final Mirror mirB = mirrorFromOrdinal(placement[2]);
                final BlockPos originB = new BlockPos(placement[3], placement[4], placement[5]);
                final TemplateConnector b = cand.connectors().get(connBIdx);
                final String zoneB = b.zone().isEmpty() ? cand.zoneGroup() : b.zone();
                final int newIdx = addNode(cand, originB, rotB, mirB, zoneB, false, node.index, connIdx, true);
                if (newIdx < 0) {
                    continue;
                }
                node.connectorUsed.set(connIdx, Boolean.TRUE);
                this.plan.nodes.get(newIdx).connectorUsed.set(connBIdx, Boolean.TRUE);
                this.plan.edges.add(new MapPlan.Edge(node.index, connIdx, newIdx, connBIdx, "dock"));
                return true;
            }
            return false;
        }

        // --- validation ---

        void validate() {
            final int n = this.plan.nodes.size();
            if (n == 0) {
                this.plan.connected = false;
                this.plan.validationMessage = "empty";
                return;
            }
            final List<List<Integer>> adj = new ArrayList<>(n);
            for (int i = 0; i < n; i++) {
                adj.add(new ArrayList<>());
            }
            for (final MapPlan.Edge e : this.plan.edges) {
                if (e.fromNode() >= 0 && e.fromNode() < n && e.toNode() >= 0 && e.toNode() < n) {
                    adj.get(e.fromNode()).add(e.toNode());
                    adj.get(e.toNode()).add(e.fromNode());
                }
            }
            // A1 (batch-2): flood-fill from EVERY landmark — each BFS must reach all nodes, so all
            // landmarks share ONE component and no generated node is orphaned. Deterministic order.
            final List<Integer> roots = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                if (this.plan.nodes.get(i).landmark) {
                    roots.add(i);
                }
            }
            if (roots.isEmpty()) {
                roots.add(0);
            }
            boolean allReached = true;
            int worstUnreachable = 0;
            final boolean[] seen = new boolean[n];
            final Deque<Integer> queue = new ArrayDeque<>();
            for (final int root : roots) {
                java.util.Arrays.fill(seen, false);
                queue.clear();
                queue.add(root);
                seen[root] = true;
                int visited = 1;
                while (!queue.isEmpty()) {
                    final int cur = queue.poll();
                    for (final int nb : adj.get(cur)) {
                        if (!seen[nb]) {
                            seen[nb] = true;
                            visited++;
                            queue.add(nb);
                        }
                    }
                }
                if (visited != n) {
                    allReached = false;
                    worstUnreachable = Math.max(worstUnreachable, n - visited);
                }
            }
            if (this.banDeadEnds && this.unresolvedOpenSockets > 0) {
                this.plan.connected = false;
                this.plan.validationMessage = "open_sockets:" + this.unresolvedOpenSockets;
                return;
            }
            this.plan.connected = allReached;
            this.plan.validationMessage = this.plan.connected
                    ? "ok"
                    : "disconnected:" + worstUnreachable + "_unreachable";
        }

        // --- helpers ---

        List<int[]> openConnectors() {
            final List<int[]> open = new ArrayList<>();
            for (int ni = 0; ni < this.plan.nodes.size(); ni++) {
                final PlacedNode node = this.plan.nodes.get(ni);
                for (int ci = 0; ci < node.connectorUsed.size(); ci++) {
                    if (!node.connectorUsed.get(ci)) {
                        open.add(new int[]{ni, ci});
                    }
                }
            }
            return open;
        }

        /** Exact multi-box collision against placed nodes (face-touching allowed via epsilon shrink). */
        boolean collides(final List<AABB> worldBounds, final int ignoreIndex) {
            for (int ni = 0; ni < this.plan.nodes.size(); ni++) {
                if (ni == ignoreIndex) {
                    continue;
                }
                final PlacedNode other = this.plan.nodes.get(ni);
                if (boxesIntersect(worldBounds, other.bounds)) {
                    return true;
                }
            }
            // M-5 (v0.1.49 audit): also reject growth intersecting another map's placed-node hulls
            // (coarse hull per foreign node; face-touching allowed via the same epsilon shrink).
            for (final AABB a : worldBounds) {
                final AABB as = a.deflate(TOUCH_EPSILON);
                for (final AABB b : this.foreignBounds) {
                    if (as.intersects(b.deflate(TOUCH_EPSILON))) {
                        return true;
                    }
                }
            }
            // A3 (batch-2): same-map registered landmark hulls are occupied space too — growth must
            // never bury a landmark even when it is not a plan node (template load failure, etc.).
            for (final AABB a : worldBounds) {
                final AABB as = a.deflate(TOUCH_EPSILON);
                for (final AABB b : this.sameMapLandmarkHulls) {
                    if (as.intersects(b.deflate(TOUCH_EPSILON))) {
                        return true;
                    }
                }
            }
            return false;
        }
    }

    /** Epsilon-shrunk multi-box intersection (face-touching allowed) — shared by collision checks. */
    private static boolean boxesIntersect(final List<AABB> a, final List<AABB> b) {
        for (final AABB x : a) {
            final AABB xs = x.deflate(TOUCH_EPSILON);
            for (final AABB y : b) {
                if (xs.intersects(y.deflate(TOUCH_EPSILON))) {
                    return true;
                }
            }
        }
        return false;
    }

    // ------------------------------------------------------------------
    // Variant groups (13.6 F1)
    // ------------------------------------------------------------------

    /**
     * 13.6 F1: variant eligibility — excludes verticals (STAIR/SHAFT roles) and any template carrying
     * a vertical connector type (stairwell / elevator_shaft / create_elevator_shaft). Preserves
     * connector types so the native/Create elevator auto-bind detection is unaffected by variant
     * substitution. Bridge corridors never reach the variant path (they bypass pickTemplate).
     */
    static boolean variantEligible(final MapTemplate tpl) {
        if (tpl.role().isVertical()) {
            return false;
        }
        for (final TemplateConnector c : tpl.connectors()) {
            if (ConnectorMatcher.isVerticalType(c.type())) {
                return false;
            }
        }
        return true;
    }

    /**
     * 13.6 F1: pure, deterministic (RNG-free) diagnostic listing variant-group members whose connector
     * type/zone/direction signature diverges from their group's reference (first eligible member in
     * library insertion order). Used at capture/GUI time to warn mapmakers; never affects planning.
     * Bounded to 64 entries.
     *
     * <p>M-2 (13.6 audit): pre-filtered on {@code IndexEntry.variantGroup} (the index already carries
     * it) — a library with ZERO groups costs ZERO payload loads (previously every GUI open/REFRESH
     * re-read up to 512 full NBT payloads through an 8-entry LRU). Only group members are loaded.
     */
    public static List<VariantDivergence> variantGroupDivergences(final TemplateLibrary lib) {
        final List<VariantDivergence> out = new ArrayList<>();
        final List<TemplateLibrary.IndexEntry> members = new ArrayList<>();
        for (final TemplateLibrary.IndexEntry entry : lib.entries()) {
            if (entry.variantGroup != null && !entry.variantGroup.isEmpty()) {
                members.add(entry);
            }
        }
        if (members.isEmpty()) {
            return out; // no groups anywhere -> skip every loadTemplate entirely
        }
        final Map<String, MapTemplate> groupBase = new LinkedHashMap<>();
        final List<MapTemplate> ordered = new ArrayList<>();
        for (final TemplateLibrary.IndexEntry entry : members) {
            final MapTemplate tpl = lib.loadTemplate(entry.id);
            if (tpl != null && !tpl.variantGroup().isEmpty() && variantEligible(tpl)) {
                ordered.add(tpl);
                groupBase.putIfAbsent(tpl.variantGroup(), tpl);
            }
        }
        for (final MapTemplate tpl : ordered) {
            final MapTemplate base = groupBase.get(tpl.variantGroup());
            if (base == null || base.id().equals(tpl.id())) {
                continue;
            }
            final String baseSig = connectorSignature(base);
            final String memberSig = connectorSignature(tpl);
            if (!baseSig.equals(memberSig)) {
                out.add(new VariantDivergence(tpl.id(), base.id(), memberSig, baseSig));
                if (out.size() >= 64) {
                    break;
                }
            }
        }
        return out;
    }

    /** Order-independent multiset of (type, zone, direction) triples — the variant divergence signature. */
        private static String connectorSignature(final MapTemplate tpl) {
            final List<String> triples = new ArrayList<>(tpl.connectors().size());
            for (final TemplateConnector c : tpl.connectors()) {
                triples.add(c.type() + "@" + c.zone() + ":" + c.direction().getName()
                        + (c.tag().isEmpty() ? "" : "#" + c.tag()));
            }
            Collections.sort(triples);
            return String.join(",", triples);
        }

    /** Deep copy of a zone -> (template id -> count) counter map (corridor-bridge rollback snapshot). */
    private static Map<String, Map<String, Integer>> copyNested(final Map<String, Map<String, Integer>> src) {
        final Map<String, Map<String, Integer>> out = new HashMap<>();
        for (final Map.Entry<String, Map<String, Integer>> e : src.entrySet()) {
            out.put(e.getKey(), new HashMap<>(e.getValue()));
        }
        return out;
    }

    /** Decrements a counter, clamping at 0 and dropping the key when it reaches 0 (leaf-pruning rollback). */
    private static <K> void decMap(final Map<K, Integer> map, final K key, final int amount) {
        final int next = Math.max(0, map.getOrDefault(key, 0) - amount);
        if (next == 0) {
            map.remove(key);
        } else {
            map.put(key, next);
        }
    }

    /** Decrements a nested zone -> key counter, clamping at 0 and dropping empty inner maps. */
    private static <Z, K> void decNested(final Map<Z, Map<K, Integer>> map, final Z outer, final K key) {
        final Map<K, Integer> inner = map.get(outer);
        if (inner == null) {
            return;
        }
        final int next = Math.max(0, inner.getOrDefault(key, 0) - 1);
        if (next == 0) {
            inner.remove(key);
        } else {
            inner.put(key, next);
        }
        if (inner.isEmpty()) {
            map.remove(outer);
        }
    }

    /** Deep copy of a zone -> (role -> count) counter map (corridor-bridge rollback snapshot). */
    private static Map<String, Map<TemplateRole, Integer>> copyNestedRoles(final Map<String, Map<TemplateRole, Integer>> src) {
        final Map<String, Map<TemplateRole, Integer>> out = new HashMap<>();
        for (final Map.Entry<String, Map<TemplateRole, Integer>> e : src.entrySet()) {
            out.put(e.getKey(), new HashMap<>(e.getValue()));
        }
        return out;
    }

    // ------------------------------------------------------------------
    // Static geometry helpers
    // ------------------------------------------------------------------

    /**
     * B3 (batch-2) native-elevator bind hook: true when the template participates in a NATIVE
     * FrontMine elevator shaft chain (at least one {@code elevator_shaft} connector). The placer calls
     * this after a recorded placement/clear to schedule the tick-spread elevator (re)bind job; the
     * Create variant ({@code create_elevator_shaft}) is deliberately NOT matched (guarded, later batch).
     * Pure, deterministic, consumes no RNG.
     */
    public static boolean isNativeElevatorShaft(final MapTemplate tpl) {
        if (tpl == null) {
            return false;
        }
        for (final TemplateConnector c : tpl.connectors()) {
            if (ConnectorMatcher.isNativeElevatorShaft(c.type())) {
                return true;
            }
        }
        return false;
    }

    /** Public since B3 (batch-2): the native-elevator floor derivation reuses the canonical socket math. */
    public static Direction connectorWorldDir(final PlacedNode node, final TemplateConnector c) {
        return MapgenTransform.transformDirection(c.direction(), node.rotation, node.mirror);
    }

    /** Public since B3 (batch-2): the native-elevator floor derivation reuses the canonical socket math. */
    public static Vec3 connectorWorldPos(final PlacedNode node, final MapTemplate tpl, final TemplateConnector c) {
        final BlockPos rootWorld = node.pos.offset(
                MapgenTransform.transformBlockPos(tpl.rootOffset(), node.rotation, node.mirror));
        final double[] off = socketOffset(c, node.rotation, node.mirror);
        return new Vec3(rootWorld.getX() + off[0], rootWorld.getY() + off[1], rootWorld.getZ() + off[2]);
    }

    /**
     * Socket offset from the root anchor BLOCK CORNER in placement-local space, under rotation/mirror.
     *
     * <p><b>Block-aligned socket math (v0.1.59).</b> Connector offsets are measured from the root anchor
     * <i>center</i> ({@code rootOffset + (0.5,0.5,0.5)}). The placement convention is block-aligned
     * (see {@link MapgenTransform#blockAlignedAabb}): a rotated/mirrored template's integer block
     * {@code [b, b+1)} maps to {@code [T_block(b), T_block(b)+1)}, so the block-center half-offset is
     * kept local and added AFTER the integer offset transform as a constant {@code (+0.5,+0.5,+0.5)},
     * i.e. {@code T(rel) + 0.5}. The earlier {@code T(rel + 0.5)} form transformed the half-offset
     * together with {@code rel}, which shifted every socket by {@code T_child(0.5) - T_parent(0.5)}
     * ∈ {−1,0,+1} on any horizontal axis whose basis vector is negated by mirror/rotation — the ±1
     * block docking gap/offset on rotated/mirrored children. {@link MapgenTransform#transformOffset}
     * is linear, so the socket center is exactly {@code pos + T(rootOffset) + T(rel) + 0.5} for ALL
     * rotation/mirror combos, matching the block-aligned AABB/hull math.
     */
    private static double[] socketOffset(final TemplateConnector c, final Rotation rot, final Mirror mirror) {
        final double[] t = MapgenTransform.transformOffset(c.relX(), c.relY(), c.relZ(), rot, mirror);
        return new double[]{t[0] + 0.5, t[1] + 0.5, t[2] + 0.5};
    }

    /**
     * Legacy point-coincidence dock: placement origin for {@code tpl} so its connector {@code c} socket
     * coincides with {@code meet}. Exact only when both sockets sit on their bounds faces; kept as the
     * fallback of the face-aligned overload below (and its behavior is unchanged for on-face sockets).
     */
    static BlockPos dockOrigin(final Vec3 meet, final MapTemplate tpl, final TemplateConnector c,
                               final Rotation rot, final Mirror mirror) {
        final BlockPos rootLocal = MapgenTransform.transformBlockPos(tpl.rootOffset(), rot, mirror);
        final double[] off = socketOffset(c, rot, mirror);
        final double ox = meet.x - rootLocal.getX() - off[0];
        final double oy = meet.y - rootLocal.getY() - off[1];
        final double oz = meet.z - rootLocal.getZ() - off[2];
        return new BlockPos((int) Math.round(ox), (int) Math.round(oy), (int) Math.round(oz));
    }

    /**
     * Face-aligned docking origin for {@code tpl} onto {@code parent}'s socket — tolerant to inset
     * connectors (sockets placed inside the body instead of on the bounds boundary).
     *
     * <p><b>Why.</b> Point coincidence buries the child body {@code insetParent + insetChild} blocks
     * into the parent when either socket is inset, so {@code collides()} rejects every candidate and
     * growth yields 0 edges. Aligning the bounds FACE planes instead makes the hulls touch exactly.
     *
     * <p><b>Math.</b> Let {@code axis} be the dock axis ({@code parentDir}'s axis; the child socket
     * faces {@code parentDir.getOpposite()}, enforced by {@link ConnectorMatcher#canDock}). With
     * {@code meet} = parent socket world point and {@code connLocal} = child socket point in
     * placement-local space (relative to the child origin):
     * <pre>
     *   parentFace = extreme of parent.bounds along parentDir at meet's lateral coords
     *   childFace  = extreme of localBounds along parentDir.getOpposite() at connLocal's lateral coords
     *   origin[axis]    = parentFace - childFace              (face planes touch, gap 0)
     *   origin[lateral] = meet[lateral] - connLocal[lateral]  (socket lateral alignment, as coincidence)
     * </pre>
     * This shifts the child outward by exactly the total inset depth. The dock-axis coordinate is
     * rounded OUTWARD (ceil for positive directions, floor for negative) so fractional face planes can
     * never penetrate the parent; for integer-aligned faces the gap is exactly 0. The exact
     * {@code collides()} check remains authoritative for the full multi-box hulls.
     *
     * <p>Falls back to point coincidence when the sockets are not opposite-facing, when either socket
     * lies laterally outside every bounds box, or when BOTH sockets already sit on their face planes
     * (within {@link #TOUCH_EPSILON}) — in the last case the face math reduces to coincidence anyway,
     * and returning the legacy origin keeps correctly-placed templates byte-identical.
     */
    @Nullable
    static BlockPos dockOrigin(final PlacedNode parent, final Direction parentDir, final Vec3 meet,
                               final MapTemplate tpl, final TemplateConnector c,
                               final Rotation rot, final Mirror mirror, final List<AABB> localBounds) {
        final BlockPos coincident = dockOrigin(meet, tpl, c, rot, mirror);
        if (parentDir == null || parent.bounds.isEmpty() || localBounds.isEmpty()) {
            return coincident;
        }
        final Direction childDir = MapgenTransform.transformDirection(c.direction(), rot, mirror);
        if (childDir != parentDir.getOpposite()) {
            return fallbackIfNoParentOverlap(parent, localBounds, coincident); // not a face-to-face dock
        }
        final Direction.Axis axis = parentDir.getAxis();
        final BlockPos rootLocal = MapgenTransform.transformBlockPos(tpl.rootOffset(), rot, mirror);
        final double[] off = socketOffset(c, rot, mirror);
        final Vec3 connLocal = new Vec3(rootLocal.getX() + off[0],
                rootLocal.getY() + off[1], rootLocal.getZ() + off[2]);
        final double parentFace = facePlane(parent.bounds, parentDir, meet);
        final double childFace = facePlane(localBounds, childDir, connLocal);
        if (Double.isNaN(parentFace) || Double.isNaN(childFace)) {
            return fallbackIfNoParentOverlap(parent, localBounds, coincident); // socket laterally outside the bounds
        }
        if (Math.abs(vecComponent(meet, axis) - parentFace) <= TOUCH_EPSILON
                && Math.abs(vecComponent(connLocal, axis) - childFace) <= TOUCH_EPSILON) {
            return coincident; // both sockets on their faces: behavior unchanged
        }
        // Inset socket(s): touch face planes instead of connector points. Round outward so the child
        // mouth plane never penetrates the parent (gap 0 for integer faces, < 1 block for fractional).
        final double raw = parentFace - childFace;
        final boolean positive = parentDir.getAxisDirection() == Direction.AxisDirection.POSITIVE;
        final int dockCoord = positive
                ? (int) Math.ceil(raw - TOUCH_EPSILON)
                : (int) Math.floor(raw + TOUCH_EPSILON);
        return new BlockPos(
                axis == Direction.Axis.X ? dockCoord : coincident.getX(),
                axis == Direction.Axis.Y ? dockCoord : coincident.getY(),
                axis == Direction.Axis.Z ? dockCoord : coincident.getZ());
    }

    /** Rejects a fallback coincident placement if it would overlap the parent hull. */
    @Nullable
    private static BlockPos fallbackIfNoParentOverlap(final PlacedNode parent, final List<AABB> localBounds,
                                                      final BlockPos coincident) {
        final List<AABB> worldBounds = new ArrayList<>(localBounds.size());
        for (final AABB box : localBounds) {
            worldBounds.add(box.move(coincident));
        }
        return boxesIntersect(worldBounds, parent.bounds) ? null : coincident;
    }

    /**
     * 13.9a: true when two opposite-facing sockets actually touch physically — face-plane gap along
     * the dock axis &lt;= {@link #TOUCH_EPSILON} and lateral coordinates match within
     * {@link #TOUCH_EPSILON}.
     */
    static boolean socketsTouchPhysically(final PlacedNode nodeA, final Vec3 pa, final Direction dirA,
                                          final PlacedNode nodeB, final Vec3 pb, final Direction dirB) {
        if (dirA == null || dirB == null || dirB != dirA.getOpposite()) {
            return false;
        }
        final Direction.Axis axis = dirA.getAxis();
        // Lateral coordinates must align.
        if (axis != Direction.Axis.X && Math.abs(pa.x - pb.x) > TOUCH_EPSILON) {
            return false;
        }
        if (axis != Direction.Axis.Y && Math.abs(pa.y - pb.y) > TOUCH_EPSILON) {
            return false;
        }
        if (axis != Direction.Axis.Z && Math.abs(pa.z - pb.z) > TOUCH_EPSILON) {
            return false;
        }
        // Gap along the dock axis between outer face planes (or socket points if bounds absent).
        final double faceA = nodeA.bounds.isEmpty() ? vecComponent(pa, axis) : facePlane(nodeA.bounds, dirA, pa);
        final double faceB = nodeB.bounds.isEmpty() ? vecComponent(pb, axis) : facePlane(nodeB.bounds, dirB, pb);
        if (Double.isNaN(faceA) || Double.isNaN(faceB)) {
            return false;
        }
        return Math.abs(faceA - faceB) <= TOUCH_EPSILON;
    }

    /**
     * 13.9e: computes the cap block position on the OUTER face of a socket so the plug is not placed
     * inside the node's hull.
     */
    static BlockPos capOuterBlockPos(final List<AABB> bounds, final Vec3 socketPos, final Direction dir) {
        final BlockPos base = BlockPos.containing(socketPos);
        if (dir == null || bounds.isEmpty()) {
            return base;
        }
        final double face = facePlane(bounds, dir, socketPos);
        if (Double.isNaN(face)) {
            return base;
        }
        final Direction.Axis axis = dir.getAxis();
        final boolean positive = dir.getAxisDirection() == Direction.AxisDirection.POSITIVE;
        final int coord = positive
                ? (int) Math.ceil(face - TOUCH_EPSILON)
                : (int) Math.floor(face + TOUCH_EPSILON) - 1;
        return new BlockPos(
                axis == Direction.Axis.X ? coord : base.getX(),
                axis == Direction.Axis.Y ? coord : base.getY(),
                axis == Direction.Axis.Z ? coord : base.getZ());
    }

    /**
     * Bounds-face plane along {@code dir} at {@code point}'s lateral coordinates: the outermost box
     * extreme (max for positive directions, min for negative) among the boxes whose cross-section
     * perpendicular to {@code dir} covers the point. {@code NaN} when no box covers it laterally.
     */
    private static double facePlane(final List<AABB> boxes, final Direction dir, final Vec3 point) {
        final Direction.Axis axis = dir.getAxis();
        final boolean positive = dir.getAxisDirection() == Direction.AxisDirection.POSITIVE;
        double best = Double.NaN;
        for (final AABB b : boxes) {
            if (!coversLaterally(b, axis, point)) {
                continue;
            }
            final double face = positive ? boxMax(b, axis) : boxMin(b, axis);
            if (Double.isNaN(best) || (positive ? face > best : face < best)) {
                best = face;
            }
        }
        return best;
    }

    /** True when {@code point} lies inside the box cross-section perpendicular to {@code skip} (±epsilon). */
    private static boolean coversLaterally(final AABB b, final Direction.Axis skip, final Vec3 p) {
        if (skip != Direction.Axis.X && (p.x < b.minX - TOUCH_EPSILON || p.x > b.maxX + TOUCH_EPSILON)) {
            return false;
        }
        if (skip != Direction.Axis.Y && (p.y < b.minY - TOUCH_EPSILON || p.y > b.maxY + TOUCH_EPSILON)) {
            return false;
        }
        return skip == Direction.Axis.Z || (p.z >= b.minZ - TOUCH_EPSILON && p.z <= b.maxZ + TOUCH_EPSILON);
    }

    private static double vecComponent(final Vec3 v, final Direction.Axis axis) {
        return axis == Direction.Axis.X ? v.x : axis == Direction.Axis.Y ? v.y : v.z;
    }

    private static double boxMin(final AABB b, final Direction.Axis axis) {
        return axis == Direction.Axis.X ? b.minX : axis == Direction.Axis.Y ? b.minY : b.minZ;
    }

    private static double boxMax(final AABB b, final Direction.Axis axis) {
        return axis == Direction.Axis.X ? b.maxX : axis == Direction.Axis.Y ? b.maxY : b.maxZ;
    }

    private static AABB hullOf(final List<AABB> boxes, final BlockPos fallback) {
        if (boxes.isEmpty()) {
            return new AABB(fallback);
        }
        double minX = Double.POSITIVE_INFINITY, minY = Double.POSITIVE_INFINITY, minZ = Double.POSITIVE_INFINITY;
        double maxX = Double.NEGATIVE_INFINITY, maxY = Double.NEGATIVE_INFINITY, maxZ = Double.NEGATIVE_INFINITY;
        for (final AABB b : boxes) {
            minX = Math.min(minX, b.minX);
            minY = Math.min(minY, b.minY);
            minZ = Math.min(minZ, b.minZ);
            maxX = Math.max(maxX, b.maxX);
            maxY = Math.max(maxY, b.maxY);
            maxZ = Math.max(maxZ, b.maxZ);
        }
        return new AABB(minX, minY, minZ, maxX, maxY, maxZ);
    }

    private static Mirror mirrorFromOrdinal(final int ordinal) {
        final Mirror[] values = Mirror.values();
        return ordinal >= 0 && ordinal < values.length ? values[ordinal] : Mirror.NONE;
    }

    /** Rotation aligning a corridor's {@code endA} connector (facing {@code axisDir.getOpposite()}) to the run. */
    private static Rotation rotationForAxis(final MapTemplate corridor, final int endA, final Direction axisDir) {
        final Direction local = corridor.connectors().get(endA).direction();
        final Direction target = axisDir.getOpposite();
        for (int steps = 0; steps < 4; steps++) {
            final Rotation rot = MapgenTransform.rotationFromSteps(steps);
            if (MapgenTransform.transformDirection(local, rot, Mirror.NONE) == target) {
                return rot;
            }
        }
        return Rotation.NONE;
    }

    /**
     * Per-segment advance of one corridor segment along the run axis (M-4, v0.1.49 audit): the
     * distance between the near and far bounds FACE planes at the end sockets' lateral coordinates,
     * AFTER rotation — the same {@link #facePlane} math {@link #dockOrigin} uses to stack segments
     * face-to-face. This is the true advance even for inset sockets (whose socket-to-socket pitch is
     * shorter than the body) and for X/Y/Z-long templates alike, unlike {@code size().getX()} or the
     * raw connector pitch. Falls back to the socket pitch when a socket lies laterally outside every
     * bounds box (the case where {@code dockOrigin} reverts to point coincidence).
     */
    private static int corridorPitch(final MapTemplate corridor, final int endA, final int endB,
                                     final Rotation rot, final Direction axisDir, final List<AABB> localBounds) {
        final TemplateConnector ca = corridor.connectors().get(endA);
        final TemplateConnector cb = corridor.connectors().get(endB);
        final BlockPos rootLocal = MapgenTransform.transformBlockPos(corridor.rootOffset(), rot, Mirror.NONE);
        final double[] oa = socketOffset(ca, rot, Mirror.NONE);
        final double[] ob = socketOffset(cb, rot, Mirror.NONE);
        final Vec3 nearLocal = new Vec3(rootLocal.getX() + oa[0],
                rootLocal.getY() + oa[1], rootLocal.getZ() + oa[2]);
        final Vec3 farLocal = new Vec3(rootLocal.getX() + ob[0],
                rootLocal.getY() + ob[1], rootLocal.getZ() + ob[2]);
        // Near face = extreme along the inward direction (endA faces axisDir.getOpposite()); far face =
        // extreme along the run direction. Their separation is the face-to-face advance per segment.
        final double nearFace = facePlane(localBounds, axisDir.getOpposite(), nearLocal);
        final double farFace = facePlane(localBounds, axisDir, farLocal);
        if (!Double.isNaN(nearFace) && !Double.isNaN(farFace)) {
            return Math.max(1, (int) Math.round(Math.abs(farFace - nearFace)));
        }
        // Fallback: socket pitch (dockOrigin coincides points when a socket is laterally outside bounds).
        final double d = (ob[0] - oa[0]) * axisDir.getStepX()
                + (ob[1] - oa[1]) * axisDir.getStepY()
                + (ob[2] - oa[2]) * axisDir.getStepZ();
        return Math.max(1, (int) Math.round(Math.abs(d)));
    }
}
