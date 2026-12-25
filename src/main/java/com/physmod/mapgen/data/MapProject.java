package com.physmod.mapgen.data;

import com.physmod.elevator.ElevatorBind;
import com.physmod.mapgen.model.LandmarkRecord;
import com.physmod.mapgen.model.LayoutMode;
import com.physmod.mapgen.model.MapPlan;
import com.physmod.mapgen.model.MapTemplate;
import com.physmod.mapgen.model.MapgenBudgets;
import com.physmod.mapgen.model.PlacedNode;
import com.physmod.mapgen.model.TemplateRole;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.phys.AABB;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * One independent generated map ("location", multi-map projects): its OWN registered landmarks,
 * placed-node registry, last computed {@link MapPlan}, persisted budget overrides and coordinate
 * zone authoring (A2, batch-2: multi-box region volumes + per-zone template whitelist/weights).
 * Server-thread only; owned by {@link MapgenSavedData} which keys projects by map id and tracks the
 * per-dimension active map. Caps are per-project.
 */
public final class MapProject {

    public static final int MAX_LANDMARKS = 64;
    public static final int MAX_PLACED_NODES = 4096;
    /** Cap of recorded dead-end seal positions (S3); oldest evicted FIFO beyond it. */
    public static final int MAX_SEALS = 8192;
    /** A2 (batch-2): max coordinate zones per map. */
    public static final int MAX_ZONES = 32;
    /** A2 (batch-2): max AABB boxes per zone (multi-box region volumes). */
    public static final int MAX_ZONE_BOXES = 64;
    /** A2 (batch-2): max span of a single zone box per axis (blocks). */
    public static final int MAX_ZONE_AXIS = 1024;
    /** A2 (batch-2): max whitelisted template ids per zone. */
    public static final int MAX_ZONE_ALLOWED = 512;
    /** B3 (batch-2): max native-elevator bindings per map. */
    public static final int MAX_ELEVATORS = 256;
    /** 13.6 F3: max total zone-template quota entries per map (bounds persistence + wire). */
    public static final int MAX_QUOTA_ENTRIES = 4096;
    /** Containment tolerance for hull-in-zone-box tests (face-touching counts as inside). */
    private static final double ZONE_EPS = 1.0e-6;

    private final Map<String, LandmarkRecord> landmarks = new LinkedHashMap<>();
    private final List<PlacedNode> placedNodes = new ArrayList<>();
    /**
     * S3: world positions of dead-end seal plugs (STONE_BRICKS) this map's {@code CapJob} actually wrote.
     * Seals are NOT part of any template palette, so the placed-node clear reconstruction never sees them;
     * recording them here lets {@code clear}/{@code regen} remove the plugs too. Value-deduped, capped.
     */
    private final List<BlockPos> seals = new ArrayList<>();
    /**
     * A2 (batch-2): coordinate-defined zone region volumes — multi-box AABB list per zone id
     * (world-space, insertion-ordered). {@link #zoneAt(BlockPos)} resolves a position to its zone with
     * smallest-total-volume-wins overlap priority (ties: lexicographic zone name). Legacy saves have no
     * zones -> empty map -> resolver returns "" and the planner keeps declared connector/template zones.
     */
    private final Map<String, List<AABB>> zoneVolumes = new LinkedHashMap<>();
    /**
     * A2 (batch-2): per-zone template whitelist. Empty/absent set = ALL templates allowed; a non-empty
     * set restricts {@code pickTemplate} candidates docking inside that zone. {@code zone allow <zone> *}
     * clears the set.
     */
    private final Map<String, Set<String>> zoneAllowed = new LinkedHashMap<>();
    /** A2 (batch-2): per-zone template weight overrides (zone -> template id -> weight). */
    private final Map<String, Map<String, Double>> zoneWeights = new LinkedHashMap<>();
    /**
     * 13.6 F2: per-map GLOBAL template weight overrides (template id -> weight). Precedence is
     * REPLACEMENT: zone override &gt; this per-map override &gt; {@code template.weight()}. An override
     * of {@code 0.0} EXCLUDES the candidate (overrides only — the base weight keeps the legacy
     * {@code 0.0001} clamp). Negative weight removes the override. Empty = no overrides (legacy
     * byte-identical plans). Insertion-ordered; persisted omitted-when-empty.
     */
    private final Map<String, Double> globalWeights = new LinkedHashMap<>();
    /**
     * 13.6 F3: global per-role generation quotas (role -> max count; 0/absent = unlimited). Enforced
     * in {@code pickTemplate} before the roulette AND re-checked authoritatively in {@code addNode}
     * (covers corridor-bridge segments). Landmarks are exempt. AND-ed with the existing budgets.
     */
    private final Map<TemplateRole, Integer> roleQuotas = new LinkedHashMap<>();
    /** 13.6 F3: per-zone per-template quotas (zone -> template id -> max count; 0/absent = unlimited). */
    private final Map<String, Map<String, Integer>> zoneTemplateQuotas = new LinkedHashMap<>();
    /** 13.6 F3: per-zone per-role quotas (zone -> role -> max count; 0/absent = unlimited). */
    private final Map<String, Map<TemplateRole, Integer>> zoneRoleQuotas = new LinkedHashMap<>();
    /**
     * 13.7: per-map growth layout mode. {@link LayoutMode#DEFAULT} reproduces legacy FIFO growth
     * BYTE-IDENTICALLY (zero extra RNG draws / reordering); RADIAL/AXIAL reorder the growth frontier
     * deterministically (RNG-free). Persisted omit-when-DEFAULT, absent-safe (legacy loads → DEFAULT).
     */
    private LayoutMode layoutMode = LayoutMode.DEFAULT;
    /**
     * 13.7: when true, terminal {@code DEAD_END} templates are never picked during growth (excluded in
     * {@code MapPlanner.candidateWeight}); landmarks are exempt and bridges/loops are unaffected.
     * Default false = legacy behavior (byte-identical plans). Persisted omit-when-false, absent-safe.
     */
    private boolean banDeadEnds;
    /**
     * 13.7: per-zone class labels (zone id -> class label, both {@code MapTemplate.sanitizeId} charset).
     * Authoring metadata for the generation GUI (zone grouping/typing); does NOT affect planning.
     * Keys count toward {@link #MAX_ZONES} like other rule-only zones. Empty class removes the entry.
     * Persisted omit-when-empty, absent-safe (legacy loads → empty).
     */
    private final Map<String, String> zoneClasses = new LinkedHashMap<>();
    /**
     * 13.9: per-map socket docking rules (cap {@link com.physmod.mapgen.model.SocketRuleSet#MAX_RULES}).
     * Persisted omit-when-empty, absent-safe. {@code LOCAL}/{@code GATE} rules never create zones.
     */
    private com.physmod.mapgen.model.SocketRuleSet socketRules = new com.physmod.mapgen.model.SocketRuleSet();
    /**
     * 13.9: opt-in per-map flag forbidding adjacent docked pairs with identical template id
     * (regardless of rotation/mirror/tags/rules). Default false = legacy. Persisted omit-when-false.
     */
    private boolean banSameTemplate;
    /**
     * B3 (batch-2): native-elevator bindings (controller position + shaft column + floor list + call
     * points), insertion-ordered. Lets regen/clear remove the fixtures of regenerated shafts and lets
     * the elevator commands address user-built shafts. Legacy saves have no elevators -> empty list.
     */
    private final List<ElevatorBind> elevators = new ArrayList<>();
    @Nullable
    private MapPlan lastPlan;
    private MapgenBudgets budgets = new MapgenBudgets();
    /** True only when budgets were explicitly persisted via {@link #setBudgets}; otherwise the live SERVER config wins. */
    private boolean budgetsExplicit;

