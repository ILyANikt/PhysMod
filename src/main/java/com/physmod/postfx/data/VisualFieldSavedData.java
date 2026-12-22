package com.physmod.postfx.data;

import com.physmod.ambient.zone.ZoneSet;
import com.physmod.postfx.content.VisualFieldBlockEntity;
import com.physmod.postfx.model.VisualFieldConfig;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.saveddata.SavedData;
import org.jetbrains.annotations.Nullable;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Per-dimension persistent registry of Visual Field blocks ({@code frontmine_visual_fields.dat}).
 *
 * <p>Mirrors {@link com.physmod.ambient.play.SoundPlayerSavedData}: decouples mega-zones from
 * whether the anchor block's chunk is loaded. Also supports unloaded-chunk edits via
 * {@link #upsertRaw} (marked {@code dirtyForBe} so the block entity reconciles automatically when
 * its chunk loads).
 */
public final class VisualFieldSavedData extends SavedData {

    public static final String DATA_NAME = "frontmine_visual_fields";

    public static final class Entry {
        private final BlockPos pos;
        private final ZoneSet zones;
        private final VisualFieldConfig config;
        private final int revision;
        /** True when mutated via {@link #upsertRaw} while the anchor chunk was unloaded. */
        private final boolean dirtyForBe;

        public Entry(final BlockPos pos, final ZoneSet zones, final VisualFieldConfig config,
                     final int revision, final boolean dirtyForBe) {
            this.pos = pos.immutable();
            this.zones = zones;
            this.config = config.sanitized();
            this.revision = revision;
            this.dirtyForBe = dirtyForBe;
        }

        public BlockPos pos() {
            return this.pos;
        }

        public ZoneSet zones() {
            return this.zones;
        }

        public VisualFieldConfig config() {
            return this.config;
        }

        public int revision() {
            return this.revision;
        }

        public boolean isDirtyForBe() {
            return this.dirtyForBe;
        }

        /** Stable human-readable label (configured name or coordinates). */
        public String label() {
            return !this.config.name().isEmpty()
                    ? this.config.name()
                    : (this.pos.getX() + "," + this.pos.getY() + "," + this.pos.getZ());
        }
    }

    private final Map<BlockPos, Entry> entries = new LinkedHashMap<>();

    public static VisualFieldSavedData get(final ServerLevel level) {
        return level.getDataStorage().computeIfAbsent(
                VisualFieldSavedData::load, VisualFieldSavedData::new, DATA_NAME);
    }

    /** Inserts or updates the persistent snapshot from a loaded {@link VisualFieldBlockEntity}. */
    public static void upsert(final ServerLevel level, final VisualFieldBlockEntity be) {
        final VisualFieldSavedData data = get(level);
        final BlockPos key = be.getBlockPos().immutable();
        final Entry prev = data.entries.get(key);
        final VisualFieldConfig cfg = be.getConfig().sanitized();
        if (prev != null && !prev.isDirtyForBe()
                && prev.config().equals(cfg)
                && prev.zones().sameZones(be.getZoneSet())) {
            return;
        }
        final int rev = prev == null ? 1 : prev.revision() + 1;
        data.entries.put(key, new Entry(key, be.getZoneSet().copy(), cfg, rev, false));
        data.setDirty();
    }

    /**
     * Inserts or updates a Visual Field entry directly (used for unloaded-chunk wand or command edits).
     * When the anchor chunk is currently loaded and the {@link VisualFieldBlockEntity} no longer
     * exists (e.g. broken via WorldEdit/setblock), purges the ghost entry and returns {@code null}.
     */
    @Nullable
    public static Entry upsertRaw(final ServerLevel level, final BlockPos pos,
                                  final ZoneSet zones, final VisualFieldConfig config) {
        final VisualFieldSavedData data = get(level);
        final BlockPos key = pos.immutable();
        final boolean chunkLoaded = level.hasChunkAt(key);
        VisualFieldBlockEntity loadedBe = null;
        if (chunkLoaded) {
            if (level.getBlockEntity(key) instanceof VisualFieldBlockEntity be) {
                loadedBe = be;
            } else {
                if (data.entries.remove(key) != null) {
                    data.setDirty();
                }
                return null;
            }
        }
        final Entry prev = data.entries.get(key);
        final int rev = prev == null ? 1 : prev.revision() + 1;
        final Entry next = new Entry(key, zones.copy(), config.sanitized(), rev, loadedBe == null);
        data.entries.put(key, next);
        data.setDirty();
        if (loadedBe != null) {
            loadedBe.applyFromSavedData(next.zones(), next.config());
        }
        return next;
    }

