package com.physmod.lights.model;

import java.util.Locale;

/**
 * Attachment / positioning mode for a decorative shader light source.
 *
 * <ul>
 *   <li>{@link #STATIC}: fixed world coordinates in the light's dimension.</li>
 *   <li>{@link #FOLLOW}: tracks a player name, entity UUID, scoreboard {@code tag:<tag>}, or {@code @self}.</li>
 *   <li>{@link #FLASHLIGHT}: camera-aligned spotlight/flashlight beam (with camera lag), optional entity target.</li>
 *   <li>{@link #VS_SHIP}: anchored in Valkyrien Skies 2 shipyard coordinates ({@code shipId} + local
 *       position &amp; local orientation); transformed every frame through {@code ClientShip.getRenderTransform()}
 *       so the light projects seamlessly onto BOTH the moving ship and the static world.</li>
 * </ul>
 */
public enum LightAnchorType {
    STATIC,
    FOLLOW,
    FLASHLIGHT,
    VS_SHIP;

    public String serializedName() {
        return this.name().toLowerCase(Locale.ROOT);
    }

    public static LightAnchorType byOrdinal(final int ordinal) {
        final LightAnchorType[] values = values();
        return (ordinal >= 0 && ordinal < values.length) ? values[ordinal] : STATIC;
    }

    public static LightAnchorType byName(final String name) {
        if (name == null || name.isBlank()) {
            return STATIC;
        }
        final String norm = name.trim().toLowerCase(Locale.ROOT);
        for (final LightAnchorType t : values()) {
            if (t.serializedName().equals(norm)) {
                return t;
            }
        }
        return STATIC;
    }
}
