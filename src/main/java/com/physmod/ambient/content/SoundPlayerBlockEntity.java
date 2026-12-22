package com.physmod.ambient.content;

import com.physmod.ambient.menu.SoundPlayerMenu;
import com.physmod.ambient.play.AmbientGates;
import com.physmod.ambient.play.PlaylistMode;
import com.physmod.ambient.play.SoundPlayerRegistry;
import com.physmod.ambient.play.SoundPlayerSavedData;
import com.physmod.ambient.zone.ZoneSet;
import com.physmod.config.PhysModServerConfig;
import com.physmod.registry.ModBlockEntities;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.MenuProvider;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Sound Player block entity: the anchor of a composite ambient region and its playlist configuration.
 *
 * <p>Persisted state (BE-attached NBT, the original CustomAmbient approach):
 * <ul>
 *   <li>{@code Zones} — {@link ZoneSet} ListTag of cuboids (add/cut CSG).</li>
 *   <li>{@code Mode} — {@link PlaylistMode} ordinal.</li>
 *   <li>{@code Volume} — playlist volume percent {@code [0,100]}.</li>
 *   <li>{@code FadeMode} — 0 = Uniform (stereo music), 1 = ByDistance (positional).</li>
 *   <li>{@code TimeGate} / {@code WeatherGate} — see {@code AmbientGates}.</li>
 *   <li>{@code Tracks} — ordered ListTag of library track ids.</li>
 * </ul>
 *
 * <p>Playback itself is server-authoritative and lives in {@code PlaybackEngine} (per-player state),
 * not here. The BE registers itself in {@link SoundPlayerRegistry} on load so the engine can find
 * zones without scanning every block entity.
 */
public class SoundPlayerBlockEntity extends BlockEntity implements MenuProvider {

    public static final int FADE_UNIFORM = 0;
    public static final int FADE_BY_DISTANCE = 1;
    /** Maximum playlist volume percent (300% ≈ +9.5 dB boost, soft-clipped on the client). */
    public static final int MAX_VOLUME_PERCENT = 300;
    public static final int MIN_FADE_DISTANCE = 1;
    public static final int MAX_FADE_DISTANCE = 256;
    public static final int DEFAULT_FADE_DISTANCE = 24;
    /** Maximum inter-track queue delay in ticks (600 s). Internal unit is TICKS; seconds only at GUI/command edges. */
    public static final int MAX_TRACK_DELAY_TICKS = 12000;

    /** Wire/NBT bound for a single track id (matches the GUI / library id format). */
    public static final int MAX_TRACK_ID_LENGTH = 64;
    /** Wire/NBT bound for an entity/player anchor target (username, UUID, or {@code tag:<name>}). */
    public static final int MAX_ANCHOR_TARGET_LENGTH = 64;
    /**
     * Hard bound on RAW track entries accepted from the network or NBT before validation (anti-DoS:
     * a hostile packet / corrupted save must not allocate an unbounded list). The validated playlist
     * itself is additionally capped by {@code ambientPlay.maxPlaylistTracks} (default 64).
     */
    public static final int MAX_RAW_TRACKS = 256;
    private static final Pattern VALID_TRACK_ID = Pattern.compile("[a-z0-9_.-]+");

