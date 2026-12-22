package com.physmod.postfx.model;

import net.minecraft.util.Mth;

/**
 * Shared (dedicated-server safe, zero client imports) lunar/solar ephemeris for the FrontMine
 * astronomical sky. Single source of truth for BOTH lunar cycles so the client renderer
 * ({@code AstroSkyRenderer}) and the OP2 {@code /fm env astro info} diagnostic always agree.
 *
 * <p><b>Minecraft time mapping:</b> 24000 ticks = 1 MC day; {@code dayTime = 93000} is day 3.875
 * (night of day 3, {@code timeOfDay = 0.875}). Vanilla's lunar month is <b>8 MC days</b>:
 * {@code getMoonPhase() = (dayTime / 24000) % 8} with 0 = Full, 1 = Waning Gibbous, 2 = Last
 * Quarter, 3 = Waning Crescent, 4 = New, 5 = Waxing Crescent, 6 = First Quarter, 7 = Waxing
 * Gibbous. <b>True Darkness night brightness follows this vanilla phase</b>, so the DEFAULT
 * visual cycle is the vanilla 8-day month ({@code astroMoonSynodic = false}).</p>
 *
 * <p><b>Vanilla phase &rarr; elongation mapping</b> ({@link #vanillaPhaseElongation(int)},
 * {@code E = (phase * 45 + 180) mod 360}): phase 0 &rarr; 180° Full (opposite Sun), 1 &rarr; 225°
 * Waning Gibbous, 2 &rarr; 270° Last Quarter (morning/day), 3 &rarr; 315° Waning Crescent,
 * 4 &rarr; 0° New (near Sun), 5 &rarr; 45° Waxing Crescent, 6 &rarr; 90° First Quarter
 * (afternoon/day), 7 &rarr; 135° Waxing Gibbous. Day 0 = Full; 3 days after Full = Waning
 * Crescent — matching True Darkness.</p>
 *
 * <p><b>Optional synodic cycle</b> ({@code astroMoonSynodic = true}): {@code age =
 * (worldDayCount mod 29.53059) / 29.53059}, {@code E = 360 * age} with day 0 = New. Realistic
 * slow phase progression, but it DESYNCS from vanilla / True Darkness night lighting.</p>
 *
 * <p><b>Elongation convention:</b> E degrees EAST of the Sun. E = 0 New (near Sun, invisible),
 * 90 First Quarter (transits sunset), 180 Full (opposite), 270 Last Quarter (transits sunrise).</p>
 *
 * <p><b>Position convention:</b> both Sun and Moon ride the same Minecraft diurnal circle.
 * Sun rotation is {@code timeOfDay * 360}; the Moon rotation is
 * {@code timeOfDay * 360 + 180 - E} (drawn at local -Y, Sun at local +Y) — equivalently
 * {@code timeOfDay * 360 - phase * 45} for the vanilla cycle — so the Moon transits
 * {@code E / 15} hours after the Sun: waxing phases in the afternoon/evening, waning phases in
 * the morning.</p>
 */
public final class AstroEphemeris {

    /** Simulated synodic month in Minecraft world days (real 29.53059 d mapped 1:1 onto MC days). */
    public static final double SYNODIC_MONTH_DAYS = 29.53059d;
    /** Anomalistic month (perigee-to-perigee) in MC days — drives perigee/apogee size & roll libration. */
    public static final double ANOMALISTIC_MONTH_DAYS = 27.55455d;
    /** Draconic month (node-to-node) in MC days — drives latitude (nod) libration. */
    public static final double DRACONIC_MONTH_DAYS = 27.21222d;

    private static final double TWO_PI = Math.PI * 2.0d;

    private AstroEphemeris() {
    }

    /** Fractional world day count from absolute game time (advances with {@code /time add}, sleeps, etc.). */
    public static double dayCount(final long dayTime, final float partialTick) {
        return (dayTime + (double) partialTick) / 24000.0d;
    }

    /** Synodic age in {@code [0, 1)}: 0 = New, 0.25 = First Quarter, 0.5 = Full, 0.75 = Last Quarter. */
    public static double synodicAge(final double dayCount) {
        double age = (dayCount % SYNODIC_MONTH_DAYS) / SYNODIC_MONTH_DAYS;
        if (age < 0.0d) {
            age += 1.0d;
        }
        return age;
    }

