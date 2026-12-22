package com.physmod.postfx.model;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.FriendlyByteBuf;

import java.util.Locale;

/**
 * Pure mathematical animation track driving a single scalar parameter of a {@link PostFxPreset}.
 *
 * <p>Evaluated deterministically from monotonic wall/render time in seconds ({@link #evaluate(double)})
 * with zero heap allocations and guaranteed finite output.
 */
public record PostFxModulator(
        Target target,
        Waveform waveform,
        float speedHz,
        float minVal,
        float maxVal,
        float phase,
        float duty
) {
    public static final int MAX_MODULATORS = 4;
    public static final float MIN_SPEED_HZ = 0.01f;
    public static final float MAX_SPEED_HZ = 20.0f;

    public enum Target {
        MASTER_STRENGTH(0, "master_strength"),
        TINT_OPACITY(1, "tint_opacity"),
        VIGNETTE_INTENSITY(2, "vignette_intensity"),
        OVERLAY_OPACITY(3, "overlay_opacity"),
        EXPOSURE(4, "exposure"),
        SATURATION(5, "saturation"),
        INVERT(6, "invert"),
        BLUR(7, "blur"),
        CHROMATIC(8, "chromatic"),
        GLITCH(9, "glitch"),
        DISTORTION(10, "distortion"),
        CUSTOM_PARAM_1(11, "custom_param_1"),
        CUSTOM_PARAM_2(12, "custom_param_2"),
        CUSTOM_PARAM_3(13, "custom_param_3"),
        CUSTOM_PARAM_4(14, "custom_param_4");

        private static final Target[] BY_ID = values();

        private final int id;
        private final String serializedName;

        Target(final int id, final String serializedName) {
            this.id = id;
            this.serializedName = serializedName;
        }

        public int id() {
            return this.id;
        }

        public String serializedName() {
            return this.serializedName;
        }

        public static Target fromId(final int id) {
            return (id >= 0 && id < BY_ID.length) ? BY_ID[id] : MASTER_STRENGTH;
        }

        public static Target byName(final String name) {
            if (name == null || name.isBlank()) {
                return MASTER_STRENGTH;
            }
            final String norm = name.trim().toLowerCase(Locale.ROOT);
            for (final Target t : BY_ID) {
                if (t.serializedName.equals(norm)) {
                    return t;
                }
            }
            return MASTER_STRENGTH;
        }
    }

    public enum Waveform {
        SINE(0, "sine"),
        PULSE_HEARTBEAT(1, "pulse_heartbeat"),
        TRIANGLE(2, "triangle"),
        SAWTOOTH(3, "sawtooth"),
        SQUARE(4, "square"),
        FLICKER(5, "flicker"),
        NOISE_1D(6, "noise_1d"),
        EXP_DECAY(7, "exp_decay"),
        FADE_LOOP(8, "fade_loop");

        private static final Waveform[] BY_ID = values();

        private final int id;
        private final String serializedName;

        Waveform(final int id, final String serializedName) {
            this.id = id;
            this.serializedName = serializedName;
        }

        public int id() {
            return this.id;
        }

        public String serializedName() {
            return this.serializedName;
        }

        public static Waveform fromId(final int id) {
            return (id >= 0 && id < BY_ID.length) ? BY_ID[id] : SINE;
        }

        public static Waveform byName(final String name) {
            if (name == null || name.isBlank()) {
                return SINE;
            }
            final String norm = name.trim().toLowerCase(Locale.ROOT);
            for (final Waveform w : BY_ID) {
                if (w.serializedName.equals(norm)) {
                    return w;
                }
            }
            return SINE;
        }
    }

    /**
     * Pure, finite, zero-GC waveform evaluation mapped into {@code [minVal, maxVal]}.
     */
    public float evaluate(final double timeSec) {
        final double safeTime = Double.isFinite(timeSec) ? timeSec : 0.0;
        final double speed = clamp(this.speedHz, MIN_SPEED_HZ, MAX_SPEED_HZ);
        final double ph = clamp(this.phase, 0.0f, 1.0f);
        final double dt = clamp(this.duty, 0.01f, 0.99f);
        final double cycle = safeTime * speed + ph;
        final double u = cycle - Math.floor(cycle); // [0, 1)

        final double norm;
        switch (this.waveform != null ? this.waveform : Waveform.SINE) {
            case SINE -> norm = 0.5 + 0.5 * Math.sin(u * (Math.PI * 2.0));
            case PULSE_HEARTBEAT -> {
                // Double-peak lub-dub pulse centered near u=0.14 and u=0.34.
                final double p1 = Math.exp(-Math.pow((u - 0.14) / (0.045 + 0.04 * dt), 2.0));
                final double p2 = 0.65 * Math.exp(-Math.pow((u - 0.34) / (0.055 + 0.04 * dt), 2.0));
                norm = Math.min(1.0, p1 + p2);
            }
            case TRIANGLE -> norm = u < 0.5 ? (u * 2.0) : (2.0 - u * 2.0);
            case SAWTOOTH -> norm = u;
            case SQUARE -> norm = u < dt ? 1.0 : 0.0;
            case FLICKER -> {
                // Deterministic pseudo-random harsh flicker stepped at ~16 sub-steps per cycle.
                final double step = Math.floor(cycle * 16.0);
                final double h1 = hash11(step);
                final double h2 = hash11(step * 1.73 + 19.19);
                norm = h1 < dt ? (0.35 + 0.65 * h2) : (0.15 * h2);
            }
            case NOISE_1D -> {
                // Smooth 1D value noise (Hermite interpolation between integer cycle lattice points).
                final double x = cycle * 4.0;
                final double i0 = Math.floor(x);
                final double f = x - i0;
                final double s = f * f * (3.0 - 2.0 * f);
                norm = hash11(i0) * (1.0 - s) + hash11(i0 + 1.0) * s;
            }
            case EXP_DECAY -> {
                // Sharp attack at cycle start, exponential decay controlled by duty (higher duty = slower decay).
                final double rate = 1.5 + (1.0 - dt) * 8.0;
                norm = Math.exp(-u * rate);
            }
            case FADE_LOOP -> {
                // Smooth cosine fade-in / hold / fade-out within [0..1].
                final double edge = Math.max(0.05, Math.min(0.45, dt * 0.5));
                if (u < edge) {
                    norm = 0.5 - 0.5 * Math.cos(Math.PI * (u / edge));
                } else if (u > 1.0 - edge) {
                    norm = 0.5 - 0.5 * Math.cos(Math.PI * ((1.0 - u) / edge));
                } else {
                    norm = 1.0;
                }
            }
            default -> norm = 0.5;
        }

        final float lo = finiteOr(this.minVal, 0.0f);
        final float hi = finiteOr(this.maxVal, 1.0f);
        final float out = (float) (lo + (hi - lo) * Math.max(0.0, Math.min(1.0, norm)));
        return Float.isFinite(out) ? out : lo;
    }

    private static double hash11(final double n) {
        final double s = Math.sin(n * 127.1 + 311.7) * 43758.5453123;
        return s - Math.floor(s);
    }

    public PostFxModulator sanitized() {
        return new PostFxModulator(
                this.target != null ? this.target : Target.MASTER_STRENGTH,
                this.waveform != null ? this.waveform : Waveform.SINE,
                clamp(this.speedHz, MIN_SPEED_HZ, MAX_SPEED_HZ),
                clamp(this.minVal, -16.0f, 16.0f),
                clamp(this.maxVal, -16.0f, 16.0f),
                clamp(this.phase, 0.0f, 1.0f),
                clamp(this.duty, 0.01f, 0.99f)
        );
    }

    public CompoundTag toTag() {
        final PostFxModulator s = sanitized();
        final CompoundTag tag = new CompoundTag();
        tag.putString("Target", s.target.serializedName());
        tag.putString("Waveform", s.waveform.serializedName());
        tag.putFloat("SpeedHz", s.speedHz);
        tag.putFloat("Min", s.minVal);
        tag.putFloat("Max", s.maxVal);
        tag.putFloat("Phase", s.phase);
        tag.putFloat("Duty", s.duty);
        return tag;
    }

    public static PostFxModulator fromTag(final CompoundTag tag) {
        if (tag == null) {
            return new PostFxModulator(Target.MASTER_STRENGTH, Waveform.SINE, 1.0f, 0.0f, 1.0f, 0.0f, 0.5f);
        }
        return new PostFxModulator(
                Target.byName(tag.getString("Target")),
                Waveform.byName(tag.getString("Waveform")),
                tag.contains("SpeedHz") ? tag.getFloat("SpeedHz") : 1.0f,
                tag.contains("Min") ? tag.getFloat("Min") : 0.0f,
                tag.contains("Max") ? tag.getFloat("Max") : 1.0f,
                tag.getFloat("Phase"),
                tag.contains("Duty") ? tag.getFloat("Duty") : 0.5f
        ).sanitized();
    }

    public void toBuf(final FriendlyByteBuf buf) {
        final PostFxModulator s = sanitized();
        buf.writeVarInt(s.target.id());
        buf.writeVarInt(s.waveform.id());
        buf.writeFloat(s.speedHz);
        buf.writeFloat(s.minVal);
        buf.writeFloat(s.maxVal);
        buf.writeFloat(s.phase);
        buf.writeFloat(s.duty);
    }

    public static PostFxModulator fromBuf(final FriendlyByteBuf buf) {
        return new PostFxModulator(
                Target.fromId(buf.readVarInt()),
                Waveform.fromId(buf.readVarInt()),
                buf.readFloat(),
                buf.readFloat(),
                buf.readFloat(),
                buf.readFloat(),
                buf.readFloat()
        ).sanitized();
    }

    private static float clamp(final float v, final float lo, final float hi) {
        if (!Float.isFinite(v)) {
            return lo;
        }
        return Math.max(lo, Math.min(hi, v));
    }

    private static float finiteOr(final float v, final float fallback) {
        return Float.isFinite(v) ? v : fallback;
    }
}