    private final ZoneSet zones = new ZoneSet();
    private PlaylistMode mode = PlaylistMode.byId(PhysModServerConfig.getAmbientPlayDefaultMode());
    private int volumePercent = 100;
    /** Round 9: default to Uniform (0) so large ambient zones play evenly even for mono files;
     *  players can still switch to ByDistance (1) in the Sound Player GUI for positional sources. */
    private int fadeMode = FADE_UNIFORM;
    private int timeGate = 0;
    private int weatherGate = 0;
    /** Round 10: mute vanilla Minecraft background music while playing/fading in this zone (default true). */
    private boolean muteVanillaMusic = true;
    /** Round 10: shared server zone clock so all players hear the same moment and re-entry doesn't restart from 0 (default true). */
    private boolean serverSync = true;
    /** Optional smooth fade-in when entering/re-entering the zone (default false). */
    private boolean fadeInOnEnter = false;
    /** Optional spatial proximity fade-in/fade-out driven by distance to this block (default false). */
    private boolean spatialFade = false;
    /** Distance radius (blocks) for spatial proximity fade [{@value #MIN_FADE_DISTANCE}..{@value #MAX_FADE_DISTANCE}]. */
    private int fadeDistance = DEFAULT_FADE_DISTANCE;
    /** Optional entity/player proximity anchor (empty = standard zone/block mode; player name, UUID, or {@code tag:<name>}). */
    private String anchorTarget = "";
    /** When {@code false}, the anchor player themselves does not hear this proximity sound (default {@code true}). */
    private boolean affectAnchorSelf = true;
    /** Inter-track queue delay lower bound (ticks, {@code [0, MAX_TRACK_DELAY_TICKS]}). Default 0 (no gap). */
    private int delayMinTicks = 0;
    /** Inter-track queue delay upper bound (ticks, normalized {@code >= delayMinTicks}). Default 0. */
    private int delayMaxTicks = 0;
    /** When {@code true}, the gap is rolled uniformly in {@code [delayMinTicks, delayMaxTicks]}; else fixed at min. */
    private boolean delayRandom = false;
    /** When {@code true}, ALL tracks originate from the exact world point {@code (pointX, pointY, pointZ)}
     *  (may be in mid-air), overriding entity-anchor / block-center / player origins. */
    private boolean hasPointSource = false;
    private double pointX = 0.0;
    private double pointY = 0.0;
    private double pointZ = 0.0;
    private final List<String> tracks = new ArrayList<>();
    /** Monotonic counter bumped on every {@link #applyConfig} so {@code PlaybackEngine} immediately
     *  reacts to live GUI edits (volume, fadeMode, mode, playlist) while players are inside the zone. */
    private int configRevision;

    public SoundPlayerBlockEntity(final BlockPos pos, final BlockState state) {
        super(ModBlockEntities.SOUND_PLAYER.get(), pos, state);
    }

    // ------------------------------------------------------------------
    // Accessors
    // ------------------------------------------------------------------

    public ZoneSet getZoneSet() {
        return this.zones;
    }

    public PlaylistMode getMode() {
        return this.mode;
    }

    public int getVolumePercent() {
        return this.volumePercent;
    }

    public int getFadeMode() {
        return this.fadeMode;
    }

    public int getTimeGate() {
        return this.timeGate;
    }

    public int getWeatherGate() {
        return this.weatherGate;
    }

    public boolean isMuteVanillaMusic() {
        return this.muteVanillaMusic;
    }

    public boolean isServerSync() {
        return this.serverSync;
    }

    public boolean isFadeInOnEnter() {
        return this.fadeInOnEnter;
    }

    public boolean isSpatialFade() {
        return this.spatialFade;
    }

    public int getFadeDistance() {
        return this.fadeDistance;
    }

    public String getAnchorTarget() {
        return this.anchorTarget;
    }

    public boolean isAffectAnchorSelf() {
        return this.affectAnchorSelf;
    }

    public int getDelayMinTicks() {
        return this.delayMinTicks;
    }

    public int getDelayMaxTicks() {
        return this.delayMaxTicks;
    }

    public boolean isDelayRandom() {
        return this.delayRandom;
    }

    public boolean hasPointSource() {
        return this.hasPointSource;
    }

    public double getPointX() {
        return this.pointX;
    }

    public double getPointY() {
        return this.pointY;
    }

    public double getPointZ() {
        return this.pointZ;
    }

    /** Non-finite coordinates (NaN/Inf from a hostile packet or corrupted save) fall back to 0. */
    private static double finiteOrZero(final double v) {
        return Double.isFinite(v) ? v : 0.0;
    }

    public List<String> getTracks() {
        return this.tracks;
    }

    public boolean hasPlaylist() {
        return !this.tracks.isEmpty();
    }

    public int getConfigRevision() {
        return this.configRevision;
    }

