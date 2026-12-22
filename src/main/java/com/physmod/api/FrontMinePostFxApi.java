package com.physmod.api;

import com.physmod.postfx.data.PostFxPresetSavedData;
import com.physmod.postfx.model.BuiltInAtmospheres;
import com.physmod.postfx.model.PlayerEffectLayer;
import com.physmod.postfx.model.PostFxBlendMode;
import com.physmod.postfx.model.PostFxPreset;
import com.physmod.postfx.model.PostFxRenderLayer;
import com.physmod.postfx.model.WorldAtmosphereConfig;
import com.physmod.postfx.play.PostFxServerEngine;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Locale;

/**
 * Public, server-safe Java API for submods and addons to drive FrontMine's per-player PostFX
 * pipeline without touching internal packages or client classes.
 *
 * <p>All methods are dedicated-server safe (zero client imports) and must be called on the main
 * server thread. Effects are synchronized exclusively to the target {@link ServerPlayer}.
 */
public final class FrontMinePostFxApi {

    /** Default stacking priority used when none is specified (matches {@code /fm fx apply}). */
    public static final int DEFAULT_PRIORITY = 100;

    private FrontMinePostFxApi() {
    }

    /**
     * Applies a named PostFX preset (built-in or custom server preset) to {@code player} on the
     * given {@code layerId} with default priority ({@value #DEFAULT_PRIORITY}).
     *
     * @param player        target server player
     * @param layerId       unique per-player layer identifier (replaces any existing layer with the same ID)
     * @param presetId      built-in or custom preset ID (see {@link #getPresetIds(MinecraftServer)})
     * @param durationTicks hold duration in server ticks ({@code < 0} for indefinite until cleared)
     * @param fadeInTicks   fade-in duration in ticks ({@code 0..400})
     * @param fadeOutTicks  fade-out duration in ticks ({@code 0..400})
     * @param strength      effect strength multiplier ({@code 0.0..1.0})
     * @return {@code true} if applied; {@code false} if the preset does not exist, arguments are
     *         invalid, or the player reached the active layer limit ({@value PlayerEffectLayer#MAX_LAYERS_PER_PLAYER})
     */
    public static boolean applyPreset(
            final ServerPlayer player,
            final String layerId,
            final String presetId,
            final int durationTicks,
            final int fadeInTicks,
            final int fadeOutTicks,
            final float strength
    ) {
        return applyPreset(player, layerId, presetId, durationTicks, fadeInTicks, fadeOutTicks,
                strength, null, null, DEFAULT_PRIORITY);
    }

    /**
     * Applies a named PostFX preset to {@code player} with optional blend mode, render layer,
     * and priority overrides.
     *
     * @param player        target server player
     * @param layerId       unique per-player layer identifier
     * @param presetId      built-in or custom preset ID
     * @param durationTicks hold duration in ticks ({@code < 0} for indefinite)
     * @param fadeInTicks   fade-in duration in ticks ({@code 0..400})
     * @param fadeOutTicks  fade-out duration in ticks ({@code 0..400})
     * @param strength      effect strength multiplier ({@code 0.0..1.0})
     * @param blendOverride optional blend mode override ({@code null} to keep preset default)
     * @param layerOverride optional render layer override ({@code null} to keep preset default)
     * @param priority      stacking priority (higher values render on top)
     * @return {@code true} if applied
     */
    public static boolean applyPreset(
            final ServerPlayer player,
            final String layerId,
            final String presetId,
            final int durationTicks,
            final int fadeInTicks,
            final int fadeOutTicks,
            final float strength,
            @Nullable final PostFxBlendMode blendOverride,
            @Nullable final PostFxRenderLayer layerOverride,
            final int priority
    ) {
        if (player == null || player.server == null || presetId == null || presetId.isBlank()) {
            return false;
        }
        final String cleanLayerId = PostFxPreset.sanitizeId(layerId);
        if (cleanLayerId.isEmpty()) {
            return false;
        }
        final PostFxPreset base = PostFxPresetSavedData.get(player.server).getPreset(presetId);
        if (base == null) {
            return false;
        }
        final PostFxPreset resolved;
        if (blendOverride != null || layerOverride != null) {
            final PostFxPreset.Builder builder = base.toBuilder();
            if (blendOverride != null) {
                builder.blendMode(blendOverride);
            }
            if (layerOverride != null) {
                builder.renderLayer(layerOverride);
            }
            resolved = builder.build();
        } else {
            resolved = base;
        }
        return applyCustomPreset(player, cleanLayerId, resolved,
                durationTicks, fadeInTicks, fadeOutTicks, strength, priority);
    }

