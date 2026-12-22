package com.physmod.ambient.play;

import com.physmod.PhysMod;
import com.physmod.ambient.content.SoundConfiguratorItem;
import com.physmod.ambient.network.AmbientNetwork;
import com.physmod.ambient.network.S2CClientSoundPlayPacket;
import com.physmod.ambient.network.S2CClientSoundStopPacket;
import com.physmod.ambient.network.S2CStopPacket;
import com.physmod.ambient.pack.AudioDeliveryManager;
import com.physmod.ambient.pack.SoundLibrary;
import com.physmod.ambient.pack.SoundTrack;
import com.physmod.ambient.zone.AmbientZone;
import com.physmod.config.PhysModServerConfig;
import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.DustParticleOptions;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.scores.Team;
import net.minecraftforge.common.util.FakePlayer;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.event.level.LevelEvent;
import net.minecraftforge.event.server.ServerAboutToStartEvent;
import net.minecraftforge.event.server.ServerStoppedEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import org.jetbrains.annotations.Nullable;
import org.joml.Vector3f;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.UUID;

/**
 * Server-authoritative ambient playback engine (the inversion of the original client-side
 * CustomAmbient). Registered on {@code MinecraftForge.EVENT_BUS} from the FrontMine constructor.
 *
 * <p>Every server player tick (END phase) it: finds the Sound Player whose composite zones contain
 * the player's feet and whose time/weather gates pass (from persistent {@link SoundPlayerSavedData},
 * so mega-zones work even when the Sound Player block's chunk is unloaded), then drives either:
 * <ul>
 *   <li><b>Server-synced zone clock</b> ({@code serverSync == true} and {@code LOOP}/{@code SHUFFLE}):
 *       a shared {@link ZoneClock} per {@code (dimension, pos)} advances lazily against
 *       {@code level.getGameTime()}. All players inside the zone hear the same track at the same
 *       timestamp ({@code seekSeconds}), and crossing the zone boundary never restarts from 0.</li>
 *   <li><b>Per-player local playback</b> ({@code !serverSync} or {@code PLAY_ONCE}): each player
 *       has an independent {@link PlayerAmbientState} machine with client-side resume.</li>
 * </ul>
 *
 * <p>Threading: all state lives on the server thread (plain {@link HashMap}s cleaned on logout /
 * respawn / dimension change / level unload / server stop).
 */
public final class PlaybackEngine {

    /** Fallback track length (seconds) when the library has no probed duration. */
    private static final double FALLBACK_DURATION_SECONDS = 60.0;
    /** Round 9: retry cooldown (ticks) after a transient start failure (missing track / 0 vol / engine off). */
    private static final long RETRY_COOLDOWN_TICKS = 40L;
    /** Round 10: cap on lazy ZoneClock catch-up iterations after long idle periods. */
    private static final int MAX_CLOCK_STEPS = 64;
    /** Wand zone-highlight cadence (ticks) and caps (vanilla particle fallback). */
    private static final int HIGHLIGHT_INTERVAL_TICKS = 8;
    private static final int MAX_HIGHLIGHT_ZONES = 4;
    private static final double HIGHLIGHT_RANGE = 64.0;
    private static final double HIGHLIGHT_RANGE_SQR = HIGHLIGHT_RANGE * HIGHLIGHT_RANGE;
    /** B7 (round 3): particle spacing along EVERY edge (blocks) and the per-burst point budget. */
    private static final double HIGHLIGHT_EDGE_STEP = 0.5;
    private static final int MAX_HIGHLIGHT_POINTS = 256;
    /** B7: bigger dust so the outline reads at a glance (was 1.0). */
    private static final float HIGHLIGHT_DUST_SIZE = 1.75F;
    /** Immediate origin re-sync threshold (squared blocks) for moving anchor entities. */
    private static final double ANCHOR_RESYNC_DIST_SQR = 1.5 * 1.5;
    /** Periodic origin re-sync cadence (ticks) while an anchor entity is moving. */
    private static final long ANCHOR_RESYNC_INTERVAL_TICKS = 5L;
    /** Minimum squared displacement (blocks²) considered moving for periodic origin re-sync. */
    private static final double ANCHOR_MIN_MOVE_SQR = 0.05 * 0.05;

    /** Result of matching a player against a Sound Player entry ({@code anchorPos} non-null for entity proximity). */
    private record TargetMatch(SoundPlayerSavedData.Entry entry, @Nullable Vec3 anchorPos) {
    }

    /** Last live anchor origin pushed to a player (used to smoothly track moving anchor entities). */
    private static final class AnchorOriginState {
        double x;
        double y;
        double z;
        long lastSyncTick;
    }

    /** Key for a shared server zone clock. */
    private record ZoneKey(ResourceKey<Level> dim, BlockPos pos) {
    }

    /** Shared server playback clock for one Sound Player (used when {@code serverSync == true}). */
    private static final class ZoneClock {
        @Nullable
        String currentTrack;
        int trackIndex;
        long startTick;
        long durationTicks;
        long shuffleSeed;
        /** Inter-track silence (ticks) inserted AFTER the current track before the next one starts. */
        long gapTicks;
    }

    /** Server-thread-only per-player playback state. */
    private static final Map<UUID, PlayerAmbientState> STATES = new HashMap<>();
    /** Server-thread-only shared clocks per Sound Player (for {@code serverSync}). */
    private static final Map<ZoneKey, ZoneClock> ZONE_CLOCKS = new HashMap<>();
    /** Server-thread-only last sent anchor origin per player (for smooth moving-entity proximity re-sync). */
    private static final Map<UUID, AnchorOriginState> ANCHOR_ORIGINS = new HashMap<>();

    private PlaybackEngine() {
    }

    // ------------------------------------------------------------------
    // Forge events
    // ------------------------------------------------------------------

    @SubscribeEvent
    public static void onPlayerTick(final TickEvent.PlayerTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        if (event.player.level().isClientSide()) {
            return;
        }
        if (event.player instanceof ServerPlayer player && !(player instanceof FakePlayer)) {
            tickPlayer(player);
        }
    }

    @SubscribeEvent
    public static void onPlayerLoggedOut(final PlayerEvent.PlayerLoggedOutEvent event) {
        ANCHOR_ORIGINS.remove(event.getEntity().getUUID());
        if (event.getEntity() instanceof ServerPlayer player) {
            final PlayerAmbientState st = STATES.remove(player.getUUID());
            if (st != null) {
                sendStop(player, st);
            }
        } else {
            STATES.remove(event.getEntity().getUUID());
        }
    }

    @SubscribeEvent
    public static void onPlayerRespawn(final PlayerEvent.PlayerRespawnEvent event) {
        if (event.getEntity() instanceof ServerPlayer player) {
            stopAndClear(player);
        }
    }

    @SubscribeEvent
    public static void onPlayerChangedDimension(final PlayerEvent.PlayerChangedDimensionEvent event) {
        if (event.getEntity() instanceof ServerPlayer player) {
            stopAndClear(player);
        }
    }

    @SubscribeEvent
    public static void onLevelUnload(final LevelEvent.Unload event) {
        // W1: Unload also fires for ClientLevel (respawn / dimension change in singleplayer);
        // clearing on the client event would wipe the SERVER registry of the same dimension and
        // kill ambient after the first death. Only a real server level unload may clear it.
        if (event.getLevel() instanceof ServerLevel sl) {
            final ResourceKey<Level> dim = sl.dimension();
            SoundPlayerRegistry.clearDimension(dim);
            ZONE_CLOCKS.keySet().removeIf(k -> k.dim().equals(dim));
        }
    }

