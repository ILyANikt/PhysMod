package com.physmod.postfx.play;

import com.physmod.postfx.model.PostFxPreset;
import net.minecraft.core.BlockPos;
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
import java.util.Locale;
import java.util.Map;

/**
 * Per-dimension persistent registry of command-created entity/player/tag/team proximity PostFX
 * &amp; World Atmosphere auras ({@code frontmine_postfx_auras.dat}). Zero placed Visual Field block
 * required.
 *
 * <p>Dedicated-server safe (zero client imports). Designed to be evaluated by
 * {@link PostFxServerEngine} alongside {@link com.physmod.postfx.data.VisualFieldSavedData} with
 * smooth spatial feathering, enter/exit temporal fading, and {@code affectSelf} control.
 */
public final class PostFxAuraSavedData extends SavedData {

    public static final String DATA_NAME = "frontmine_postfx_auras";

    public static final int MAX_ID_LEN = 48;
    public static final int MAX_TARGET_LEN = 64;
    public static final int MAX_PRESET_ID_LEN = 64;
    public static final float MIN_RADIUS = 1.0f;
    public static final float MAX_RADIUS = 256.0f;
    public static final float DEFAULT_RADIUS = 24.0f;
    public static final float MIN_FEATHER = 0.0f;
    public static final float MAX_FEATHER = 64.0f;
    public static final int MIN_FADE_TICKS = 0;
    public static final int MAX_FADE_TICKS = 400;
    public static final int DEFAULT_FADE_IN_TICKS = 20;
    public static final int DEFAULT_FADE_OUT_TICKS = 20;
    public static final int MIN_PRIORITY = -1000;
    public static final int MAX_PRIORITY = 1000;
    public static final int DEFAULT_PRIORITY = 100;
    /** Hard per-dimension cap on persisted PostFX auras (anti-DoS). */
    public static final int MAX_AURAS = 256;

    /**
     * Immutable persistent definition of one proximity PostFX / Atmosphere aura.
     *
     * @param id                 unique sanitized aura ID (max {@value #MAX_ID_LEN} chars)
     * @param targetExpr         entity/player anchor target: player name, {@code uuid:<id>},
     *                           {@code tag:<scoreboardTag>}, or {@code team:<teamName>}
     * @param presetId           PostFX preset ID (empty allowed if atmosphere-only)
     * @param atmospherePresetId optional {@link com.physmod.postfx.model.BuiltInAtmospheres} ID (empty if VFX-only)
     * @param radius             proximity radius in blocks ({@value #MIN_RADIUS}..{@value #MAX_RADIUS})
     * @param edgeFeather        outer spatial feather shell in blocks ({@value #MIN_FEATHER}..{@value #MAX_FEATHER})
     * @param fadeInTicks        temporal enter fade in ticks ({@value #MIN_FADE_TICKS}..{@value #MAX_FADE_TICKS})
     * @param fadeOutTicks       temporal exit fade in ticks ({@value #MIN_FADE_TICKS}..{@value #MAX_FADE_TICKS})
     * @param strength           effect strength multiplier ({@code 0..1})
     * @param priority           compositing priority ({@value #MIN_PRIORITY}..{@value #MAX_PRIORITY})
     * @param affectSelf         whether the anchor player/entity experiences their own aura
     * @param enabled            whether this aura is currently active
     */
    public record AuraEntry(
            String id,
            String targetExpr,
            String presetId,
            String atmospherePresetId,
            float radius,
            float edgeFeather,
            int fadeInTicks,
            int fadeOutTicks,
            float strength,
            int priority,
            boolean affectSelf,
            boolean enabled
    ) {
        public AuraEntry {
            id = sanitizeId(id);
            targetExpr = sanitizeTargetExpr(targetExpr);
            presetId = sanitizeOptionalPresetId(presetId);
            atmospherePresetId = sanitizeOptionalPresetId(atmospherePresetId);
            radius = clampFloat(radius, MIN_RADIUS, MAX_RADIUS, DEFAULT_RADIUS);
            edgeFeather = clampFloat(edgeFeather, MIN_FEATHER, MAX_FEATHER, 0.0f);
            fadeInTicks = Math.max(MIN_FADE_TICKS, Math.min(MAX_FADE_TICKS, fadeInTicks));
            fadeOutTicks = Math.max(MIN_FADE_TICKS, Math.min(MAX_FADE_TICKS, fadeOutTicks));
            strength = clampFloat(strength, 0.0f, 1.0f, 1.0f);
            priority = Math.max(MIN_PRIORITY, Math.min(MAX_PRIORITY, priority));
        }

        public boolean isValid() {
            return !this.id.isEmpty() && !this.targetExpr.isEmpty();
        }

        public boolean hasVfx() {
            return !this.presetId.isEmpty();
        }

        public boolean hasAtmosphere() {
            return !this.atmospherePresetId.isEmpty();
        }

        public BlockPos syntheticPos() {
            return auraPos(this.id);
        }

        public AuraEntry withAtmospherePresetId(@Nullable final String nextAtmospherePresetId) {
            return new AuraEntry(
                    this.id,
                    this.targetExpr,
                    this.presetId,
                    nextAtmospherePresetId == null ? "" : nextAtmospherePresetId,
                    this.radius,
                    this.edgeFeather,
                    this.fadeInTicks,
                    this.fadeOutTicks,
                    this.strength,
                    this.priority,
                    this.affectSelf,
                    this.enabled
            );
        }

        public AuraEntry withEnabled(final boolean nextEnabled) {
            return new AuraEntry(
                    this.id,
                    this.targetExpr,
                    this.presetId,
                    this.atmospherePresetId,
                    this.radius,
                    this.edgeFeather,
                    this.fadeInTicks,
                    this.fadeOutTicks,
                    this.strength,
                    this.priority,
                    this.affectSelf,
                    nextEnabled
            );
        }
    }