    // ------------------------------------------------------------------
    // Landmarks
    // ------------------------------------------------------------------

    public boolean addLandmark(final LandmarkRecord rec) {
        if (rec == null || rec.name().isEmpty()) {
            return false;
        }
        if (!this.landmarks.containsKey(rec.name()) && this.landmarks.size() >= MAX_LANDMARKS) {
            return false;
        }
        this.landmarks.put(rec.name(), rec);
        return true;
    }

    @Nullable
    public LandmarkRecord removeLandmark(final String name) {
        return this.landmarks.remove(name);
    }

    public Collection<LandmarkRecord> landmarks() {
        return Collections.unmodifiableCollection(this.landmarks.values());
    }

    // ------------------------------------------------------------------
    // Plan + placed-node registry
    // ------------------------------------------------------------------

    public void setLastPlan(@Nullable final MapPlan plan) {
        this.lastPlan = plan;
    }

    @Nullable
    public MapPlan lastPlan() {
        return this.lastPlan;
    }

    public boolean addPlacedNode(final PlacedNode node) {
        if (node == null || this.placedNodes.size() >= MAX_PLACED_NODES) {
            return false;
        }
        this.placedNodes.add(node);
        return true;
    }

    public List<PlacedNode> placedNodes() {
        return Collections.unmodifiableList(this.placedNodes);
    }

    /**
     * Removes exactly the given node records (matched by object identity) after their blocks/entities
     * were cleared. Identity matching ensures a clear job only deregisters the nodes it actually
     * processed — never records added concurrently by a later place/regen (H-1). Landmarks are never
     * passed here, so they are always preserved.
     */
    public int removePlacedNodes(final Collection<PlacedNode> processed) {
        if (processed == null || processed.isEmpty()) {
            return 0;
        }
        final Set<PlacedNode> identities = Collections.newSetFromMap(new IdentityHashMap<>());
        identities.addAll(processed);
        int removed = 0;
        final var it = this.placedNodes.iterator();
        while (it.hasNext()) {
            if (identities.contains(it.next())) {
                it.remove();
                removed++;
            }
        }
        return removed;
    }

    public void clearAllPlacedNodes() {
        this.placedNodes.clear();
    }

    // ------------------------------------------------------------------
    // Dead-end seal registry (S3)
    // ------------------------------------------------------------------

    /** Records seal plug positions actually written by a CapJob (value-deduped, capped FIFO). */
    public void addSeals(final Collection<BlockPos> positions) {
        if (positions == null || positions.isEmpty()) {
            return;
        }
        for (final BlockPos p : positions) {
            if (p == null || this.seals.contains(p)) {
                continue;
            }
            this.seals.add(p.immutable());
            if (this.seals.size() > MAX_SEALS) {
                this.seals.remove(0);
            }
        }
    }

    /** Removes exactly the given seal positions (by value) after they were cleared. */
    public int removeSeals(final Collection<BlockPos> positions) {
        if (positions == null || positions.isEmpty()) {
            return 0;
        }
        int removed = 0;
        final var it = this.seals.iterator();
        while (it.hasNext()) {
            if (positions.contains(it.next())) {
                it.remove();
                removed++;
            }
        }
        return removed;
    }

    public List<BlockPos> seals() {
        return Collections.unmodifiableList(this.seals);
    }

    // ------------------------------------------------------------------
    // Native elevator registry (B3, batch-2)
    // ------------------------------------------------------------------

    public List<ElevatorBind> elevators() {
        return Collections.unmodifiableList(this.elevators);
    }

    /**
     * Upserts a bind by controller position OR shaft column (a re-bind whose base floor moved replaces
     * the old record in place, keeping insertion order). Returns true when the registry changed;
     * false when the persisted state is identical (idempotent re-bind — no dirty flag) or the cap is
     * reached for a NEW bind.
     */
    public boolean upsertElevator(final ElevatorBind bind) {
        if (bind == null) {
            return false;
        }
        for (int i = 0; i < this.elevators.size(); i++) {
            final ElevatorBind existing = this.elevators.get(i);
            if (existing.controllerPos().equals(bind.controllerPos()) || existing.column().equals(bind.column())) {
                if (existing.sameState(bind)) {
                    return false;
                }
                this.elevators.set(i, bind);
                return true;
            }
        }
        if (this.elevators.size() >= MAX_ELEVATORS) {
            return false;
        }
        this.elevators.add(bind);
        return true;
    }

    /** Removes exactly the given bind records (object identity, H-1 semantics — never a wholesale wipe). */
    public int removeElevators(final Collection<ElevatorBind> binds) {
        if (binds == null || binds.isEmpty()) {
            return 0;
        }
        final Set<ElevatorBind> identities = Collections.newSetFromMap(new IdentityHashMap<>());
        identities.addAll(binds);
        int removed = 0;
        final var it = this.elevators.iterator();
        while (it.hasNext()) {
            if (identities.contains(it.next())) {
                it.remove();
                removed++;
            }
        }
        return removed;
    }

    // ------------------------------------------------------------------
    // Coordinate zones (A2, batch-2)
    // ------------------------------------------------------------------