    /**
     * Applies an inline/programmatically built {@link PostFxPreset} to {@code player} without
     * registering it into the global server preset library.
     *
     * @param player        target server player
     * @param layerId       unique per-player layer identifier
     * @param preset        inline preset instance (sanitized automatically)
     * @param durationTicks hold duration in ticks ({@code < 0} for indefinite)
     * @param fadeInTicks   fade-in duration in ticks ({@code 0..400})
     * @param fadeOutTicks  fade-out duration in ticks ({@code 0..400})
     * @param strength      effect strength multiplier ({@code 0.0..1.0})
     * @param priority      stacking priority (higher values render on top)
     * @return {@code true} if applied
     */
    public static boolean applyCustomPreset(
            final ServerPlayer player,
            final String layerId,
            final PostFxPreset preset,
            final int durationTicks,
            final int fadeInTicks,
            final int fadeOutTicks,
            final float strength,
            final int priority
    ) {
        if (player == null || preset == null) {
            return false;
        }
        final String cleanLayerId = PostFxPreset.sanitizeId(layerId);
        if (cleanLayerId.isEmpty()) {
            return false;
        }
        final long now = player.serverLevel().getGameTime();
        final PlayerEffectLayer layer = new PlayerEffectLayer(
                cleanLayerId,
                preset.sanitized(),
                priority,
                strength,
                durationTicks,
                fadeInTicks,
                fadeOutTicks,
                now
        );
        return PostFxServerEngine.applyLayer(player, layer);
    }

    /**
     * Convenience helper that applies a fullscreen color tint flash/overlay to {@code player}.
     *
     * @param player        target server player
     * @param layerId       unique per-player layer identifier
     * @param rgb           24-bit RGB color (e.g. {@code 0xFF2222})
     * @param opacity       tint opacity ({@code 0.0..1.0})
     * @param blendMode     blend mode ({@code null} defaults to {@link PostFxBlendMode#NORMAL})
     * @param renderLayer   render layer ({@code null} defaults to {@link PostFxRenderLayer#ABOVE_HUD})
     * @param durationTicks hold duration in ticks ({@code < 0} for indefinite)
     * @param fadeInTicks   fade-in duration in ticks ({@code 0..400})
     * @param fadeOutTicks  fade-out duration in ticks ({@code 0..400})
     * @return {@code true} if applied
     */
    public static boolean applyTint(
            final ServerPlayer player,
            final String layerId,
            final int rgb,
            final float opacity,
            @Nullable final PostFxBlendMode blendMode,
            @Nullable final PostFxRenderLayer renderLayer,
            final int durationTicks,
            final int fadeInTicks,
            final int fadeOutTicks
    ) {
        if (player == null) {
            return false;
        }
        final String cleanLayerId = PostFxPreset.sanitizeId(layerId);
        if (cleanLayerId.isEmpty()) {
            return false;
        }
        final int cleanRgb = rgb & 0xFFFFFF;
        final PostFxBlendMode blend = blendMode != null ? blendMode : PostFxBlendMode.NORMAL;
        final PostFxRenderLayer rl = renderLayer != null ? renderLayer : PostFxRenderLayer.ABOVE_HUD;
        final PostFxPreset preset = PostFxPreset.builder("tint_" + cleanLayerId)
                .displayName("Tint #" + String.format(Locale.ROOT, "%06X", cleanRgb))
                .renderLayer(rl)
                .blendMode(blend)
                .masterStrength(1.0f)
                .tintEnabled(true)
                .tintColor(cleanRgb)
                .tintOpacity(opacity)
                .tintBlendMode(blend)
                .build();
        return applyCustomPreset(player, cleanLayerId, preset,
                durationTicks, fadeInTicks, fadeOutTicks, 1.0f, DEFAULT_PRIORITY);
    }

