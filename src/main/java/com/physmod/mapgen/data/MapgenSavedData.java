package com.physmod.mapgen.data;

import com.physmod.elevator.ElevatorBind;
import com.physmod.mapgen.model.LandmarkRecord;
import com.physmod.mapgen.model.MapPlan;
import com.physmod.mapgen.model.MapTemplate;
import com.physmod.mapgen.model.MapgenBudgets;
import com.physmod.mapgen.model.PlacedNode;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.phys.AABB;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Per-dimension mapgen state (mapgen 13.3, {@code frontmine_mapgen}), now MULTI-MAP: every map id
 * ("location") owns an independent {@link MapProject} — registered landmarks, last computed
 * {@link MapPlan}, placed-node registry (for regen/clear) and persisted budget overrides. The
 * dimension tracks one {@link #activeMapId()} (default {@value #DEFAULT_MAP_ID}); all no-mapId
 * overloads operate on the active map, explicit-mapId overloads on the named one.
 *
 * <p>Legacy single-map data (root-level {@code Landmarks}/{@code PlacedNodes}/{@code LastPlan}/
 * {@code Budgets}) migrates into the {@value #DEFAULT_MAP_ID} project on first load.
 *
 * <p>Landmarks are never cleared by regen. The placed-node registry records what the
 * {@link com.physmod.mapgen.place.TemplatePlacer} actually materialized (including spawned entity UUIDs)
 * so {@code clear}/{@code regen} can remove exactly the generated content of THAT map and nothing else.
 * Landmark hulls of DELETED maps survive in a dimension-level graveyard
 * ({@link #abandonedLandmarkHulls()}) so their still-standing blocks stay protected (L-3, v0.1.50 audit).
 * Server-thread only.
 */
public final class MapgenSavedData extends SavedData {

    public static final String DATA_NAME = "frontmine_mapgen";
    public static final String DEFAULT_MAP_ID = "default";
    public static final int MAX_MAPS = 64;
    /** Kept for source compatibility; caps are per-project now. */
    public static final int MAX_LANDMARKS = MapProject.MAX_LANDMARKS;
    public static final int MAX_PLACED_NODES = MapProject.MAX_PLACED_NODES;
    /**
     * L-3 (v0.1.50 audit): cap of the dimension-level abandoned-landmark graveyard. Bounded so
     * repeated create/delete cycles cannot grow the save without limit; oldest hulls are evicted
     * FIFO once the cap is reached (a deleted map's landmark blocks stay in the world either way —
     * eviction only relaxes protection of the oldest abandoned hulls, never deletes blocks).
     */
    public static final int MAX_ABANDONED_HULLS = 4096;

    private final Map<String, MapProject> projects = new LinkedHashMap<>();
    private String activeMapId = DEFAULT_MAP_ID;
    /**
     * L-3 (v0.1.50 audit): hulls of landmark builds whose owning map was DELETED. The blocks stay in
     * the world, so their hulls must keep protecting that space from every map's clear/regen growth
     * and planner collision checks — protection must not end at deletion. Dimension-level (belongs
     * to no map), persisted, deterministic insertion order.
     */
    private final List<AABB> abandonedLandmarkHulls = new ArrayList<>();

    public MapgenSavedData() {
        this.projects.put(DEFAULT_MAP_ID, new MapProject());
    }

    public static MapgenSavedData get(final ServerLevel level) {
        return level.getDataStorage().computeIfAbsent(MapgenSavedData::load, MapgenSavedData::new, DATA_NAME);
    }

    /** Map ids use the template-id charset (a-z, 0-9, _, -, .; lowercased, capped). */
    public static String sanitizeMapId(@Nullable final String raw) {
        return MapTemplate.sanitizeId(raw);
    }

    public static MapgenSavedData load(final CompoundTag tag) {
        final MapgenSavedData data = new MapgenSavedData();
        if (tag.contains("Projects", Tag.TAG_COMPOUND)) {
            final CompoundTag projects = tag.getCompound("Projects");
            // M-3 (v0.1.49 audit): the constructor seeds an empty "default" project. When the saved
            // compound has no "default" entry, drop that seed BEFORE loading so it never occupies a
            // MAX_MAPS slot — otherwise a full 64-map save would silently lose its last map.
            boolean savedHasDefault = false;
            for (final String key : projects.getAllKeys()) {
                if (DEFAULT_MAP_ID.equals(sanitizeMapId(key))) {
                    savedHasDefault = true;
                    break;
                }
            }
            if (!savedHasDefault) {
                data.projects.remove(DEFAULT_MAP_ID);
            }
            for (final String key : projects.getAllKeys()) {
                final String id = sanitizeMapId(key);
                if (id.isEmpty()) {
                    continue;
                }
                if (data.projects.size() >= MAX_MAPS && !data.projects.containsKey(id)) {
                    break;
                }
                data.projects.put(id, MapProject.fromTag(projects.getCompound(key)));
            }
            final String active = sanitizeMapId(tag.getString("ActiveMap"));
            if (!active.isEmpty() && data.projects.containsKey(active)) {
                data.activeMapId = active;
            }
        } else {
            // Legacy single-map format → migrate into the "default" project.
            data.projects.put(DEFAULT_MAP_ID, MapProject.fromTag(tag));
        }
        // Never leave the dimension without a project (e.g. an empty/invalid Projects compound).
        if (data.projects.isEmpty()) {
            data.projects.put(DEFAULT_MAP_ID, new MapProject());
        }
        // Active-map fallback ONLY when the persisted id is truly missing from the loaded projects.
        if (!data.projects.containsKey(data.activeMapId)) {
            data.activeMapId = data.projects.keySet().iterator().next();
        }
        // L-3 (v0.1.50 audit): abandoned-landmark graveyard (absent in pre-0.1.50 saves -> empty).
        if (tag.contains("AbandonedLandmarks", Tag.TAG_LIST)) {
            final ListTag hulls = tag.getList("AbandonedLandmarks", Tag.TAG_COMPOUND);
            for (int i = 0; i < hulls.size() && i < MAX_ABANDONED_HULLS; i++) {
                final CompoundTag ht = hulls.getCompound(i);
                data.abandonedLandmarkHulls.add(new AABB(
                        ht.getDouble("MinX"), ht.getDouble("MinY"), ht.getDouble("MinZ"),
                        ht.getDouble("MaxX"), ht.getDouble("MaxY"), ht.getDouble("MaxZ")));
            }
        }
        return data;
    }

    @Override
    public CompoundTag save(final CompoundTag tag) {
        final CompoundTag projects = new CompoundTag();
        for (final Map.Entry<String, MapProject> e : this.projects.entrySet()) {
            projects.put(e.getKey(), e.getValue().toTag());
        }
        tag.put("Projects", projects);
        tag.putString("ActiveMap", this.activeMapId);
        // L-3 (v0.1.50 audit): persist the graveyard so deleted maps' landmark blocks stay protected
        // across reloads (same MinX..MaxZ double convention as PlacedNode bounds).
        final ListTag abandoned = new ListTag();
        for (final AABB b : this.abandonedLandmarkHulls) {
            final CompoundTag ht = new CompoundTag();
            ht.putDouble("MinX", b.minX);
            ht.putDouble("MinY", b.minY);
            ht.putDouble("MinZ", b.minZ);
            ht.putDouble("MaxX", b.maxX);
            ht.putDouble("MaxY", b.maxY);
            ht.putDouble("MaxZ", b.maxZ);
            abandoned.add(ht);
        }
        tag.put("AbandonedLandmarks", abandoned);
        return tag;
    }

    // ------------------------------------------------------------------
    // Map ("location") management
    // ------------------------------------------------------------------

    public String activeMapId() {
        return this.activeMapId;
    }

    /** Switches the active map; false when the id is unknown (never auto-creates). */
    public boolean setActiveMap(final String mapId) {
        final String id = sanitizeMapId(mapId);
        if (id.isEmpty() || !this.projects.containsKey(id) || id.equals(this.activeMapId)) {
            return id.equals(this.activeMapId);
        }
        this.activeMapId = id;
        setDirty();
        return true;
    }

    public boolean hasMap(final String mapId) {
        return this.projects.containsKey(sanitizeMapId(mapId));
    }

    /** Creates an empty project; false when the id is invalid, already present or the map cap is reached. */
    public boolean createMap(final String mapId) {
        final String id = sanitizeMapId(mapId);
        if (id.isEmpty() || this.projects.containsKey(id) || this.projects.size() >= MAX_MAPS) {
            return false;
        }
        this.projects.put(id, new MapProject());
        setDirty();
        return true;
    }

    /**
     * Drops a map's record (landmarks / plan / budgets / registry). The caller must first clear its
     * placed blocks tick-spread; the returned project carries the node snapshot for that job. Refuses
     * the ACTIVE map (switch away first) and unknown ids. Late-finishing jobs of a deleted map find no
     * project and their registry writes become no-ops.
     *
     * <p>L-3 (v0.1.50 audit): the map's landmark BLOCKS stay in the world, so their placed-node hulls
     * are moved into the dimension-level {@link #abandonedLandmarkHulls() graveyard} BEFORE the record
     * is dropped — {@link #allLandmarkHulls()} and the planner's foreign-bounds collision checks keep
     * protecting them permanently instead of orphaning them at deletion.</p>
     */
    @Nullable
    public MapProject deleteMap(final String mapId) {
        final String id = sanitizeMapId(mapId);
        if (id.isEmpty() || id.equals(this.activeMapId)) {
            return null;
        }
        final MapProject removed = this.projects.remove(id);
        if (removed != null) {
            for (final PlacedNode node : removed.placedNodes()) {
                if (node.landmark) {
                    this.abandonedLandmarkHulls.add(node.hull());
                }
            }
            while (this.abandonedLandmarkHulls.size() > MAX_ABANDONED_HULLS) {
                this.abandonedLandmarkHulls.remove(0);
            }
            setDirty();
        }
        return removed;
    }

    /**
     * L-3 (v0.1.50 audit): read-only view of the abandoned-landmark graveyard (hulls of deleted maps'
     * landmark builds, whose blocks remain in the world). Dimension-level: applies to EVERY map's
     * growth/clear protection, including a new map reusing a deleted id. Deterministic insertion order.
     */
    public List<AABB> abandonedLandmarkHulls() {
        return Collections.unmodifiableList(this.abandonedLandmarkHulls);
    }

    public Collection<String> mapIds() {
        return Collections.unmodifiableCollection(this.projects.keySet());
    }

    public int mapCount() {
        return this.projects.size();
    }

    @Nullable
    public MapProject project(final String mapId) {
        return this.projects.get(sanitizeMapId(mapId));
    }

    /** Active project (never null — the active id always resolves). */
    public MapProject activeProject() {
        final MapProject p = this.projects.get(this.activeMapId);
        return p != null ? p : this.projects.values().iterator().next();
    }

    // ------------------------------------------------------------------
    // Landmarks — active-map delegates + explicit-mapId overloads
    // ------------------------------------------------------------------

    public boolean addLandmark(final LandmarkRecord rec) {
        return addLandmark(this.activeMapId, rec);
    }

    public boolean addLandmark(final String mapId, final LandmarkRecord rec) {
        final MapProject p = project(mapId);
        if (p == null || !p.addLandmark(rec)) {
            return false;
        }
        setDirty();
        return true;
    }

    @Nullable
    public LandmarkRecord removeLandmark(final String name) {
        return removeLandmark(this.activeMapId, name);
    }

    @Nullable
    public LandmarkRecord removeLandmark(final String mapId, final String name) {
        final MapProject p = project(mapId);
        final LandmarkRecord removed = p == null ? null : p.removeLandmark(name);
        if (removed != null) {
            setDirty();
        }
        return removed;
    }

    public Collection<LandmarkRecord> landmarks() {
        return landmarks(this.activeMapId);
    }

    public Collection<LandmarkRecord> landmarks(final String mapId) {
        final MapProject p = project(mapId);
        return p == null ? List.of() : p.landmarks();
    }

    // ------------------------------------------------------------------
    // Plan + placed-node registry — active-map delegates + explicit overloads
    // ------------------------------------------------------------------

    public void setLastPlan(@Nullable final MapPlan plan) {
        setLastPlan(this.activeMapId, plan);
    }

    public void setLastPlan(final String mapId, @Nullable final MapPlan plan) {
        final MapProject p = project(mapId);
        if (p != null) {
            p.setLastPlan(plan);
            setDirty();
        }
    }

    @Nullable
    public MapPlan lastPlan() {
        return lastPlan(this.activeMapId);
    }

    @Nullable
    public MapPlan lastPlan(final String mapId) {
        final MapProject p = project(mapId);
        return p == null ? null : p.lastPlan();
    }

    public boolean addPlacedNode(final PlacedNode node) {
        return addPlacedNode(this.activeMapId, node);
    }

    public boolean addPlacedNode(final String mapId, final PlacedNode node) {
        final MapProject p = project(mapId);
        if (p == null || !p.addPlacedNode(node)) {
            return false;
        }
        setDirty();
        return true;
    }

    public List<PlacedNode> placedNodes() {
        return placedNodes(this.activeMapId);
    }

    public List<PlacedNode> placedNodes(final String mapId) {
        final MapProject p = project(mapId);
        return p == null ? List.of() : p.placedNodes();
    }

    public int removePlacedNodes(final Collection<PlacedNode> processed) {
        return removePlacedNodes(this.activeMapId, processed);
    }

    public int removePlacedNodes(final String mapId, final Collection<PlacedNode> processed) {
        final MapProject p = project(mapId);
        final int removed = p == null ? 0 : p.removePlacedNodes(processed);
        if (removed > 0) {
            setDirty();
        }
        return removed;
    }

    public void clearAllPlacedNodes() {
        clearAllPlacedNodes(this.activeMapId);
    }

    public void clearAllPlacedNodes(final String mapId) {
        final MapProject p = project(mapId);
        if (p != null && !p.placedNodes().isEmpty()) {
            p.clearAllPlacedNodes();
            setDirty();
        }
    }

    // ------------------------------------------------------------------
    // Dead-end seal registry (S3) — per-map delegates
    // ------------------------------------------------------------------

    public List<BlockPos> seals(final String mapId) {
        final MapProject p = project(mapId);
        return p == null ? List.of() : p.seals();
    }

    public void addSeals(final String mapId, final Collection<BlockPos> positions) {
        final MapProject p = project(mapId);
        if (p != null && positions != null && !positions.isEmpty()) {
            p.addSeals(positions);
            setDirty();
        }
    }

    public int removeSeals(final String mapId, final Collection<BlockPos> positions) {
        final MapProject p = project(mapId);
        final int removed = p == null ? 0 : p.removeSeals(positions);
        if (removed > 0) {
            setDirty();
        }
        return removed;
    }

    // ------------------------------------------------------------------
    // Native elevator registry (B3, batch-2) — per-map delegates
    // ------------------------------------------------------------------

    /** Read-only elevator bindings of a map (empty when the map is unknown). */
    public List<ElevatorBind> elevatorBinds(final String mapId) {
        final MapProject p = project(mapId);
        return p == null ? List.of() : p.elevators();
    }

    /** Upserts a bind (by controller pos / column); marks dirty ONLY when the state actually changed. */
    public boolean upsertElevatorBind(final String mapId, final ElevatorBind bind) {
        final MapProject p = project(mapId);
        if (p == null || !p.upsertElevator(bind)) {
            return false;
        }
        setDirty();
        return true;
    }

    /** Removes exactly the given bind records (identity match); returns the removed count. */
    public int removeElevatorBinds(final String mapId, final Collection<ElevatorBind> binds) {
        final MapProject p = project(mapId);
        final int removed = p == null ? 0 : p.removeElevators(binds);
        if (removed > 0) {
            setDirty();
        }
        return removed;
    }

    /** A bind together with its owning map id (dimension-wide lookup result). */
    public record ElevatorLocation(String mapId, ElevatorBind bind) {
    }

    /**
     * Dimension-wide lookup by controller position (map insertion order, then registry order —
     * deterministic). Used when a controller block is broken to find and drop its bind.
     */
    @Nullable
    public ElevatorLocation findElevatorByController(final BlockPos pos) {
        for (final Map.Entry<String, MapProject> e : this.projects.entrySet()) {
            for (final ElevatorBind bind : e.getValue().elevators()) {
                if (bind.controllerPos().equals(pos)) {
                    return new ElevatorLocation(e.getKey(), bind);
                }
            }
        }
        return null;
    }

    /**
     * M-5 (v0.1.49 audit): union of every landmark placed-node hull across ALL maps (not just the
     * active one). Landmark builds are physical world content shared by the dimension, so a
     * {@code clear}/{@code regen}/{@code delete} of any single map must protect neighbouring maps'
     * landmarks too — otherwise map A's clear could erase map B's landmark hull. Deterministic order
     * (map insertion order, then registry order); read-only, no dirty flag.
     *
     * <p>L-3 (v0.1.50 audit): also includes the {@link #abandonedLandmarkHulls() graveyard} — landmark
     * hulls of DELETED maps whose blocks stay in the world, so protection does not end at deletion.
     * Graveyard hulls come last, in insertion order.</p>
     */
    public List<AABB> allLandmarkHulls() {
        final List<AABB> hulls = new ArrayList<>();
        for (final MapProject p : this.projects.values()) {
            for (final PlacedNode node : p.placedNodes()) {
                if (node.landmark) {
                    hulls.add(node.hull());
                }
            }
        }
        hulls.addAll(this.abandonedLandmarkHulls);
        return hulls;
    }

    // ------------------------------------------------------------------
    // Budgets — active-map delegates + explicit overloads
    // ------------------------------------------------------------------

    public MapgenBudgets budgets() {
        return budgets(this.activeMapId);
    }

    public MapgenBudgets budgets(final String mapId) {
        final MapProject p = project(mapId);
        return p == null ? new MapgenBudgets() : p.budgets();
    }

    public boolean hasExplicitBudgets() {
        return hasExplicitBudgets(this.activeMapId);
    }

    public boolean hasExplicitBudgets(final String mapId) {
        final MapProject p = project(mapId);
        return p != null && p.hasExplicitBudgets();
    }

    public void setBudgets(final MapgenBudgets budgets) {
        setBudgets(this.activeMapId, budgets);
    }

    public void setBudgets(final String mapId, final MapgenBudgets budgets) {
        final MapProject p = project(mapId);
        if (p != null) {
            p.setBudgets(budgets);
            setDirty();
        }
    }

    // ------------------------------------------------------------------
    // Coordinate zones (A2, batch-2) — per-map delegates
    // ------------------------------------------------------------------

    /** Adds a world-space zone box; false on invalid input/caps or unknown map. */
    public boolean addZoneBox(final String mapId, final String zone, final AABB box) {
        final MapProject p = project(mapId);
        if (p == null || !p.addZoneBox(zone, box)) {
            return false;
        }
        setDirty();
        return true;
    }

    /** Removes a zone box by index, or the whole zone when {@code index < 0}. */
    public boolean removeZone(final String mapId, final String zone, final int index) {
        final MapProject p = project(mapId);
        if (p == null || !p.removeZone(zone, index)) {
            return false;
        }
        setDirty();
        return true;
    }

    // 13.9: socket rules & banSameTemplate delegates (always mark dirty on mutation).

    public boolean addSocketRule(final String mapId, final com.physmod.mapgen.model.SocketRule rule) {
        final MapProject p = project(mapId);
        if (p == null || !p.addSocketRule(rule)) {
            return false;
        }
        setDirty();
        return true;
    }

    public boolean removeSocketRule(final String mapId, final String ruleId) {
        final MapProject p = project(mapId);
        if (p == null || !p.removeSocketRule(ruleId)) {
            return false;
        }
        setDirty();
        return true;
    }

    public int clearSocketRules(final String mapId) {
        final MapProject p = project(mapId);
        if (p == null) {
            return 0;
        }
        final int removed = p.clearSocketRules();
        if (removed > 0) {
            setDirty();
        }
        return removed;
    }

    public boolean setBanSameTemplate(final String mapId, final boolean ban) {
        final MapProject p = project(mapId);
        if (p == null || !p.setBanSameTemplate(ban)) {
            return false;
        }
        setDirty();
        return true;
    }

    /** Whitelists a template for a zone ({@code *} clears the whitelist = allow all). */
    public boolean allowZoneTemplate(final String mapId, final String zone, final String templateId) {
        final MapProject p = project(mapId);
        if (p == null || !p.allowTemplate(zone, templateId)) {
            return false;
        }
        setDirty();
        return true;
    }

    /** Sets (weight &gt;= 0) or removes (weight &lt; 0) a per-zone template weight override. */
    public boolean setZoneWeight(final String mapId, final String zone, final String templateId, final double weight) {
        final MapProject p = project(mapId);
        if (p == null || !p.setZoneWeight(zone, templateId, weight)) {
            return false;
        }
        setDirty();
        return true;
    }

    // ------------------------------------------------------------------
    // Per-map global weights + generation quotas (13.6 F2/F3) — per-map delegates
    // ------------------------------------------------------------------

    /** Sets (weight &gt;= 0) or removes (weight &lt; 0) a per-map GLOBAL template weight override. */
    public boolean setGlobalWeight(final String mapId, final String templateId, final double weight) {
        final MapProject p = project(mapId);
        if (p == null || !p.setGlobalWeight(templateId, weight)) {
            return false;
        }
        setDirty();
        return true;
    }

    /** Sets (quota &gt; 0) or removes (quota &lt;= 0) a global per-role quota of a map. */
    public boolean setRoleQuota(final String mapId, final com.physmod.mapgen.model.TemplateRole role, final int quota) {
        final MapProject p = project(mapId);
        if (p == null || !p.setRoleQuota(role, quota)) {
            return false;
        }
        setDirty();
        return true;
    }

    /** Sets (quota &gt; 0) or removes (quota &lt;= 0) a per-zone per-template quota of a map. */
    public boolean setZoneTemplateQuota(final String mapId, final String zone, final String templateId, final int quota) {
        final MapProject p = project(mapId);
        if (p == null || !p.setZoneTemplateQuota(zone, templateId, quota)) {
            return false;
        }
        setDirty();
        return true;
    }

    /** Sets (quota &gt; 0) or removes (quota &lt;= 0) a per-zone per-role quota of a map. */
    public boolean setZoneRoleQuota(final String mapId, final String zone, final com.physmod.mapgen.model.TemplateRole role, final int quota) {
        final MapProject p = project(mapId);
        if (p == null || !p.setZoneRoleQuota(zone, role, quota)) {
            return false;
        }
        setDirty();
        return true;
    }

    /**
     * Sets per-zone room/block caps ({@code -1} = unlimited). Mutates the persisted budgets WITHOUT
     * marking them explicit — global caps keep following the live SERVER config (M-3 semantics).
     */
    public boolean setZoneBudget(final String mapId, final String zone, final int maxRooms, final int maxBlocks) {
        final MapProject p = project(mapId);
        final String id = MapTemplate.sanitizeId(zone);
        if (p == null || id.isEmpty() || maxRooms < -1 || maxBlocks < -1) {
            return false;
        }
        final MapgenBudgets.ZoneBudget zb = p.budgets().perZoneBudgets.computeIfAbsent(id, k -> new MapgenBudgets.ZoneBudget());
        zb.maxRooms = maxRooms;
        zb.maxBlocks = maxBlocks;
        setDirty();
        return true;
    }

    /** Coordinate-zone resolver delegate ("" when the map/zone is unknown). */
    public String zoneAt(final String mapId, final BlockPos pos) {
        final MapProject p = project(mapId);
        return p == null ? "" : p.zoneAt(pos);
    }

    /** Per-map counts for {@code /fm mapgen maps}. */
    public record MapSummary(String id, int nodes, int landmarks, boolean active) {
    }

    /** Snapshot of every map's node/landmark counts for {@code /fm mapgen maps}. */
    public List<MapSummary> mapSummaries() {
        final List<MapSummary> out = new ArrayList<>();
        for (final Map.Entry<String, MapProject> e : this.projects.entrySet()) {
            out.add(new MapSummary(e.getKey(), e.getValue().placedNodes().size(),
                    e.getValue().landmarks().size(), e.getKey().equals(this.activeMapId)));
        }
        return out;
    }
}