    /** Solar elongation in degrees EAST of the Sun, {@code [0, 360)}. */
    public static float elongationDeg(final double dayCount) {
        return (float) (synodicAge(dayCount) * 360.0d);
    }

    /** Moon diurnal rotation (deg) for the shared Sun/Moon circle: {@code timeOfDay*360 + 180 - E}. */
    public static float moonRotationDeg(final float timeOfDay, final float elongationDeg) {
        return timeOfDay * 360.0f + 180.0f - elongationDeg;
    }

    /** Sun altitude sine ({@code cos(timeOfDay*2pi)}): +1 noon, 0 rise/set, -1 midnight. */
    public static float sunSinAlt(final float timeOfDay) {
        return Mth.cos(timeOfDay * Mth.TWO_PI);
    }

    /** Moon altitude sine for the local -Y disc convention ({@code -cos(moonRot)}). */
    public static float moonSinAlt(final float moonRotationDeg) {
        return -Mth.cos(moonRotationDeg * Mth.DEG_TO_RAD);
    }

    /** Illuminated fraction {@code k = (1 - cos E) / 2}: full = 1, quarter = 0.5, new = 0. */
    public static float illuminatedFraction(final float elongationDeg) {
        return 0.5f * (1.0f - Mth.cos(elongationDeg * Mth.DEG_TO_RAD));
    }

    /**
     * Phase-dependent surface luminance (regolith backscatter / opposition effect): a quarter
     * Moon is ~1/10 as bright as full, NOT Lambertian half. {@code pow(k, 3.3)} gives
     * full = 1.0, quarter (k = 0.5) ~= 0.10, new = 0.
     */
    public static float phaseLuminance(final float illuminatedFraction) {
        return (float) Math.pow(Mth.clamp(illuminatedFraction, 0.0f, 1.0f), 3.3d);
    }

    /** Latitude libration (nod), ±6.7° over the draconic month. */
    public static float librationNodDeg(final double dayCount) {
        return 6.7f * Mth.sin((float) (dayCount / DRACONIC_MONTH_DAYS * TWO_PI));
    }

    /** Longitude libration (roll), ±7.7° over the anomalistic month. */
    public static float librationRollDeg(final double dayCount) {
        return 7.7f * Mth.sin((float) (dayCount / ANOMALISTIC_MONTH_DAYS * TWO_PI));
    }

    /** Perigee/apogee angular-size modulation, ±7% over the anomalistic month (1.07 at perigee). */
    public static float perigeeSizeFactor(final double dayCount) {
        return 1.0f + 0.07f * Mth.cos((float) (dayCount / ANOMALISTIC_MONTH_DAYS * TWO_PI));
    }

    /** Translation key for the 8 traditional phase names, sector-centered on the elongation. */
    public static String phaseNameKey(final float elongationDeg) {
        float e = elongationDeg % 360.0f;
        if (e < 0.0f) {
            e += 360.0f;
        }
        final int idx = (int) ((e + 22.5f) / 45.0f) & 7;
        return switch (idx) {
            case 0 -> "phase.frontmine.astro.new";
            case 1 -> "phase.frontmine.astro.waxing_crescent";
            case 2 -> "phase.frontmine.astro.first_quarter";
            case 3 -> "phase.frontmine.astro.waxing_gibbous";
            case 4 -> "phase.frontmine.astro.full";
            case 5 -> "phase.frontmine.astro.waning_gibbous";
            case 6 -> "phase.frontmine.astro.last_quarter";
            default -> "phase.frontmine.astro.waning_crescent";
        };
    }

    /**
     * DEFAULT cycle: elongation from vanilla's 8-MC-day phase (0 = Full, 2 = Last Quarter,
     * 4 = New, 6 = First Quarter): {@code E = (phase * 45 + 180) mod 360}. Matches True Darkness
     * night lighting (day 0 = Full, day 3 = Waning Crescent, day 4 = New).
     */
    public static float vanillaPhaseElongation(final int vanillaPhase) {
        return (180.0f + (vanillaPhase & 7) * 45.0f) % 360.0f;
    }
}