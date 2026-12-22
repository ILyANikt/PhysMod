package com.physmod.ambient.play;

import com.physmod.ambient.content.SoundPlayerBlockEntity;
import com.physmod.ambient.zone.ZoneSet;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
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
 * Per-dimension persistent registry of Sound Players ({@code frontmine_sound_players.dat}).
 *
 * <p>Round 10: decouples mega-zones (up to 4096×4096+) from whether the Sound Player block's own
 * chunk is currently loaded. {@link PlaybackEngine} looks up zones from this {@link SavedData}
 * instead of requiring {@code level.hasChunkAt(pos)}, so a player standing 3000 blocks away from
 * the Sound Player block still hears its music even while the anchor chunk is unloaded.
 *
 * <p>Updated whenever a {@link SoundPlayerBlockEntity} loads on the server thread ({@code onLoad})
 * or changes ({@code markChanged}); removed ONLY on real block removal ({@code SoundPlayerBlock.onRemove}),
 * never on chunk unload.
 */
public final class SoundPlayerSavedData extends SavedData {

    public static final String DATA_NAME = "frontmine_sound_players";

    /** Immutable snapshot of one Sound Player's zones and playback configuration. */
    public static final class Entry {
        private final BlockPos pos;
        private final ZoneSet zones;
        private final PlaylistMode mode;
        private final int volumePercent;
        private final int fadeMode;
        private final int timeGate;
        private final int weatherGate;
        private final boolean muteVanillaMusic;
        private final boolean serverSync;
        private final boolean fadeInOnEnter;
        private final boolean spatialFade;
        private final int fadeDistance;
        private final String anchorTarget;
        private final boolean affectAnchorSelf;
        private final int delayMinTicks;
        private final int delayMaxTicks;
        private final boolean delayRandom;
        private final boolean hasPointSource;
        private final double pointX;
        private final double pointY;
        private final double pointZ;
        private final List<String> tracks;
        /** Transient monotonic revision counter (bumped on live config changes). */
        private final int configRevision;

        public Entry(final BlockPos pos, final ZoneSet zones, final PlaylistMode mode,
                     final int volumePercent, final int fadeMode, final int timeGate,
                     final int weatherGate, final boolean muteVanillaMusic, final boolean serverSync,
                     final boolean fadeInOnEnter, final boolean spatialFade, final int fadeDistance,
                     final String anchorTarget, final boolean affectAnchorSelf,
                     final int delayMinTicks, final int delayMaxTicks, final boolean delayRandom,
                     final boolean hasPointSource, final double pointX, final double pointY, final double pointZ,
                     final List<String> tracks, final int configRevision) {
            this.pos = pos.immutable();
            this.zones = zones;
            this.mode = mode;
            this.volumePercent = volumePercent;
            this.fadeMode = fadeMode;
            this.timeGate = timeGate;
            this.weatherGate = weatherGate;
            this.muteVanillaMusic = muteVanillaMusic;
            this.serverSync = serverSync;
            this.fadeInOnEnter = fadeInOnEnter;
            this.spatialFade = spatialFade;
            this.fadeDistance = Math.max(SoundPlayerBlockEntity.MIN_FADE_DISTANCE,
                    Math.min(SoundPlayerBlockEntity.MAX_FADE_DISTANCE, fadeDistance));
            this.anchorTarget = SoundPlayerBlockEntity.sanitizeAnchorTarget(anchorTarget);
            this.affectAnchorSelf = affectAnchorSelf;
            this.delayMinTicks = Math.max(0, Math.min(SoundPlayerBlockEntity.MAX_TRACK_DELAY_TICKS, delayMinTicks));
            this.delayMaxTicks = Math.max(this.delayMinTicks,
                    Math.min(SoundPlayerBlockEntity.MAX_TRACK_DELAY_TICKS, delayMaxTicks));
            this.delayRandom = delayRandom;
            // Mirror the BE's finite-check: NaN/Inf can never reach the playback engine via SavedData.
            this.hasPointSource = hasPointSource
                    && Double.isFinite(pointX) && Double.isFinite(pointY) && Double.isFinite(pointZ);
            this.pointX = Double.isFinite(pointX) ? pointX : 0.0;
            this.pointY = Double.isFinite(pointY) ? pointY : 0.0;
            this.pointZ = Double.isFinite(pointZ) ? pointZ : 0.0;
            this.tracks = Collections.unmodifiableList(new ArrayList<>(tracks));
            this.configRevision = configRevision;
        }

        public BlockPos pos() {
            return this.pos;
        }

        public ZoneSet zones() {
            return this.zones;
        }

        public PlaylistMode mode() {
            return this.mode;
        }

        public int volumePercent() {
            return this.volumePercent;
        }

        public int fadeMode() {
            return this.fadeMode;
        }

        public int timeGate() {
            return this.timeGate;
        }

        public int weatherGate() {
            return this.weatherGate;
        }

        public boolean muteVanillaMusic() {
            return this.muteVanillaMusic;
        }

