package com.physmod.api;

import com.physmod.lights.data.LightSavedData;
import com.physmod.lights.model.LightAnchorType;
import com.physmod.lights.model.LightColors;
import com.physmod.lights.model.LightData;
import com.physmod.lights.model.LightShape;
import com.physmod.lights.network.C2SToggleOwnFlashlightPacket;
import com.physmod.lights.network.LightNetwork;
import com.physmod.lights.network.S2CLightRemovePacket;
import com.physmod.lights.network.S2CLightUpsertPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Public, server-safe Java API for submods and addons to grant, toggle, and remove player-attached
 * dynamic flashlights without touching internal light storage or networking classes.
 *
 * <p>All methods are dedicated-server safe (zero client imports) and must be called on the main
 * server thread. Flashlights granted through this API are marked {@code playerToggleable = true}
 * so Survival/Adventure players can toggle them with the {@code K} keybind (rebindable).
 */
public final class FrontMineLightsApi {

    public static final float DEFAULT_RADIUS = 3.5f;
    public static final float DEFAULT_DISTANCE = 18.0f;
    public static final float DEFAULT_INTENSITY = 1.35f;
    public static final String DEFAULT_COLOR = "#fff4d6";
    public static final float DEFAULT_ANGLE = 38.0f;
    public static final float DEFAULT_ATMOSPHERE = 0.12f;

    private FrontMineLightsApi() {
    }

    /**
     * Grants or updates {@code player}'s deterministic player-toggleable flashlight
     * ({@code "fl_<uuid8>"}) using sensible warm-beam defaults.
     *
     * @return {@code true} if stored and broadcast; {@code false} if {@code player} is {@code null}
     *         or the dimension reached {@value LightSavedData#MAX_LIGHTS_PER_DIM} lights
     */
    public static boolean giveFlashlight(final ServerPlayer player) {
        return giveFlashlight(player, DEFAULT_RADIUS, DEFAULT_DISTANCE, DEFAULT_INTENSITY,
                DEFAULT_COLOR, DEFAULT_ANGLE);
    }

    /**
     * Grants or updates {@code player}'s deterministic player-toggleable flashlight
     * ({@code "fl_<uuid8>"}).
     *
     * @param player    target server player
     * @param radius    beam radius in blocks ({@code 0.05..128.0})
     * @param distance  beam reach/falloff distance in blocks ({@code 0.0..64.0})
     * @param intensity brightness multiplier ({@code -10.0..20.0})
     * @param colorHex  named color or {@code #RRGGBB} hex string (invalid values fall back to {@value #DEFAULT_COLOR})
     * @param angle     cone half-angle in degrees ({@code 1.0..179.0})
     * @return {@code true} if stored and broadcast
     */
    public static boolean giveFlashlight(
            final ServerPlayer player,
            final float radius,
            final float distance,
            final float intensity,
            final String colorHex,
            final float angle
    ) {
        if (player == null) {
            return false;
        }
        final ServerLevel level = player.serverLevel();
        final String resolvedColor = (colorHex != null && LightColors.isValidColor(colorHex))
                ? colorHex
                : DEFAULT_COLOR;
        final String id = flashlightIdFor(player);
        final LightData light = LightData.builder(id, level.dimension().location().toString())
                .applyShapePreset(LightShape.FLASHLIGHT)
                .anchorType(LightAnchorType.FLASHLIGHT)
                .target(player.getUUID().toString())
                .shape(LightShape.FLASHLIGHT)
                .color(resolvedColor)
                .radius(radius)
                .distance(distance)
                .intensity(intensity)
                .atmosphere(DEFAULT_ATMOSPHERE)
                .angle(angle)
                .playerToggleable(true)
                .enabled(true)
                .build();
        if (!LightSavedData.get(level).upsert(light)) {
            return false;
        }
        LightNetwork.sendToDimension(level, new S2CLightUpsertPacket(light));
        return true;
    }

