package com.physmod.ambient.play;

import net.minecraft.world.level.Level;

/**
 * Time-of-day and weather gates for a Sound Player playlist (server-authoritative).
 *
 * <p>Time gate uses {@code level.getDayTime() % 24000}: day = {@code [0, 12000)},
 * night = {@code [12000, 24000)}. Weather gate uses {@link Level#isRaining()} /
 * {@link Level#isThundering()}.
 *
 * <p>Gate ids (stored as ints in the BE / menu / network):
 * <pre>
 *   timeGate:    0 = any, 1 = day,   2 = night
 *   weatherGate: 0 = any, 1 = clear, 2 = rain, 3 = thunder
 * </pre>
 * A zone whose gates fail is treated as "not a playback target" — the player fades out exactly as if
 * they had left the zone.
 */
public final class AmbientGates {

    public static final int TIME_ANY = 0;
    public static final int TIME_DAY = 1;
    public static final int TIME_NIGHT = 2;

    public static final int WEATHER_ANY = 0;
    public static final int WEATHER_CLEAR = 1;
    public static final int WEATHER_RAIN = 2;
    public static final int WEATHER_THUNDER = 3;

    private AmbientGates() {
    }

    public static boolean timeAllows(final Level level, final int timeGate) {
        final long dayTime = Math.floorMod(level.getDayTime(), 24000L);
        final boolean day = dayTime < 12000L;
        return switch (timeGate) {
            case TIME_DAY -> day;
            case TIME_NIGHT -> !day;
            default -> true; // TIME_ANY (and any out-of-range value)
        };
    }

    public static boolean weatherAllows(final Level level, final int weatherGate) {
        return switch (weatherGate) {
            case WEATHER_CLEAR -> !level.isRaining();
            case WEATHER_RAIN -> level.isRaining() && !level.isThundering();
            case WEATHER_THUNDER -> level.isThundering();
            default -> true; // WEATHER_ANY
        };
    }

    public static boolean allows(final Level level, final int timeGate, final int weatherGate) {
        return timeAllows(level, timeGate) && weatherAllows(level, weatherGate);
    }

    /** Clamps a time-gate id into {@code [0,2]}. */
    public static int clampTime(final int v) {
        return Math.max(TIME_ANY, Math.min(TIME_NIGHT, v));
    }

    /** Clamps a weather-gate id into {@code [0,3]}. */
    public static int clampWeather(final int v) {
        return Math.max(WEATHER_ANY, Math.min(WEATHER_THUNDER, v));
    }
}