        public boolean serverSync() {
            return this.serverSync;
        }

        public boolean fadeInOnEnter() {
            return this.fadeInOnEnter;
        }

        public boolean spatialFade() {
            return this.spatialFade;
        }

        public int fadeDistance() {
            return this.fadeDistance;
        }

        public String anchorTarget() {
            return this.anchorTarget;
        }

        public boolean affectAnchorSelf() {
            return this.affectAnchorSelf;
        }

        public int delayMinTicks() {
            return this.delayMinTicks;
        }

        public int delayMaxTicks() {
            return this.delayMaxTicks;
        }

        public boolean delayRandom() {
            return this.delayRandom;
        }

        public boolean hasPointSource() {
            return this.hasPointSource;
        }

        public double pointX() {
            return this.pointX;
        }

        public double pointY() {
            return this.pointY;
        }

        public double pointZ() {
            return this.pointZ;
        }

        public List<String> tracks() {
            return this.tracks;
        }

        public boolean hasPlaylist() {
            return !this.tracks.isEmpty();
        }

        public int configRevision() {
            return this.configRevision;
        }

        boolean sameConfig(final SoundPlayerBlockEntity be) {
            return this.mode == be.getMode()
                    && this.volumePercent == be.getVolumePercent()
                    && this.fadeMode == be.getFadeMode()
                    && this.timeGate == be.getTimeGate()
                    && this.weatherGate == be.getWeatherGate()
                    && this.muteVanillaMusic == be.isMuteVanillaMusic()
                    && this.serverSync == be.isServerSync()
                    && this.fadeInOnEnter == be.isFadeInOnEnter()
                    && this.spatialFade == be.isSpatialFade()
                    && this.fadeDistance == be.getFadeDistance()
                    && this.anchorTarget.equals(be.getAnchorTarget())
                    && this.affectAnchorSelf == be.isAffectAnchorSelf()
                    && this.delayMinTicks == be.getDelayMinTicks()
                    && this.delayMaxTicks == be.getDelayMaxTicks()
                    && this.delayRandom == be.isDelayRandom()
                    && this.hasPointSource == be.hasPointSource()
                    && this.pointX == be.getPointX()
                    && this.pointY == be.getPointY()
                    && this.pointZ == be.getPointZ()
                    && this.tracks.equals(be.getTracks());
        }
    }

    private final Map<BlockPos, Entry> entries = new LinkedHashMap<>();

    public static SoundPlayerSavedData get(final ServerLevel level) {
        return level.getDataStorage().computeIfAbsent(
                SoundPlayerSavedData::load, SoundPlayerSavedData::new, DATA_NAME);
    }

    /** Inserts or updates the persistent snapshot for a Sound Player block entity (server thread). */
    public static void upsert(final ServerLevel level, final SoundPlayerBlockEntity be) {
        final SoundPlayerSavedData data = get(level);
        final BlockPos key = be.getBlockPos().immutable();
        final Entry prev = data.entries.get(key);
        if (prev != null && prev.sameConfig(be) && prev.zones().sameZones(be.getZoneSet())) {
            return; // unchanged (e.g. chunk reload of an already-saved player)
        }
        final int rev;
        if (prev == null) {
            rev = Math.max(1, be.getConfigRevision());
        } else if (prev.sameConfig(be)) {
            rev = prev.configRevision();
        } else {
            rev = prev.configRevision() + 1;
        }
        data.entries.put(key, new Entry(
                key,
                be.getZoneSet().copy(),
                be.getMode(),
                be.getVolumePercent(),
                be.getFadeMode(),
                be.getTimeGate(),
                be.getWeatherGate(),
                be.isMuteVanillaMusic(),
                be.isServerSync(),
                be.isFadeInOnEnter(),
                be.isSpatialFade(),
                be.getFadeDistance(),
                be.getAnchorTarget(),
                be.isAffectAnchorSelf(),
                be.getDelayMinTicks(),
                be.getDelayMaxTicks(),
                be.isDelayRandom(),
                be.hasPointSource(),
                be.getPointX(),
                be.getPointY(),
                be.getPointZ(),
                be.getTracks(),
                rev
        ));
        data.setDirty();
    }

    /** Removes a Sound Player on real block removal (server thread). */
    public static void remove(final ServerLevel level, final BlockPos pos) {
        final SoundPlayerSavedData data = get(level);
        if (data.entries.remove(pos) != null) {
            data.setDirty();
        }
    }

    public Collection<Entry> values() {
        return this.entries.values();
    }

    @Nullable
    public Entry getEntry(final BlockPos pos) {
        return this.entries.get(pos);
    }

    // ------------------------------------------------------------------
    // NBT
    // ------------------------------------------------------------------