    private final Map<String, AuraEntry> entries = new LinkedHashMap<>();
    /** Transient monotonic revision per aura ID (for PostFxServerEngine structural digests). */
    private final Map<String, Integer> revisions = new LinkedHashMap<>();
    private int nextRevision = 2;

    public static PostFxAuraSavedData get(final ServerLevel level) {
        return level.getDataStorage().computeIfAbsent(
                PostFxAuraSavedData::load, PostFxAuraSavedData::new, DATA_NAME);
    }

    /** Inserts or updates an aura in {@code level}. Returns {@code false} if invalid or cap reached. */
    public static boolean upsert(final ServerLevel level, final AuraEntry raw) {
        if (raw == null || !raw.isValid()) {
            return false;
        }
        final PostFxAuraSavedData data = get(level);
        final boolean exists = data.entries.containsKey(raw.id());
        if (!exists && data.entries.size() >= MAX_AURAS) {
            return false;
        }
        final int nextRev = ++data.nextRevision;
        data.entries.put(raw.id(), raw);
        data.revisions.put(raw.id(), nextRev);
        data.setDirty();
        return true;
    }

    /** Removes an aura by ID from {@code level}. Returns {@code true} if an entry was removed. */
    public static boolean remove(final ServerLevel level, final String id) {
        final String clean = sanitizeId(id);
        if (clean.isEmpty()) {
            return false;
        }
        final PostFxAuraSavedData data = get(level);
        if (data.entries.remove(clean) != null) {
            data.revisions.remove(clean);
            data.setDirty();
            return true;
        }
        return false;
    }

    /** Removes all auras in {@code level}. Returns the number of entries cleared. */
    public static int clear(final ServerLevel level) {
        final PostFxAuraSavedData data = get(level);
        final int count = data.entries.size();
        if (count > 0) {
            data.entries.clear();
            data.revisions.clear();
            data.setDirty();
        }
        return count;
    }

    @Nullable
    public static AuraEntry get(final ServerLevel level, final String id) {
        return get(level).getEntry(id);
    }

    public static Collection<AuraEntry> all(final ServerLevel level) {
        return get(level).values();
    }