    @SubscribeEvent
    public static void onServerAboutToStart(final ServerAboutToStartEvent event) {
        reset();
    }

    @SubscribeEvent
    public static void onServerStopped(final ServerStoppedEvent event) {
        reset();
    }

    // ------------------------------------------------------------------
    // Public API
    // ------------------------------------------------------------------

    /** Stops every player currently hearing the Sound Player at {@code pos} (block broken / replaced). */
    public static void stopForBlock(final Level level, final BlockPos pos) {
        if (level.isClientSide()) {
            return;
        }
        final ResourceKey<Level> dim = level.dimension();
        ZONE_CLOCKS.remove(new ZoneKey(dim, pos));
        final MinecraftServer server = level.getServer();
        if (server == null) {
            return;
        }
        for (final Map.Entry<UUID, PlayerAmbientState> entry : STATES.entrySet()) {
            final PlayerAmbientState st = entry.getValue();
            if (st.matches(dim, pos)) {
                final ServerPlayer player = server.getPlayerList().getPlayer(entry.getKey());
                if (player != null) {
                    sendStop(player, st);
                }
                ANCHOR_ORIGINS.remove(entry.getKey());
                st.clear();
            }
        }
    }

    /** Player-initiated track skip (C2S SkipTrack): advances the playlist immediately. */
    public static void skipTrack(final ServerPlayer player, final BlockPos pos) {
        final ServerLevel level = player.serverLevel();
        final SoundPlayerSavedData.Entry entry = SoundPlayerSavedData.get(level).getEntry(pos);
        if (entry == null || !entry.hasPlaylist()) {
            return;
        }
        final ResourceKey<Level> dim = level.dimension();
        if (usesZoneClock(entry)) {
            final ZoneClock clock = skipZoneClock(level, entry);
            if (clock == null || clock.currentTrack == null) {
                return;
            }
            final SoundTrack track = findTrack(clock.currentTrack);
            if (track == null) {
                return;
            }
            final MinecraftServer server = level.getServer();
            for (final Map.Entry<UUID, PlayerAmbientState> mapEntry : STATES.entrySet()) {
                final PlayerAmbientState pst = mapEntry.getValue();
                if (!pst.matches(dim, pos) || !pst.playing || pst.fading) {
                    continue;
                }
                final ServerPlayer listener = server.getPlayerList().getPlayer(mapEntry.getKey());
                if (listener == null || !AmbientNetwork.usesClientSoundEngine(listener)) {
                    continue;
                }
                sendStop(listener, pst);
                pst.clearInstance();
                if (entry.volumePercent() > 0) {
                    final Vec3 anchorPos = resolveAnchorPos(level, listener, entry);
                    sendSyncedPlay(pst, listener, level, entry, clock, track, 0.0F, false, anchorPos);
                }
            }
            return;
        }

        final PlayerAmbientState st = STATES.get(player.getUUID());
        if (st == null || !st.matches(dim, pos)) {
            return;
        }
        sendStop(player, st);
        st.clearInstance();
        st.finished = false;
        st.inGap = false;
        st.retryAfterTick = 0L;
        st.trackIndex = (st.trackIndex + 1) % entry.tracks().size();
        st.shuffleSeed = level.getGameTime() ^ player.getUUID().getLeastSignificantBits();
        final Vec3 anchorPos = resolveAnchorPos(level, player, entry);
        startTrack(st, player, level, entry, false, anchorPos);
    }

    /**
     * Cleans up the shared server {@link ZoneClock} when a command-created ambient aura is removed.
     * Any player currently hearing it will detect {@code match == null} on the next tick and smoothly
     * fade out instead of popping abruptly.
     */
    public static void onAuraRemoved(final ServerLevel level, final String id) {
        final String clean = AmbientAuraSavedData.sanitizeId(id);
        if (!clean.isEmpty()) {
            ZONE_CLOCKS.remove(new ZoneKey(level.dimension(), AmbientAuraSavedData.auraPos(clean)));
        }
    }

    /** Cleans up shared server {@link ZoneClock}s for a batch of removed ambient auras. */
    public static void onAurasCleared(final ServerLevel level, final Collection<String> ids) {
        final ResourceKey<Level> dim = level.dimension();
        for (final String id : ids) {
            final String clean = AmbientAuraSavedData.sanitizeId(id);
            if (!clean.isEmpty()) {
                ZONE_CLOCKS.remove(new ZoneKey(dim, AmbientAuraSavedData.auraPos(clean)));
            }
        }
    }

    public static void reset() {
        STATES.clear();
        ZONE_CLOCKS.clear();
        ANCHOR_ORIGINS.clear();
        SoundPlayerRegistry.clearAll();
    }

    // ------------------------------------------------------------------
    // Per-player tick
    // ------------------------------------------------------------------