    /**
     * Shared anchor-target validator used by the C2S config packet, NBT load, SavedData load, and GUI.
     * Strips control characters, trims whitespace, and bounds length to {@value #MAX_ANCHOR_TARGET_LENGTH}.
     */
    public static String sanitizeAnchorTarget(@Nullable final String raw) {
        if (raw == null) {
            return "";
        }
        final String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        final StringBuilder sb = new StringBuilder(Math.min(trimmed.length(), MAX_ANCHOR_TARGET_LENGTH));
        for (int i = 0; i < trimmed.length() && sb.length() < MAX_ANCHOR_TARGET_LENGTH; i++) {
            final char c = trimmed.charAt(i);
            if (c >= 0x20 && c != 0x7F) {
                sb.append(c);
            }
        }
        return sb.toString().trim();
    }

    /**
     * Shared track-list validator (audit W4): used by BOTH the C2S config packet and {@link #load}
     * so a corrupted/hand-edited NBT cannot exceed the playlist cap or inject malformed ids (which
     * would also bloat {@link #getUpdateTag()} and kick clients). Caps the count at the configured
     * playlist limit, drops malformed ids, de-duplicates while preserving order.
     */
    public static List<String> sanitizeTracks(final List<String> raw) {
        final int cap = PhysModServerConfig.getAmbientPlayMaxPlaylistTracks();
        final LinkedHashSet<String> seen = new LinkedHashSet<>();
        for (final String id : raw) {
            if (seen.size() >= cap) {
                break;
            }
            if (id != null && !id.isEmpty() && id.length() <= MAX_TRACK_ID_LENGTH
                    && VALID_TRACK_ID.matcher(id).matches()) {
                seen.add(id);
            }
        }
        return new ArrayList<>(seen);
    }

    /** Applies a full validated config snapshot (from the GUI / network) and syncs to clients. */
    public void applyConfig(final PlaylistMode mode, final int volumePercent, final int fadeMode,
                            final int timeGate, final int weatherGate, final boolean muteVanillaMusic,
                            final boolean serverSync, final boolean fadeInOnEnter,
                            final boolean spatialFade, final int fadeDistance,
                            final String anchorTarget, final boolean affectAnchorSelf,
                            final int delayMinTicks, final int delayMaxTicks, final boolean delayRandom,
                            final boolean hasPointSource, final double pointX, final double pointY, final double pointZ,
                            final List<String> tracks) {
        this.mode = mode;
        this.volumePercent = Math.max(0, Math.min(MAX_VOLUME_PERCENT, volumePercent));
        this.fadeMode = fadeMode;
        this.timeGate = timeGate;
        this.weatherGate = weatherGate;
        this.muteVanillaMusic = muteVanillaMusic;
        this.serverSync = serverSync;
        this.fadeInOnEnter = fadeInOnEnter;
        this.spatialFade = spatialFade;
        this.fadeDistance = Math.max(MIN_FADE_DISTANCE, Math.min(MAX_FADE_DISTANCE, fadeDistance));
        this.anchorTarget = sanitizeAnchorTarget(anchorTarget);
        this.affectAnchorSelf = affectAnchorSelf;
        // Queue delay: clamp to [0, MAX_TRACK_DELAY_TICKS] and normalize max >= min (server authority).
        this.delayMinTicks = Math.max(0, Math.min(MAX_TRACK_DELAY_TICKS, delayMinTicks));
        this.delayMaxTicks = Math.max(this.delayMinTicks, Math.min(MAX_TRACK_DELAY_TICKS, delayMaxTicks));
        this.delayRandom = delayRandom;
        // Point source: finite-check every coordinate (server authority); a non-finite value disables
        // the point mode and falls back to 0 so NaN/Inf can never reach the playback engine.
        this.hasPointSource = hasPointSource
                && Double.isFinite(pointX) && Double.isFinite(pointY) && Double.isFinite(pointZ);
        // L-2 (v0.1.42 audit): also range-clamp to world bounds so absurd finite values (±1e300)
        // cannot break GUI reconcile/format; non-finite still neutralized to 0.
        this.pointX = Double.isFinite(pointX) ? Math.max(-3.0e7d, Math.min(3.0e7d, pointX)) : 0.0d;
        this.pointY = Double.isFinite(pointY) ? Math.max(-3.0e7d, Math.min(3.0e7d, pointY)) : 0.0d;
        this.pointZ = Double.isFinite(pointZ) ? Math.max(-3.0e7d, Math.min(3.0e7d, pointZ)) : 0.0d;
        // C1 (v0.1.41 audit): callers may pass the LIVE internal list (be.getTracks() from commands /
        // setPointSource) — copy BEFORE clear() or the playlist would wipe itself on every pass-through.
        final List<String> copy = new ArrayList<>(tracks);
        this.tracks.clear();
        this.tracks.addAll(copy);
        this.configRevision++;
        markChanged();
    }

