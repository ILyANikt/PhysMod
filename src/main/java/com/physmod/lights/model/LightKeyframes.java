package com.physmod.lights.model;

import net.minecraft.util.Mth;

import java.util.List;

/**
 * Deterministic, server-synchronized keyframe timeline evaluator for Custom Lights.
 *
 * <p>Dedicated-server safe and zero-allocation in the hot render path (writes into a reusable
 * {@link EvalOut}). Evaluates against synchronized world ticks {@code (gameTime + partialTick)}
 * so every player sees the exact same interpolated state on STATIC, FOLLOW, FLASHLIGHT, and VS_SHIP lights.
 */
public final class LightKeyframes {

    private LightKeyframes() {
    }

    public static final class EvalOut {
        public boolean active;
        public double x;
        public double y;
        public double z;
        public float yaw;
        public float pitch;
        public float roll;
        public float r = 1.0f;
        public float g = 1.0f;
        public float b = 1.0f;
        public float radius = 1.5f;
        public float distance = 1.5f;
        public float intensity = 2.0f;
        public float atmosphere = 3.0f;
        public float luminosity = 0.0f;
        public float stretchX = 1.0f;
        public float stretchY = 1.0f;
        public float stretchZ = 1.0f;
        public float angle = 0.0f;
        public boolean darkColor;
    }

    /**
     * Evaluates {@code data.keyframes()} at {@code worldTicks} ({@code gameTime + partialTick}).
     * Sets {@code out.active = false} when the light has no keyframes.
     */
    public static void evaluate(final LightData data, final double worldTicks, final double timeSec, final EvalOut out) {
        final List<LightKeyframe> frames = data.keyframes();
        if (frames == null || frames.isEmpty()) {
            out.active = false;
            return;
        }
        out.active = true;
        final int n = frames.size();
        if (n == 1) {
            copySingle(frames.get(0), timeSec, out);
            return;
        }

        // Build segment count: Loop has N segments (0->1..N-1->0); Ping-Pong has 2*(N-1) segments (0->..->N-1->..->0)
        final boolean loop = data.keyframeLoop();
        final int segCount = loop ? n : (n - 1) * 2;
        double totalTicks = 0.0d;
        for (int s = 0; s < segCount; s++) {
            final int fromIdx = segFromIndex(s, n, loop);
            totalTicks += Math.max(1, frames.get(fromIdx).durationTicks());
        }
        if (totalTicks <= 0.0d) {
            copySingle(frames.get(0), timeSec, out);
            return;
        }

        double pos = worldTicks % totalTicks;
        if (pos < 0.0d) {
            pos += totalTicks;
        }

        int chosenSeg = segCount - 1;
        double segOffset = 0.0d;
        double segLen = 1.0d;
        double accum = 0.0d;
        for (int s = 0; s < segCount; s++) {
            final int fromIdx = segFromIndex(s, n, loop);
            final double dur = Math.max(1, frames.get(fromIdx).durationTicks());
            if (pos < accum + dur || s == segCount - 1) {
                chosenSeg = s;
                segOffset = pos - accum;
                segLen = dur;
                break;
            }
            accum += dur;
        }

        final int idxA = segFromIndex(chosenSeg, n, loop);
        final int idxB = segToIndex(chosenSeg, n, loop);
        final LightKeyframe a = frames.get(idxA);
        final LightKeyframe b = frames.get(idxB);
        final double rawT = Mth.clamp(segOffset / segLen, 0.0d, 1.0d);
        final double t = applyEasing(a.easing(), rawT);
        final float tf = (float) t;

        out.x = a.x() + (b.x() - a.x()) * t;
        out.y = a.y() + (b.y() - a.y()) * t;
        out.z = a.z() + (b.z() - a.z()) * t;
        out.yaw = Mth.rotLerp(tf, a.yaw(), b.yaw());
        out.pitch = Mth.lerp(tf, a.pitch(), b.pitch());
        out.roll = Mth.rotLerp(tf, a.roll(), b.roll());

        final float[] colA = LightColors.parseRgb(a.color(), timeSec);
        final float[] colB = LightColors.parseRgb(b.color(), timeSec);
        out.r = Mth.lerp(tf, colA[0], colB[0]);
        out.g = Mth.lerp(tf, colA[1], colB[1]);
        out.b = Mth.lerp(tf, colA[2], colB[2]);
        out.darkColor = (tf < 0.5f ? LightColors.isDark(a.color()) : LightColors.isDark(b.color()))
                && Math.max(out.r, Math.max(out.g, out.b)) <= 0.001f;

        out.radius = Mth.lerp(tf, a.radius(), b.radius());
        out.distance = Mth.lerp(tf, a.distance(), b.distance());
        out.intensity = Mth.lerp(tf, a.intensity(), b.intensity());
        out.atmosphere = Mth.lerp(tf, a.atmosphere(), b.atmosphere());
        out.luminosity = Mth.lerp(tf, a.luminosity(), b.luminosity());
        out.stretchX = Mth.lerp(tf, a.stretchX(), b.stretchX());
        out.stretchY = Mth.lerp(tf, a.stretchY(), b.stretchY());
        out.stretchZ = Mth.lerp(tf, a.stretchZ(), b.stretchZ());
        out.angle = Mth.lerp(tf, a.angle(), b.angle());
    }