    /**
     * Adds a world-space box to a zone's region volume (creating the zone when new). Zone ids use the
     * template-id charset. Returns false on invalid id/box, per-zone box cap or map zone cap
     * (13.6 audit M-1: the cap counts ALL zones — volumes OR rules — so the snapshot can never
     * exceed the wire bound).
     */
    public boolean addZoneBox(final String zone, final AABB box) {
        final String id = MapTemplate.sanitizeId(zone);
        if (id.isEmpty() || !isValidZoneBox(box)) {
            return false;
        }
        if (newZoneBeyondCap(id)) {
            return false;
        }
        final List<AABB> boxes = this.zoneVolumes.computeIfAbsent(id, k -> new ArrayList<>());
        if (boxes.size() >= MAX_ZONE_BOXES) {
            return false;
        }
        boxes.add(box);
        return true;
    }

    /**
     * Removes a zone box by index, or the WHOLE zone (volumes + whitelist + weights) when
     * {@code index < 0}. Returns false when the zone/box is unknown.
     */
    public boolean removeZone(final String zone, final int index) {
        final String id = MapTemplate.sanitizeId(zone);
        if (id.isEmpty()) {
            return false;
        }
        if (index < 0) {
            final boolean removed = this.zoneVolumes.remove(id) != null;
            // 13.6 F3: a whole-zone removal also drops its template/role quotas (consistent with
            // whitelist/weights). Legacy maps without quotas behave exactly as before.
            final boolean rules = this.zoneAllowed.remove(id) != null | this.zoneWeights.remove(id) != null
                    | this.zoneTemplateQuotas.remove(id) != null | this.zoneRoleQuotas.remove(id) != null
                    | this.zoneClasses.remove(id) != null | this.socketRules.onZoneRemoved(id) > 0;
            return removed || rules;
        }
        final List<AABB> boxes = this.zoneVolumes.get(id);
        if (boxes == null || index >= boxes.size()) {
            return false;
        }
        boxes.remove(index);
        return true;
    }

    /** Read-only box list of a zone (empty when unknown). */
    public List<AABB> zoneBoxes(final String zone) {
        final List<AABB> boxes = this.zoneVolumes.get(MapTemplate.sanitizeId(zone));
        return boxes == null ? List.of() : Collections.unmodifiableList(boxes);
    }

    /** Read-only zone volumes view (insertion order). */
    public Map<String, List<AABB>> zoneVolumes() {
        return Collections.unmodifiableMap(this.zoneVolumes);
    }

    /** All zone ids with volumes OR rules (whitelist/weights/quotas/classes), deterministic order. */
    public Set<String> zones() {
        final Set<String> out = new LinkedHashSet<>(this.zoneVolumes.keySet());
        out.addAll(this.zoneAllowed.keySet());
        out.addAll(this.zoneWeights.keySet());
        out.addAll(this.zoneTemplateQuotas.keySet());
        out.addAll(this.zoneRoleQuotas.keySet());
        out.addAll(this.zoneClasses.keySet());
        return Collections.unmodifiableSet(out);
    }

    /**
     * 13.6 audit M-1: true when {@code id} is a NEW zone and the map already holds {@link #MAX_ZONES}
     * zones (volumes OR rules). Every zone-creating path consults this so rule-only zones
     * (whitelist/weights/quotas) are capped exactly like volume zones — the generation-GUI snapshot
     * iterates {@link #zones()} and the client decoder rejects more than MAX_ZONES entries.
     */
    private boolean newZoneBeyondCap(final String id) {
        final Set<String> all = zones();
        return !all.contains(id) && all.size() >= MAX_ZONES;
    }

    /**
     * Deterministic coordinate-zone resolver: the zone whose region volume contains the block CENTER
     * of {@code pos}. Overlap priority: smallest TOTAL box volume wins; exact ties resolve by
     * lexicographic zone name. Returns "" when no zone contains the position (legacy-absent-safe).
     */
    public String zoneAt(final BlockPos pos) {
        final double px = pos.getX() + 0.5, py = pos.getY() + 0.5, pz = pos.getZ() + 0.5;
        String best = "";
        double bestVol = Double.MAX_VALUE;
        for (final Map.Entry<String, List<AABB>> e : this.zoneVolumes.entrySet()) {
            double vol = 0.0;
            boolean contains = false;
            for (final AABB b : e.getValue()) {
                vol += (b.maxX - b.minX) * (b.maxY - b.minY) * (b.maxZ - b.minZ);
                if (b.contains(px, py, pz)) {
                    contains = true;
                }
            }
            if (contains && (vol < bestVol - ZONE_EPS
                    || (Math.abs(vol - bestVol) <= ZONE_EPS && (best.isEmpty() || e.getKey().compareTo(best) < 0)))) {
                best = e.getKey();
                bestVol = vol;
            }
        }
        return best;
    }

    /**
     * Zone for a node HULL: the zone with a single box fully containing the hull (face-touching
     * tolerated). Same smallest-volume-wins / name-tie priority as {@link #zoneAt}. Returns "" when
     * no zone fully contains the hull — the caller keeps the declared connector/template zone.
     */
    public String zoneForHull(final AABB hull) {
        String best = "";
        double bestVol = Double.MAX_VALUE;
        for (final Map.Entry<String, List<AABB>> e : this.zoneVolumes.entrySet()) {
            double vol = 0.0;
            boolean contains = false;
            for (final AABB b : e.getValue()) {
                vol += (b.maxX - b.minX) * (b.maxY - b.minY) * (b.maxZ - b.minZ);
                if (b.minX - ZONE_EPS <= hull.minX && b.minY - ZONE_EPS <= hull.minY && b.minZ - ZONE_EPS <= hull.minZ
                        && b.maxX + ZONE_EPS >= hull.maxX && b.maxY + ZONE_EPS >= hull.maxY && b.maxZ + ZONE_EPS >= hull.maxZ) {
                    contains = true;
                }
            }
            if (contains && (vol < bestVol - ZONE_EPS
                    || (Math.abs(vol - bestVol) <= ZONE_EPS && (best.isEmpty() || e.getKey().compareTo(best) < 0)))) {
                best = e.getKey();
                bestVol = vol;
            }
        }
        return best;
    }