    /**
     * Convenience pass-through for the wand / commands: changes ONLY the point-source config,
     * keeping every other field at its current value. Marks changed + syncs via {@link #applyConfig}.
     */
    public void setPointSource(final boolean hasPoint, final double px, final double py, final double pz) {
        applyConfig(this.mode, this.volumePercent, this.fadeMode,
                this.timeGate, this.weatherGate, this.muteVanillaMusic,
                this.serverSync, this.fadeInOnEnter, this.spatialFade, this.fadeDistance,
                this.anchorTarget, this.affectAnchorSelf,
                this.delayMinTicks, this.delayMaxTicks, this.delayRandom,
                hasPoint, px, py, pz, this.tracks);
    }

    /** Marks the BE dirty, updates persistent {@link SoundPlayerSavedData}, and pushes an update to tracking clients. */
    public void markChanged() {
        setChanged();
        if (this.level instanceof ServerLevel sl) {
            SoundPlayerSavedData.upsert(sl, this);
            final BlockState state = getBlockState();
            sl.sendBlockUpdated(this.worldPosition, state, state, 3);
        }
    }

    // ------------------------------------------------------------------
    // MenuProvider
    // ------------------------------------------------------------------

    @Override
    public Component getDisplayName() {
        return Component.translatable("block.frontmine.sound_player");
    }

    @Nullable
    @Override
    public AbstractContainerMenu createMenu(final int id, final Inventory inventory, final Player player) {
        return new SoundPlayerMenu(id, inventory, this);
    }

    // ------------------------------------------------------------------
    // Lifecycle / registry
    // ------------------------------------------------------------------

    @Override
    public void onLoad() {
        super.onLoad();
        SoundPlayerRegistry.register(this);
        if (this.level instanceof ServerLevel sl) {
            SoundPlayerSavedData.upsert(sl, this);
        }
    }

    @Override
    public void setRemoved() {
        super.setRemoved();
        SoundPlayerRegistry.unregister(this);
    }

    // ------------------------------------------------------------------
    // NBT
    // ------------------------------------------------------------------

    @Override
    protected void saveAdditional(final CompoundTag tag) {
        super.saveAdditional(tag);
        tag.put("Zones", this.zones.save());
        tag.putInt("Mode", this.mode.id());
        tag.putInt("Volume", this.volumePercent);
        tag.putInt("FadeMode", this.fadeMode);
        tag.putInt("TimeGate", this.timeGate);
        tag.putInt("WeatherGate", this.weatherGate);
        tag.putBoolean("MuteVanillaMusic", this.muteVanillaMusic);
        tag.putBoolean("ServerSync", this.serverSync);
        tag.putBoolean("FadeIn", this.fadeInOnEnter);
        tag.putBoolean("SpatialFade", this.spatialFade);
        tag.putInt("FadeDistance", this.fadeDistance);
        tag.putString("AnchorTarget", this.anchorTarget);
        tag.putBoolean("AffectAnchorSelf", this.affectAnchorSelf);
        tag.putInt("DelayMin", this.delayMinTicks);
        tag.putInt("DelayMax", this.delayMaxTicks);
        tag.putBoolean("DelayRandom", this.delayRandom);
        tag.putBoolean("HasPointSource", this.hasPointSource);
        tag.putDouble("PointX", this.pointX);
        tag.putDouble("PointY", this.pointY);
        tag.putDouble("PointZ", this.pointZ);
        final ListTag trackList = new ListTag();
        for (final String track : this.tracks) {
            trackList.add(StringTag.valueOf(track));
        }
        tag.put("Tracks", trackList);
    }

