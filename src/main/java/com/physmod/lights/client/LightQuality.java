package com.physmod.lights.client;

import java.util.Locale;

/**
 * Quality presets for FrontMine deferred screen-space lighting (default: {@link #HIGH}, per CustomLights 1.0.5).
 * Tuned so volumetric cones, spotlights, and beams render with crisp lit/unlit air boundaries.
 */
public enum LightQuality {
    LOW(0, 12, 96, 12, 4, 8, 3.0f),
    MEDIUM(1, 18, 160, 24, 2, 4, 6.0f),
    HIGH(2, 24, 256, 36, 2, 4, 10.0f),
    ULTRA(3, 32, 256, 48, 1, 2, 16.0f);

    public final int index;
    public final int steps;
    public final int maxLights;
    public final int maxHazyLights;
    public final int lightDivisor;
    public final int hazeDivisor;
    public final float screenCoverageBudget;

    LightQuality(
            final int index,
            final int steps,
            final int maxLights,
            final int maxHazyLights,
            final int lightDivisor,
            final int hazeDivisor,
            final float screenCoverageBudget
    ) {
        this.index = index;
        this.steps = steps;
        this.maxLights = maxLights;
        this.maxHazyLights = maxHazyLights;
        this.lightDivisor = lightDivisor;
        this.hazeDivisor = hazeDivisor;
        this.screenCoverageBudget = screenCoverageBudget;
    }

    public static LightQuality fromIndex(final int index) {
        return switch (Math.max(0, Math.min(3, index))) {
            case 0 -> LOW;
            case 1 -> MEDIUM;
            case 3 -> ULTRA;
            default -> HIGH;
        };
    }

    public static LightQuality byName(final String name) {
        if (name == null || name.isBlank()) {
            return HIGH;
        }
        try {
            return valueOf(name.trim().toUpperCase(Locale.ROOT));
        } catch (final IllegalArgumentException ignored) {
            return HIGH;
        }
    }
}
