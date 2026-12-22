package com.physmod.lights.model;

import net.minecraft.util.Mth;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * 32 deterministic, server-synchronized light animation presets (Phase 7.2).
 *
 * <p>Dedicated-server safe (pure math, zero client imports). Evaluated deterministically from
 * synchronized world time {@code (gameTime + partialTick) / 20.0} so every player sees the exact
 * same phase on {@link LightAnchorType#STATIC}, {@link LightAnchorType#FOLLOW},
 * {@link LightAnchorType#FLASHLIGHT}, and {@link LightAnchorType#VS_SHIP} lights.
 */
public enum LightAnimation {
    NONE(false),
    PULSE(false),
    FLICKER(false),
    STROBE(false),
    CANDLE(false),
    TORCH(false),
    HEARTBEAT(false),
    BREATHE(false),
    SIREN(true),
    SPIN(false),
    ORBIT(false),
    BOB(false),
    SWAY(false),
    ALARM(true),
    RAINBOW(false),
    NEON(false),
    GLITCH(false),
    SPARK(false),
    BEACON(false),
    LIGHTHOUSE(false),
    WAVE(false),
    BOUNCE(false),
    FADE_PULSE(true),
    FIRE_FLICKER(true),
    LIGHTNING_FLASH(true),
    POLICE(true),
    EMERGENCY(true),
    PENDULUM(false),
    SEARCHLIGHT(false),
    SPIRAL(false),
    SHIMMER(false),
    THUNDER(true);

    private static final List<String> ALL_NAMES;
    private static final double TWO_PI = Math.PI * 2.0d;

    static {
        final List<String> names = new ArrayList<>(values().length);
        for (final LightAnimation a : values()) {
            names.add(a.serializedName());
        }
        ALL_NAMES = Collections.unmodifiableList(names);
    }

    private final boolean usesSecondaryColor;
    private final String serializedName;

    LightAnimation(final boolean usesSecondaryColor) {
        this.usesSecondaryColor = usesSecondaryColor;
        this.serializedName = this.name().toLowerCase(Locale.ROOT);
    }

    public boolean isAnimated() {
        return this != NONE;
    }

    public boolean usesSecondaryColor() {
        return this.usesSecondaryColor;
    }

    public String serializedName() {
        return this.serializedName;
    }

    public static List<String> allNames() {
        return ALL_NAMES;
    }

    public static LightAnimation byName(@Nullable final String raw) {
        if (raw == null || raw.isBlank()) {
            return NONE;
        }
        final String norm = raw.trim().toLowerCase(Locale.ROOT).replace('-', '_');
        for (final LightAnimation a : values()) {
            if (a.serializedName().equals(norm)) {
                return a;
            }
        }
        return NONE;
    }

    public static boolean isKnownName(@Nullable final String raw) {
        if (raw == null || raw.isBlank()) {
            return false;
        }
        final String norm = raw.trim().toLowerCase(Locale.ROOT).replace('-', '_');
        for (final LightAnimation a : values()) {
            if (a.serializedName().equals(norm)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Reusable per-frame evaluation output (zero steady-state GC overhead).
     */
    public static final class EvalOut {
        public double dx;
        public double dy;
        public double dz;
        public float dYaw;
        public float dPitch;
        public float dRoll;
        public float intensityMul = 1.0f;
        public float radiusMul = 1.0f;
        public float r = 1.0f;
        public float g = 1.0f;
        public float b = 1.0f;

        public void reset(final float baseR, final float baseG, final float baseB) {
            this.dx = 0.0d;
            this.dy = 0.0d;
            this.dz = 0.0d;
            this.dYaw = 0.0f;
            this.dPitch = 0.0f;
            this.dRoll = 0.0f;
            this.intensityMul = 1.0f;
            this.radiusMul = 1.0f;
            this.r = baseR;
            this.g = baseG;
            this.b = baseB;
        }
    }

    /**
     * Evaluates {@code data}'s animation preset at synchronized world time {@code timeSec}
     * ({@code (gameTime + partialTick) / 20.0}) into {@code out}.
     */
    public static void evaluate(final LightData data, final double timeSec, final EvalOut out) {
        evaluate(data, timeSec, out, data.id().toLowerCase(Locale.ROOT).hashCode());
    }

    /** Seed-aware overload: callers with a cached per-light seed avoid re-hashing the id each frame. */
    public static void evaluate(final LightData data, final double timeSec, final EvalOut out, final int seed) {
        final double safeTime = Double.isFinite(timeSec) ? timeSec : 0.0d;
        final float[] baseRgb = LightColors.parseRgb(data.color(), safeTime);
        final float br = (baseRgb != null && baseRgb.length >= 3) ? baseRgb[0] : 1.0f;
        final float bg = (baseRgb != null && baseRgb.length >= 3) ? baseRgb[1] : 1.0f;
        final float bb = (baseRgb != null && baseRgb.length >= 3) ? baseRgb[2] : 1.0f;
        out.reset(br, bg, bb);
        if (!Double.isFinite(timeSec)) {
            return;
        }

        final LightAnimation preset = byName(data.animPreset());
        if (preset == NONE) {
            return;
        }

        final double speed = Mth.clamp(data.animSpeed(), 0.05f, 10.0f);
        final double amt = Mth.clamp(data.animAmount(), 0.0f, 2.0f);
        if (amt <= 1.0e-5d) {
            return;
        }

        final double seedPhase = ((seed & 1023) / 1024.0d) * TWO_PI;
        final double t = timeSec * speed;
        final double w = t * TWO_PI;

        // Secondary color for 2-color presets (falls back to preset-appropriate complementary color)
        final boolean hasColor2 = data.color2() != null && !data.color2().isBlank()
                && LightColors.isValidColor(data.color2());
        float s2r = br;
        float s2g = bg;
        float s2b = bb;
        if (hasColor2) {
            final float[] c2 = LightColors.parseRgb(data.color2(), timeSec);
            if (c2 != null && c2.length >= 3) {
                s2r = c2[0];
                s2g = c2[1];
                s2b = c2[2];
            }
        }

        switch (preset) {
            case NONE -> {
            }
            case PULSE -> {
                final double s = Math.sin(w * 0.85d + seedPhase);
                out.intensityMul = clampIntensity(1.0d + 0.45d * amt * s);
                out.radiusMul = clampRadius(1.0d + 0.14d * amt * s);
            }
            case FLICKER -> {
                final double n = 0.55d * Math.sin(t * 17.3d + seedPhase)
                        + 0.30d * Math.sin(t * 31.7d + seedPhase * 1.7d)
                        + 0.15d * smoothNoise(t * 14.0d, seed);
                final double dip = (smoothNoise(t * 5.2d, seed + 19) > 0.72d) ? -0.45d : 0.0d;
                out.intensityMul = clampIntensity(1.0d + amt * (0.35d * n + dip));
                out.radiusMul = clampRadius(1.0d + amt * 0.06d * n);
            }
            case STROBE -> {
                final double cycle = fract(t * 3.5d);
                final boolean on = cycle < 0.35d;
                out.intensityMul = on
                        ? clampIntensity(1.0d + 0.5d * amt)
                        : clampIntensity(Math.max(0.0d, 1.0d - 0.95d * amt));
            }
            case CANDLE -> {
                final double f1 = Math.sin(t * 7.1d + seedPhase);
                final double f2 = Math.sin(t * 13.7d + seedPhase * 2.1d);
                final double f3 = smoothNoise(t * 6.5d, seed + 7);
                final double wave = 0.5d * f1 + 0.3d * f2 + 0.2d * f3;
                out.intensityMul = clampIntensity(1.0d + 0.22d * amt * wave);
                out.radiusMul = clampRadius(1.0d + 0.07d * amt * wave);
                out.dx = 0.025d * amt * Math.sin(t * 4.3d + seedPhase);
                out.dy = 0.02d * amt * Math.cos(t * 5.7d + seedPhase);
                out.dz = 0.025d * amt * Math.cos(t * 3.9d + seedPhase);
                // Subtle warm ember tint on dips
                final float warmMix = (float) Mth.clamp(0.15d * amt * Math.max(0.0d, -wave), 0.0d, 0.35d);
                lerpRgb(out, br, bg, bb, 1.0f, 0.62f, 0.22f, warmMix);
            }
            case TORCH -> {
                final double f1 = Math.sin(t * 9.8d + seedPhase);
                final double f2 = Math.sin(t * 21.3d + seedPhase * 1.4d);
                final double f3 = smoothNoise(t * 11.0d, seed + 13);
                final double wave = 0.45d * f1 + 0.35d * f2 + 0.20d * f3;
                out.intensityMul = clampIntensity(1.0d + 0.36d * amt * wave);
                out.radiusMul = clampRadius(1.0d + 0.12d * amt * wave);
                out.dx = 0.045d * amt * Math.sin(t * 6.1d + seedPhase);
                out.dy = 0.05d * amt * (0.5d + 0.5d * f1);
                out.dz = 0.045d * amt * Math.cos(t * 5.3d + seedPhase);
                final float warmMix = (float) Mth.clamp(0.28d * amt * (0.5d - 0.5d * wave), 0.0d, 0.55d);
                lerpRgb(out, br, bg, bb, 1.0f, 0.45f, 0.10f, warmMix);
            }
            case HEARTBEAT -> {
                final double p = fract(t * 0.95d + seedPhase / TWO_PI);
                final double b1 = Math.exp(-sq((p - 0.14d) / 0.055d));
                final double b2 = 0.72d * Math.exp(-sq((p - 0.30d) / 0.065d));
                final double beat = Math.min(1.0d, b1 + b2);
                out.intensityMul = clampIntensity((1.0d - 0.42d * amt) + 0.85d * amt * beat);
                out.radiusMul = clampRadius(1.0d + 0.24d * amt * beat);
            }
            case BREATHE -> {
                final double breath = 0.5d - 0.5d * Math.cos(w * 0.35d + seedPhase);
                final double eased = breath * breath * (3.0d - 2.0d * breath);
                out.intensityMul = clampIntensity((1.0d - 0.55d * amt) + 0.95d * amt * eased);
                out.radiusMul = clampRadius((1.0d - 0.12d * amt) + 0.28d * amt * eased);
            }
            case SIREN -> {
                out.dYaw = wrapDeg(t * 240.0d);
                final double half = Math.sin(w * 1.4d);
                final float mix = (float) (0.5d + 0.5d * half);
                final float r2 = hasColor2 ? s2r : (br > bb ? 0.15f : 1.0f);
                final float g2 = hasColor2 ? s2g : 0.20f;
                final float b2 = hasColor2 ? s2b : (br > bb ? 1.0f : 0.15f);
                lerpRgb(out, br, bg, bb, r2, g2, b2, (float) Mth.clamp(mix * Math.min(1.0d, amt), 0.0d, 1.0d));
                out.intensityMul = clampIntensity(1.0d + 0.35d * amt * Math.abs(half));
            }
            case SPIN -> {
                out.dYaw = wrapDeg(t * 180.0d * Math.max(0.25d, amt));
            }
            case ORBIT -> {
                final double ang = w * 0.6d + seedPhase;
                final double rad = 0.75d * amt;
                out.dx = Math.cos(ang) * rad;
                out.dz = Math.sin(ang) * rad;
                out.dYaw = wrapDeg(Math.toDegrees(ang));
            }
            case BOB -> {
                out.dy = Math.sin(w * 0.75d + seedPhase) * 0.45d * amt;
            }
            case SWAY -> {
                final double s = Math.sin(w * 0.55d + seedPhase);
                out.dx = s * 0.40d * amt;
                out.dRoll = (float) (s * 20.0d * amt);
            }
            case ALARM -> {
                final double p = fract(t * 1.6d);
                final double ramp = p < 0.5d ? (p * 2.0d) : ((1.0d - p) * 2.0d);
                final float r2 = hasColor2 ? s2r : 0.25f;
                final float g2 = hasColor2 ? s2g : 0.02f;
                final float b2 = hasColor2 ? s2b : 0.02f;
                lerpRgb(out, r2, g2, b2, br, bg, bb, (float) Mth.clamp(ramp, 0.0d, 1.0d));
                out.intensityMul = clampIntensity((1.0d - 0.55d * amt) + 1.05d * amt * ramp);
                out.radiusMul = clampRadius(1.0d + 0.18d * amt * ramp);
            }
            case RAINBOW -> {
                final float hue = (float) fract(t * 0.22d + seedPhase / TWO_PI);
                final float[] rgb = hsvToRgb(hue, 0.92f, 1.0f);
                final float blend = (float) Mth.clamp(amt, 0.0d, 1.0d);
                lerpRgb(out, br, bg, bb, rgb[0], rgb[1], rgb[2], blend);
            }
            case NEON -> {
                final double window = fract(t * 0.35d + seedPhase / TWO_PI);
                final boolean buzz = window > 0.86d && window < 0.95d;
                if (buzz) {
                    final double h = hash01((int) Math.floor(t * 48.0d), seed);
                    out.intensityMul = h > 0.45d
                            ? clampIntensity(1.0d + 0.15d * amt)
                            : clampIntensity(Math.max(0.08d, 1.0d - 0.85d * amt));
                } else {
                    out.intensityMul = clampIntensity(1.0d + 0.03d * amt * Math.sin(t * 60.0d));
                }
            }
            case GLITCH -> {
                final int step = (int) Math.floor(t * 18.0d);
                final double trigger = hash01(step, seed + 31);
                if (trigger > 0.72d) {
                    final double jx = (hash01(step, seed + 41) - 0.5d) * 0.55d * amt;
                    final double jy = (hash01(step, seed + 53) - 0.5d) * 0.55d * amt;
                    final double jz = (hash01(step, seed + 67) - 0.5d) * 0.55d * amt;
                    out.dx = jx;
                    out.dy = jy;
                    out.dz = jz;
                    out.intensityMul = (hash01(step, seed + 79) > 0.5d)
                            ? clampIntensity(1.0d + 0.65d * amt)
                            : clampIntensity(Math.max(0.05d, 1.0d - 0.85d * amt));
                    out.dRoll = (float) ((hash01(step, seed + 97) - 0.5d) * 40.0d * amt);
                    // Chromatic channel glitch
                    final float shift = (float) Mth.clamp(0.45d * amt, 0.0d, 0.85d);
                    lerpRgb(out, br, bg, bb, bb, br, bg, shift);
                }
            }
            case SPARK -> {
                final double base = Math.max(0.15d, 1.0d - 0.65d * amt);
                final int slot = (int) Math.floor(t * 9.0d);
                final double local = fract(t * 9.0d);
                final double chance = hash01(slot, seed + 101);
                if (chance > 0.74d) {
                    final double spike = Math.exp(-local * 9.0d);
                    out.intensityMul = clampIntensity(base + 1.45d * amt * spike);
                    out.radiusMul = clampRadius(1.0d + 0.35d * amt * spike);
                    lerpRgb(out, br, bg, bb, 1.0f, 0.96f, 0.82f, (float) (0.6d * spike));
                } else {
                    out.intensityMul = clampIntensity(base);
                }
            }
            case BEACON -> {
                out.dYaw = wrapDeg(t * 95.0d);
                final double s = 0.5d + 0.5d * Math.sin(w * 0.5d + seedPhase);
                out.intensityMul = clampIntensity(1.0d + 0.25d * amt * s);
            }
            case LIGHTHOUSE -> {
                out.dYaw = wrapDeg(t * 52.0d);
                final double sweep = Math.sin(w * 0.35d + seedPhase);
                out.dPitch = (float) (sweep * 8.0d * amt);
                out.intensityMul = clampIntensity(1.0d + 0.38d * amt * Math.pow(0.5d + 0.5d * sweep, 2.0d));
                out.radiusMul = clampRadius(1.0d + 0.15d * amt * (0.5d + 0.5d * sweep));
            }
            case WAVE -> {
                final double phase = w * 0.65d + seedPhase;
                out.dx = Math.sin(phase) * 0.50d * amt;
                out.dy = Math.cos(phase * 2.0d) * 0.25d * amt;
                out.intensityMul = clampIntensity(1.0d + 0.30d * amt * Math.sin(phase));
            }
            case BOUNCE -> {
                final double b = Math.abs(Math.sin(w * 0.85d + seedPhase));
                out.dy = b * 0.80d * amt;
                out.radiusMul = clampRadius(1.0d + 0.16d * amt * (1.0d - b));
            }
            case FADE_PULSE -> {
                final double s = 0.5d - 0.5d * Math.cos(w * 0.5d + seedPhase);
                final float r2 = hasColor2 ? s2r : (1.0f - br * 0.65f);
                final float g2 = hasColor2 ? s2g : (1.0f - bg * 0.65f);
                final float b2 = hasColor2 ? s2b : (1.0f - bb * 0.65f);
                lerpRgb(out, br, bg, bb, r2, g2, b2, (float) Mth.clamp(s * Math.min(1.0d, amt), 0.0d, 1.0d));
                out.intensityMul = clampIntensity(1.0d + 0.25d * amt * (s - 0.5d));
            }
            case FIRE_FLICKER -> {
                final double n = 0.45d * Math.sin(t * 11.4d + seedPhase)
                        + 0.35d * Math.sin(t * 23.8d + seedPhase * 1.9d)
                        + 0.20d * smoothNoise(t * 16.0d, seed + 23);
                final double heat = Mth.clamp(0.5d + 0.5d * n, 0.0d, 1.0d);
                out.intensityMul = clampIntensity(1.0d + 0.45d * amt * n);
                out.radiusMul = clampRadius(1.0d + 0.18d * amt * n);
                out.dy = 0.08d * amt * heat;
                final float r2 = hasColor2 ? s2r : 1.0f;
                final float g2 = hasColor2 ? s2g : 0.30f;
                final float b2 = hasColor2 ? s2b : 0.04f;
                lerpRgb(out, r2, g2, b2, br, bg, bb, (float) Mth.clamp(0.35d + 0.65d * heat, 0.0d, 1.0d));
            }
            case LIGHTNING_FLASH -> {
                final double cycleLen = 2.6d;
                final int strikeIdx = (int) Math.floor(t / cycleLen);
                final double local = (t - strikeIdx * cycleLen) / cycleLen;
                final double offset = 0.15d + 0.55d * hash01(strikeIdx, seed + 131);
                final double dt = local - offset;
                double flash = 0.0d;
                if (dt >= 0.0d && dt < 0.22d) {
                    final double f1 = Math.exp(-dt * 38.0d);
                    final double f2 = (dt > 0.06d) ? 0.85d * Math.exp(-(dt - 0.06d) * 32.0d) : 0.0d;
                    flash = Math.min(1.0d, f1 + f2);
                }
                final double base = Math.max(0.08d, 1.0d - 0.80d * amt);
                out.intensityMul = clampIntensity(base + 1.85d * amt * flash);
                out.radiusMul = clampRadius(1.0d + 0.45d * amt * flash);
                final float r2 = hasColor2 ? s2r : 0.82f;
                final float g2 = hasColor2 ? s2g : 0.92f;
                final float b2 = hasColor2 ? s2b : 1.0f;
                lerpRgb(out, br, bg, bb, r2, g2, b2, (float) Mth.clamp(flash * 0.85d, 0.0d, 1.0d));
            }
            case POLICE -> {
                // Classic double-flash left (color1) / double-flash right (color2)
                final double p = fract(t * 1.45d);
                final boolean firstHalf = p < 0.5d;
                final double sub = firstHalf ? (p * 2.0d) : ((p - 0.5d) * 2.0d);
                final boolean pulseOn = (sub < 0.22d) || (sub > 0.34d && sub < 0.56d);
                final float r1 = br;
                final float g1 = bg;
                final float b1 = bb;
                final float r2 = hasColor2 ? s2r : (br > bb ? 0.12f : 1.0f);
                final float g2 = hasColor2 ? s2g : 0.22f;
                final float b2 = hasColor2 ? s2b : (br > bb ? 1.0f : 0.12f);
                if (firstHalf) {
                    out.r = r1;
                    out.g = g1;
                    out.b = b1;
                } else {
                    out.r = r2;
                    out.g = g2;
                    out.b = b2;
                }
                out.intensityMul = pulseOn
                        ? clampIntensity(1.0d + 0.65d * amt)
                        : clampIntensity(Math.max(0.05d, 1.0d - 0.85d * amt));
            }
            case EMERGENCY -> {
                out.dYaw = wrapDeg(t * 300.0d);
                final double p = fract(t * 2.2d);
                final boolean swap = p >= 0.5d;
                final double flash = 0.5d + 0.5d * Math.sin(w * 4.4d);
                final float r2 = hasColor2 ? s2r : 1.0f;
                final float g2 = hasColor2 ? s2g : 0.65f;
                final float b2 = hasColor2 ? s2b : 0.10f;
                if (swap) {
                    lerpRgb(out, br, bg, bb, r2, g2, b2, (float) Mth.clamp(amt, 0.0d, 1.0d));
                }
                out.intensityMul = clampIntensity(0.7d + (0.3d + 0.75d * amt) * flash);
            }
            case PENDULUM -> {
                final double swing = Math.sin(w * 0.65d + seedPhase);
                final double rad = swing * 0.60d * amt;
                out.dPitch = (float) (swing * 35.0d * amt);
                out.dx = Math.sin(rad) * 0.75d;
                out.dy = (1.0d - Math.cos(rad)) * 0.45d;
            }
            case SEARCHLIGHT -> {
                out.dYaw = (float) (Math.sin(w * 0.25d + seedPhase) * 65.0d * amt);
                out.dPitch = (float) (Math.sin(w * 0.16d + seedPhase * 1.3d) * 18.0d * amt);
            }
            case SPIRAL -> {
                final double ang = w * 0.9d + seedPhase;
                final double rad = 0.65d * amt;
                out.dx = Math.cos(ang) * rad;
                out.dz = Math.sin(ang) * rad;
                out.dy = Math.sin(w * 0.35d + seedPhase) * 0.60d * amt;
                out.dYaw = wrapDeg(Math.toDegrees(ang));
            }
            case SHIMMER -> {
                final double s = 0.5d * Math.sin(t * 14.0d + seedPhase)
                        + 0.3d * Math.sin(t * 23.0d + seedPhase * 1.6d)
                        + 0.2d * Math.cos(t * 37.0d + seedPhase * 0.7d);
                out.intensityMul = clampIntensity(1.0d + 0.24d * amt * s);
                out.radiusMul = clampRadius(1.0d + 0.09d * amt * s);
                final float sparkle = (float) Mth.clamp(0.25d * amt * Math.max(0.0d, s), 0.0d, 0.5f);
                lerpRgb(out, br, bg, bb, 1.0f, 1.0f, 1.0f, sparkle);
            }
            case THUNDER -> {
                final double cycleLen = 4.2d;
                final int stormIdx = (int) Math.floor(t / cycleLen);
                final double local = (t - stormIdx * cycleLen) / cycleLen;
                final double onset = 0.10d + 0.50d * hash01(stormIdx, seed + 173);
                final double dt = local - onset;
                double bolt = 0.0d;
                if (dt >= 0.0d && dt < 0.35d) {
                    final double p1 = Math.exp(-dt * 28.0d);
                    final double p2 = dt > 0.05d ? 0.90d * Math.exp(-(dt - 0.05d) * 24.0d) : 0.0d;
                    final double p3 = dt > 0.13d ? 0.60d * Math.exp(-(dt - 0.13d) * 16.0d) : 0.0d;
                    bolt = Math.min(1.0d, p1 + p2 + p3);
                }
                final double rumble = 0.08d * Math.sin(t * 5.0d + seedPhase);
                final double base = Math.max(0.05d, 1.0d - 0.88d * amt + rumble);
                out.intensityMul = clampIntensity(base + 2.15d * amt * bolt);
                out.radiusMul = clampRadius(1.0d + 0.60d * amt * bolt);
                final float r2 = hasColor2 ? s2r : 0.78f;
                final float g2 = hasColor2 ? s2g : 0.88f;
                final float b2 = hasColor2 ? s2b : 1.0f;
                lerpRgb(out, br, bg, bb, r2, g2, b2, (float) Mth.clamp(bolt * 0.90d, 0.0d, 1.0d));
            }
        }
    }

    // ------------------------------------------------------------------
    // Deterministic pure-math helpers
    // ------------------------------------------------------------------

    private static float clampIntensity(final double v) {
        if (!Double.isFinite(v)) {
            return 1.0f;
        }
        return (float) Mth.clamp(v, 0.0d, 4.0d);
    }

    private static float clampRadius(final double v) {
        if (!Double.isFinite(v)) {
            return 1.0f;
        }
        return (float) Mth.clamp(v, 0.05d, 16.0d);
    }

    private static float wrapDeg(final double deg) {
        if (!Double.isFinite(deg)) {
            return 0.0f;
        }
        double d = deg % 360.0d;
        if (d > 180.0d) {
            d -= 360.0d;
        } else if (d < -180.0d) {
            d += 360.0d;
        }
        return (float) d;
    }

    private static double fract(final double v) {
        return v - Math.floor(v);
    }

    private static double sq(final double v) {
        return v * v;
    }

    private static double hash01(final int x, final int seed) {
        int h = x * 0x27d4eb2d ^ seed * 0x165667b1;
        h ^= (h >>> 15);
        h *= 0x85ebca6b;
        h ^= (h >>> 13);
        return (h & 0x7fffffff) / (double) 0x7fffffff;
    }

    private static double smoothNoise(final double x, final int seed) {
        final int i = (int) Math.floor(x);
        final double f = x - i;
        final double u = f * f * (3.0d - 2.0d * f);
        final double a = hash01(i, seed) * 2.0d - 1.0d;
        final double b = hash01(i + 1, seed) * 2.0d - 1.0d;
        return a + (b - a) * u;
    }

    private static void lerpRgb(
            final EvalOut out,
            final float r1, final float g1, final float b1,
            final float r2, final float g2, final float b2,
            final float t
    ) {
        final float k = Mth.clamp(t, 0.0f, 1.0f);
        out.r = r1 + (r2 - r1) * k;
        out.g = g1 + (g2 - g1) * k;
        out.b = b1 + (b2 - b1) * k;
    }

    private static float[] hsvToRgb(final float h, final float s, final float v) {
        final float h6 = h * 6.0f;
        final int sector = ((int) Math.floor(h6)) % 6;
        final float f = h6 - (float) Math.floor(h6);
        final float p = v * (1.0f - s);
        final float q = v * (1.0f - f * s);
        final float t = v * (1.0f - (1.0f - f) * s);
        return switch (sector) {
            case 0 -> new float[]{v, t, p};
            case 1 -> new float[]{q, v, p};
            case 2 -> new float[]{p, v, t};
            case 3 -> new float[]{p, q, v};
            case 4 -> new float[]{t, p, v};
            default -> new float[]{v, p, q};
        };
    }
}