    private static void tickPlayer(final ServerPlayer player) {
        final ServerLevel level = player.serverLevel();
        final PlayerAmbientState st = STATES.computeIfAbsent(player.getUUID(), k -> new PlayerAmbientState());

        maybeHighlightWand(player, level);

        if (!player.isAlive() || player.isSpectator()) {
            stopAndClear(player, st);
            return;
        }

        final Vec3 feet = player.position();
        final TargetMatch match = findTarget(level, player, feet);

        if (match == null) {
            if (st.playing && !st.fading) {
                st.fading = true;
                // The client owns a smooth normalized 1->0 fade curve and remembers the position for resume.
                st.fadeVolume = 1.0F;
                sendClientFade(player, st);
            }
            tickFade(st, player, level);
            // Fully idle outside any zone (e.g. PLAY_ONCE exhausted): reset so re-entry is fresh.
            if (!st.isActive() && st.playingPos != null) {
                st.clear();
                ANCHOR_ORIGINS.remove(player.getUUID());
            }
            return;
        }

        final SoundPlayerSavedData.Entry target = match.entry();
        final Vec3 anchorPos = match.anchorPos();

        if (usesZoneClock(target)) {
            tickPlayerSynced(st, player, level, target, anchorPos);
            return;
        }

        final ResourceKey<Level> dim = level.dimension();
        if (st.fading) {
            // Local mode: re-entering the same zone mid-fade continues from the client's saved position.
            if (st.currentTrack != null && st.matches(dim, target.pos())
                    && target.tracks().contains(st.currentTrack) && target.volumePercent() > 0) {
                final SoundTrack track = findTrack(st.currentTrack);
                final String url = track != null ? AudioDeliveryManager.getFileUrl(track) : null;
                if (track != null) {
                    st.fading = false;
                    st.fadeVolume = 0.0F;
                    final float liveVol = target.volumePercent() / 100.0F;
                    final Vec3 origin = soundOrigin(player, target, track.stereo(), anchorPos);
                    final boolean effectiveFadeIn = !target.spatialFade() && target.fadeInOnEnter();
                    AmbientNetwork.sendToPlayer(player, new S2CClientSoundPlayPacket(
                            st.currentTrack, url == null ? "" : url, track.format().extension(),
                            origin.x, origin.y, origin.z, liveVol, target.fadeMode(),
                            track.stereo(), true, track.sizeBytes(), track.sha1(),
                            target.muteVanillaMusic(), -1.0F, effectiveFadeIn,
                            target.spatialFade(), target.fadeDistance()));
                    recordAnchorOrigin(player.getUUID(), anchorPos, level.getGameTime());
                    st.lastPlayVolume = liveVol;
                    st.lastConfigRevision = target.configRevision();
                    st.playing = true;
                    st.finished = false;
                    st.inGap = false;
                    st.retryAfterTick = 0L;
                    return;
                }
            }
            // Track vanished from the library: cancel the fade and restart from the beginning.
            sendStop(player, st);
            st.clearInstance();
            ANCHOR_ORIGINS.remove(player.getUUID());
            st.finished = false;
            st.trackIndex = 0;
            st.playingPos = null;
        }

        if (!st.matches(dim, target.pos())) {
            sendStop(player, st);
            st.clearInstance();
            ANCHOR_ORIGINS.remove(player.getUUID());
            st.dimension = dim;
            st.playingPos = target.pos();
            st.trackIndex = 0;
            st.finished = false;
            st.inGap = false;
            st.retryAfterTick = 0L;
            st.lastConfigRevision = target.configRevision();
            st.shuffleSeed = level.getGameTime() ^ player.getUUID().getLeastSignificantBits();
            startTrack(st, player, level, target, target.fadeInOnEnter(), anchorPos);
            return;
        }

        // Round 9/10: react immediately to live Sound Player GUI edits (volume, fadeMode, mute, mode, playlist)
        // while the player is already standing inside the zone.
        boolean sentLiveUpdate = false;
        final int rev = target.configRevision();
        if (st.lastConfigRevision != rev) {
            st.lastConfigRevision = rev;
            st.retryAfterTick = 0L;
            if (st.finished) {
                st.finished = false;
            }
            if (st.playing && st.currentTrack != null && target.tracks().contains(st.currentTrack)) {
                final float newVol = target.volumePercent() / 100.0F;
                if (newVol <= 0.0F) {
                    sendStop(player, st);
                    st.clearInstance();
                    ANCHOR_ORIGINS.remove(player.getUUID());
                    st.retryAfterTick = level.getGameTime() + RETRY_COOLDOWN_TICKS;
                    return;
                }
                final SoundTrack track = findTrack(st.currentTrack);
                if (track != null) {
                    final String url = AudioDeliveryManager.getFileUrl(track);
                    final Vec3 origin = soundOrigin(player, target, track.stereo(), anchorPos);
                    AmbientNetwork.sendToPlayer(player, new S2CClientSoundPlayPacket(
                            st.currentTrack, url == null ? "" : url, track.format().extension(),
                            origin.x, origin.y, origin.z, newVol, target.fadeMode(),
                            track.stereo(), true, track.sizeBytes(), track.sha1(),
                            target.muteVanillaMusic(), -1.0F, false,
                            target.spatialFade(), target.fadeDistance()));
                    recordAnchorOrigin(player.getUUID(), anchorPos, level.getGameTime());
                    st.lastPlayVolume = newVol;
                    sentLiveUpdate = true;
                }
            }
        }

        if (st.finished) {
            return;
        }
        if (!st.playing) {
            if (level.getGameTime() >= st.retryAfterTick) {
                // A gap restart is a continuation, not a zone entry: suppress fade-in while inGap.
                startTrack(st, player, level, target, target.fadeInOnEnter() && !st.inGap, anchorPos);
            }
            return;
        }
        // Playlist edited under us: current track no longer present → re-pick.
        if (st.currentTrack != null && !target.tracks().contains(st.currentTrack)) {
            sendStop(player, st);
            st.clearInstance();
            st.trackIndex = 0;
            startTrack(st, player, level, target, false, anchorPos);
            return;
        }
        // Re-sync moving entity anchor origin smoothly without restarting the track.
        // M-2 (v0.1.42 audit): a fixed point source never moves, so skip the periodic resync entirely
        // (avoids redundant full play packets every 5 ticks per listener for point+anchor configs).
        if (!sentLiveUpdate && st.currentTrack != null && !target.hasPointSource()
                && shouldResyncAnchorOrigin(player.getUUID(), anchorPos, level.getGameTime())) {
            final SoundTrack track = findTrack(st.currentTrack);
            final float liveVol = target.volumePercent() / 100.0F;
            if (track != null && liveVol > 0.0F) {
                final String url = AudioDeliveryManager.getFileUrl(track);
                final Vec3 origin = soundOrigin(player, target, track.stereo(), anchorPos);
                AmbientNetwork.sendToPlayer(player, new S2CClientSoundPlayPacket(
                        st.currentTrack, url == null ? "" : url, track.format().extension(),
                        origin.x, origin.y, origin.z, liveVol, target.fadeMode(),
                        track.stereo(), true, track.sizeBytes(), track.sha1(),
                        target.muteVanillaMusic(), -1.0F, false,
                        target.spatialFade(), target.fadeDistance()));
                recordAnchorOrigin(player.getUUID(), anchorPos, level.getGameTime());
            }
        }
        tickPlaying(st, player, level, target, anchorPos);
    }