    @Override
    public void load(final CompoundTag tag) {
        super.load(tag);
        if (tag.contains("Zones", Tag.TAG_LIST)) {
            this.zones.load(tag.getList("Zones", Tag.TAG_COMPOUND));
        }
        this.mode = PlaylistMode.byId(tag.getInt("Mode"));
        this.volumePercent = Math.max(0, Math.min(MAX_VOLUME_PERCENT, tag.getInt("Volume")));
        this.fadeMode = tag.getInt("FadeMode") == FADE_UNIFORM ? FADE_UNIFORM : FADE_BY_DISTANCE;
        // W4: gates are clamped exactly like the C2S path (raw ints from a corrupted save must not
        // reach the engine / menu / update tag).
        this.timeGate = AmbientGates.clampTime(tag.getInt("TimeGate"));
        this.weatherGate = AmbientGates.clampWeather(tag.getInt("WeatherGate"));
        // Default true for legacy saves that predate these fields.
        this.muteVanillaMusic = !tag.contains("MuteVanillaMusic") || tag.getBoolean("MuteVanillaMusic");
        this.serverSync = !tag.contains("ServerSync") || tag.getBoolean("ServerSync");
        // Default false for legacy saves that predate FadeIn / SpatialFade.
        this.fadeInOnEnter = tag.getBoolean("FadeIn");
        this.spatialFade = tag.getBoolean("SpatialFade");
        this.fadeDistance = tag.contains("FadeDistance", Tag.TAG_ANY_NUMERIC)
                ? Math.max(MIN_FADE_DISTANCE, Math.min(MAX_FADE_DISTANCE, tag.getInt("FadeDistance")))
                : DEFAULT_FADE_DISTANCE;
        // Backward-compatible defaults for legacy saves that predate AnchorTarget / AffectAnchorSelf.
        this.anchorTarget = tag.contains("AnchorTarget", Tag.TAG_STRING)
                ? sanitizeAnchorTarget(tag.getString("AnchorTarget"))
                : "";
        this.affectAnchorSelf = !tag.contains("AffectAnchorSelf") || tag.getBoolean("AffectAnchorSelf");
        // Queue delay: legacy saves default to 0/0/false; clamp + normalize max >= min like applyConfig.
        this.delayMinTicks = tag.contains("DelayMin", Tag.TAG_ANY_NUMERIC)
                ? Math.max(0, Math.min(MAX_TRACK_DELAY_TICKS, tag.getInt("DelayMin"))) : 0;
        this.delayMaxTicks = tag.contains("DelayMax", Tag.TAG_ANY_NUMERIC)
                ? Math.max(this.delayMinTicks, Math.min(MAX_TRACK_DELAY_TICKS, tag.getInt("DelayMax")))
                : this.delayMinTicks;
        this.delayRandom = tag.getBoolean("DelayRandom");
        // Point source: legacy saves default to false/0/0/0; corrupted NaN/Inf doubles are neutralized.
        this.pointX = finiteOrZero(tag.getDouble("PointX"));
        this.pointY = finiteOrZero(tag.getDouble("PointY"));
        this.pointZ = finiteOrZero(tag.getDouble("PointZ"));
        this.hasPointSource = tag.getBoolean("HasPointSource")
                && Double.isFinite(this.pointX) && Double.isFinite(this.pointY) && Double.isFinite(this.pointZ);
        this.tracks.clear();
        if (tag.contains("Tracks", Tag.TAG_LIST)) {
            final ListTag trackList = tag.getList("Tracks", Tag.TAG_STRING);
            // W4: bound the raw read, then apply the SAME validator as C2SUpdateConfigPacket
            // (playlist cap + id pattern + de-dup) — keeps getUpdateTag small enough to sync.
            final List<String> raw = new ArrayList<>();
            for (int i = 0; i < trackList.size() && i < MAX_RAW_TRACKS; i++) {
                raw.add(trackList.getString(i));
            }
            this.tracks.addAll(sanitizeTracks(raw));
        }
        this.configRevision++;
    }

    // ------------------------------------------------------------------
    // Client sync (zones + config available to the client BE for rendering / future use)
    // ------------------------------------------------------------------

    @Override
    public CompoundTag getUpdateTag() {
        return saveWithoutMetadata();
    }

    @Nullable
    @Override
    public ClientboundBlockEntityDataPacket getUpdatePacket() {
        return ClientboundBlockEntityDataPacket.create(this);
    }
}