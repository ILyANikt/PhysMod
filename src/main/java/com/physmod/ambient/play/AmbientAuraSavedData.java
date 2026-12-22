package com.physmod.ambient.play;

import com.physmod.ambient.content.SoundPlayerBlockEntity;
import com.physmod.ambient.zone.ZoneSet;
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
import java.util.regex.Pattern;

/**
 * Per-dimension persistent registry of command-created entity/player/tag/team proximity ambient
 * sound auras ({@code frontmine_ambient_auras.dat}). Zero placed Sound Player block required.
 *
 * <p>Dedicated-server safe (zero client imports). Evaluated directly by {@link PlaybackEngine}
 * alongside {@link SoundPlayerSavedData} with smooth spatial proximity fade, enter/exit fade,
 * moving-entity origin sync, and {@code affectSelf} control.
 */
public final class AmbientAuraSavedData extends SavedData {

    public static final String DATA_NAME = "frontmine_ambient_auras";

    public static final int MAX_ID_LEN = 48;
    public static final int MAX_TARGET_LEN = 64;
    public static final int MAX_TRACK_ID_LEN = SoundPlayerBlockEntity.MAX_TRACK_ID_LENGTH;
    public static final int MIN_RADIUS = SoundPlayerBlockEntity.MIN_FADE_DISTANCE;
    public static final int MAX_RADIUS = SoundPlayerBlockEntity.MAX_FADE_DISTANCE;
    public static final int MIN_VOLUME_PERCENT = 0;
    public static final int MAX_VOLUME_PERCENT = SoundPlayerBlockEntity.MAX_VOLUME_PERCENT;
    public static final int DEFAULT_VOLUME_PERCENT = 100;
    /** Hard per-dimension cap on persisted sound auras (anti-DoS). */
    public static final int MAX_AURAS = 256;

    private static final Pattern VALID_TRACK_ID = Pattern.compile("[a-z0-9_.-]+");
    private static final ZoneSet EMPTY_ZONES = new ZoneSet();

    /**
     * Immutable persistent definition of one proximity ambient sound aura.
     *
     * @param id               unique sanitized aura ID (max {@value #MAX_ID_LEN} chars)
     * @param targetExpr       entity/player anchor target: player name, {@code uuid:<id>},
     *                         {@code tag:<scoreboardTag>}, or {@code team:<teamName>}
     * @param trackId          sound library track ID (max {@value #MAX_TRACK_ID_LEN} chars)
     * @param radius           proximity radius in blocks ({@value #MIN_RADIUS}..{@value #MAX_RADIUS})
     * @param volumePercent    playback volume percent ({@value #MIN_VOLUME_PERCENT}..{@value #MAX_VOLUME_PERCENT})
     * @param spatialFade      smooth proximity distance attenuation when {@code true}
     * @param fadeInOnEnter    smooth fade-in on approach &amp; fade-out on leaving when {@code true}
     * @param affectSelf       whether the anchor player/entity hears their own aura
     * @param muteVanillaMusic whether vanilla Minecraft background music is muted while hearing this aura
     * @param enabled          whether this aura is currently active
     */
    public record AuraEntry(
            String id,
            String targetExpr,
            String trackId,
            int radius,
            int volumePercent,
            boolean spatialFade,
            boolean fadeInOnEnter,
            boolean affectSelf,
            boolean muteVanillaMusic,
            boolean enabled
    ) {
        public AuraEntry {
            id = sanitizeId(id);
            targetExpr = sanitizeTargetExpr(targetExpr);
            trackId = sanitizeTrackId(trackId);
            radius = Math.max(MIN_RADIUS, Math.min(MAX_RADIUS, radius));
            volumePercent = Math.max(MIN_VOLUME_PERCENT, Math.min(MAX_VOLUME_PERCENT, volumePercent));
        }

        public boolean isValid() {
            return !this.id.isEmpty() && !this.targetExpr.isEmpty() && !this.trackId.isEmpty();
        }

        public BlockPos syntheticPos() {
            return auraPos(this.id);
        }

        public SoundPlayerSavedData.Entry toSoundPlayerEntry(final int configRevision) {
            return new SoundPlayerSavedData.Entry(
                    syntheticPos(),
                    EMPTY_ZONES,
                    PlaylistMode.LOOP,
                    this.volumePercent,
                    SoundPlayerBlockEntity.FADE_UNIFORM,
                    0,
                    0,
                    this.muteVanillaMusic,
                    true,
                    this.fadeInOnEnter,
                    this.spatialFade,
                    this.radius,
                    this.targetExpr,
                    this.affectSelf,
                    0,
                    0,
                    false,
                    false,
                    0.0,
                    0.0,
                    0.0,
                    List.of(this.trackId),
                    Math.max(1, configRevision)
            );
        }
    }

    private final Map<String, AuraEntry> entries = new LinkedHashMap<>();
    /** Transient monotonic revisions per aura ID so {@link PlaybackEngine} pushes live edits immediately. */
    private final Map<String, Integer> revisions = new LinkedHashMap<>();
    /** Prebuilt {@link SoundPlayerSavedData.Entry} snapshots for enabled auras (zero per-tick allocation). */
    private final Map<String, SoundPlayerSavedData.Entry> soundEntries = new LinkedHashMap<>();
    private int nextRevision = 2;

    public static AmbientAuraSavedData get(final ServerLevel level) {
        return level.getDataStorage().computeIfAbsent(
                AmbientAuraSavedData::load, AmbientAuraSavedData::new, DATA_NAME);
    }