    /**
     * Server-synced playback path (round 10): drives the shared {@link ZoneClock} for this Sound
     * Player and keeps every listener inside the zone aligned to the same track and timestamp.
     */
    private static void tickPlayerSynced(final PlayerAmbientState st, final ServerPlayer player,
                                         final ServerLevel level, final SoundPlayerSavedData.Entry target,
                                         @Nullable final Vec3 anchorPos) {
        final ResourceKey<Level> dim = level.dimension();
        final long now = level.getGameTime();

        // S2 (login race): wait for client engine status up to the bounded grace window.
        if (AmbientNetwork.hasAmbientChannel(player)
                && !AmbientNetwork.hasClientEngineStatus(player)
                && !AmbientNetwork.engineStatusGraceExpired(player)) {
            return;
        }

        // Back off retries on transient failures unless the block's config changed.
        if (!st.playing && !st.fading && st.matches(dim, target.pos())
                && st.lastConfigRevision == target.configRevision()
                && now < st.retryAfterTick) {
            return;
        }

        final float liveVol = target.volumePercent() / 100.0F;
        if (!AmbientNetwork.usesClientSoundEngine(player) || liveVol <= 0.0F) {
            if (st.isActive()) {
                sendStop(player, st);
                st.clearInstance();
                ANCHOR_ORIGINS.remove(player.getUUID());
            }
            st.dimension = dim;
            st.playingPos = target.pos();
            st.lastConfigRevision = target.configRevision();
            st.retryAfterTick = now + RETRY_COOLDOWN_TICKS;
            return;
        }

        final ZoneClock clock = advanceZoneClock(level, target);
        if (clock == null || clock.currentTrack == null) {
            if (st.isActive()) {
                sendStop(player, st);
                st.clearInstance();
                ANCHOR_ORIGINS.remove(player.getUUID());
            }
            st.dimension = dim;
            st.playingPos = target.pos();
            st.lastConfigRevision = target.configRevision();
            st.retryAfterTick = now + RETRY_COOLDOWN_TICKS;
            return;
        }

        final SoundTrack track = findTrack(clock.currentTrack);
        if (track == null) {
            if (st.isActive()) {
                sendStop(player, st);
                st.clearInstance();
                ANCHOR_ORIGINS.remove(player.getUUID());
            }
            st.dimension = dim;
            st.playingPos = target.pos();
            st.lastConfigRevision = target.configRevision();
            st.retryAfterTick = now + RETRY_COOLDOWN_TICKS;
            return;
        }

        // Inter-track queue gap: the shared clock is between tracks. Stay silent (hard stop any active
        // instance) and do NOT sendSyncedPlay/seek; re-evaluate next tick so the gap end resumes in sync.
        final long elapsed = now - clock.startTick;
        if (clock.gapTicks > 0L && elapsed >= clock.durationTicks && elapsed < clock.durationTicks + clock.gapTicks) {
            if (st.isActive()) {
                sendStop(player, st);
                st.clearInstance();
                ANCHOR_ORIGINS.remove(player.getUUID());
            }
            st.dimension = dim;
            st.playingPos = target.pos();
            st.lastConfigRevision = target.configRevision();
            st.retryAfterTick = 0L;
            return;
        }

        final boolean sameInstance = st.matches(dim, target.pos())
                && clock.currentTrack.equals(st.currentTrack)
                && st.startTick == clock.startTick;

        if (sameInstance && st.playing && !st.fading) {
            // Already playing this exact synced track instance: push live config updates or moving anchor origin.
            final boolean configChanged = st.lastConfigRevision != target.configRevision();
            // M-2 (v0.1.42 audit): fixed point source never moves → no periodic anchor resync.
            if (configChanged || (!target.hasPointSource()
                    && shouldResyncAnchorOrigin(player.getUUID(), anchorPos, now))) {
                st.lastConfigRevision = target.configRevision();
                final String url = AudioDeliveryManager.getFileUrl(track);
                final Vec3 origin = soundOrigin(player, target, track.stereo(), anchorPos);
                AmbientNetwork.sendToPlayer(player, new S2CClientSoundPlayPacket(
                        clock.currentTrack, url == null ? "" : url, track.format().extension(),
                        origin.x, origin.y, origin.z, liveVol, target.fadeMode(),
                        track.stereo(), true, track.sizeBytes(), track.sha1(),
                        target.muteVanillaMusic(), -1.0F, false,
                        target.spatialFade(), target.fadeDistance()));
                recordAnchorOrigin(player.getUUID(), target.hasPointSource() ? null : anchorPos, now);
                st.lastPlayVolume = liveVol;
            }
            return;
        }

        final float seekSeconds = Math.max(0.0F, (now - clock.startTick) / 20.0F);
        if (sameInstance && st.fading) {
            // Re-entered mid-fade while the same ZoneClock instance is still active:
            // if the client's PlayingTrack is still alive it seamlessly cancels the fade; if it
            // already finished fading out it seeks directly to seekSeconds.
            final String url = AudioDeliveryManager.getFileUrl(track);
            final Vec3 origin = soundOrigin(player, target, track.stereo(), anchorPos);
            final boolean effectiveFadeIn = !target.spatialFade() && target.fadeInOnEnter();
            AmbientNetwork.sendToPlayer(player, new S2CClientSoundPlayPacket(
                    clock.currentTrack, url == null ? "" : url, track.format().extension(),
                    origin.x, origin.y, origin.z, liveVol, target.fadeMode(),
                    track.stereo(), false, track.sizeBytes(), track.sha1(),
                    target.muteVanillaMusic(), seekSeconds, effectiveFadeIn,
                    target.spatialFade(), target.fadeDistance()));
            recordAnchorOrigin(player.getUUID(), anchorPos, now);
            st.fading = false;
            st.fadeVolume = 0.0F;
            st.playing = true;
            st.finished = false;
            st.lastPlayVolume = liveVol;
            st.lastConfigRevision = target.configRevision();
            st.retryAfterTick = 0L;
            return;
        }

        // Newly entered zone, switched zone, or ZoneClock moved to a new track / looped / skipped.
        final boolean enteringZone = !st.matches(dim, target.pos()) || !st.playing || st.fading;
        if (st.isActive()) {
            sendStop(player, st);
            st.clearInstance();
        }
        sendSyncedPlay(st, player, level, target, clock, track, seekSeconds,
                enteringZone && target.fadeInOnEnter(), anchorPos);
    }

    private static void sendSyncedPlay(final PlayerAmbientState st, final ServerPlayer player,
                                       final ServerLevel level, final SoundPlayerSavedData.Entry target,
                                       final ZoneClock clock, final SoundTrack track, final float seekSeconds,
                                       final boolean fadeIn, @Nullable final Vec3 anchorPos) {
        final float liveVol = target.volumePercent() / 100.0F;
        final String url = AudioDeliveryManager.getFileUrl(track);
        final Vec3 origin = soundOrigin(player, target, track.stereo(), anchorPos);
        final boolean effectiveFadeIn = !target.spatialFade() && fadeIn;
        AmbientNetwork.sendToPlayer(player, new S2CClientSoundPlayPacket(
                clock.currentTrack, url == null ? "" : url, track.format().extension(),
                origin.x, origin.y, origin.z, liveVol, target.fadeMode(),
                track.stereo(), false, track.sizeBytes(), track.sha1(),
                target.muteVanillaMusic(), seekSeconds, effectiveFadeIn,
                target.spatialFade(), target.fadeDistance()));
        recordAnchorOrigin(player.getUUID(), anchorPos, level.getGameTime());
        st.dimension = level.dimension();
        st.playingPos = target.pos();
        st.currentTrack = clock.currentTrack;
        st.trackIndex = clock.trackIndex;
        st.startTick = clock.startTick;
        st.durationTicks = clock.durationTicks;
        st.lastPlayVolume = liveVol;
        st.lastConfigRevision = target.configRevision();
        st.playing = true;
        st.fading = false;
        st.fadeVolume = 0.0F;
        st.finished = false;
        st.retryAfterTick = 0L;
        PhysMod.LOGGER.info("[Ambient] Play (sync): player={} track={} ({}) seek={}s stereo={} fade={} vol={} muteMC={} fadeIn={} spatialFade={} fadeDist={}",
                player.getGameProfile().getName(), clock.currentTrack, track.format().extension(),
                String.format(Locale.ROOT, "%.2f", seekSeconds), track.stereo(),
                target.fadeMode(), liveVol, target.muteVanillaMusic(), effectiveFadeIn,
                target.spatialFade(), target.fadeDistance());
    }

    /**
     * Sound origin sent to the client. An explicit point source ({@code hasPointSource}) wins over
     * everything: ALL tracks (mono + stereo) originate from the exact configured world point, which
     * may be in mid-air. Otherwise, when bound to a live entity anchor ({@code anchorPos != null}),
     * always tracks that entity's current position so spatial fade / positional mono follow it live.
     * Otherwise, when {@code spatialFade} is enabled, the origin is the Sound Player block center
     * (even for stereo tracks); otherwise stereo tracks use the player's position and mono tracks
     * use the block center.
     */
    private static Vec3 soundOrigin(final ServerPlayer player, final SoundPlayerSavedData.Entry target,
                                    final boolean stereo, @Nullable final Vec3 anchorPos) {
        if (target.hasPointSource()) {
            return new Vec3(target.pointX(), target.pointY(), target.pointZ());
        }
        if (anchorPos != null) {
            return anchorPos;
        }
        return (stereo && !target.spatialFade()) ? player.position() : Vec3.atCenterOf(target.pos());
    }

    private static void recordAnchorOrigin(final UUID playerId, @Nullable final Vec3 anchorPos, final long now) {
        if (anchorPos == null) {
            ANCHOR_ORIGINS.remove(playerId);
            return;
        }
        final AnchorOriginState state = ANCHOR_ORIGINS.computeIfAbsent(playerId, k -> new AnchorOriginState());
        state.x = anchorPos.x;
        state.y = anchorPos.y;
        state.z = anchorPos.z;
        state.lastSyncTick = now;
    }