    @Nullable
    public AuraEntry getEntry(final String id) {
        final String clean = sanitizeId(id);
        return clean.isEmpty() ? null : this.entries.get(clean);
    }

    public Collection<AuraEntry> values() {
        return Collections.unmodifiableCollection(this.entries.values());
    }

    public List<String> allIds() {
        return new ArrayList<>(this.entries.keySet());
    }

    public int size() {
        return this.entries.size();
    }

    public int revision(final String id) {
        final String clean = sanitizeId(id);
        return clean.isEmpty() ? 1 : this.revisions.getOrDefault(clean, 1);
    }

    // ------------------------------------------------------------------
    // Synthetic BlockPos & Sanitizers
    // ------------------------------------------------------------------

    /**
     * Derives a deterministic, unique negative-Y synthetic {@link BlockPos} for a PostFX aura ID.
     *
     * <p>Uses signed 26-bit X/Z and Y in {@code [-2048..-2033]} so it is strictly below Minecraft's
     * lowest valid block coordinate ({@code -2032}) AND round-trips losslessly through 64-bit
     * packed {@link BlockPos#asLong()} / {@code FriendlyByteBuf#writeBlockPos(BlockPos)}.
     */
    public static BlockPos auraPos(final String id) {
        final String clean = sanitizeId(id);
        int h1 = 0x811c9dc5;
        int h2 = 0x9e3779b9;
        for (int i = 0; i < clean.length(); i++) {
            final char c = clean.charAt(i);
            h1 = (h1 ^ c) * 0x01000193;
            h2 = (h2 ^ (c + i * 31)) * 0x85ebca6b;
        }
        h1 ^= (h1 >>> 16);
        h2 ^= (h2 >>> 15);
        final int x = (h1 << 6) >> 6;
        final int z = (h2 << 6) >> 6;
        final int y = -2048 + Math.floorMod(h1 ^ h2, 16);
        return new BlockPos(x, y, z);
    }