    /** Clears the {@code dirtyForBe} marker after a loaded BE reconciled from SavedData. */
    public static void clearDirtyForBe(final ServerLevel level, final BlockPos pos) {
        final VisualFieldSavedData data = get(level);
        final Entry prev = data.entries.get(pos);
        if (prev != null && prev.isDirtyForBe()) {
            data.entries.put(prev.pos(), new Entry(prev.pos(), prev.zones(), prev.config(), prev.revision(), false));
            data.setDirty();
        }
    }

    /** Removes a Visual Field on real block removal. */
    public static void remove(final ServerLevel level, final BlockPos pos) {
        final VisualFieldSavedData data = get(level);
        if (data.entries.remove(pos) != null) {
            data.setDirty();
        }
    }

    @Nullable
    public Entry getByPos(final BlockPos pos) {
        return this.entries.get(pos);
    }

    /**
     * Resolves a Visual Field by either its configured name (case-insensitive) or coordinates
     * ({@code x,y,z} or {@code x_y_z}).
     */
    @Nullable
    public Entry findByNameOrPos(final String query) {
        if (query == null || query.isBlank()) {
            return null;
        }
        final String trimmed = query.trim();
        // 1. Exact/case-insensitive name match
        for (final Entry e : this.entries.values()) {
            if (!e.config().name().isEmpty() && e.config().name().equalsIgnoreCase(trimmed)) {
                return e;
            }
        }
        // 2. Coordinate parse ("x,y,z" or "x_y_z")
        final String[] parts = trimmed.replace('_', ',').split(",");
        if (parts.length == 3) {
            try {
                final int x = Integer.parseInt(parts[0].trim());
                final int y = Integer.parseInt(parts[1].trim());
                final int z = Integer.parseInt(parts[2].trim());
                return this.entries.get(new BlockPos(x, y, z));
            } catch (final NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    public Collection<Entry> values() {
        return this.entries.values();
    }

    public int size() {
        return this.entries.size();
    }

    // ------------------------------------------------------------------
    // NBT
    // ------------------------------------------------------------------

    public static VisualFieldSavedData load(final CompoundTag tag) {
        final VisualFieldSavedData data = new VisualFieldSavedData();
        final ListTag list = tag.getList("Fields", Tag.TAG_COMPOUND);
        for (int i = 0; i < list.size(); i++) {
            final CompoundTag e = list.getCompound(i);
            if (!e.contains("Pos", Tag.TAG_LONG)) {
                continue;
            }
            final BlockPos pos = BlockPos.of(e.getLong("Pos")).immutable();
            final ZoneSet zones = new ZoneSet();
            if (e.contains("Zones", Tag.TAG_LIST)) {
                zones.load(e.getList("Zones", Tag.TAG_COMPOUND));
            }
            final VisualFieldConfig config = e.contains("Config", Tag.TAG_COMPOUND)
                    ? VisualFieldConfig.fromTag(e.getCompound("Config"))
                    : VisualFieldConfig.DEFAULT;
            final boolean dirtyForBe = e.getBoolean("DirtyForBe");
            data.entries.put(pos, new Entry(pos, zones, config, 1, dirtyForBe));
        }
        return data;
    }

    @Override
    public CompoundTag save(final CompoundTag tag) {
        final ListTag list = new ListTag();
        for (final Entry entry : this.entries.values()) {
            final CompoundTag e = new CompoundTag();
            e.putLong("Pos", entry.pos().asLong());
            e.put("Zones", entry.zones().save());
            e.put("Config", entry.config().toTag());
            if (entry.isDirtyForBe()) {
                e.putBoolean("DirtyForBe", true);
            }
            list.add(e);
        }
        tag.put("Fields", list);
        return tag;
    }
}
