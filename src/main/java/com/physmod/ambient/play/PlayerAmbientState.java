package com.physmod.ambient.play;

import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import org.jetbrains.annotations.Nullable;

/**
 * Per-player ambient playback state, owned by {@link PlaybackEngine} and confined to the server
 * thread (keyed by player UUID in a plain map, cleaned on logout / dimension change / server stop).
 *
 * <p>Tracks the Sound Player currently audible to the player, the active track and its start tick
 * (for duration-based looping), the shuffle seed, and the fade-out machine used when the player
 * leaves a zone or its gates close.
 *
 * <p>All playback goes through the FrontMine client javax.sound engine (the resource pack / vanilla
 * route was removed): the client owns the smooth fade curve and the exact resume position; the
 * server only mirrors the fade countdown to know when the session is fully idle.
 */
public final class PlayerAmbientState {

    @Nullable
    public ResourceKey<Level> dimension;
    @Nullable
    public BlockPos playingPos;

    @Nullable
    public String currentTrack;
    public int trackIndex;
    public long startTick;
    public long shuffleSeed;
    /** Cached track length in ticks (known duration, or a fallback) for duration-based looping. */
    public long durationTicks;

    /** Base playlist volume of the live instance (sent to the client; used for mid-fade resume). */
    public float lastPlayVolume;

    public boolean playing;
    public boolean finished; // PLAY_ONCE exhausted; stays silent until re-entry or config edit
    /** True while waiting out an inter-track queue gap (local LOOP/SHUFFLE); suppresses fade-in on the gap restart. */
    public boolean inGap;
    /** Round 9: server gameTime before which transient start failures (missing track / 0 vol / engine off) do not retry. */
    public long retryAfterTick;
    /** Round 9: last observed SoundPlayerBlockEntity configRevision (detects live GUI edits while standing inside a zone). */
    public int lastConfigRevision = -1;

    // Fade-out machine (zone exit / gate close): normalized 1 -> 0 countdown mirroring the client.
    public boolean fading;
    public float fadeVolume;

    /** Full reset (logout, death, dimension change, server stop). */
    public void clear() {
        this.dimension = null;
        this.playingPos = null;
        this.currentTrack = null;
        this.trackIndex = 0;
        this.startTick = 0L;
        this.shuffleSeed = 0L;
        this.durationTicks = 0L;
        this.lastPlayVolume = 0.0F;
        this.playing = false;
        this.finished = false;
        this.inGap = false;
        this.retryAfterTick = 0L;
        this.lastConfigRevision = -1;
        this.fading = false;
        this.fadeVolume = 0.0F;
    }

    /** Clears the live-instance identity after a stop (keeps playlist position for LOOP continuity). */
    public void clearInstance() {
        this.currentTrack = null;
        this.playing = false;
        this.fading = false;
        this.fadeVolume = 0.0F;
    }

    public boolean isActive() {
        return this.playing || this.fading;
    }

    public boolean matches(@Nullable final ResourceKey<Level> dim, @Nullable final BlockPos pos) {
        return this.playingPos != null && this.playingPos.equals(pos)
                && this.dimension != null && this.dimension.equals(dim);
    }
}
