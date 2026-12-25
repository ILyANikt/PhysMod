package com.physmod.mapgen.data;

import com.physmod.PhysMod;
import com.physmod.mapgen.model.MapTemplate;
import com.physmod.mapgen.model.TemplateRole;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraftforge.fml.loading.FMLPaths;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Global template library (mapgen 13.2): a lightweight SavedData index
 * ({@code frontmine_mapgen_templates}, stored in the overworld so it is shared across dimensions) plus
 * full-fidelity payload files {@code frontmine/mapgen/templates/<id>.nbt} under the game directory
 * (same convention as the ambient sound library).
 *
 * <p>The index keeps summary metadata so {@code template list} never touches disk per entry; the full
 * {@link MapTemplate} (structure NBT + entities + subsystems + bounds + connectors) is read from the
 * file on demand ({@code place}/{@code info}). Server-thread only.
 *
 * <p><b>Payload cache (M-3)</b>: recently loaded payloads stay in a small access-ordered LRU so repeated
 * GUI Place clicks do not re-read and re-parse the full NBT from disk on the main thread. Bounded by
 * entry count AND total block entries (large templates evict sooner). Cached instances are <b>shared</b>:
 * consumers (placer/planner/commands) treat them as read-only; the only mutator path
 * ({@link #setWeightQuota}) routes through {@link #saveTemplate}, which refreshes the cache entry.
 * {@link #removeTemplate} invalidates. All access is server-thread, so no synchronization is needed.
 */
public final class TemplateLibrary extends SavedData {

    public static final String DATA_NAME = "frontmine_mapgen_templates";
    public static final int MAX_TEMPLATES = 512;
    private static final String TEMPLATE_DIR = "frontmine/mapgen/templates";

    /** Lightweight index entry (persisted in SavedData; no block payload). */
    public static final class IndexEntry {
        public final String id;
        public String zone;
        public TemplateRole role;
        public int sizeX;
        public int sizeY;
        public int sizeZ;
        public int blockCount;
        public int connectorCount;
        public int boundsCount;
        public int entityCount;
        public int subsystemCount;
        public String landmarkName;
        public double weight;
        public int quota;
        /** 13.6 F1: variant-group id ("" = no group); mirrors {@link MapTemplate#variantGroup()}. */
        public String variantGroup;
        /** 13.9: unique non-empty socket tags in appearance order (read-only cache, omit-when-empty). */
        public List<String> socketTags;

        IndexEntry(final String id) {
            this.id = id;
            this.zone = "";
            this.role = TemplateRole.UNKNOWN;
            this.landmarkName = "";
            this.weight = 1.0d;
            this.variantGroup = "";
            this.socketTags = List.of();
        }

        static IndexEntry of(final MapTemplate tpl) {
            final IndexEntry e = new IndexEntry(tpl.id());
            e.zone = tpl.zoneGroup();
            e.role = tpl.role();
            e.sizeX = tpl.size().getX();
            e.sizeY = tpl.size().getY();
            e.sizeZ = tpl.size().getZ();
            e.blockCount = tpl.blockCount();
            e.connectorCount = tpl.connectors().size();
            e.boundsCount = tpl.boundsBoxes().size();
            e.entityCount = tpl.entities().size();
            e.subsystemCount = tpl.subsystems().size();
            e.landmarkName = tpl.landmarkName();
            e.weight = tpl.weight();
            e.quota = tpl.quota();
            e.variantGroup = tpl.variantGroup();
            final java.util.LinkedHashSet<String> tags = new java.util.LinkedHashSet<>();
            for (final com.physmod.mapgen.model.TemplateConnector c : tpl.connectors()) {
                if (c.tag() != null && !c.tag().isEmpty()) {
                    tags.add(c.tag());
                    if (tags.size() >= MapTemplate.MAX_CONNECTORS) {
                        break;
                    }
                }
            }
            e.socketTags = tags.isEmpty() ? List.of() : List.copyOf(tags);
            return e;
        }

        CompoundTag toTag() {
            final CompoundTag t = new CompoundTag();
            t.putString("Id", this.id);
            t.putString("Zone", this.zone);
            t.putString("Role", this.role.serialName());
            t.putInt("SizeX", this.sizeX);
            t.putInt("SizeY", this.sizeY);
            t.putInt("SizeZ", this.sizeZ);
            t.putInt("Blocks", this.blockCount);
            t.putInt("Connectors", this.connectorCount);
            t.putInt("Bounds", this.boundsCount);
            t.putInt("Entities", this.entityCount);
            t.putInt("Subsystems", this.subsystemCount);
            t.putString("LandmarkName", this.landmarkName);
            t.putDouble("Weight", this.weight);
            t.putInt("Quota", this.quota);
            // 13.6 F1/F8: omitted when empty → legacy library index stays byte-compatible.
            if (!this.variantGroup.isEmpty()) {
                t.putString("VariantGroup", this.variantGroup);
            }
            // 13.9: omitted when empty → legacy library index stays byte-compatible.
            if (this.socketTags != null && !this.socketTags.isEmpty()) {
                final ListTag st = new ListTag();
                for (final String tag : this.socketTags) {
                    st.add(net.minecraft.nbt.StringTag.valueOf(tag));
                }
                t.put("SocketTags", st);
            }
            return t;
        }

        static IndexEntry fromTag(final CompoundTag t) {
            final IndexEntry e = new IndexEntry(t.getString("Id"));
            e.zone = t.getString("Zone");
            e.role = TemplateRole.byName(t.getString("Role"));
            e.sizeX = t.getInt("SizeX");
            e.sizeY = t.getInt("SizeY");
            e.sizeZ = t.getInt("SizeZ");
            e.blockCount = t.getInt("Blocks");
            e.connectorCount = t.getInt("Connectors");
            e.boundsCount = t.getInt("Bounds");
            e.entityCount = t.getInt("Entities");
            e.subsystemCount = t.getInt("Subsystems");
            e.landmarkName = t.getString("LandmarkName");
            e.weight = t.getDouble("Weight");
            e.quota = t.getInt("Quota");
            e.variantGroup = t.getString("VariantGroup"); // absent in legacy index -> ""
            if (t.contains("SocketTags", Tag.TAG_LIST)) {
                final ListTag st = t.getList("SocketTags", Tag.TAG_STRING);
                final java.util.LinkedHashSet<String> tags = new java.util.LinkedHashSet<>();
                for (int i = 0; i < st.size() && tags.size() < MapTemplate.MAX_CONNECTORS; i++) {
                    final String clean = com.physmod.mapgen.model.TemplateConnector.cleanTag(st.getString(i));
                    if (!clean.isEmpty()) {
                        tags.add(clean);
                    }
                }
                e.socketTags = tags.isEmpty() ? List.of() : List.copyOf(tags);
            }
            return e;
        }
    }

    private final Map<String, IndexEntry> index = new LinkedHashMap<>();

    /** M-3: max cached payloads (LRU, access-ordered). */
    private static final int MAX_CACHED_TEMPLATES = 8;
    /** M-3: total block entries across the cache — keeps worst-case heap bounded (~100 MB ballpark). */
    private static final int MAX_CACHED_BLOCKS = 500_000;

    /** M-3: bounded LRU of recently loaded full payloads; invalidated/refreshed by save/remove. */
    private final Map<String, MapTemplate> payloadCache = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(final Map.Entry<String, MapTemplate> eldest) {
            if (size() > MAX_CACHED_TEMPLATES) {
                return true;
            }
            int totalBlocks = 0;
            for (final MapTemplate tpl : values()) {
                totalBlocks += tpl.blockCount();
            }
            return totalBlocks > MAX_CACHED_BLOCKS;
        }
    };

    public static TemplateLibrary get(final MinecraftServer server) {
        return server.overworld().getDataStorage()
                .computeIfAbsent(TemplateLibrary::load, TemplateLibrary::new, DATA_NAME);
    }

    public static TemplateLibrary load(final CompoundTag tag) {
        final TemplateLibrary lib = new TemplateLibrary();
        if (tag.contains("Templates", Tag.TAG_LIST)) {
            final ListTag list = tag.getList("Templates", Tag.TAG_COMPOUND);
            for (int i = 0; i < list.size() && i < MAX_TEMPLATES; i++) {
                final IndexEntry e = IndexEntry.fromTag(list.getCompound(i));
                if (!e.id.isEmpty()) {
                    lib.index.put(e.id, e);
                }
            }
        }
        return lib;
    }

    @Override
    public CompoundTag save(final CompoundTag tag) {
        final ListTag list = new ListTag();
        for (final IndexEntry e : this.index.values()) {
            list.add(e.toTag());
        }
        tag.put("Templates", list);
        return tag;
    }

    // ------------------------------------------------------------------
    // File payload
    // ------------------------------------------------------------------

    public static Path templateDir() {
        return FMLPaths.GAMEDIR.get().toAbsolutePath().normalize().resolve(TEMPLATE_DIR);
    }

    public static Path templateFile(final String id) {
        return templateDir().resolve(MapTemplate.sanitizeId(id) + ".nbt");
    }

    /** Writes the full template payload to disk and updates the index. Returns false on IO failure/cap. */
    public boolean saveTemplate(final MapTemplate tpl) {
        if (tpl == null || tpl.id().isEmpty()) {
            return false;
        }
        if (!this.index.containsKey(tpl.id()) && this.index.size() >= MAX_TEMPLATES) {
            return false;
        }
        try {
            final Path file = templateFile(tpl.id());
            Files.createDirectories(file.getParent());
            NbtIo.writeCompressed(tpl.toTag(), file.toFile());
        } catch (final IOException e) {
            PhysMod.LOGGER.warn("[Mapgen] Failed to write template '{}': {}", tpl.id(), e.toString());
            return false;
        }
        this.index.put(tpl.id(), IndexEntry.of(tpl));
        // M-3: refresh the cached payload so later loads see the saved state (capture / weight / quota).
        this.payloadCache.put(tpl.id(), tpl);
        setDirty();
        return true;
    }

    /**
     * Reads the full template payload; null when missing/unreadable. Recently loaded payloads are served
     * from the bounded LRU (M-3) so repeated GUI Place clicks skip the main-thread disk read + NBT parse.
     * The returned instance is shared — treat it as read-only (see class javadoc).
     */
    @Nullable
    public MapTemplate loadTemplate(final String id) {
        final String clean = MapTemplate.sanitizeId(id);
        if (clean.isEmpty()) {
            return null;
        }
        final MapTemplate cached = this.payloadCache.get(clean);
        if (cached != null) {
            return cached;
        }
        final Path file = templateFile(clean);
        if (!Files.isRegularFile(file)) {
            return null;
        }
        try {
            final CompoundTag tag = NbtIo.readCompressed(file.toFile());
            final MapTemplate tpl = MapTemplate.fromTag(tag);
            this.payloadCache.put(clean, tpl);
            return tpl;
        } catch (final IOException e) {
            PhysMod.LOGGER.warn("[Mapgen] Failed to read template '{}': {}", clean, e.toString());
            return null;
        }
    }

    /** Removes the index entry, invalidates the cached payload and deletes the payload file. */
    public boolean removeTemplate(final String id) {
        final String clean = MapTemplate.sanitizeId(id);
        this.payloadCache.remove(clean);
        final IndexEntry removed = this.index.remove(clean);
        if (removed != null) {
            setDirty();
        }
        try {
            Files.deleteIfExists(templateFile(clean));
        } catch (final IOException e) {
            PhysMod.LOGGER.warn("[Mapgen] Failed to delete template file '{}': {}", clean, e.toString());
        }
        return removed != null;
    }

    public boolean exists(final String id) {
        return this.index.containsKey(MapTemplate.sanitizeId(id));
    }

    @Nullable
    public IndexEntry entry(final String id) {
        return this.index.get(MapTemplate.sanitizeId(id));
    }

    public Collection<IndexEntry> entries() {
        return Collections.unmodifiableCollection(this.index.values());
    }

    public List<String> ids() {
        return new ArrayList<>(this.index.keySet());
    }

    public int size() {
        return this.index.size();
    }

    /** Updates weight/quota on an existing template (index + payload). */
    public boolean setWeightQuota(final String id, final double weight, final int quota) {
        final MapTemplate tpl = loadTemplate(id);
        if (tpl == null) {
            return false;
        }
        tpl.weight(weight).quota(quota);
        return saveTemplate(tpl);
    }
}
