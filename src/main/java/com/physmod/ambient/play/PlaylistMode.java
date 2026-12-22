package com.physmod.ambient.play;

/**
 * Playlist playback mode of a Sound Player.
 *
 * <ul>
 *   <li>{@link #LOOP} — restart the current track when its known duration elapses.</li>
 *   <li>{@link #SHUFFLE} — pick the next track with a seeded RNG when the current one ends.</li>
 *   <li>{@link #PLAY_ONCE} — play the playlist through a single track then stop until re-entry.</li>
 * </ul>
 *
 * <p>Track skipping is a separate player action ({@code SkipTrack} C2S), available in every mode.
 */
public enum PlaylistMode {
    LOOP,
    SHUFFLE,
    PLAY_ONCE;

    public static final PlaylistMode[] VALUES = values();

    /** Resolves a mode from its ordinal, clamping out-of-range input to {@link #LOOP} (fail-safe). */
    public static PlaylistMode byId(final int id) {
        if (id < 0 || id >= VALUES.length) {
            return LOOP;
        }
        return VALUES[id];
    }

    public int id() {
        return ordinal();
    }
}