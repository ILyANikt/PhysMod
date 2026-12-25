package com.physmod.mapgen.model;

import com.physmod.mapgen.MapgenTransform;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Vec3i;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.phys.AABB;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * A captured map template (mapgen 13.2): vanilla {@code StructureTemplate} NBT plus full-fidelity
 * metadata — multi-box bounds, typed connectors, root anchor offset, entity snapshots, mod-subsystem
 * snapshots (for 13.5), and spawn weight/quota.
 *
 * <p>All spatial metadata is <b>template-local</b>: {@code boundsBoxes} are relative to the capture min
 * corner (the placement origin), {@code connectors} are relative to the root anchor center, and
 * {@code rootOffset} is the primary anchor block position inside the template. The planner/placer
 * transform them into world space with {@link MapgenTransform} (vanilla mirror/rotation convention).
 *
 * <p>Persisted as {@code frontmine/mapgen/templates/<id>.nbt} by
 * {@link com.physmod.mapgen.data.TemplateLibrary}; the SavedData index keeps only a lightweight summary.
 *
 * <p>Multi-box anchor captures ({@code /fm mapgen captureanchor} / the anchor editor's Capture button)
 * additionally bake a void mask into the structure NBT via {@link #applyVoidMask()}: hull cells outside
 * the union of bounds boxes become {@code structure_void} and are never placed.
 */
public final class MapTemplate {

    public static final int MAX_ID_LEN = 64;
    public static final int MAX_BOUNDS_BOXES = 64;
    public static final int MAX_CONNECTORS = 32;
    public static final int MAX_ENTITIES = 512;
    public static final int MAX_SUBSYSTEMS = 256;
    /** Vanilla structure save limit per axis; our capture enforces the same default ceiling. */
    /** Absolute hard cap per axis; the live limit is [mapgen] maxCaptureAxis (default 128). */
    public static final int MAX_SIZE_AXIS = 256;

    private final String id;
    private String zoneGroup;
    private TemplateRole role;
    private String landmarkName;
    private Vec3i size;
    private BlockPos rootOffset;
    private final List<AABB> boundsBoxes;
    private final List<TemplateConnector> connectors;
    private CompoundTag structureTag;
    /**
     * 13.5 subsystem-transfer snapshots (PART L2 SPI): per-hook sub-tags keyed by
     * {@code SubsystemTransferHook.id()} (e.g. {@code "create"}). Written at capture BEFORE
     * {@code fillFromWorld}, handed back to each hook on place. Empty for legacy templates.
     */
    private CompoundTag transferTag;
    private final List<EntitySnapshot> entities;
    private final List<SubsystemSnapshot> subsystems;
    private double weight;
    private int quota;
    /**
     * 13.6 F1: variant-group id for nested randomization. Empty (default) = no group → the planner's
     * base weighted roulette result is used as-is (legacy byte-identical). A non-empty group makes
     * {@code MapPlanner.pickTemplate} re-pick among the group's compatible members on a DERIVED RNG
     * stream after the base roulette. Persisted as {@code VariantGroup} (omitted when empty;
     * absent-safe on load so pre-13.6 templates keep "").
     */
    private String variantGroup;

    public MapTemplate(final String id) {
        this.id = sanitizeId(id);
        this.zoneGroup = "";
        this.role = TemplateRole.UNKNOWN;
        this.landmarkName = "";
        this.size = new Vec3i(1, 1, 1);
        this.rootOffset = BlockPos.ZERO;
        this.boundsBoxes = new ArrayList<>();
        this.connectors = new ArrayList<>();
        this.structureTag = new CompoundTag();
        this.transferTag = new CompoundTag();
        this.entities = new ArrayList<>();
        this.subsystems = new ArrayList<>();
        this.weight = 1.0d;
        this.quota = 0;
        this.variantGroup = "";
    }

    // ------------------------------------------------------------------
    // Accessors
    // ------------------------------------------------------------------

    public String id() {
        return this.id;
    }

    public String zoneGroup() {
        return this.zoneGroup;
    }

    public MapTemplate zoneGroup(final String zone) {
        this.zoneGroup = clean(zone);
        return this;
    }

    public TemplateRole role() {
        return this.role;
    }

    public MapTemplate role(final TemplateRole role) {
        this.role = role == null ? TemplateRole.UNKNOWN : role;
        return this;
    }

    public String landmarkName() {
        return this.landmarkName;
    }

    public MapTemplate landmarkName(final String name) {
        this.landmarkName = clean(name);
        return this;
    }

    public Vec3i size() {
        return this.size;
    }

    public MapTemplate size(final Vec3i size) {
        this.size = size == null ? new Vec3i(1, 1, 1) : size;
        return this;
    }

    public BlockPos rootOffset() {
        return this.rootOffset;
    }

    public MapTemplate rootOffset(final BlockPos pos) {
        this.rootOffset = pos == null ? BlockPos.ZERO : pos.immutable();
        return this;
    }

    public List<AABB> boundsBoxes() {
        return Collections.unmodifiableList(this.boundsBoxes);
    }

    public List<TemplateConnector> connectors() {
        return Collections.unmodifiableList(this.connectors);
    }

    public CompoundTag structureTag() {
        return this.structureTag;
    }

    public MapTemplate structureTag(final CompoundTag tag) {
        this.structureTag = tag == null ? new CompoundTag() : tag.copy();
        return this;
    }

    /** 13.5 subsystem-transfer snapshot tag (per-hook sub-tags keyed by hook id); never null. */
    public CompoundTag transferTag() {
        return this.transferTag;
    }

    public MapTemplate transferTag(final CompoundTag tag) {
        this.transferTag = tag == null ? new CompoundTag() : tag.copy();
        return this;
    }

    public List<EntitySnapshot> entities() {
        return Collections.unmodifiableList(this.entities);
    }

    public List<SubsystemSnapshot> subsystems() {
        return Collections.unmodifiableList(this.subsystems);
    }

    public double weight() {
        return this.weight;
    }

    public MapTemplate weight(final double weight) {
        this.weight = Double.isFinite(weight) ? Math.max(0.0d, weight) : 1.0d;
        return this;
    }

    /** 0 = unlimited; otherwise the maximum number of this template the planner may place per plan. */
    public int quota() {
        return this.quota;
    }

    public MapTemplate quota(final int quota) {
        this.quota = Math.max(0, quota);
        return this;
    }

    /** 13.6 F1: variant-group id ("" = no group). Cleaned/capped like other metadata strings. */
    public String variantGroup() {
        return this.variantGroup;
    }

    public MapTemplate variantGroup(final String group) {
        this.variantGroup = clean(group);
        return this;
    }

    // ------------------------------------------------------------------
    // Mutators (capture builds the template incrementally)
    // ------------------------------------------------------------------

    public boolean addBoundsBox(final AABB box) {
        if (box == null || this.boundsBoxes.size() >= MAX_BOUNDS_BOXES || !isFiniteBox(box)) {
            return false;
        }
        this.boundsBoxes.add(box);
        return true;
    }

    public boolean addConnector(final TemplateConnector connector) {
        if (connector == null || this.connectors.size() >= MAX_CONNECTORS) {
            return false;
        }
        this.connectors.add(connector);
        return true;
    }

    public boolean addEntity(final EntitySnapshot snapshot) {
        if (snapshot == null || this.entities.size() >= MAX_ENTITIES) {
            return false;
        }
        this.entities.add(snapshot);
        return true;
    }

    public boolean addSubsystem(final SubsystemSnapshot snapshot) {
        if (snapshot == null || this.subsystems.size() >= MAX_SUBSYSTEMS) {
            return false;
        }
        this.subsystems.add(snapshot);
        return true;
    }

    /** Number of block entries in the vanilla structure NBT (cheap; no template parse). */
    public int blockCount() {
        return this.structureTag.contains("blocks", Tag.TAG_LIST)
                ? this.structureTag.getList("blocks", Tag.TAG_COMPOUND).size() : 0;
    }

    /**
     * Transformed multi-box bounds in <b>placement-local</b> space (relative to the placement origin),
     * under the given rotation/mirror. Add the world placement origin to get world-space AABBs.
     * Falls back to the full template footprint when no explicit bounds boxes were captured.
     */
    public List<AABB> transformedBounds(final Rotation rotation, final Mirror mirror) {
        final List<AABB> out = new ArrayList<>();
        if (this.boundsBoxes.isEmpty()) {
            out.add(MapgenTransform.blockAlignedAabb(footprintBox(), rotation, mirror));
            return out;
        }
        for (final AABB box : this.boundsBoxes) {
            out.add(MapgenTransform.blockAlignedAabb(box, rotation, mirror));
        }
        return out;
    }

    /** Axis-aligned template footprint box in template-local space (0,0,0 → size). */
    public AABB footprintBox() {
        return new AABB(0, 0, 0, this.size.getX(), this.size.getY(), this.size.getZ());
    }

    /** Coarse occupancy cell size (blocks per axis) for the void-mask union lookup. */
    private static final int MASK_COARSE_CELL = 8;

    /**
     * Multi-box capture void mask (playtest: multi-box anchor templates). Rewrites every structure
     * block whose cell center lies <b>outside the union of {@link #boundsBoxes()}</b> to
     * {@code minecraft:structure_void} (adding the palette entry when absent) and drops its BE NBT,
     * so a paste of the hull AABB only places the union boxes — everything else stays untouched
     * ("dry"). Entity/subsystem snapshots outside the union are dropped as well.
     *
     * <p>The mask is baked into the vanilla structure NBT, so the existing placer/clear paths need no
     * changes: {@code TemplatePlacer} already excludes {@code structure_void} palette entries from
     * batches, finalize and clear reconstruction. No-op when no bounds boxes were captured.
     *
     * <p><b>Cost (M-2)</b>: a coarse occupancy grid ({@value #MASK_COARSE_CELL} blocks per axis) holds
     * one {@code long} bitmask per coarse cell — bit {@code b} set when bounds box {@code b} could
     * contain any cell center inside that coarse cell (boxes ≤ {@link #MAX_BOUNDS_BOXES} = 64, so one
     * bit each). Build is O(boxes × coarse cells intersected), at most 64 × ceil(axis/8)³ bit-ORs;
     * grid memory ≤ ceil(256/8)³ longs = 256 KB transient. Per block cell the lookup is O(1): an empty
     * coarse cell masks immediately, otherwise only the boxes intersecting that coarse cell run the
     * exact cell-center {@code contains} test (typically 0–2). This replaces the former
     * O(blocks × boxes) full scan (worst case 128³ × 64). Cell-center containment semantics are
     * unchanged; entity/subsystem pruning (≤ 768 entries) keeps the exact scan.
     *
     * @return number of block cells masked to {@code structure_void}
     */
    public int applyVoidMask() {
        if (this.boundsBoxes.isEmpty()
                || !this.structureTag.contains("blocks", Tag.TAG_LIST)
                || !this.structureTag.contains("palette", Tag.TAG_LIST)) {
            return 0;
        }
        // L-1: entity snapshots are the source of truth (full fidelity, passengers preserved); the
        // vanilla structure entity list is redundant and ignored by the placer — never persist it.
        this.structureTag.remove("entities");
        final ListTag palette = this.structureTag.getList("palette", Tag.TAG_COMPOUND);
        final ListTag blocks = this.structureTag.getList("blocks", Tag.TAG_COMPOUND);
        int voidIndex = -1;
        for (int i = 0; i < palette.size(); i++) {
            if ("minecraft:structure_void".equals(palette.getCompound(i).getString("Name"))) {
                voidIndex = i;
                break;
            }
        }
        if (voidIndex < 0) {
            final CompoundTag voidState = new CompoundTag();
            voidState.putString("Name", "minecraft:structure_void");
            palette.add(voidState);
            voidIndex = palette.size() - 1;
        }
        // M-2: build the coarse occupancy grid (conservative superset per coarse cell — the exact
        // cell-center test below still decides). Boxes outside the hull simply mark nothing.
        final int sx = this.size.getX(), sy = this.size.getY(), sz = this.size.getZ();
        long[] grid = null;
        int gy = 0, gz = 0;
        if (sx > 0 && sy > 0 && sz > 0 && this.boundsBoxes.size() <= Long.SIZE) {
            final int gx = (sx + MASK_COARSE_CELL - 1) / MASK_COARSE_CELL;
            gy = (sy + MASK_COARSE_CELL - 1) / MASK_COARSE_CELL;
            gz = (sz + MASK_COARSE_CELL - 1) / MASK_COARSE_CELL;
            grid = new long[gx * gy * gz];
            for (int b = 0; b < this.boundsBoxes.size(); b++) {
                final AABB box = this.boundsBoxes.get(b);
                final long bit = 1L << b;
                final int cx0 = Math.max(0, (int) Math.floor(box.minX / MASK_COARSE_CELL));
                final int cx1 = Math.min(gx - 1, (int) Math.ceil(box.maxX / MASK_COARSE_CELL) - 1);
                final int cy0 = Math.max(0, (int) Math.floor(box.minY / MASK_COARSE_CELL));
                final int cy1 = Math.min(gy - 1, (int) Math.ceil(box.maxY / MASK_COARSE_CELL) - 1);
                final int cz0 = Math.max(0, (int) Math.floor(box.minZ / MASK_COARSE_CELL));
                final int cz1 = Math.min(gz - 1, (int) Math.ceil(box.maxZ / MASK_COARSE_CELL) - 1);
                for (int cx = cx0; cx <= cx1; cx++) {
                    for (int cy = cy0; cy <= cy1; cy++) {
                        for (int cz = cz0; cz <= cz1; cz++) {
                            grid[(cx * gy + cy) * gz + cz] |= bit;
                        }
                    }
                }
            }
        }
        int masked = 0;
        for (int i = 0; i < blocks.size(); i++) {
            final CompoundTag block = blocks.getCompound(i);
            final ListTag p = block.getList("pos", Tag.TAG_INT);
            if (p.size() < 3) {
                continue;
            }
            final int x = p.getInt(0), y = p.getInt(1), z = p.getInt(2);
            // In-hull cells use the O(1) coarse lookup; malformed/out-of-hull positions fall back to
            // the exact scan so legacy payloads keep their original semantics.
            final boolean inside = grid != null && x >= 0 && x < sx && y >= 0 && y < sy && z >= 0 && z < sz
                    ? insideBoundsCoarse(grid, gy, gz, x, y, z)
                    : insideBounds(x + 0.5d, y + 0.5d, z + 0.5d);
            if (!inside) {
                block.putInt("state", voidIndex);
                block.remove("nbt");
                masked++;
            }
        }
        this.entities.removeIf(e -> !insideBounds(e.relPos().x, e.relPos().y, e.relPos().z));
        this.subsystems.removeIf(s -> !insideBounds(
                s.relPos().getX() + 0.5d, s.relPos().getY() + 0.5d, s.relPos().getZ() + 0.5d));
        return masked;
    }

    /**
     * Exact cell-center containment against ONLY the bounds boxes whose bit is set in this cell's
     * coarse occupancy bitmask (M-2). Empty mask → outside in O(1).
     */
    private boolean insideBoundsCoarse(final long[] grid, final int gy, final int gz,
                                       final int x, final int y, final int z) {
        long candidates = grid[((x / MASK_COARSE_CELL) * gy + (y / MASK_COARSE_CELL)) * gz + (z / MASK_COARSE_CELL)];
        while (candidates != 0L) {
            final int b = Long.numberOfTrailingZeros(candidates);
            candidates &= candidates - 1;
            if (this.boundsBoxes.get(b).contains(x + 0.5d, y + 0.5d, z + 0.5d)) {
                return true;
            }
        }
        return false;
    }

    /** True when the point lies inside ANY captured bounds box (template-local space). */
    private boolean insideBounds(final double x, final double y, final double z) {
        for (final AABB box : this.boundsBoxes) {
            if (box.contains(x, y, z)) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------
    // NBT (file payload)
    // ------------------------------------------------------------------

    public CompoundTag toTag() {
        final CompoundTag t = new CompoundTag();
        t.putString("Id", this.id);
        t.putString("Zone", this.zoneGroup);
        t.putString("Role", this.role.serialName());
        t.putString("LandmarkName", this.landmarkName);
        t.putInt("SizeX", this.size.getX());
        t.putInt("SizeY", this.size.getY());
        t.putInt("SizeZ", this.size.getZ());
        t.putInt("RootX", this.rootOffset.getX());
        t.putInt("RootY", this.rootOffset.getY());
        t.putInt("RootZ", this.rootOffset.getZ());
        t.putDouble("Weight", this.weight);
        t.putInt("Quota", this.quota);
        // 13.6 F1/F8: variant group omitted when empty → legacy templates stay byte-compatible.
        if (!this.variantGroup.isEmpty()) {
            t.putString("VariantGroup", this.variantGroup);
        }
        t.put("Structure", this.structureTag.copy());
        if (!this.transferTag.isEmpty()) {
            t.put("Transfer", this.transferTag.copy());
        }

        final ListTag boxes = new ListTag();
        for (final AABB box : this.boundsBoxes) {
            final CompoundTag bt = new CompoundTag();
            bt.putDouble("MinX", box.minX);
            bt.putDouble("MinY", box.minY);
            bt.putDouble("MinZ", box.minZ);
            bt.putDouble("MaxX", box.maxX);
            bt.putDouble("MaxY", box.maxY);
            bt.putDouble("MaxZ", box.maxZ);
            boxes.add(bt);
        }
        t.put("BoundsBoxes", boxes);

        final ListTag conns = new ListTag();
        for (final TemplateConnector c : this.connectors) {
            conns.add(c.toTag());
        }
        t.put("Connectors", conns);

        final ListTag ents = new ListTag();
        for (final EntitySnapshot e : this.entities) {
            ents.add(e.toTag());
        }
        t.put("Entities", ents);

        final ListTag subs = new ListTag();
        for (final SubsystemSnapshot s : this.subsystems) {
            subs.add(s.toTag());
        }
        t.put("Subsystems", subs);
        return t;
    }

    public static MapTemplate fromTag(final CompoundTag t) {
        final MapTemplate tpl = new MapTemplate(t.getString("Id"));
        tpl.zoneGroup(t.getString("Zone"));
        tpl.role(TemplateRole.byName(t.getString("Role")));
        tpl.landmarkName(t.getString("LandmarkName"));
        tpl.size(new Vec3i(t.getInt("SizeX"), t.getInt("SizeY"), t.getInt("SizeZ")));
        tpl.rootOffset(new BlockPos(t.getInt("RootX"), t.getInt("RootY"), t.getInt("RootZ")));
        tpl.weight(t.getDouble("Weight"));
        tpl.quota(t.getInt("Quota"));
        // 13.6 F1/F8: absent in pre-13.6 templates -> "" (no group, legacy behavior).
        tpl.variantGroup(t.getString("VariantGroup"));
        if (t.contains("Structure", Tag.TAG_COMPOUND)) {
            tpl.structureTag(t.getCompound("Structure"));
        }
        if (t.contains("Transfer", Tag.TAG_COMPOUND)) {
            tpl.transferTag(t.getCompound("Transfer"));
        }
        if (t.contains("BoundsBoxes", Tag.TAG_LIST)) {
            final ListTag boxes = t.getList("BoundsBoxes", Tag.TAG_COMPOUND);
            for (int i = 0; i < boxes.size() && i < MAX_BOUNDS_BOXES; i++) {
                final CompoundTag bt = boxes.getCompound(i);
                final AABB box = new AABB(bt.getDouble("MinX"), bt.getDouble("MinY"), bt.getDouble("MinZ"),
                        bt.getDouble("MaxX"), bt.getDouble("MaxY"), bt.getDouble("MaxZ"));
                tpl.addBoundsBox(box);
            }
        }
        if (t.contains("Connectors", Tag.TAG_LIST)) {
            final ListTag conns = t.getList("Connectors", Tag.TAG_COMPOUND);
            for (int i = 0; i < conns.size() && i < MAX_CONNECTORS; i++) {
                tpl.addConnector(TemplateConnector.fromTag(conns.getCompound(i)));
            }
        }
        if (t.contains("Entities", Tag.TAG_LIST)) {
            final ListTag ents = t.getList("Entities", Tag.TAG_COMPOUND);
            for (int i = 0; i < ents.size() && i < MAX_ENTITIES; i++) {
                tpl.addEntity(EntitySnapshot.fromTag(ents.getCompound(i)));
            }
        }
        if (t.contains("Subsystems", Tag.TAG_LIST)) {
            final ListTag subs = t.getList("Subsystems", Tag.TAG_COMPOUND);
            for (int i = 0; i < subs.size() && i < MAX_SUBSYSTEMS; i++) {
                tpl.addSubsystem(SubsystemSnapshot.fromTag(subs.getCompound(i)));
            }
        }
        return tpl;
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    public static String sanitizeId(@Nullable final String raw) {
        if (raw == null) {
            return "";
        }
        final String trimmed = raw.trim().toLowerCase(Locale.ROOT);
        final StringBuilder sb = new StringBuilder();
        for (int i = 0; i < trimmed.length() && sb.length() < MAX_ID_LEN; i++) {
            final char ch = trimmed.charAt(i);
            if ((ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9') || ch == '_' || ch == '-' || ch == '.') {
                sb.append(ch);
            }
        }
        return sb.toString();
    }

    private static String clean(@Nullable final String s) {
        if (s == null) {
            return "";
        }
        final String trimmed = s.trim();
        return trimmed.length() <= MAX_ID_LEN ? trimmed : trimmed.substring(0, MAX_ID_LEN);
    }

    private static boolean isFiniteBox(final AABB b) {
        return Double.isFinite(b.minX) && Double.isFinite(b.minY) && Double.isFinite(b.minZ)
                && Double.isFinite(b.maxX) && Double.isFinite(b.maxY) && Double.isFinite(b.maxZ)
                && b.maxX > b.minX && b.maxY > b.minY && b.maxZ > b.minZ;
    }
}