    public static SoundPlayerSavedData load(final CompoundTag tag) {
        final SoundPlayerSavedData data = new SoundPlayerSavedData();
        final ListTag list = tag.getList("Players", Tag.TAG_COMPOUND);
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
            final PlaylistMode mode = PlaylistMode.byId(e.getInt("Mode"));
            final int volume = Math.max(0, Math.min(SoundPlayerBlockEntity.MAX_VOLUME_PERCENT, e.getInt("Volume")));
            final int fadeMode = e.getInt("FadeMode") == SoundPlayerBlockEntity.FADE_UNIFORM
                    ? SoundPlayerBlockEntity.FADE_UNIFORM : SoundPlayerBlockEntity.FADE_BY_DISTANCE;
            final int timeGate = AmbientGates.clampTime(e.getInt("TimeGate"));
            final int weatherGate = AmbientGates.clampWeather(e.getInt("WeatherGate"));
            final boolean muteVanilla = !e.contains("MuteVanillaMusic") || e.getBoolean("MuteVanillaMusic");
            final boolean serverSync = !e.contains("ServerSync") || e.getBoolean("ServerSync");
            final boolean fadeInOnEnter = e.getBoolean("FadeIn");
            final boolean spatialFade = e.getBoolean("SpatialFade");
            final int fadeDistance = e.contains("FadeDistance", Tag.TAG_ANY_NUMERIC)
                    ? Math.max(SoundPlayerBlockEntity.MIN_FADE_DISTANCE,
                            Math.min(SoundPlayerBlockEntity.MAX_FADE_DISTANCE, e.getInt("FadeDistance")))
                    : SoundPlayerBlockEntity.DEFAULT_FADE_DISTANCE;
            final String anchorTarget = e.contains("AnchorTarget", Tag.TAG_STRING)
                    ? SoundPlayerBlockEntity.sanitizeAnchorTarget(e.getString("AnchorTarget"))
                    : "";
            final boolean affectAnchorSelf = !e.contains("AffectAnchorSelf") || e.getBoolean("AffectAnchorSelf");
            final int delayMin = e.contains("DelayMin", Tag.TAG_ANY_NUMERIC)
                    ? Math.max(0, Math.min(SoundPlayerBlockEntity.MAX_TRACK_DELAY_TICKS, e.getInt("DelayMin"))) : 0;
            final int delayMax = e.contains("DelayMax", Tag.TAG_ANY_NUMERIC)
                    ? Math.max(delayMin, Math.min(SoundPlayerBlockEntity.MAX_TRACK_DELAY_TICKS, e.getInt("DelayMax")))
                    : delayMin;
            final boolean delayRandom = e.getBoolean("DelayRandom");
            // Point source: legacy entries default to false/0/0/0 (Entry ctor neutralizes NaN/Inf).
            final boolean hasPointSource = e.getBoolean("HasPointSource");
            final double pointX = e.getDouble("PointX");
            final double pointY = e.getDouble("PointY");
            final double pointZ = e.getDouble("PointZ");
            final List<String> rawTracks = new ArrayList<>();
            if (e.contains("Tracks", Tag.TAG_LIST)) {
                final ListTag trackList = e.getList("Tracks", Tag.TAG_STRING);
                for (int t = 0; t < trackList.size() && t < SoundPlayerBlockEntity.MAX_RAW_TRACKS; t++) {
                    rawTracks.add(trackList.getString(t));
                }
            }
            final List<String> tracks = SoundPlayerBlockEntity.sanitizeTracks(rawTracks);
            data.entries.put(pos, new Entry(
                    pos, zones, mode, volume, fadeMode, timeGate, weatherGate,
                    muteVanilla, serverSync, fadeInOnEnter, spatialFade, fadeDistance,
                    anchorTarget, affectAnchorSelf, delayMin, delayMax, delayRandom,
                    hasPointSource, pointX, pointY, pointZ, tracks, 1));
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
            e.putInt("Mode", entry.mode().id());
            e.putInt("Volume", entry.volumePercent());
            e.putInt("FadeMode", entry.fadeMode());
            e.putInt("TimeGate", entry.timeGate());
            e.putInt("WeatherGate", entry.weatherGate());
            e.putBoolean("MuteVanillaMusic", entry.muteVanillaMusic());
            e.putBoolean("ServerSync", entry.serverSync());
            e.putBoolean("FadeIn", entry.fadeInOnEnter());
            e.putBoolean("SpatialFade", entry.spatialFade());
            e.putInt("FadeDistance", entry.fadeDistance());
            e.putString("AnchorTarget", entry.anchorTarget());
            e.putBoolean("AffectAnchorSelf", entry.affectAnchorSelf());
            e.putInt("DelayMin", entry.delayMinTicks());
            e.putInt("DelayMax", entry.delayMaxTicks());
            e.putBoolean("DelayRandom", entry.delayRandom());
            e.putBoolean("HasPointSource", entry.hasPointSource());
            e.putDouble("PointX", entry.pointX());
            e.putDouble("PointY", entry.pointY());
            e.putDouble("PointZ", entry.pointZ());
            final ListTag trackList = new ListTag();
            for (final String track : entry.tracks()) {
                trackList.add(StringTag.valueOf(track));
            }
            e.put("Tracks", trackList);
            list.add(e);
        }
        tag.put("Players", list);
        return tag;
    }
}
