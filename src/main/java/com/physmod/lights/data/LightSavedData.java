package com.physmod.lights.data;

import com.physmod.lights.model.LightData;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.saveddata.SavedData;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Per-dimension persistent registry of decorative lights ({@code frontmine_lights.dat}).
 * Server-thread only; synchronized to clients via {@code frontmine:lights}.
 */
public final class LightSavedData extends SavedData {

    public static final String DATA_NAME = "frontmine_lights";
    public static final int MAX_LIGHTS_PER_DIM = 512;

    private final Map<String, LightData> lights = new LinkedHashMap<>();

    public static LightSavedData get(final ServerLevel level) {
        return level.getDataStorage().computeIfAbsent(LightSavedData::load, LightSavedData::new, DATA_NAME);
    }

    public static LightSavedData load(final CompoundTag tag) {
        final LightSavedData data = new LightSavedData();
        final ListTag list = tag.getList("Lights", Tag.TAG_COMPOUND);
        final int count = Math.min(list.size(), MAX_LIGHTS_PER_DIM);
        for (int i = 0; i < count; i++) {
            final LightData light = LightData.fromTag(list.getCompound(i));
            data.lights.put(light.id(), light);
        }
        return data;
    }

    @Override
    public CompoundTag save(final CompoundTag tag) {
        final ListTag list = new ListTag();
        for (final LightData light : this.lights.values()) {
            list.add(light.toTag());
        }
        tag.put("Lights", list);
        return tag;
    }

    public boolean upsert(final LightData raw) {
        final LightData clean = raw.sanitized();
        if (!this.lights.containsKey(clean.id()) && this.lights.size() >= MAX_LIGHTS_PER_DIM) {
            return false;
        }
        this.lights.put(clean.id(), clean);
        setDirty();
        return true;
    }

    /**
     * Atomically renames an existing light from {@code oldId} to {@code newId}, preserving all
     * properties. Returns the renamed {@link LightData}, or {@code null} if {@code oldId} does not
     * exist or {@code newId} collides with another existing light.
     */
    @Nullable
    public LightData rename(final String oldId, final String newId) {
        final String cleanOld = LightData.sanitizeId(oldId);
        final String cleanNew = LightData.sanitizeId(newId);
        final LightData existing = this.lights.get(cleanOld);
        if (existing == null) {
            return null;
        }
        if (cleanOld.equals(cleanNew)) {
            return existing;
        }
        if (this.lights.containsKey(cleanNew)) {
            return null;
        }
        this.lights.remove(cleanOld);
        final LightData renamed = existing.withId(cleanNew);
        this.lights.put(cleanNew, renamed);
        setDirty();
        return renamed;
    }

    @Nullable
    public LightData setEnabled(final String id, final boolean enabled) {
        final String clean = LightData.sanitizeId(id);
        final LightData existing = this.lights.get(clean);
        if (existing == null) {
            return null;
        }
        final LightData updated = existing.withEnabled(enabled);
        this.lights.put(clean, updated);
        setDirty();
        return updated;
    }

    public List<LightData> setGroupEnabled(final String group, final boolean enabled) {
        if (group == null || group.isBlank()) {
            return List.of();
        }
        final String norm = group.trim();
        final List<LightData> updated = new ArrayList<>();
        for (final Map.Entry<String, LightData> entry : this.lights.entrySet()) {
            if (norm.equalsIgnoreCase(entry.getValue().group())) {
                final LightData next = entry.getValue().withEnabled(enabled);
                entry.setValue(next);
                updated.add(next);
            }
        }
        if (!updated.isEmpty()) {
            setDirty();
        }
        return updated;
    }

    @Nullable
    public LightData get(final String id) {
        return this.lights.get(LightData.sanitizeId(id));
    }

    @Nullable
    public LightData remove(final String id) {
        final LightData removed = this.lights.remove(LightData.sanitizeId(id));
        if (removed != null) {
            setDirty();
        }
        return removed;
    }

    public List<String> removeGroup(final String group) {
        if (group == null || group.isBlank()) {
            return List.of();
        }
        final String norm = group.trim();
        final List<String> removed = new ArrayList<>();
        this.lights.entrySet().removeIf(e -> {
            if (norm.equalsIgnoreCase(e.getValue().group())) {
                removed.add(e.getKey());
                return true;
            }
            return false;
        });
        if (!removed.isEmpty()) {
            setDirty();
        }
        return removed;
    }

    public int clear() {
        final int n = this.lights.size();
        if (n > 0) {
            this.lights.clear();
            setDirty();
        }
        return n;
    }

    public Collection<LightData> all() {
        return Collections.unmodifiableCollection(this.lights.values());
    }

    public int size() {
        return this.lights.size();
    }
}