    /**
     * Whitelists a template for a zone ({@code *} clears the whitelist = allow all). Returns false on
     * invalid ids, the whitelist cap or the map zone cap (M-1). A zone without volumes may still carry
     * rules (inert until volumes exist).
     */
    public boolean allowTemplate(final String zone, final String templateId) {
        final String id = MapTemplate.sanitizeId(zone);
        if (id.isEmpty()) {
            return false;
        }
        if ("*".equals(templateId)) {
            this.zoneAllowed.remove(id);
            return true;
        }
        final String tpl = MapTemplate.sanitizeId(templateId);
        if (tpl.isEmpty() || newZoneBeyondCap(id)) {
            return false;
        }
        final Set<String> allowed = this.zoneAllowed.computeIfAbsent(id, k -> new LinkedHashSet<>());
        if (!allowed.contains(tpl) && allowed.size() >= MAX_ZONE_ALLOWED) {
            return false;
        }
        allowed.add(tpl);
        return true;
    }

    /** Read-only whitelist of a zone; EMPTY means all templates are allowed. */
    public Set<String> allowedTemplates(final String zone) {
        final Set<String> allowed = this.zoneAllowed.get(MapTemplate.sanitizeId(zone));
        return allowed == null ? Set.of() : Collections.unmodifiableSet(allowed);
    }

    /**
     * Sets (weight &gt;= 0) or removes (weight &lt; 0) a per-zone template weight override.
     * Returns false on the map zone cap (M-1) when creating a NEW zone.
     */
    public boolean setZoneWeight(final String zone, final String templateId, final double weight) {
        final String id = MapTemplate.sanitizeId(zone);
        final String tpl = MapTemplate.sanitizeId(templateId);
        if (id.isEmpty() || tpl.isEmpty() || !Double.isFinite(weight)) {
            return false;
        }
        if (weight < 0.0) {
            final Map<String, Double> weights = this.zoneWeights.get(id);
            if (weights != null) {
                weights.remove(tpl);
                if (weights.isEmpty()) {
                    this.zoneWeights.remove(id);
                }
            }
            return true;
        }
        if (newZoneBeyondCap(id)) {
            return false;
        }
        this.zoneWeights.computeIfAbsent(id, k -> new LinkedHashMap<>()).put(tpl, weight);
        return true;
    }

    /** Weight override for a template in a zone, or null when none is set. */
    @Nullable
    public Double zoneWeight(final String zone, final String templateId) {
        final Map<String, Double> weights = this.zoneWeights.get(MapTemplate.sanitizeId(zone));
        return weights == null ? null : weights.get(MapTemplate.sanitizeId(templateId));
    }

    /** Read-only weight overrides of a zone. */
    public Map<String, Double> zoneWeights(final String zone) {
        final Map<String, Double> weights = this.zoneWeights.get(MapTemplate.sanitizeId(zone));
        return weights == null ? Map.of() : Collections.unmodifiableMap(weights);
    }

    // ------------------------------------------------------------------
    // Per-map global weight overrides (13.6 F2)
    // ------------------------------------------------------------------

    /**
     * Sets (weight &gt;= 0) or removes (weight &lt; 0) a per-map GLOBAL template weight override.
     * Precedence: zone override &gt; this &gt; {@code template.weight()}; an override of {@code 0.0}
     * excludes the candidate. Mirrors {@link #setZoneWeight} semantics (finite check, negative removes).
     */
    public boolean setGlobalWeight(final String templateId, final double weight) {
        final String tpl = MapTemplate.sanitizeId(templateId);
        if (tpl.isEmpty() || !Double.isFinite(weight)) {
            return false;
        }
        if (weight < 0.0) {
            this.globalWeights.remove(tpl);
            return true;
        }
        this.globalWeights.put(tpl, weight);
        return true;
    }

    /** Per-map global weight override for a template, or null when none is set. */
    @Nullable
    public Double globalWeight(final String templateId) {
        return this.globalWeights.get(MapTemplate.sanitizeId(templateId));
    }

    /** Read-only per-map global weight overrides (insertion order). */
    public Map<String, Double> globalWeights() {
        return Collections.unmodifiableMap(this.globalWeights);
    }

    // ------------------------------------------------------------------
    // Generation quotas (13.6 F3) — 0/absent = unlimited; landmarks exempt
    // ------------------------------------------------------------------

    /** Sets (quota &gt; 0) or removes (quota &lt;= 0) a global per-role quota. */
    public boolean setRoleQuota(final TemplateRole role, final int quota) {
        if (role == null) {
            return false;
        }
        if (quota <= 0) {
            this.roleQuotas.remove(role);
            return true;
        }
        this.roleQuotas.put(role, quota);
        return true;
    }

    /** Global per-role quota (0 = unlimited). */
    public int roleQuota(final TemplateRole role) {
        final Integer q = role == null ? null : this.roleQuotas.get(role);
        return q == null ? 0 : q;
    }

    /** Read-only global per-role quotas. */
    public Map<TemplateRole, Integer> roleQuotas() {
        return Collections.unmodifiableMap(this.roleQuotas);
    }

    /**
     * Sets (quota &gt; 0) or removes (quota &lt;= 0) a per-zone per-template quota. Returns false on
     * the map zone cap (M-1) or the total quota-entry cap.
     */
    public boolean setZoneTemplateQuota(final String zone, final String templateId, final int quota) {
        final String id = MapTemplate.sanitizeId(zone);
        final String tpl = MapTemplate.sanitizeId(templateId);
        if (id.isEmpty() || tpl.isEmpty()) {
            return false;
        }
        if (quota <= 0) {
            final Map<String, Integer> quotas = this.zoneTemplateQuotas.get(id);
            if (quotas != null) {
                quotas.remove(tpl);
                if (quotas.isEmpty()) {
                    this.zoneTemplateQuotas.remove(id);
                }
            }
            return true;
        }
        if (newZoneBeyondCap(id)) {
            return false;
        }
        final Map<String, Integer> quotas = this.zoneTemplateQuotas.computeIfAbsent(id, k -> new LinkedHashMap<>());
        if (!quotas.containsKey(tpl) && countZoneTemplateQuotaEntries() >= MAX_QUOTA_ENTRIES) {
            if (quotas.isEmpty()) {
                this.zoneTemplateQuotas.remove(id); // no phantom zone left behind by a rejected entry
            }
            return false;
        }
        quotas.put(tpl, quota);
        return true;
    }

    /** Per-zone per-template quota (0 = unlimited). */
    public int zoneTemplateQuota(final String zone, final String templateId) {
        final Map<String, Integer> quotas = this.zoneTemplateQuotas.get(MapTemplate.sanitizeId(zone));
        final Integer q = quotas == null ? null : quotas.get(MapTemplate.sanitizeId(templateId));
        return q == null ? 0 : q;
    }