    private static void copySingle(final LightKeyframe kf, final double timeSec, final EvalOut out) {
        out.x = kf.x();
        out.y = kf.y();
        out.z = kf.z();
        out.yaw = kf.yaw();
        out.pitch = kf.pitch();
        out.roll = kf.roll();
        final float[] col = LightColors.parseRgb(kf.color(), timeSec);
        out.r = col[0];
        out.g = col[1];
        out.b = col[2];
        out.darkColor = LightColors.isDark(kf.color());
        out.radius = kf.radius();
        out.distance = kf.distance();
        out.intensity = kf.intensity();
        out.atmosphere = kf.atmosphere();
        out.luminosity = kf.luminosity();
        out.stretchX = kf.stretchX();
        out.stretchY = kf.stretchY();
        out.stretchZ = kf.stretchZ();
        out.angle = kf.angle();
    }

    private static int segFromIndex(final int seg, final int n, final boolean loop) {
        if (loop) {
            return seg;
        }
        return seg < (n - 1) ? seg : (2 * (n - 1) - seg);
    }

    private static int segToIndex(final int seg, final int n, final boolean loop) {
        if (loop) {
            return (seg + 1) % n;
        }
        return seg < (n - 1) ? (seg + 1) : (2 * (n - 1) - seg - 1);
    }

    public static double applyEasing(final String easing, final double raw) {
        if (easing == null) {
            return raw * raw * (3.0d - 2.0d * raw);
        }
        return switch (easing) {
            case "linear" -> raw;
            case "step" -> raw >= 0.999d ? 1.0d : 0.0d;
            case "ease_in" -> raw * raw * raw;
            case "ease_out" -> {
                final double inv = 1.0d - raw;
                yield 1.0d - inv * inv * inv;
            }
            case "bounce" -> {
                if (raw < 1.0d / 2.75d) {
                    yield 7.5625d * raw * raw;
                } else if (raw < 2.0d / 2.75d) {
                    final double u = raw - 1.5d / 2.75d;
                    yield 7.5625d * u * u + 0.75d;
                } else if (raw < 2.5d / 2.75d) {
                    final double u = raw - 2.25d / 2.75d;
                    yield 7.5625d * u * u + 0.9375d;
                } else {
                    final double u = raw - 2.625d / 2.75d;
                    yield 7.5625d * u * u + 0.984375d;
                }
            }
            default -> raw * raw * (3.0d - 2.0d * raw); // smooth
        };
    }
}
