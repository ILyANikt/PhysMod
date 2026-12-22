package com.physmod.lights.model;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.util.Mth;

import java.util.Locale;

/**
 * A single keyframe state for a Custom Light's keyframe animation timeline (FrontMine Lights v4).
 *
 * <p>Dedicated-server safe (pure data + NBT/Buf serialization, zero client imports). Each keyframe
 * captures the light's full spatial &amp; visual state plus the transition duration
 * ({@link #durationTicks}) and {@link #easing} used to interpolate from this keyframe into the next.
 */
public record LightKeyframe(
        int durationTicks,
        String easing,
        double x,
        double y,
        double z,
        float yaw,
        float pitch,
        float roll,
        String color,
        float radius,
        float distance,
        float intensity,
        float atmosphere,
        float luminosity,
        float stretchX,
        float stretchY,
        float stretchZ,
        float angle
) {

    public static final int MAX_KEYFRAMES = 32;
    public static final int DEFAULT_DURATION_TICKS = 40;
    public static final String[] EASINGS = {"smooth", "linear", "ease_in", "ease_out", "bounce", "step"};

    /** Captures a light's current state into a keyframe. */
    public static LightKeyframe fromLight(final LightData d, final int durationTicks, final String easing) {
        return new LightKeyframe(
                durationTicks,
                easing,
                d.x(), d.y(), d.z(),
                d.yaw(), d.pitch(), d.roll(),
                d.color(),
                d.radius(), d.distance(), d.intensity(), d.atmosphere(), d.luminosity(),
                d.stretchX(), d.stretchY(), d.stretchZ(),
                d.angle()
        ).sanitized();
    }

    public LightKeyframe withDuration(final int ticks) {
        return new LightKeyframe(
                Mth.clamp(ticks, 1, 2400),
                this.easing,
                this.x, this.y, this.z,
                this.yaw, this.pitch, this.roll,
                this.color,
                this.radius, this.distance, this.intensity, this.atmosphere, this.luminosity,
                this.stretchX, this.stretchY, this.stretchZ,
                this.angle
        );
    }

    public LightKeyframe withEasing(final String nextEasing) {
        return new LightKeyframe(
                this.durationTicks,
                normalizeEasing(nextEasing),
                this.x, this.y, this.z,
                this.yaw, this.pitch, this.roll,
                this.color,
                this.radius, this.distance, this.intensity, this.atmosphere, this.luminosity,
                this.stretchX, this.stretchY, this.stretchZ,
                this.angle
        );
    }

    public LightKeyframe sanitized() {
        final String cleanColor = (this.color == null || !LightColors.isValidColor(this.color))
                ? "white" : (this.color.trim().length() <= 32 ? this.color.trim() : this.color.trim().substring(0, 32));
        return new LightKeyframe(
                Mth.clamp(this.durationTicks, 1, 2400),
                normalizeEasing(this.easing),
                finiteClampedWorld(this.x),
                finiteClampedWorld(this.y),
                finiteClampedWorld(this.z),
                finiteF(this.yaw, 0.0f),
                clampF(this.pitch, -180.0f, 180.0f, 0.0f),
                finiteF(this.roll, 0.0f),
                cleanColor,
                clampF(this.radius, 0.05f, 128.0f, 1.5f),
                clampF(this.distance, 0.0f, 64.0f, 1.5f),
                clampF(this.intensity, -10.0f, 20.0f, 2.0f),
                clampF(this.atmosphere, 0.0f, 10.0f, 3.0f),
                clampF(this.luminosity, 0.0f, 10.0f, 0.0f),
                clampStretch(this.stretchX),
                clampStretch(this.stretchY),
                clampStretch(this.stretchZ),
                (Float.isFinite(this.angle) && this.angle <= 0.0f) ? 0.0f : clampF(this.angle, 1.0f, 179.0f, 0.0f)
        );
    }

    public static String normalizeEasing(final String raw) {
        if (raw == null || raw.isBlank()) {
            return "smooth";
        }
        final String norm = raw.trim().toLowerCase(Locale.ROOT).replace('-', '_');
        for (final String e : EASINGS) {
            if (e.equals(norm)) {
                return e;
            }
        }
        return "smooth";
    }

    public static String nextEasing(final String cur) {
        final String norm = normalizeEasing(cur);
        for (int i = 0; i < EASINGS.length; i++) {
            if (EASINGS[i].equals(norm)) {
                return EASINGS[(i + 1) % EASINGS.length];
            }
        }
        return EASINGS[0];
    }

    public void toBuf(final FriendlyByteBuf buf) {
        buf.writeVarInt(this.durationTicks);
        buf.writeUtf(this.easing, 16);
        buf.writeDouble(this.x);
        buf.writeDouble(this.y);
        buf.writeDouble(this.z);
        buf.writeFloat(this.yaw);
        buf.writeFloat(this.pitch);
        buf.writeFloat(this.roll);
        buf.writeUtf(this.color, 32);
        buf.writeFloat(this.radius);
        buf.writeFloat(this.distance);
        buf.writeFloat(this.intensity);
        buf.writeFloat(this.atmosphere);
        buf.writeFloat(this.luminosity);
        buf.writeFloat(this.stretchX);
        buf.writeFloat(this.stretchY);
        buf.writeFloat(this.stretchZ);
        buf.writeFloat(this.angle);
    }

    public static LightKeyframe fromBuf(final FriendlyByteBuf buf) {
        return new LightKeyframe(
                buf.readVarInt(),
                buf.readUtf(16),
                buf.readDouble(),
                buf.readDouble(),
                buf.readDouble(),
                buf.readFloat(),
                buf.readFloat(),
                buf.readFloat(),
                buf.readUtf(32),
                buf.readFloat(),
                buf.readFloat(),
                buf.readFloat(),
                buf.readFloat(),
                buf.readFloat(),
                buf.readFloat(),
                buf.readFloat(),
                buf.readFloat(),
                buf.readFloat()
        ).sanitized();
    }

    public CompoundTag toTag() {
        final CompoundTag t = new CompoundTag();
        t.putInt("Ticks", this.durationTicks);
        t.putString("Easing", this.easing);
        t.putDouble("X", this.x);
        t.putDouble("Y", this.y);
        t.putDouble("Z", this.z);
        t.putFloat("Yaw", this.yaw);
        t.putFloat("Pitch", this.pitch);
        t.putFloat("Roll", this.roll);
        t.putString("Color", this.color);
        t.putFloat("Radius", this.radius);
        t.putFloat("Distance", this.distance);
        t.putFloat("Intensity", this.intensity);
        t.putFloat("Atmosphere", this.atmosphere);
        t.putFloat("Luminosity", this.luminosity);
        t.putFloat("StretchX", this.stretchX);
        t.putFloat("StretchY", this.stretchY);
        t.putFloat("StretchZ", this.stretchZ);
        t.putFloat("Angle", this.angle);
        return t;
    }

    public static LightKeyframe fromTag(final CompoundTag t) {
        return new LightKeyframe(
                t.contains("Ticks") ? t.getInt("Ticks") : DEFAULT_DURATION_TICKS,
                t.contains("Easing") ? t.getString("Easing") : "smooth",
                t.getDouble("X"),
                t.getDouble("Y"),
                t.getDouble("Z"),
                t.getFloat("Yaw"),
                t.getFloat("Pitch"),
                t.getFloat("Roll"),
                t.contains("Color") ? t.getString("Color") : "white",
                t.contains("Radius") ? t.getFloat("Radius") : 1.5f,
                t.contains("Distance") ? t.getFloat("Distance") : 1.5f,
                t.contains("Intensity") ? t.getFloat("Intensity") : 2.0f,
                t.contains("Atmosphere") ? t.getFloat("Atmosphere") : 3.0f,
                t.getFloat("Luminosity"),
                t.contains("StretchX") ? t.getFloat("StretchX") : 1.0f,
                t.contains("StretchY") ? t.getFloat("StretchY") : 1.0f,
                t.contains("StretchZ") ? t.getFloat("StretchZ") : 1.0f,
                t.getFloat("Angle")
        ).sanitized();
    }

    private static double finiteClampedWorld(final double v) {
        return Double.isFinite(v) ? Mth.clamp(v, -30_000_000.0, 30_000_000.0) : 0.0;
    }

    private static float finiteF(final float v, final float fallback) {
        return Float.isFinite(v) ? v : fallback;
    }

    private static float clampF(final float v, final float min, final float max, final float fallback) {
        return Float.isFinite(v) ? Mth.clamp(v, min, max) : fallback;
    }

    private static float clampStretch(final float v) {
        if (!Float.isFinite(v)) {
            return 1.0f;
        }
        final float c = Mth.clamp(v, -64.0f, 64.0f);
        if (Math.abs(c) < 0.05f) {
            return c < 0.0f ? -0.05f : 0.05f;
        }
        return c;
    }
}