    /** Read-only per-zone per-template quotas. */
    public Map<String, Integer> zoneTemplateQuotas(final String zone) {
        final Map<String, Integer> quotas = this.zoneTemplateQuotas.get(MapTemplate.sanitizeId(zone));
        return quotas == null ? Map.of() : Collections.unmodifiableMap(quotas);
    }

    /** Read-only view of ALL per-zone per-template quotas (zone -> template -> quota). */
    public Map<String, Map<String, Integer>> zoneTemplateQuotas() {
        return Collections.unmodifiableMap(this.zoneTemplateQuotas);
    }

    private int countZoneTemplateQuotaEntries() {
        int n = 0;
        for (final Map<String, Integer> m : this.zoneTemplateQuotas.values()) {
            n += m.size();
        }
        return n;
    }

    /**
     * Sets (quota &gt; 0) or removes (quota &lt;= 0) a per-zone per-role quota. Returns false on the
     * map zone cap (M-1) when creating a NEW zone.
     */
    public boolean setZoneRoleQuota(final String zone, final TemplateRole role, final int quota) {
        final String id = MapTemplate.sanitizeId(zone);
        if (id.isEmpty() || role == null) {
            return false;
        }
        if (quota <= 0) {
            final Map<TemplateRole, Integer> quotas = this.zoneRoleQuotas.get(id);
            if (quotas != null) {
                quotas.remove(role);
                if (quotas.isEmpty()) {
                    this.zoneRoleQuotas.remove(id);
                }
            }
            return true;
        }
        if (newZoneBeyondCap(id)) {
            return false;
        }
        this.zoneRoleQuotas.computeIfAbsent(id, k -> new LinkedHashMap<>()).put(role, quota);
        return true;
    }

    /** Per-zone per-role quota (0 = unlimited). */
    public int zoneRoleQuota(final String zone, final TemplateRole role) {
        final Map<TemplateRole, Integer> quotas = this.zoneRoleQuotas.get(MapTemplate.sanitizeId(zone));
        final Integer q = quotas == null || role == null ? null : quotas.get(role);
        return q == null ? 0 : q;
    }

    /** Read-only per-zone per-role quotas. */
    public Map<TemplateRole, Integer> zoneRoleQuotas(final String zone) {
        final Map<TemplateRole, Integer> quotas = this.zoneRoleQuotas.get(MapTemplate.sanitizeId(zone));
        return quotas == null ? Map.of() : Collections.unmodifiableMap(quotas);
    }

    /** Read-only view of ALL per-zone per-role quotas (zone -> role -> quota). */
    public Map<String, Map<TemplateRole, Integer>> zoneRoleQuotas() {
        return Collections.unmodifiableMap(this.zoneRoleQuotas);
    }

    // ------------------------------------------------------------------
    // 13.7: layout mode / dead-end ban / zone classes
    // ------------------------------------------------------------------

    /** Growth layout mode (never null; legacy maps are {@link LayoutMode#DEFAULT} = byte-identical). */
    public LayoutMode layoutMode() {
        return this.layoutMode;
    }

    /** Sets the layout mode; null sanitizes to {@link LayoutMode#DEFAULT}. */
    public void setLayoutMode(@Nullable final LayoutMode mode) {
        this.layoutMode = mode == null ? LayoutMode.DEFAULT : mode;
    }

    /** True when terminal DEAD_END templates are excluded from growth picks (landmarks exempt). */
    public boolean banDeadEnds() {
        return this.banDeadEnds;
    }

    public void setBanDeadEnds(final boolean ban) {
        this.banDeadEnds = ban;
    }

    /** Class label of a zone ("" when unset). */
    public String zoneClass(final String zone) {
        final String cls = this.zoneClasses.get(MapTemplate.sanitizeId(zone));
        return cls == null ? "" : cls;
    }

    /**
     * Sets (non-empty) or removes (empty) a zone class label. Both ids go through
     * {@code MapTemplate.sanitizeId}. Returns false on an invalid zone id or the map zone cap (M-1)
     * when creating a NEW rule-only zone; removal always succeeds.
     */
    public boolean setZoneClass(final String zone, @Nullable final String cls) {
        final String id = MapTemplate.sanitizeId(zone);
        if (id.isEmpty()) {
            return false;
        }
        final String value = MapTemplate.sanitizeId(cls);
        if (value.isEmpty()) {
            this.zoneClasses.remove(id);
            return true;
        }
        if (newZoneBeyondCap(id)) {
            return false;
        }
        this.zoneClasses.put(id, value);
        return true;
    }

    /** Read-only view of ALL zone class labels (zone -> class). */
    public Map<String, String> zoneClasses() {
        return Collections.unmodifiableMap(this.zoneClasses);
    }

    private static boolean isValidZoneBox(final AABB b) {
        return b != null
                && Double.isFinite(b.minX) && Double.isFinite(b.minY) && Double.isFinite(b.minZ)
                && Double.isFinite(b.maxX) && Double.isFinite(b.maxY) && Double.isFinite(b.maxZ)
                && b.maxX > b.minX && b.maxY > b.minY && b.maxZ > b.minZ
                && b.maxX - b.minX <= MAX_ZONE_AXIS && b.maxY - b.minY <= MAX_ZONE_AXIS && b.maxZ - b.minZ <= MAX_ZONE_AXIS;
    }

    // ------------------------------------------------------------------
    // Budgets
    // ------------------------------------------------------------------

    public MapgenBudgets budgets() {
        return this.budgets;
    }

    /** True when budgets were explicitly set (persisted override); otherwise the live SERVER config is authoritative. */
    public boolean hasExplicitBudgets() {
        return this.budgetsExplicit;
    }

    public void setBudgets(final MapgenBudgets budgets) {
        this.budgets = budgets == null ? new MapgenBudgets() : budgets;
        this.budgetsExplicit = true;
    }

    // ------------------------------------------------------------------
    // Persistence
    // ------------------------------------------------------------------

