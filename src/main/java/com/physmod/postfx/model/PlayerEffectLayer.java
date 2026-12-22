package com.physmod.postfx.model;

import net.minecraft.network.FriendlyByteBuf;

/**
 * Targeted per-player PostFX layer applied via {@code /fm fx apply|shader|tint}.
 *
 * <p>Synced strictly to the target {@link net.minecraft.server.level.ServerPlayer} — other clients
 * never see or receive it.
 *
 * <p>Envelope timing (relative to {@code appliedGameTime} in server ticks):
 * <ul>
 *   <li>{@code durationTicks < 0}: stays active indefinitely after {@code fadeInTicks} until cleared.</li>
 *   <li>{@code durationTicks >= 0}: holds until {@code appliedGameTime + durationTicks}, then fades out
 *       over {@code fadeOutTicks} and expires at {@code appliedGameTime + durationTicks + fadeOutTicks}.</li>
 * </ul>
 */
public record PlayerEffectLayer(
        String layerId,
        PostFxPreset preset,
        int priority,
        float strength,
        int durationTicks,
        int fadeInTicks,
        int fadeOutTicks,
        long appliedGameTime
) {
    public static final int MAX_LAYER_ID_LEN = 64;
    public static final int MAX_LAYERS_PER_PLAYER = 16;
    public static final int MAX_DURATION_TICKS = 20 * 60 * 60 * 24; // 24h cap for finite durations
    public static final int MAX_FADE_TICKS = 400;

    public PlayerEffectLayer sanitized() {
        String id = PostFxPreset.sanitizeId(this.layerId);
        if (id.isEmpty()) {
            id = "default";
        }
        final PostFxPreset cleanPreset = this.preset != null
                ? this.preset.sanitized()
                : PostFxPreset.builder(id).build();
        final int cleanDur = this.durationTicks < 0
                ? -1
                : Math.min(MAX_DURATION_TICKS, this.durationTicks);
        return new PlayerEffectLayer(
                id,
                cleanPreset,
                Math.max(VisualFieldConfig.MIN_PRIORITY, Math.min(VisualFieldConfig.MAX_PRIORITY, this.priority)),
                clamp(this.strength, 0.0f, 1.0f),
                cleanDur,
                Math.max(0, Math.min(MAX_FADE_TICKS, this.fadeInTicks)),
                Math.max(0, Math.min(MAX_FADE_TICKS, this.fadeOutTicks)),
                Math.max(0L, this.appliedGameTime)
        );
    }

    /** True once a finite-duration layer has finished its fade-out window. */
    public boolean isExpiredAt(final long serverGameTime) {
        if (this.durationTicks < 0) {
            return false;
        }
        return serverGameTime >= this.appliedGameTime + (long) this.durationTicks + (long) this.fadeOutTicks;
    }

    /**
     * Pure deterministic envelope weight {@code [0..1]} evaluated at fractional {@code gameTimeTicks}.
     * Used on the client to smoothly fade in / hold / fade out aligned with server time.
     */
    public float evaluateEnvelope(final double gameTimeTicks) {
        final double elapsed = gameTimeTicks - (double) this.appliedGameTime;
        if (elapsed < 0.0) {
            return 0.0f;
        }
        double inW = 1.0;
        if (this.fadeInTicks > 0 && elapsed < this.fadeInTicks) {
            inW = elapsed / (double) this.fadeInTicks;
        }
        double outW = 1.0;
        if (this.durationTicks >= 0) {
            if (elapsed >= this.durationTicks) {
                if (this.fadeOutTicks <= 0) {
                    return 0.0f;
                }
                final double fadeElapsed = elapsed - this.durationTicks;
                outW = 1.0 - (fadeElapsed / (double) this.fadeOutTicks);
            }
        }
        final double w = Math.max(0.0, Math.min(1.0, Math.min(inW, outW)));
        return (float) (w * this.strength);
    }

    public void toBuf(final FriendlyByteBuf buf) {
        final PlayerEffectLayer s = sanitized();
        buf.writeUtf(s.layerId, MAX_LAYER_ID_LEN);
        s.preset.toBuf(buf);
        buf.writeVarInt(s.priority);
        buf.writeFloat(s.strength);
        buf.writeVarInt(s.durationTicks);
        buf.writeVarInt(s.fadeInTicks);
        buf.writeVarInt(s.fadeOutTicks);
        buf.writeVarLong(s.appliedGameTime);
    }

    public static PlayerEffectLayer fromBuf(final FriendlyByteBuf buf) {
        return new PlayerEffectLayer(
                buf.readUtf(MAX_LAYER_ID_LEN),
                PostFxPreset.fromBuf(buf),
                buf.readVarInt(),
                buf.readFloat(),
                buf.readVarInt(),
                buf.readVarInt(),
                buf.readVarInt(),
                buf.readVarLong()
        ).sanitized();
    }

    private static float clamp(final float v, final float lo, final float hi) {
        if (!Float.isFinite(v)) {
            return lo;
        }
        return Math.max(lo, Math.min(hi, v));
    }
}