    private static boolean shouldResyncAnchorOrigin(final UUID playerId, @Nullable final Vec3 anchorPos,
                                                    final long now) {
        if (anchorPos == null) {
            return false;
        }
        final AnchorOriginState prev = ANCHOR_ORIGINS.get(playerId);
        if (prev == null) {
            return true;
        }
        final double dx = anchorPos.x - prev.x;
        final double dy = anchorPos.y - prev.y;
        final double dz = anchorPos.z - prev.z;
        final double movedSqr = dx * dx + dy * dy + dz * dz;
        if (movedSqr >= ANCHOR_RESYNC_DIST_SQR) {
            return true;
        }
        return movedSqr >= ANCHOR_MIN_MOVE_SQR && (now - prev.lastSyncTick) >= ANCHOR_RESYNC_INTERVAL_TICKS;
    }

    private static boolean usesZoneClock(final SoundPlayerSavedData.Entry entry) {
        return entry.serverSync()
                && (entry.mode() == PlaylistMode.LOOP || entry.mode() == PlaylistMode.SHUFFLE);
    }

    /**
     * Lazily advances the shared {@link ZoneClock} for {@code entry} up to {@code level.getGameTime()}.
     * Returns null when the playlist is empty or the selected track is missing from the catalog.
     */
    @Nullable
    private static ZoneClock advanceZoneClock(final ServerLevel level, final SoundPlayerSavedData.Entry entry) {
        final List<String> tracks = entry.tracks();
        if (tracks.isEmpty()) {
            return null;
        }
        final long now = level.getGameTime();
        final ZoneKey key = new ZoneKey(level.dimension(), entry.pos());
        final ZoneClock clock = ZONE_CLOCKS.computeIfAbsent(key, k -> {
            final ZoneClock c = new ZoneClock();
            c.shuffleSeed = now ^ entry.pos().asLong();
            return c;
        });

        if (clock.currentTrack == null || !tracks.contains(clock.currentTrack)) {
            final int idx;
            if (entry.mode() == PlaylistMode.SHUFFLE) {
                final Random rng = new Random(clock.shuffleSeed);
                idx = rng.nextInt(tracks.size());
                clock.shuffleSeed = rng.nextLong();
            } else {
                idx = Mth.clamp(clock.trackIndex, 0, tracks.size() - 1);
            }
            final String id = tracks.get(idx);
            final SoundTrack track = findTrack(id);
            if (track == null) {
                clock.currentTrack = null;
                return null;
            }
            clock.trackIndex = idx;
            clock.currentTrack = id;
            clock.startTick = now;
            clock.durationTicks = durationTicks(track);
            clock.gapTicks = 0L; // first track starts immediately (no preceding gap)
            return clock;
        }

        if (clock.durationTicks <= 0L) {
            final SoundTrack cur = findTrack(clock.currentTrack);
            clock.durationTicks = cur != null ? durationTicks(cur) : (long) (FALLBACK_DURATION_SECONDS * 20.0);
        }

        int steps = 0;
        while (now - clock.startTick >= clock.durationTicks + clock.gapTicks && steps < MAX_CLOCK_STEPS) {
            final long nextStart = clock.startTick + clock.durationTicks + clock.gapTicks;
            final int nextIdx;
            final long nextGap;
            if (entry.mode() == PlaylistMode.SHUFFLE) {
                final Random rng = new Random(clock.shuffleSeed);
                int pick = rng.nextInt(tracks.size());
                // Anti-immediate-repeat on normal advance (mirrors skipZoneClock); seeded determinism kept.
                if (tracks.size() > 1 && tracks.get(pick).equals(clock.currentTrack)) {
                    pick = (pick + 1) % tracks.size();
                }
                nextIdx = pick;
                nextGap = rollGap(entry, rng);
                clock.shuffleSeed = rng.nextLong();
            } else {
                final int curIdx = tracks.indexOf(clock.currentTrack);
                nextIdx = (curIdx >= 0 ? curIdx + 1 : 0) % tracks.size();
                nextGap = rollGap(entry, new Random(nextStart ^ entry.pos().asLong()));
            }
            final String nextId = tracks.get(nextIdx);
            final SoundTrack nextTrack = findTrack(nextId);
            if (nextTrack == null) {
                clock.currentTrack = null;
                return null;
            }
            clock.trackIndex = nextIdx;
            clock.currentTrack = nextId;
            clock.startTick = nextStart;
            clock.durationTicks = durationTicks(nextTrack);
            clock.gapTicks = nextGap;
            steps++;
        }

        // Guard after long idle periods (>64 tracks elapsed): snap modulo the full track+gap cycle so
        // seekSeconds stays in-range; a remainder landing inside the gap is handled as silence by the caller.
        final long cycle = Math.max(1L, clock.durationTicks + clock.gapTicks);
        if (now - clock.startTick >= cycle) {
            clock.startTick = now - ((now - clock.startTick) % cycle);
        }
        return clock;
    }

    /** Immediately advances the shared {@link ZoneClock} to the next track at {@code now}. */
    @Nullable
    private static ZoneClock skipZoneClock(final ServerLevel level, final SoundPlayerSavedData.Entry entry) {
        final List<String> tracks = entry.tracks();
        if (tracks.isEmpty()) {
            return null;
        }
        final long now = level.getGameTime();
        final ZoneKey key = new ZoneKey(level.dimension(), entry.pos());
        final ZoneClock clock = ZONE_CLOCKS.computeIfAbsent(key, k -> {
            final ZoneClock c = new ZoneClock();
            c.shuffleSeed = now ^ entry.pos().asLong();
            return c;
        });
        final int nextIdx;
        if (entry.mode() == PlaylistMode.SHUFFLE) {
            final Random rng = new Random(clock.shuffleSeed ^ now);
            int pick = rng.nextInt(tracks.size());
            if (tracks.size() > 1 && tracks.get(pick).equals(clock.currentTrack)) {
                pick = (pick + 1) % tracks.size();
            }
            nextIdx = pick;
            clock.shuffleSeed = rng.nextLong();
        } else {
            final int curIdx = clock.currentTrack == null ? -1 : tracks.indexOf(clock.currentTrack);
            nextIdx = (curIdx + 1) % tracks.size();
        }
        final String nextId = tracks.get(nextIdx);
        final SoundTrack nextTrack = findTrack(nextId);
        if (nextTrack == null) {
            clock.currentTrack = null;
            return null;
        }
        clock.trackIndex = nextIdx;
        clock.currentTrack = nextId;
        clock.startTick = now;
        clock.durationTicks = durationTicks(nextTrack);
        clock.gapTicks = 0L; // an explicit skip starts the next track immediately (bypasses the queue gap)
        return clock;
    }

    private static long durationTicks(final SoundTrack track) {
        final double duration = track.durationSeconds() > 0.0
                ? track.durationSeconds() : FALLBACK_DURATION_SECONDS;
        return Math.max(1L, (long) (duration * 20.0));
    }

    /**
     * Rolls the inter-track queue gap (ticks) for one transition: fixed at {@code delayMinTicks}, or
     * uniform in {@code [min, max]} when {@code delayRandom} is set. The Entry already normalizes
     * {@code max >= min}; the guard keeps this safe for any hand-edited snapshot.
     */
    private static long rollGap(final SoundPlayerSavedData.Entry entry, final Random rng) {
        final int min = entry.delayMinTicks();
        final int max = Math.max(min, entry.delayMaxTicks());
        if (!entry.delayRandom() || max <= min) {
            return min;
        }
        return min + rng.nextInt(max - min + 1);
    }