    public CompoundTag toTag() {
        final CompoundTag tag = new CompoundTag();
        final ListTag lm = new ListTag();
        for (final LandmarkRecord rec : this.landmarks.values()) {
            lm.add(rec.toTag());
        }
        tag.put("Landmarks", lm);
        final ListTag placed = new ListTag();
        for (final PlacedNode node : this.placedNodes) {
            placed.add(node.toTag());
        }
        tag.put("PlacedNodes", placed);
        final ListTag sealTag = new ListTag();
        for (final BlockPos p : this.seals) {
            final CompoundTag st = new CompoundTag();
            st.putInt("X", p.getX());
            st.putInt("Y", p.getY());
            st.putInt("Z", p.getZ());
            sealTag.add(st);
        }
        tag.put("Seals", sealTag);
        // B3 (batch-2): native-elevator bindings (omitted when empty — legacy byte-compatible).
        if (!this.elevators.isEmpty()) {
            final ListTag el = new ListTag();
            for (final ElevatorBind b : this.elevators) {
                el.add(b.toTag());
            }
            tag.put("Elevators", el);
        }
        if (this.lastPlan != null) {
            tag.put("LastPlan", this.lastPlan.toTag());
        }
        tag.put("Budgets", this.budgets.toTag());
        tag.putBoolean("BudgetsExplicit", this.budgetsExplicit);
        // A2 (batch-2): coordinate zone volumes + per-zone whitelist/weights (omitted when empty so
        // legacy saves stay byte-compatible; fromTag is absent-safe).
        if (!this.zoneVolumes.isEmpty()) {
            final ListTag zv = new ListTag();
            for (final Map.Entry<String, List<AABB>> e : this.zoneVolumes.entrySet()) {
                final CompoundTag zt = new CompoundTag();
                zt.putString("Zone", e.getKey());
                final ListTag boxes = new ListTag();
                for (final AABB b : e.getValue()) {
                    boxes.add(boxTag(b));
                }
                zt.put("Boxes", boxes);
                zv.add(zt);
            }
            tag.put("ZoneVolumes", zv);
        }
        if (!this.zoneAllowed.isEmpty()) {
            final ListTag za = new ListTag();
            for (final Map.Entry<String, Set<String>> e : this.zoneAllowed.entrySet()) {
                final CompoundTag zt = new CompoundTag();
                zt.putString("Zone", e.getKey());
                final ListTag tpls = new ListTag();
                for (final String tpl : e.getValue()) {
                    tpls.add(StringTag.valueOf(tpl));
                }
                zt.put("Templates", tpls);
                za.add(zt);
            }
            tag.put("ZoneAllowed", za);
        }
        if (!this.zoneWeights.isEmpty()) {
            final ListTag zw = new ListTag();
            for (final Map.Entry<String, Map<String, Double>> e : this.zoneWeights.entrySet()) {
                final CompoundTag zt = new CompoundTag();
                zt.putString("Zone", e.getKey());
                final ListTag entries = new ListTag();
                for (final Map.Entry<String, Double> w : e.getValue().entrySet()) {
                    final CompoundTag wt = new CompoundTag();
                    wt.putString("Template", w.getKey());
                    wt.putDouble("Weight", w.getValue());
                    entries.add(wt);
                }
                zt.put("Entries", entries);
                zw.add(zt);
            }
            tag.put("ZoneWeights", zw);
        }
        // 13.6 F2/F3/F8: per-map global weights + role/zone-template/zone-role quotas (all omitted
        // when empty so legacy saves stay byte-compatible; fromTag is absent-safe).
        if (!this.globalWeights.isEmpty()) {
            final ListTag gw = new ListTag();
            for (final Map.Entry<String, Double> w : this.globalWeights.entrySet()) {
                final CompoundTag wt = new CompoundTag();
                wt.putString("Template", w.getKey());
                wt.putDouble("Weight", w.getValue());
                gw.add(wt);
            }
            tag.put("GlobalWeights", gw);
        }
        if (!this.roleQuotas.isEmpty()) {
            final ListTag rq = new ListTag();
            for (final Map.Entry<TemplateRole, Integer> q : this.roleQuotas.entrySet()) {
                final CompoundTag qt = new CompoundTag();
                qt.putString("Role", q.getKey().serialName());
                qt.putInt("Quota", q.getValue());
                rq.add(qt);
            }
            tag.put("RoleQuotas", rq);
        }
        if (!this.zoneTemplateQuotas.isEmpty()) {
            final ListTag zq = new ListTag();
            for (final Map.Entry<String, Map<String, Integer>> e : this.zoneTemplateQuotas.entrySet()) {
                final CompoundTag zt = new CompoundTag();
                zt.putString("Zone", e.getKey());
                final ListTag entries = new ListTag();
                for (final Map.Entry<String, Integer> q : e.getValue().entrySet()) {
                    final CompoundTag qt = new CompoundTag();
                    qt.putString("Template", q.getKey());
                    qt.putInt("Quota", q.getValue());
                    entries.add(qt);
                }
                zt.put("Entries", entries);
                zq.add(zt);
            }
            tag.put("ZoneTemplateQuotas", zq);
        }
        if (!this.zoneRoleQuotas.isEmpty()) {
            final ListTag zq = new ListTag();
            for (final Map.Entry<String, Map<TemplateRole, Integer>> e : this.zoneRoleQuotas.entrySet()) {
                final CompoundTag zt = new CompoundTag();
                zt.putString("Zone", e.getKey());
                final ListTag entries = new ListTag();
                for (final Map.Entry<TemplateRole, Integer> q : e.getValue().entrySet()) {
                    final CompoundTag qt = new CompoundTag();
                    qt.putString("Role", q.getKey().serialName());
                    qt.putInt("Quota", q.getValue());
                    entries.add(qt);
                }
                zt.put("Entries", entries);
                zq.add(zt);
            }
            tag.put("ZoneRoleQuotas", zq);
        }
        // 13.7: layout mode / dead-end ban / zone classes — all omitted at their defaults so legacy
        // saves stay byte-compatible; fromTag is absent-safe (DEFAULT / false / empty).
        if (this.layoutMode != LayoutMode.DEFAULT) {
            tag.putString("LayoutMode", this.layoutMode.persistenceName());
        }
        if (this.banDeadEnds) {
            tag.putBoolean("BanDeadEnds", true);
        }
        if (!this.zoneClasses.isEmpty()) {
            final ListTag zc = new ListTag();
            for (final Map.Entry<String, String> e : this.zoneClasses.entrySet()) {
                final CompoundTag zt = new CompoundTag();
                zt.putString("Zone", e.getKey());
                zt.putString("Class", e.getValue());
                zc.add(zt);
            }
            tag.put("ZoneClasses", zc);
        }
        // 13.9: socket rules & banSameTemplate — omitted when empty/false for byte-compatible legacy saves.
        if (!this.socketRules.isEmpty()) {
            tag.put("SocketRules", this.socketRules.toTag());
        }
        if (this.banSameTemplate) {
            tag.putBoolean("BanSameTemplate", true);
        }
        return tag;
    }

