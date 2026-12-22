package com.physmod.postfx.data;

import com.physmod.postfx.model.BuiltInPresets;
import com.physmod.postfx.model.PostFxPreset;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.saveddata.SavedData;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Global server-wide PostFX preset library ({@code frontmine_postfx_presets.dat}, stored on the
 * Overworld {@link net.minecraft.world.level.storage.DimensionDataStorage}).
 *
 * <p>Merges the 16 immutable {@link BuiltInPresets} with up to {@value #MAX_CUSTOM_PRESETS}
 * server-saved custom presets or overrides. Deleting a custom override of a built-in ID reverts it
 * back to the built-in default; pure built-in presets cannot be deleted.
 */
public final class PostFxPresetSavedData extends SavedData {

    public static final String DATA_NAME = "frontmine_postfx_presets";
    public static final int MAX_CUSTOM_PRESETS = 256;

    private final Map<String, PostFxPreset> customPresets = new LinkedHashMap<>();
    /** Transient monotonic revision counter bumped on every mutation (for server engine change detection). */
    private int revision = 1;

    public static PostFxPresetSavedData get(final MinecraftServer server) {
        return server.overworld().getDataStorage().computeIfAbsent(
                PostFxPresetSavedData::load, PostFxPresetSavedData::new, DATA_NAME);
    }

    public int revision() {
        return this.revision;
    }

    public int customCount() {
        return this.customPresets.size();
    }

    /** Looks up a preset by ID (custom/override takes precedence over built-in). */
    @Nullable
    public PostFxPreset getPreset(final String id) {
        final String clean = PostFxPreset.sanitizeId(id);
        if (clean.isEmpty()) {
            return null;
        }
        final PostFxPreset custom = this.customPresets.get(clean);
        if (custom != null) {
            return custom;
        }
        return BuiltInPresets.get(clean);
    }

    /** Returns all merged presets (built-in pack with overrides applied, followed by custom presets). */
    public List<PostFxPreset> allPresets() {
        final Map<String, PostFxPreset> merged = new LinkedHashMap<>(BuiltInPresets.allMap());
        merged.putAll(this.customPresets);
        return Collections.unmodifiableList(new ArrayList<>(merged.values()));
    }

    public Collection<String> allIds() {
        final List<PostFxPreset> all = allPresets();
        final List<String> ids = new ArrayList<>(all.size());
        for (final PostFxPreset p : all) {
            ids.add(p.id());
        }
        return ids;
    }

    /**
     * Inserts or updates a custom/overridden preset.
     *
     * @return {@code true} if stored; {@code false} if ID is invalid or the custom cap would be exceeded.
     */
    public boolean putPreset(final PostFxPreset preset) {
        if (preset == null) {
            return false;
        }
        final PostFxPreset clean = preset.toBuilder().builtIn(false).build();
        if (clean.id().isEmpty()) {
            return false;
        }
        if (!this.customPresets.containsKey(clean.id()) && this.customPresets.size() >= MAX_CUSTOM_PRESETS) {
            return false;
        }
        this.customPresets.put(clean.id(), clean);
        this.revision++;
        setDirty();
        return true;
    }

    /**
     * Deletes a custom preset (or removes a custom override of a built-in preset, restoring the default).
     *
     * @return {@code true} if a custom entry was removed; {@code false} if none existed (including pure built-in).
     */
    public boolean deletePreset(final String id) {
        final String clean = PostFxPreset.sanitizeId(id);
        if (clean.isEmpty()) {
            return false;
        }
        if (this.customPresets.remove(clean) != null) {
            this.revision++;
            setDirty();
            return true;
        }
        return false;
    }

    /**
     * Clones an existing preset (built-in or custom) under {@code dstId} as a new custom preset.
     *
     * @return the newly stored preset, or {@code null} if {@code srcId} was not found, {@code dstId}
     *         is invalid, or the custom cap was reached.
     */
    @Nullable
    public PostFxPreset clonePreset(final String srcId, final String dstId) {
        final PostFxPreset src = getPreset(srcId);
        final String cleanDst = PostFxPreset.sanitizeId(dstId);
        if (src == null || cleanDst.isEmpty()) {
            return null;
        }
        if (!this.customPresets.containsKey(cleanDst) && this.customPresets.size() >= MAX_CUSTOM_PRESETS) {
            return null;
        }
        final PostFxPreset copy = src.toBuilder()
                .id(cleanDst)
                .displayName(cleanDst)
                .builtIn(false)
                .build();
        this.customPresets.put(cleanDst, copy);
        this.revision++;
        setDirty();
        return copy;
    }

    // ------------------------------------------------------------------
    // NBT
    // ------------------------------------------------------------------

    public static PostFxPresetSavedData load(final CompoundTag tag) {
        final PostFxPresetSavedData data = new PostFxPresetSavedData();
        final ListTag list = tag.getList("Presets", Tag.TAG_COMPOUND);
        for (int i = 0; i < list.size() && data.customPresets.size() < MAX_CUSTOM_PRESETS; i++) {
            final PostFxPreset p = PostFxPreset.fromTag(list.getCompound(i)).toBuilder().builtIn(false).build();
            if (!p.id().isEmpty()) {
                data.customPresets.put(p.id(), p);
            }
        }
        return data;
    }

    @Override
    public CompoundTag save(final CompoundTag tag) {
        final ListTag list = new ListTag();
        for (final PostFxPreset p : this.customPresets.values()) {
            list.add(p.toTag());
        }
        tag.put("Presets", list);
        return tag;
    }
}