    /**
     * Resolves the highest-priority persisted ambient source matching {@code listener} in {@code level}:
     * <ol>
     *   <li>Command-created proximity auras from {@link AmbientAuraSavedData} (if multiple match, the
     *       nearest live anchor entity wins so approaching bosses/hunters override background zones).</li>
     *   <li>Placed Sound Players from {@link SoundPlayerSavedData} whose time/weather gates pass
     *       (either entity-anchored proximity or composite {@code ZoneSet} membership).</li>
     * </ol>
     */
    @Nullable
    private static TargetMatch findTarget(final ServerLevel level, final ServerPlayer listener, final Vec3 feet) {
        final Collection<SoundPlayerSavedData.Entry> auras = AmbientAuraSavedData.get(level).activeSoundEntries();
        if (!auras.isEmpty()) {
            SoundPlayerSavedData.Entry bestAura = null;
            Vec3 bestAnchorPos = null;
            double bestDistSqr = Double.POSITIVE_INFINITY;
            for (final SoundPlayerSavedData.Entry aura : auras) {
                if (!aura.hasPlaylist() || aura.anchorTarget().isEmpty()) {
                    continue;
                }
                final Entity nearest = findNearestAnchorEntity(level, listener, feet, aura.anchorTarget(),
                        aura.fadeDistance(), aura.affectAnchorSelf());
                if (nearest != null) {
                    final Vec3 pos = nearest.position();
                    final double d2 = pos.distanceToSqr(feet);
                    if (bestAura == null || d2 < bestDistSqr) {
                        bestAura = aura;
                        bestAnchorPos = pos;
                        bestDistSqr = d2;
                    }
                }
            }
            if (bestAura != null) {
                return new TargetMatch(bestAura, bestAnchorPos);
            }
        }

        for (final SoundPlayerSavedData.Entry entry : SoundPlayerSavedData.get(level).values()) {
            if (!entry.hasPlaylist()) {
                continue;
            }
            if (!AmbientGates.allows(level, entry.timeGate(), entry.weatherGate())) {
                continue;
            }
            final String anchorTarget = entry.anchorTarget();
            if (anchorTarget.isEmpty()) {
                if (entry.zones().contains(feet)) {
                    return new TargetMatch(entry, null);
                }
                continue;
            }
            final Entity nearest = findNearestAnchorEntity(level, listener, feet, anchorTarget,
                    entry.fadeDistance(), entry.affectAnchorSelf());
            if (nearest != null) {
                return new TargetMatch(entry, nearest.position());
            }
        }
        return null;
    }

    @Nullable
    private static Vec3 resolveAnchorPos(final ServerLevel level, final ServerPlayer listener,
                                         final SoundPlayerSavedData.Entry entry) {
        // Explicit point source overrides entity anchoring — skip entity resolution entirely.
        if (entry.hasPointSource() || entry.anchorTarget().isEmpty()) {
            return null;
        }
        final Entity nearest = findNearestAnchorEntity(level, listener, listener.position(),
                entry.anchorTarget(), entry.fadeDistance(), entry.affectAnchorSelf());
        return nearest != null ? nearest.position() : null;
    }

    /**
     * Resolves the nearest live entity in {@code level} matching {@code anchorTarget} within
     * {@code fadeDistance} blocks of {@code feet}:
     * <ul>
     *   <li>{@code tag:<scoreboardTag>} — checks online {@link ServerPlayer}s first, then spatially
     *       bounded entities via {@link ServerLevel#getEntities(Entity, AABB, java.util.function.Predicate)}.</li>
     *   <li>{@code team:<teamName>} — checks online {@link ServerPlayer}s first, then spatially
     *       bounded entities matching {@link Entity#getTeam()}.</li>
     *   <li>UUID ({@code uuid:<id>} or raw 36-char UUID) — checks online {@link ServerPlayer}s first,
     *       then {@link ServerLevel#getEntity(UUID)}.</li>
     *   <li>Player username (case-insensitive) — checks online {@link ServerPlayer}s in {@code level}.</li>
     * </ul>
     * Skips {@code entity == listener} when {@code !affectAnchorSelf}.
     */
    @Nullable
    private static Entity findNearestAnchorEntity(final ServerLevel level, final ServerPlayer listener,
                                                  final Vec3 feet, final String anchorTarget,
                                                  final int fadeDistance, final boolean affectAnchorSelf) {
        final double radius = Math.max(1.0, fadeDistance);
        final double radiusSqr = radius * radius;

        if (anchorTarget.regionMatches(true, 0, "tag:", 0, 4)) {
            final String tagName = anchorTarget.substring(4).trim();
            if (tagName.isEmpty()) {
                return null;
            }
            Entity best = null;
            double bestDistSqr = radiusSqr;
            for (final ServerPlayer p : level.players()) {
                if (!affectAnchorSelf && p == listener) {
                    continue;
                }
                if (!p.isAlive() || p.isRemoved() || p.isSpectator()) {
                    continue;
                }
                if (!p.getTags().contains(tagName)) {
                    continue;
                }
                final double d2 = p.position().distanceToSqr(feet);
                if (d2 <= radiusSqr && (best == null || d2 < bestDistSqr)) {
                    best = p;
                    bestDistSqr = d2;
                }
            }
            final AABB searchBox = new AABB(
                    feet.x - radius, feet.y - radius, feet.z - radius,
                    feet.x + radius, feet.y + radius, feet.z + radius);
            for (final Entity entity : level.getEntities((Entity) null, searchBox,
                    e -> !(e instanceof ServerPlayer) && e.isAlive() && !e.isRemoved() && e.getTags().contains(tagName))) {
                if (!affectAnchorSelf && entity == listener) {
                    continue;
                }
                final double d2 = entity.position().distanceToSqr(feet);
                if (d2 <= radiusSqr && (best == null || d2 < bestDistSqr)) {
                    best = entity;
                    bestDistSqr = d2;
                }
            }
            return best;
        }

        if (anchorTarget.regionMatches(true, 0, "team:", 0, 5)) {
            final String teamName = anchorTarget.substring(5).trim();
            if (teamName.isEmpty()) {
                return null;
            }
            Entity best = null;
            double bestDistSqr = radiusSqr;
            for (final ServerPlayer p : level.players()) {
                if (!affectAnchorSelf && p == listener) {
                    continue;
                }
                if (!p.isAlive() || p.isRemoved() || p.isSpectator()) {
                    continue;
                }
                final Team team = p.getTeam();
                if (team == null || !team.getName().equalsIgnoreCase(teamName)) {
                    continue;
                }
                final double d2 = p.position().distanceToSqr(feet);
                if (d2 <= radiusSqr && (best == null || d2 < bestDistSqr)) {
                    best = p;
                    bestDistSqr = d2;
                }
            }
            final AABB searchBox = new AABB(
                    feet.x - radius, feet.y - radius, feet.z - radius,
                    feet.x + radius, feet.y + radius, feet.z + radius);
            for (final Entity entity : level.getEntities((Entity) null, searchBox,
                    e -> {
                        if (e instanceof ServerPlayer || !e.isAlive() || e.isRemoved()) {
                            return false;
                        }
                        final Team t = e.getTeam();
                        return t != null && t.getName().equalsIgnoreCase(teamName);
                    })) {
                if (!affectAnchorSelf && entity == listener) {
                    continue;
                }
                final double d2 = entity.position().distanceToSqr(feet);
                if (d2 <= radiusSqr && (best == null || d2 < bestDistSqr)) {
                    best = entity;
                    bestDistSqr = d2;
                }
            }
            return best;
        }

        final boolean explicitUuid = anchorTarget.regionMatches(true, 0, "uuid:", 0, 5);
        final String uuidCandidate = explicitUuid ? anchorTarget.substring(5).trim() : anchorTarget;
        final UUID targetUuid = tryParseUuid(uuidCandidate);
        if (targetUuid != null) {
            Entity candidate = null;
            for (final ServerPlayer p : level.players()) {
                if (p.getUUID().equals(targetUuid)) {
                    candidate = p;
                    break;
                }
            }
            if (candidate == null) {
                candidate = level.getEntity(targetUuid);
            }
            if (candidate != null
                    && (affectAnchorSelf || candidate != listener)
                    && candidate.isAlive() && !candidate.isRemoved()
                    && !(candidate instanceof ServerPlayer sp && sp.isSpectator())
                    && candidate.position().distanceToSqr(feet) <= radiusSqr) {
                return candidate;
            }
            return null;
        }
        if (explicitUuid) {
            return null;
        }

        for (final ServerPlayer p : level.players()) {
            if (!affectAnchorSelf && p == listener) {
                continue;
            }
            if (!p.isAlive() || p.isRemoved() || p.isSpectator()) {
                continue;
            }
            final String profileName = p.getGameProfile().getName();
            if (profileName != null && profileName.equalsIgnoreCase(anchorTarget)
                    && p.position().distanceToSqr(feet) <= radiusSqr) {
                return p;
            }
        }
        return null;
    }