    /** Strict aura ID sanitizer: lowercase {@code [a-z0-9_.-]}, max {@value #MAX_ID_LEN} chars, no {@code ..}. */
    public static String sanitizeId(@Nullable final String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        final String lower = raw.trim().toLowerCase(Locale.ROOT);
        final StringBuilder sb = new StringBuilder(Math.min(lower.length(), MAX_ID_LEN));
        for (int i = 0; i < lower.length() && sb.length() < MAX_ID_LEN; i++) {
            final char c = lower.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || c == '_' || c == '-' || c == '.') {
                sb.append(c);
            }
        }
        final String out = sb.toString();
        if (out.isEmpty() || out.contains("..")) {
            return "";
        }
        return out;
    }

    /**
     * Sanitizes an anchor target expression ({@code playerName}, {@code uuid:<id>},
     * {@code tag:<scoreboardTag>}, or {@code team:<teamName>}), stripping control characters and
     * capping length to {@value #MAX_TARGET_LEN}.
     */
    public static String sanitizeTargetExpr(@Nullable final String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        final StringBuilder sb = new StringBuilder(Math.min(raw.length(), MAX_TARGET_LEN));
        for (int i = 0; i < raw.length(); ) {
            final int cp = raw.codePointAt(i);
            final int charCount = Character.charCount(cp);
            i += charCount;
            if (Character.isISOControl(cp)) {
                continue;
            }
            if (sb.length() + charCount > MAX_TARGET_LEN) {
                break;
            }
            sb.appendCodePoint(cp);
        }
        final String trimmed = sb.toString().trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        final String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.startsWith("tag:")) {
            final String rest = trimmed.substring(4).trim();
            return rest.isEmpty() ? "" : "tag:" + rest;
        }
        if (lower.startsWith("team:")) {
            final String rest = trimmed.substring(5).trim();
            return rest.isEmpty() ? "" : "team:" + rest;
        }
        if (lower.startsWith("uuid:")) {
            final String rest = trimmed.substring(5).trim().toLowerCase(Locale.ROOT);
            return rest.isEmpty() ? "" : "uuid:" + rest;
        }
        return trimmed;
    }

    private static String sanitizeOptionalPresetId(@Nullable final String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        final String clean = PostFxPreset.sanitizeId(raw);
        return clean.length() > MAX_PRESET_ID_LEN ? clean.substring(0, MAX_PRESET_ID_LEN) : clean;
    }

    private static float clampFloat(final float v, final float lo, final float hi, final float fallback) {
        if (!Float.isFinite(v)) {
            return fallback;
        }
        return Math.max(lo, Math.min(hi, v));
    }

    // ------------------------------------------------------------------
    // NBT
    // ------------------------------------------------------------------

    public static PostFxAuraSavedData load(final CompoundTag tag) {
        final PostFxAuraSavedData data = new PostFxAuraSavedData();
        final ListTag list = tag.getList("Auras", Tag.TAG_COMPOUND);
        final int limit = Math.min(list.size(), MAX_AURAS);
        for (int i = 0; i < limit; i++) {
            final CompoundTag e = list.getCompound(i);
            final String id = e.getString("Id");
            final String targetExpr = e.getString("TargetExpr");
            final String presetId = e.contains("PresetId", Tag.TAG_STRING) ? e.getString("PresetId") : "";
            final String atmoId = e.contains("AtmospherePresetId", Tag.TAG_STRING)
                    ? e.getString("AtmospherePresetId") : "";
            final float radius = e.contains("Radius", Tag.TAG_ANY_NUMERIC)
                    ? e.getFloat("Radius") : DEFAULT_RADIUS;
            final float edgeFeather = e.contains("EdgeFeather", Tag.TAG_ANY_NUMERIC)
                    ? e.getFloat("EdgeFeather") : 0.0f;
            final int fadeInTicks = e.contains("FadeInTicks", Tag.TAG_ANY_NUMERIC)
                    ? e.getInt("FadeInTicks") : DEFAULT_FADE_IN_TICKS;
            final int fadeOutTicks = e.contains("FadeOutTicks", Tag.TAG_ANY_NUMERIC)
                    ? e.getInt("FadeOutTicks") : DEFAULT_FADE_OUT_TICKS;
            final float strength = e.contains("Strength", Tag.TAG_ANY_NUMERIC)
                    ? e.getFloat("Strength") : 1.0f;
            final int priority = e.contains("Priority", Tag.TAG_ANY_NUMERIC)
                    ? e.getInt("Priority") : DEFAULT_PRIORITY;
            final boolean affectSelf = e.getBoolean("AffectSelf");
            final boolean enabled = !e.contains("Enabled") || e.getBoolean("Enabled");

            final AuraEntry entry = new AuraEntry(
                    id, targetExpr, presetId, atmoId,
                    radius, edgeFeather, fadeInTicks, fadeOutTicks,
                    strength, priority, affectSelf, enabled);
            if (!entry.isValid()) {
                continue;
            }
            data.entries.put(entry.id(), entry);
            data.revisions.put(entry.id(), 1);
        }
        return data;
    }

    @Override
    public CompoundTag save(final CompoundTag tag) {
        final ListTag list = new ListTag();
        for (final AuraEntry entry : this.entries.values()) {
            final CompoundTag e = new CompoundTag();
            e.putString("Id", entry.id());
            e.putString("TargetExpr", entry.targetExpr());
            e.putString("PresetId", entry.presetId());
            e.putString("AtmospherePresetId", entry.atmospherePresetId());
            e.putFloat("Radius", entry.radius());
            e.putFloat("EdgeFeather", entry.edgeFeather());
            e.putInt("FadeInTicks", entry.fadeInTicks());
            e.putInt("FadeOutTicks", entry.fadeOutTicks());
            e.putFloat("Strength", entry.strength());
            e.putInt("Priority", entry.priority());
            e.putBoolean("AffectSelf", entry.affectSelf());
            e.putBoolean("Enabled", entry.enabled());
            list.add(e);
        }
        tag.put("Auras", list);
        return tag;
    }
}