    /**
     * Clears a single targeted PostFX layer on {@code player}, optionally fading out smoothly over
     * {@code fadeOutTicks}.
     *
     * @return number of layers affected ({@code 0} or {@code 1})
     */
    public static int clearLayer(final ServerPlayer player, final String layerId, final int fadeOutTicks) {
        if (player == null || layerId == null || layerId.isBlank()) {
            return 0;
        }
        return PostFxServerEngine.clearLayer(player, layerId, fadeOutTicks);
    }

    /**
     * Clears all targeted PostFX layers on {@code player}, optionally fading out smoothly over
     * {@code fadeOutTicks}.
     *
     * @return number of layers affected
     */
    public static int clearAll(final ServerPlayer player, final int fadeOutTicks) {
        if (player == null) {
            return 0;
        }
        return PostFxServerEngine.clearLayer(player, null, fadeOutTicks);
    }

    /**
     * Returns {@code true} if a built-in or server-saved custom PostFX preset with {@code presetId}
     * exists on {@code server}.
     */
    public static boolean hasPreset(final MinecraftServer server, final String presetId) {
        if (server == null || presetId == null || presetId.isBlank()) {
            return false;
        }
        return PostFxPresetSavedData.get(server).getPreset(presetId) != null;
    }

    /**
     * Returns an unmodifiable list of all available PostFX preset IDs (built-in + custom) on
     * {@code server}.
     */
    public static List<String> getPresetIds(final MinecraftServer server) {
        if (server == null) {
            return List.of();
        }
        return List.copyOf(PostFxPresetSavedData.get(server).allIds());
    }

    // ------------------------------------------------------------------
    // Phase 9: World Atmosphere, Fog, Ambient Particles & Custom Skyboxes
    // ------------------------------------------------------------------

    /** Applies a built-in atmosphere preset (e.g. {@code "silent_hill_fog"}, {@code "city_night"}) to {@code player}. */
    public static boolean applyAtmospherePreset(
            final ServerPlayer player,
            final String atmospherePresetId,
            final int durationTicks,
            final int fadeInTicks,
            final int fadeOutTicks
    ) {
        if (player == null || atmospherePresetId == null || atmospherePresetId.isBlank()) {
            return false;
        }
        final WorldAtmosphereConfig cfg = BuiltInAtmospheres.get(atmospherePresetId);
        if (cfg == null) {
            return false;
        }
        PostFxServerEngine.applyAtmosphere(player, cfg, durationTicks, fadeInTicks, fadeOutTicks);
        return true;
    }

    /** Applies a custom {@link WorldAtmosphereConfig} (fog, sky tint, skybox, 3D particles) to {@code player}. */
    public static boolean applyAtmosphere(
            final ServerPlayer player,
            final WorldAtmosphereConfig config,
            final int durationTicks,
            final int fadeInTicks,
            final int fadeOutTicks
    ) {
        if (player == null || config == null || !config.isActive()) {
            return false;
        }
        PostFxServerEngine.applyAtmosphere(player, config, durationTicks, fadeInTicks, fadeOutTicks);
        return true;
    }

    /** Applies a built-in, procedural, or custom server skybox to {@code player}. */
    public static boolean applySkybox(
            final ServerPlayer player,
            final String skyboxId,
            final float opacity,
            final float rotationSpeed,
            final int durationTicks,
            final int fadeInTicks,
            final int fadeOutTicks
    ) {
        if (player == null || skyboxId == null || skyboxId.isBlank()) {
            return false;
        }
        final WorldAtmosphereConfig prev = PostFxServerEngine.getPlayerAtmosphere(player.getUUID());
        final WorldAtmosphereConfig base = prev != null ? prev : WorldAtmosphereConfig.NONE;
        final WorldAtmosphereConfig next = base.toBuilder()
                .skyboxId(skyboxId)
                .skyboxOpacity(opacity)
                .skyboxRotationSpeed(rotationSpeed)
                .build();
        PostFxServerEngine.applyAtmosphere(player, next, durationTicks, fadeInTicks, fadeOutTicks);
        return true;
    }

    /** Clears any targeted atmosphere/skybox override on {@code player}, fading out smoothly. */
    public static boolean clearAtmosphere(final ServerPlayer player, final int fadeOutTicks) {
        if (player == null) {
            return false;
        }
        return PostFxServerEngine.clearAtmosphere(player, fadeOutTicks);
    }

    /** Returns all built-in atmosphere preset IDs. */
    public static List<String> getAtmospherePresetIds() {
        return BuiltInAtmospheres.allIds();
    }
}