    @Nullable
    private static UUID tryParseUuid(final String s) {
        if (s.length() != 36
                || s.charAt(8) != '-' || s.charAt(13) != '-'
                || s.charAt(18) != '-' || s.charAt(23) != '-') {
            return null;
        }
        try {
            return UUID.fromString(s);
        } catch (final IllegalArgumentException ignored) {
            return null;
        }
    }

    // ------------------------------------------------------------------
    // Local (non-synced / PLAY_ONCE) playback
    // ------------------------------------------------------------------

    private static void startTrack(final PlayerAmbientState st, final ServerPlayer player,
                                   final ServerLevel level, final SoundPlayerSavedData.Entry entry,
                                   final boolean fadeIn, @Nullable final Vec3 anchorPos) {
        final List<String> tracks = entry.tracks();
        if (tracks.isEmpty()) {
            stopAndClear(player, st);
            return;
        }
        int index = Mth.clamp(st.trackIndex, 0, tracks.size() - 1);
        if (entry.mode() == PlaylistMode.SHUFFLE && !st.inGap) {
            // Fresh pick (zone entry / skip / re-pick). While inGap the next index was already pre-picked
            // (with anti-immediate-repeat) in tickPlaying, so reuse it and do NOT advance the seed again.
            final Random rng = new Random(st.shuffleSeed);
            index = rng.nextInt(tracks.size());
            if (tracks.size() > 1 && st.currentTrack != null && tracks.get(index).equals(st.currentTrack)) {
                index = (index + 1) % tracks.size();
            }
            st.shuffleSeed = rng.nextLong();
        }
        final String trackId = tracks.get(index);
        st.trackIndex = index;

        final SoundTrack track = findTrack(trackId);
        if (track == null) {
            sendStop(player, st);
            st.clearInstance();
            st.retryAfterTick = level.getGameTime() + RETRY_COOLDOWN_TICKS;
            return;
        }
        final boolean stereo = track.stereo();
        final Vec3 origin = soundOrigin(player, entry, stereo, anchorPos);
        final String fileUrl = AudioDeliveryManager.getFileUrl(track);
        if (AmbientNetwork.hasAmbientChannel(player)
                && !AmbientNetwork.hasClientEngineStatus(player)
                && !AmbientNetwork.engineStatusGraceExpired(player)) {
            return;
        }
        if (!AmbientNetwork.usesClientSoundEngine(player)) {
            sendStop(player, st);
            st.clearInstance();
            st.retryAfterTick = level.getGameTime() + RETRY_COOLDOWN_TICKS;
            return;
        }
        final float baseVolume = entry.volumePercent() / 100.0F;
        if (baseVolume <= 0.0F) {
            sendStop(player, st);
            st.clearInstance();
            st.retryAfterTick = level.getGameTime() + RETRY_COOLDOWN_TICKS;
            return;
        }
        final boolean effectiveFadeIn = !entry.spatialFade() && fadeIn;
        AmbientNetwork.sendToPlayer(player, new S2CClientSoundPlayPacket(
                trackId, fileUrl == null ? "" : fileUrl, track.format().extension(),
                origin.x, origin.y, origin.z, baseVolume, entry.fadeMode(), stereo, false,
                track.sizeBytes(), track.sha1(), entry.muteVanillaMusic(), -1.0F, effectiveFadeIn,
                entry.spatialFade(), entry.fadeDistance()));
        recordAnchorOrigin(player.getUUID(), anchorPos, level.getGameTime());
        st.currentTrack = trackId;
        st.lastPlayVolume = baseVolume;
        st.startTick = level.getGameTime();
        st.durationTicks = durationTicks(track);
        st.playing = true;
        st.finished = false;
        st.inGap = false;
        st.retryAfterTick = 0L;
        PhysMod.LOGGER.info("[Ambient] Play: player={} track={} ({}) stereo={} fade={} vol={} muteMC={} fadeIn={} spatialFade={} fadeDist={}",
                player.getGameProfile().getName(), trackId, track.format().extension(), stereo,
                entry.fadeMode(), baseVolume, entry.muteVanillaMusic(), effectiveFadeIn,
                entry.spatialFade(), entry.fadeDistance());
    }

    private static void tickPlaying(final PlayerAmbientState st, final ServerPlayer player,
                                    final ServerLevel level, final SoundPlayerSavedData.Entry entry,
                                    @Nullable final Vec3 anchorPos) {
        if (level.getGameTime() - st.startTick < st.durationTicks) {
            return;
        }
        final long now = level.getGameTime();
        switch (entry.mode()) {
            case LOOP -> {
                sendStop(player, st);
                st.clearInstance();
                final int size = entry.tracks().size();
                if (size > 0) {
                    st.trackIndex = (st.trackIndex + 1) % size;
                }
                // Silence for the rolled gap, then the restart gate resumes (no fade-in on a continuation).
                st.retryAfterTick = now + rollGap(entry, new Random(now ^ player.getUUID().getLeastSignificantBits()));
                st.inGap = true;
            }
            case SHUFFLE -> {
                // Pre-pick the next track NOW (before the gap) so we can avoid an immediate repeat of the
                // track that just ended; startTrack reuses this pre-picked index while inGap is set.
                final List<String> tracks = entry.tracks();
                final String ended = st.currentTrack;
                sendStop(player, st);
                st.clearInstance();
                if (!tracks.isEmpty()) {
                    final Random rng = new Random(st.shuffleSeed);
                    int pick = rng.nextInt(tracks.size());
                    if (tracks.size() > 1 && tracks.get(pick).equals(ended)) {
                        pick = (pick + 1) % tracks.size();
                    }
                    st.shuffleSeed = rng.nextLong();
                    st.trackIndex = pick;
                }
                st.retryAfterTick = now + rollGap(entry, new Random(now ^ player.getUUID().getLeastSignificantBits()));
                st.inGap = true;
            }
            case PLAY_ONCE -> {
                sendStop(player, st);
                st.clearInstance();
                ANCHOR_ORIGINS.remove(player.getUUID());
                st.finished = true;
            }
        }
    }

    /**
     * Fade-out countdown mirroring the client's smooth curve (normalized 1 -> 0 at
     * fadeOutSpeed*2/tick). The client already got a fade-stop packet and finishes / saves its
     * resume position on its own — no stepped restarts and no extra stop packet.
     */
    private static void tickFade(final PlayerAmbientState st, final ServerPlayer player, final ServerLevel level) {
        if (!st.fading) {
            return;
        }
        st.fadeVolume -= (float) PhysModServerConfig.getAmbientPlayFadeOutSpeed() * 2.0F;
        if (st.fadeVolume <= 0.0F) {
            st.clear();
            ANCHOR_ORIGINS.remove(player.getUUID());
        }
    }