    public static MapProject fromTag(final CompoundTag tag) {
        final MapProject project = new MapProject();
        if (tag.contains("Landmarks", Tag.TAG_LIST)) {
            final ListTag list = tag.getList("Landmarks", Tag.TAG_COMPOUND);
            for (int i = 0; i < list.size() && i < MAX_LANDMARKS; i++) {
                final LandmarkRecord rec = LandmarkRecord.fromTag(list.getCompound(i));
                project.landmarks.put(rec.name(), rec);
            }
        }
        if (tag.contains("PlacedNodes", Tag.TAG_LIST)) {
            final ListTag list = tag.getList("PlacedNodes", Tag.TAG_COMPOUND);
            for (int i = 0; i < list.size() && i < MAX_PLACED_NODES; i++) {
                project.placedNodes.add(PlacedNode.fromTag(list.getCompound(i)));
            }
        }
        if (tag.contains("Seals", Tag.TAG_LIST)) {
            final ListTag list = tag.getList("Seals", Tag.TAG_COMPOUND);
            for (int i = 0; i < list.size() && i < MAX_SEALS; i++) {
                final CompoundTag st = list.getCompound(i);
                project.seals.add(new BlockPos(st.getInt("X"), st.getInt("Y"), st.getInt("Z")));
            }
        }
        // B3 (batch-2): elevator registry — absent in legacy saves -> empty.
        if (tag.contains("Elevators", Tag.TAG_LIST)) {
            final ListTag list = tag.getList("Elevators", Tag.TAG_COMPOUND);
            for (int i = 0; i < list.size() && i < MAX_ELEVATORS; i++) {
                project.elevators.add(ElevatorBind.fromTag(list.getCompound(i)));
            }
        }
        if (tag.contains("LastPlan", Tag.TAG_COMPOUND)) {
            project.lastPlan = MapPlan.fromTag(tag.getCompound("LastPlan"));
        }
        if (tag.contains("Budgets", Tag.TAG_COMPOUND)) {
            project.budgets = MapgenBudgets.fromTag(tag.getCompound("Budgets"));
            project.budgetsExplicit = tag.getBoolean("BudgetsExplicit");
        }
        // A2 (batch-2): coordinate zones — absent in legacy saves -> empty (resolver returns "").
        if (tag.contains("ZoneVolumes", Tag.TAG_LIST)) {
            final ListTag zv = tag.getList("ZoneVolumes", Tag.TAG_COMPOUND);
            for (int i = 0; i < zv.size() && project.zoneVolumes.size() < MAX_ZONES; i++) {
                final CompoundTag zt = zv.getCompound(i);
                final String zone = MapTemplate.sanitizeId(zt.getString("Zone"));
                if (zone.isEmpty() || project.zoneVolumes.containsKey(zone)) {
                    continue;
                }
                final List<AABB> boxes = new ArrayList<>();
                final ListTag bt = zt.getList("Boxes", Tag.TAG_COMPOUND);
                for (int j = 0; j < bt.size() && j < MAX_ZONE_BOXES; j++) {
                    final CompoundTag b = bt.getCompound(j);
                    final AABB box = new AABB(b.getDouble("MinX"), b.getDouble("MinY"), b.getDouble("MinZ"),
                            b.getDouble("MaxX"), b.getDouble("MaxY"), b.getDouble("MaxZ"));
                    if (isValidZoneBox(box)) {
                        boxes.add(box);
                    }
                }
                project.zoneVolumes.put(zone, boxes);
            }
        }
        if (tag.contains("ZoneAllowed", Tag.TAG_LIST)) {
            final ListTag za = tag.getList("ZoneAllowed", Tag.TAG_COMPOUND);
            for (int i = 0; i < za.size(); i++) {
                final CompoundTag zt = za.getCompound(i);
                final String zone = MapTemplate.sanitizeId(zt.getString("Zone"));
                // M-1: rule-only zones count against the SAME total MAX_ZONES cap as volumes, so a
                // crafted/corrupt save can never push zones() past the generation-snapshot wire bound.
                if (zone.isEmpty() || project.newZoneBeyondCap(zone)) {
                    continue;
                }
                final Set<String> allowed = new LinkedHashSet<>();
                final ListTag tpls = zt.getList("Templates", Tag.TAG_STRING);
                for (int j = 0; j < tpls.size() && j < MAX_ZONE_ALLOWED; j++) {
                    final String tpl = MapTemplate.sanitizeId(tpls.getString(j));
                    if (!tpl.isEmpty()) {
                        allowed.add(tpl);
                    }
                }
                if (!allowed.isEmpty()) {
                    project.zoneAllowed.put(zone, allowed);
                }
            }
        }
        if (tag.contains("ZoneWeights", Tag.TAG_LIST)) {
            final ListTag zw = tag.getList("ZoneWeights", Tag.TAG_COMPOUND);
            for (int i = 0; i < zw.size(); i++) {
                final CompoundTag zt = zw.getCompound(i);
                final String zone = MapTemplate.sanitizeId(zt.getString("Zone"));
                if (zone.isEmpty() || project.newZoneBeyondCap(zone)) { // M-1 total zone cap
                    continue;
                }
                final Map<String, Double> weights = new LinkedHashMap<>();
                final ListTag entries = zt.getList("Entries", Tag.TAG_COMPOUND);
                for (int j = 0; j < entries.size(); j++) {
                    final CompoundTag wt = entries.getCompound(j);
                    final String tpl = MapTemplate.sanitizeId(wt.getString("Template"));
                    final double w = wt.getDouble("Weight");
                    if (!tpl.isEmpty() && Double.isFinite(w) && w >= 0.0) {
                        weights.put(tpl, w);
                    }
                }
                if (!weights.isEmpty()) {
                    project.zoneWeights.put(zone, weights);
                }
            }
        }
        // 13.6 F2/F3/F8: per-map global weights + quotas — absent in legacy saves -> empty.
        if (tag.contains("GlobalWeights", Tag.TAG_LIST)) {
            final ListTag gw = tag.getList("GlobalWeights", Tag.TAG_COMPOUND);
            for (int i = 0; i < gw.size(); i++) {
                final CompoundTag wt = gw.getCompound(i);
                final String tpl = MapTemplate.sanitizeId(wt.getString("Template"));
                final double w = wt.getDouble("Weight");
                if (!tpl.isEmpty() && Double.isFinite(w) && w >= 0.0) {
                    project.globalWeights.put(tpl, w);
                }
            }
        }
        if (tag.contains("RoleQuotas", Tag.TAG_LIST)) {
            final ListTag rq = tag.getList("RoleQuotas", Tag.TAG_COMPOUND);
            for (int i = 0; i < rq.size(); i++) {
                final CompoundTag qt = rq.getCompound(i);
                final TemplateRole role = roleBySerial(qt.getString("Role"));
                final int q = qt.getInt("Quota");
                if (role != null && q > 0) {
                    project.roleQuotas.put(role, q);
                }
            }
        }
        if (tag.contains("ZoneTemplateQuotas", Tag.TAG_LIST)) {
            final ListTag zq = tag.getList("ZoneTemplateQuotas", Tag.TAG_COMPOUND);
            int total = 0;
            for (int i = 0; i < zq.size() && total < MAX_QUOTA_ENTRIES; i++) {
                final CompoundTag zt = zq.getCompound(i);
                final String zone = MapTemplate.sanitizeId(zt.getString("Zone"));
                if (zone.isEmpty() || project.newZoneBeyondCap(zone)) { // M-1 total zone cap
                    continue;
                }
                final Map<String, Integer> quotas = new LinkedHashMap<>();
                final ListTag entries = zt.getList("Entries", Tag.TAG_COMPOUND);
                for (int j = 0; j < entries.size() && total < MAX_QUOTA_ENTRIES; j++) {
                    final CompoundTag qt = entries.getCompound(j);
                    final String tpl = MapTemplate.sanitizeId(qt.getString("Template"));
                    final int q = qt.getInt("Quota");
                    if (!tpl.isEmpty() && q > 0) {
                        quotas.put(tpl, q);
                        total++;
                    }
                }
                if (!quotas.isEmpty()) {
                    project.zoneTemplateQuotas.put(zone, quotas);
                }
            }
        }
        if (tag.contains("ZoneRoleQuotas", Tag.TAG_LIST)) {
            final ListTag zq = tag.getList("ZoneRoleQuotas", Tag.TAG_COMPOUND);
            for (int i = 0; i < zq.size(); i++) {
                final CompoundTag zt = zq.getCompound(i);
                final String zone = MapTemplate.sanitizeId(zt.getString("Zone"));
                if (zone.isEmpty() || project.newZoneBeyondCap(zone)) { // M-1 total zone cap
                    continue;
                }
                final Map<TemplateRole, Integer> quotas = new LinkedHashMap<>();
                final ListTag entries = zt.getList("Entries", Tag.TAG_COMPOUND);
                for (int j = 0; j < entries.size(); j++) {
                    final CompoundTag qt = entries.getCompound(j);
                    final TemplateRole role = roleBySerial(qt.getString("Role"));
                    final int q = qt.getInt("Quota");
                    if (role != null && q > 0) {
                        quotas.put(role, q);
                    }
                }
                if (!quotas.isEmpty()) {
                    project.zoneRoleQuotas.put(zone, quotas);
                }
            }
        }
        // 13.7: layout / dead-end ban / zone classes — absent in legacy saves -> DEFAULT / false / empty.
        // byName("") falls back to DEFAULT, so an unknown/corrupt string never breaks planning.
        project.layoutMode = LayoutMode.byName(tag.getString("LayoutMode"));
        project.banDeadEnds = tag.getBoolean("BanDeadEnds");
        if (tag.contains("ZoneClasses", Tag.TAG_LIST)) {
            final ListTag zc = tag.getList("ZoneClasses", Tag.TAG_COMPOUND);
            for (int i = 0; i < zc.size(); i++) {
                final CompoundTag zt = zc.getCompound(i);
                final String zone = MapTemplate.sanitizeId(zt.getString("Zone"));
                if (zone.isEmpty() || project.newZoneBeyondCap(zone)) { // M-1 total zone cap
                    continue;
                }
                final String cls = MapTemplate.sanitizeId(zt.getString("Class"));
                if (!cls.isEmpty()) {
                    project.zoneClasses.put(zone, cls);
                }
            }
        }
        project.socketRules = com.physmod.mapgen.model.SocketRuleSet.fromTag(tag, "SocketRules", project);
        project.banSameTemplate = tag.getBoolean("BanSameTemplate");
        return project;
    }