    /** Inserts or updates an aura in {@code level}. Returns {@code false} if invalid or cap reached. */
    public static boolean upsert(final ServerLevel level, final AuraEntry raw) {
        if (raw == null || !raw.isValid()) {
            return false;
        }
        final AmbientAuraSavedData data = get(level);
        final boolean exists = data.entries.containsKey(raw.id());
        if (!exists && data.entries.size() >= MAX_AURAS) {
            return false;
        }
        final int nextRev = ++data.nextRevision;
        data.entries.put(raw.id(), raw);
        data.revisions.put(raw.id(), nextRev);
        if (raw.enabled()) {
            data.soundEntries.put(raw.id(), raw.toSoundPlayerEntry(nextRev));
        } else {
            data.soundEntries.remove(raw.id());
        }
        data.setDirty();
        return true;
    }

    /** Removes an aura by ID from {@code level}. Returns {@code true} if an entry was removed. */
    public static boolean remove(final ServerLevel level, final String id) {
        final String clean = sanitizeId(id);
        if (clean.isEmpty()) {
            return false;
        }
        final AmbientAuraSavedData data = get(level);
        final AuraEntry removed = data.entries.remove(clean);
        if (removed != null) {
            data.revisions.remove(clean);
            data.soundEntries.remove(clean);
            data.setDirty();
            return true;
        }
        return false;
    }

    /** Removes all auras in {@code level}. Returns the number of entries cleared. */
    public static int clear(final ServerLevel level) {
        final AmbientAuraSavedData data = get(level);
        final int count = data.entries.size();
        if (count > 0) {
            data.entries.clear();
            data.revisions.clear();
            data.soundEntries.clear();
            data.setDirty();
        }
        return count;
    }

    @Nullable
    public static AuraEntry get(final ServerLevel level, final String id) {
        return get(level).getEntry(id);
    }

    public static Collection<AuraEntry> all(final ServerLevel level) {
        return get(level).all();
    }

    @Nullable
    public AuraEntry getEntry(final String id) {
        final String clean = sanitizeId(id);
        return clean.isEmpty() ? null : this.entries.get(clean);
    }

    public Collection<AuraEntry> all() {
        return Collections.unmodifiableCollection(this.entries.values());
    }

    public List<String> allIds() {
        return new ArrayList<>(this.entries.keySet());
    }

    /** Prebuilt {@link SoundPlayerSavedData.Entry} views for all enabled auras (zero allocation per tick). */
    public Collection<SoundPlayerSavedData.Entry> activeSoundEntries() {
        return this.soundEntries.values();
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
     * Derives a deterministic, unique negative-Y synthetic {@link BlockPos} for an aura ID.
     *
     * <p>Uses signed 26-bit X/Z and Y in {@code [-2048..-2033]} so the position is strictly below
     * Minecraft's lowest valid block coordinate ({@code -2032}) AND round-trips losslessly through
     * 64-bit packed {@link BlockPos#asLong()} / {@link BlockPos#of(long)}.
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

    /** Sanitizes a sound library track ID (matches {@link SoundPlayerBlockEntity} track ID rules). */
    public static String sanitizeTrackId(@Nullable final String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        final String trimmed = raw.trim().toLowerCase(Locale.ROOT);
        if (trimmed.length() > MAX_TRACK_ID_LEN || !VALID_TRACK_ID.matcher(trimmed).matches()) {
            return "";
        }
        return trimmed;
    }

    // ------------------------------------------------------------------
    // NBT
    // ------------------------------------------------------------------

    public static AmbientAuraSavedData load(final CompoundTag tag) {
        final AmbientAuraSavedData data = new AmbientAuraSavedData();
        final ListTag list = tag.getList("Auras", Tag.TAG_COMPOUND);
        final int limit = Math.min(list.size(), MAX_AURAS);
        for (int i = 0; i < limit; i++) {
            final CompoundTag e = list.getCompound(i);
            final String id = e.getString("Id");
            final String targetExpr = e.getString("TargetExpr");
            final String trackId = e.getString("TrackId");
            final int radius = e.contains("Radius", Tag.TAG_ANY_NUMERIC)
                    ? e.getInt("Radius") : SoundPlayerBlockEntity.DEFAULT_FADE_DISTANCE;
            final int volume = e.contains("Volume", Tag.TAG_ANY_NUMERIC)
                    ? e.getInt("Volume") : DEFAULT_VOLUME_PERCENT;
            final boolean spatialFade = !e.contains("SpatialFade") || e.getBoolean("SpatialFade");
            final boolean fadeInOnEnter = !e.contains("FadeIn") || e.getBoolean("FadeIn");
            final boolean affectSelf = e.getBoolean("AffectSelf");
            final boolean muteVanilla = e.getBoolean("MuteVanillaMusic");
            final boolean enabled = !e.contains("Enabled") || e.getBoolean("Enabled");

            final AuraEntry entry = new AuraEntry(
                    id, targetExpr, trackId, radius, volume,
                    spatialFade, fadeInOnEnter, affectSelf, muteVanilla, enabled);
            if (!entry.isValid()) {
                continue;
            }
            data.entries.put(entry.id(), entry);
            data.revisions.put(entry.id(), 1);
            if (entry.enabled()) {
                data.soundEntries.put(entry.id(), entry.toSoundPlayerEntry(1));
            }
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
            e.putString("TrackId", entry.trackId());
            e.putInt("Radius", entry.radius());
            e.putInt("Volume", entry.volumePercent());
            e.putBoolean("SpatialFade", entry.spatialFade());
            e.putBoolean("FadeIn", entry.fadeInOnEnter());
            e.putBoolean("AffectSelf", entry.affectSelf());
            e.putBoolean("MuteVanillaMusic", entry.muteVanillaMusic());
            e.putBoolean("Enabled", entry.enabled());
            list.add(e);
        }
        tag.put("Auras", list);
        return tag;
    }
}