    @Nullable
    private static SoundTrack findTrack(final String trackId) {
        final SoundLibrary.Catalog catalog = AudioDeliveryManager.getCatalog();
        if (catalog == null || trackId == null) {
            return null;
        }
        return catalog.byId().get(trackId);
    }

    // ------------------------------------------------------------------
    // Stop helpers
    // ------------------------------------------------------------------

    /**
     * Stops the live sound instance for a player's state via the client javax.sound engine
     * ({@code S2CClientSoundStopPacket}). Hard stop (no fade); resume position is not retained.
     */
    private static void sendStop(final ServerPlayer player, final PlayerAmbientState st) {
        if (st.currentTrack != null) {
            AmbientNetwork.sendToPlayer(player,
                    new S2CClientSoundStopPacket(st.currentTrack, false, false));
        }
    }

    /** Asks the client engine to fade out smoothly and remember the position for resume (zone exit). */
    private static void sendClientFade(final ServerPlayer player, final PlayerAmbientState st) {
        if (st.currentTrack != null) {
            AmbientNetwork.sendToPlayer(player,
                    new S2CClientSoundStopPacket(st.currentTrack, true, true));
        }
    }

    private static void stopAndClear(final ServerPlayer player) {
        final PlayerAmbientState st = STATES.get(player.getUUID());
        if (st != null) {
            stopAndClear(player, st);
        }
    }

    private static void stopAndClear(final ServerPlayer player, final PlayerAmbientState st) {
        sendStop(player, st);
        if (st.playingPos != null) {
            AmbientNetwork.sendToPlayer(player, new S2CStopPacket(st.playingPos));
        }
        ANCHOR_ORIGINS.remove(player.getUUID());
        st.clear();
    }

    // ------------------------------------------------------------------
    // Wand zone highlight (server particles; clients WITH the mod additionally get the precise
    // line render — com.physmod.ambient.client.ClientZoneHighlightRenderer). Both use adaptive
    // spacing / point budgets so even thousand-block zones stay cheap.
    // ------------------------------------------------------------------

    private static void maybeHighlightWand(final ServerPlayer player, final ServerLevel level) {
        if (level.getGameTime() % HIGHLIGHT_INTERVAL_TICKS != 0) {
            return;
        }
        ItemStack held = player.getMainHandItem();
        if (!(held.getItem() instanceof SoundConfiguratorItem)) {
            held = player.getOffhandItem();
            if (!(held.getItem() instanceof SoundConfiguratorItem)) {
                return;
            }
        }
        final CompoundTag tag = held.getTag();
        if (tag == null || !tag.contains("LinkedPos")) {
            return;
        }
        // S6: the link carries its dimension; never resolve it against a different level.
        if (tag.contains("LinkedDim")
                && !tag.getString("LinkedDim").equals(level.dimension().location().toString())) {
            return;
        }
        final BlockPos linked = BlockPos.of(tag.getLong("LinkedPos"));
        final SoundPlayerSavedData.Entry entry = SoundPlayerSavedData.get(level).getEntry(linked);
        if (entry == null) {
            return;
        }
        final Vector3f color = tag.getInt("Mode") == 1
                ? new Vector3f(1.0F, 0.5F, 0.1F)   // cut = orange
                : new Vector3f(0.2F, 0.8F, 1.0F);  // add = cyan
        final DustParticleOptions dust = new DustParticleOptions(color, HIGHLIGHT_DUST_SIZE);
        final Vec3 playerPos = player.position();
        // B7: one shared point budget per burst — the first nearby zones get full 0.5-block density,
        // later zones adapt their step so the total never exceeds MAX_HIGHLIGHT_POINTS packets.
        int budget = MAX_HIGHLIGHT_POINTS;
        int rendered = 0;
        for (final AmbientZone zone : entry.zones().zones()) {
            if (rendered >= MAX_HIGHLIGHT_ZONES || budget <= 0) {
                break;
            }
            if (!zone.box().inflate(HIGHLIGHT_RANGE).contains(playerPos)) {
                continue;
            }
            budget = highlightBox(player, level, zone.box(), dust, budget);
            rendered++;
        }
        if (tag.contains("Pos1")) {
            final BlockPos p1 = BlockPos.of(tag.getLong("Pos1"));
            if (player.distanceToSqr(Vec3.atCenterOf(p1)) <= HIGHLIGHT_RANGE_SQR) {
                level.sendParticles(player, ParticleTypes.END_ROD, true,
                        p1.getX() + 0.5, p1.getY() + 0.5, p1.getZ() + 0.5, 4, 0.2, 0.2, 0.2, 0.0);
            }
        }
    }

    /**
     * B7 (round 3): emits dust along ALL 12 edges of the box, interpolated every
     * {@link #HIGHLIGHT_EDGE_STEP} blocks (was: 8 corners + 12 edge midpoints only). The step widens
     * adaptively for huge boxes so every edge stays visible within the shared point budget; returns
     * the remaining budget.
     */
    private static int highlightBox(final ServerPlayer player, final ServerLevel level,
                                    final AABB box, final DustParticleOptions dust, int budget) {
        final double w = box.maxX - box.minX;
        final double h = box.maxY - box.minY;
        final double d = box.maxZ - box.minZ;
        final double perimeter = 4.0 * (w + h + d);
        final double step = Math.max(HIGHLIGHT_EDGE_STEP, perimeter / Math.max(1, budget));
        for (final double y : new double[]{box.minY, box.maxY}) {          // 4 X-parallel edges
            for (final double z : new double[]{box.minZ, box.maxZ}) {
                budget = edge(player, level, dust, box.minX, y, z, box.maxX, y, z, step, budget);
            }
        }
        for (final double x : new double[]{box.minX, box.maxX}) {          // 4 Y-parallel edges
            for (final double z : new double[]{box.minZ, box.maxZ}) {
                budget = edge(player, level, dust, x, box.minY, z, x, box.maxY, z, step, budget);
            }
        }
        for (final double x : new double[]{box.minX, box.maxX}) {          // 4 Z-parallel edges
            for (final double y : new double[]{box.minY, box.maxY}) {
                budget = edge(player, level, dust, x, y, box.minZ, x, y, box.maxZ, step, budget);
            }
        }
        return budget;
    }

    /** Interpolates dust points along one edge at {@code step} spacing; returns the remaining budget. */
    private static int edge(final ServerPlayer player, final ServerLevel level, final DustParticleOptions dust,
                            final double x1, final double y1, final double z1,
                            final double x2, final double y2, final double z2,
                            final double step, int budget) {
        final double dx = x2 - x1;
        final double dy = y2 - y1;
        final double dz = z2 - z1;
        final double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (len <= 0.0 || budget <= 0) {
            return budget;
        }
        final int segments = Math.max(1, (int) Math.floor(len / step));
        for (int i = 0; i <= segments && budget > 0; i++) {
            final double t = Math.min(1.0, i * step / len);
            dust(player, level, dust, x1 + dx * t, y1 + dy * t, z1 + dz * t);
            budget--;
        }
        return budget;
    }

    private static void dust(final ServerPlayer player, final ServerLevel level,
                             final DustParticleOptions dust, final double x, final double y, final double z) {
        level.sendParticles(player, dust, true, x, y, z, 1, 0.0, 0.0, 0.0, 0.0);
    }
}