    // ------------------------------------------------------------------
    // 13.9: socket rules & banSameTemplate
    // ------------------------------------------------------------------

    public com.physmod.mapgen.model.SocketRuleSet socketRules() {
        return this.socketRules;
    }

    public boolean addSocketRule(@Nullable final com.physmod.mapgen.model.SocketRule rule) {
        if (rule == null || !rule.isValid()) {
            return false;
        }
        final com.physmod.mapgen.model.SocketScope scope = rule.scope();
        if (scope.isLocalOrGate()) {
            final Set<String> zones = zones();
            if (scope.kind() == com.physmod.mapgen.model.SocketScope.Kind.LOCAL
                    && !zones.contains(scope.fromZone())) {
                return false;
            }
            if (scope.kind() == com.physmod.mapgen.model.SocketScope.Kind.GATE
                    && (!zones.contains(scope.fromZone()) || !zones.contains(scope.toZone()))) {
                return false;
            }
        }
        return this.socketRules.add(rule);
    }

    public boolean removeSocketRule(final String id) {
        return this.socketRules.remove(id);
    }

    public int clearSocketRules() {
        return this.socketRules.clear();
    }

    public boolean banSameTemplate() {
        return this.banSameTemplate;
    }

    public boolean setBanSameTemplate(final boolean ban) {
        if (this.banSameTemplate == ban) {
            return false;
        }
        this.banSameTemplate = ban;
        return true;
    }

    /** Exact serial-name lookup (null for unrecognized strings — never silently maps garbage to UNKNOWN). */
    @Nullable
    private static TemplateRole roleBySerial(final String name) {
        if (name != null) {
            for (final TemplateRole role : TemplateRole.values()) {
                if (role.serialName().equals(name)) {
                    return role;
                }
            }
        }
        return null;
    }

    private static CompoundTag boxTag(final AABB box) {
        final CompoundTag t = new CompoundTag();
        t.putDouble("MinX", box.minX);
        t.putDouble("MinY", box.minY);
        t.putDouble("MinZ", box.minZ);
        t.putDouble("MaxX", box.maxX);
        t.putDouble("MaxY", box.maxY);
        t.putDouble("MaxZ", box.maxZ);
        return t;
    }
}