    /**
     * Returns {@code true} if {@code player} currently has at least one {@code FLASHLIGHT} light
     * targeting them in their current dimension.
     */
    public static boolean hasFlashlight(final ServerPlayer player) {
        if (player == null) {
            return false;
        }
        final LightSavedData saved = LightSavedData.get(player.serverLevel());
        for (final LightData d : saved.all()) {
            if (d.anchorType() == LightAnchorType.FLASHLIGHT
                    && C2SToggleOwnFlashlightPacket.matchesPlayerTarget(d.target(), player)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Enables or disables all {@code FLASHLIGHT} lights bound to {@code player} in their current
     * dimension.
     *
     * @return number of flashlight lights updated
     */
    public static int setFlashlightEnabled(final ServerPlayer player, final boolean enabled) {
        if (player == null) {
            return 0;
        }
        final ServerLevel level = player.serverLevel();
        final LightSavedData saved = LightSavedData.get(level);
        final List<String> matchingIds = new ArrayList<>();
        for (final LightData d : saved.all()) {
            if (d.anchorType() == LightAnchorType.FLASHLIGHT
                    && C2SToggleOwnFlashlightPacket.matchesPlayerTarget(d.target(), player)) {
                matchingIds.add(d.id());
            }
        }
        int updatedCount = 0;
        for (final String id : matchingIds) {
            final LightData updated = saved.setEnabled(id, enabled);
            if (updated != null) {
                LightNetwork.sendToDimension(level, new S2CLightUpsertPacket(updated));
                updatedCount++;
            }
        }
        return updatedCount;
    }

    /**
     * Toggles all {@code FLASHLIGHT} lights bound to {@code player} in their current dimension
     * (if any is currently ON, turns all OFF; otherwise turns all ON).
     *
     * @return the resulting enabled state ({@code true} if turned ON, {@code false} if turned OFF
     *         or if {@code player} has no flashlight in the current dimension)
     */
    public static boolean toggleFlashlight(final ServerPlayer player) {
        if (player == null) {
            return false;
        }
        final ServerLevel level = player.serverLevel();
        final LightSavedData saved = LightSavedData.get(level);
        final List<String> matchingIds = new ArrayList<>();
        boolean anyEnabled = false;
        for (final LightData d : saved.all()) {
            if (d.anchorType() == LightAnchorType.FLASHLIGHT
                    && C2SToggleOwnFlashlightPacket.matchesPlayerTarget(d.target(), player)) {
                matchingIds.add(d.id());
                if (d.enabled()) {
                    anyEnabled = true;
                }
            }
        }
        if (matchingIds.isEmpty()) {
            return false;
        }
        final boolean nextState = !anyEnabled;
        for (final String id : matchingIds) {
            final LightData updated = saved.setEnabled(id, nextState);
            if (updated != null) {
                LightNetwork.sendToDimension(level, new S2CLightUpsertPacket(updated));
            }
        }
        return nextState;
    }

    /**
     * Removes {@code player}'s deterministic flashlight ({@code "fl_<uuid8>"}) and any
     * {@code playerToggleable} {@code FLASHLIGHT} lights targeting {@code player} in their current
     * dimension.
     *
     * @return number of flashlight lights removed
     */
    public static int removeFlashlight(final ServerPlayer player) {
        if (player == null) {
            return 0;
        }
        final ServerLevel level = player.serverLevel();
        final LightSavedData saved = LightSavedData.get(level);
        final Set<String> toRemove = new LinkedHashSet<>();
        final String deterministicId = flashlightIdFor(player);
        if (saved.get(deterministicId) != null) {
            toRemove.add(deterministicId);
        }
        for (final LightData d : saved.all()) {
            if (d.anchorType() == LightAnchorType.FLASHLIGHT
                    && d.playerToggleable()
                    && C2SToggleOwnFlashlightPacket.matchesPlayerTarget(d.target(), player)) {
                toRemove.add(d.id());
            }
        }
        int removedCount = 0;
        for (final String id : toRemove) {
            if (saved.remove(id) != null) {
                LightNetwork.sendToDimension(level, new S2CLightRemovePacket(id));
                removedCount++;
            }
        }
        return removedCount;
    }

    private static String flashlightIdFor(final ServerPlayer player) {
        return "fl_" + player.getUUID().toString().substring(0, 8);
    }
}
