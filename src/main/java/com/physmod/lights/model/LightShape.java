package com.physmod.lights.model;

import java.util.Locale;

/**
 * All 26 decorative light shapes matching the CC0 {@code cotiipriv/customlights} GLSL shader
 * dispatch IDs ({@code common.glsl}: 0..27, omitting legacy unused IDs 9 and 19), enriched with
 * the official CustomLights 1.0.5+ editor starting presets (radius, blur distance, intensity,
 * volumetric atmosphere, opening angle, default color, and shadow default).
 */
public enum LightShape {
    //             id  anim   dir    angle   rad    dist   int    atmo   ang    defColor   defSeeThrough (shadows OFF by default)
    SPHERE(         0, false, false, false, 0.6f,  5.0f,  1.6f,  3.0f,  0.0f,  "",        true),
    PAD(            1, false, false, false, 2.5f,  0.6f,  1.4f,  1.5f,  0.0f,  "",        true),
    CONE(           2, false, true,  true,  3.0f,  1.5f,  1.6f,  3.5f, 53.0f,  "",        true),
    INVERTED_CONE(  3, false, true,  true,  1.5f,  1.0f,  1.4f,  4.0f, 53.0f,  "",        true),
    SPOTLIGHT(      4, false, true,  true,  1.5f,  1.5f,  2.5f,  3.5f, 20.0f,  "",        true),
    BEAM(           5, false, true,  false, 0.5f,  1.5f,  2.0f,  7.0f,  0.0f,  "",        true),
    RING(           6, false, true,  false, 1.5f,  1.0f,  2.0f,  4.0f,  0.0f,  "",        true),
    BOX(            7, false, true,  false, 0.5f,  2.0f,  1.5f,  2.0f,  0.0f,  "",        true),
    STAR(           8, false, true,  false, 1.5f,  0.4f,  1.8f,  1.0f,  0.0f,  "",        true),
    CROSS(         10, false, true,  false, 1.5f,  0.4f,  1.8f,  1.0f,  0.0f,  "",        true),
    TRIANGLE(      11, false, true,  false, 1.5f,  0.4f,  1.8f,  1.0f,  0.0f,  "",        true),
    FLASHLIGHT(    12, false, true,  true,  2.0f,  0.5f,  2.8f,  1.2f, 40.0f,  "",        true),
    SIREN(         13, true,  true,  true,  0.5f,  0.3f,  2.6f,  2.5f, 30.0f,  "",        true),
    FIRE(          14, true,  false, false, 0.7f,  0.35f, 3.0f,  2.0f,  0.0f,  "#FF7A1E", true),
    PORTAL(        15, true,  true,  false, 1.8f,  0.7f,  2.4f,  3.5f,  0.0f,  "#A24BFF", true),
    LIGHTNING(     16, true,  true,  false, 0.35f, 0.7f,  3.0f,  3.5f,  0.0f,  "#BBD7FF", true),
    AURORA(        17, true,  true,  false, 2.5f,  1.2f,  1.8f,  5.0f,  0.0f,  "#46FFB4", true),
    RIPPLE(        18, true,  true,  false, 3.0f,  0.8f,  2.0f,  2.5f,  0.0f,  "#3FD8FF", true),
    PLASMA(        20, true,  false, false, 1.2f,  1.0f,  2.4f,  4.0f,  0.0f,  "#7FD0FF", true),
    TORNADO(       21, true,  false, false, 0.9f,  1.0f,  2.0f,  4.5f,  0.0f,  "#BFC8E0", true),
    SINGULARITY(   22, true,  false, false, 2.6f,  0.6f,  2.6f,  3.0f,  0.0f,  "#7A3CFF", true),
    RUNE(          23, true,  true,  false, 2.4f,  0.35f, 2.8f,  1.5f,  0.0f,  "#8CFFE8", true),
    FLARE(         24, true,  false, false, 1.6f,  0.8f,  3.0f,  3.0f,  0.0f,  "#FFD26A", true),
    MIST(          25, true,  false, false, 4.0f,  1.4f,  1.2f,  6.0f,  0.0f,  "#C8E0FF", true),
    COMET(         26, true,  true,  false, 0.7f,  0.6f,  3.2f,  4.0f,  0.0f,  "#BFE8FF", true),
    LASER_DOOR(    27, true,  true,  false, 1.4f,  0.05f, 3.6f,  3.0f,  0.0f,  "#39FF6A", true);

    private final int shaderId;
    private final boolean animated;
    private final boolean usesDirection;
    private final boolean usesAngle;
    private final float defaultRadius;
    private final float defaultDistance;
    private final float defaultIntensity;
    private final float defaultAtmosphere;
    private final float defaultAngle;
    private final String defaultColor;
    private final boolean defaultSeeThrough;

    LightShape(
            final int shaderId,
            final boolean animated,
            final boolean usesDirection,
            final boolean usesAngle,
            final float defaultRadius,
            final float defaultDistance,
            final float defaultIntensity,
            final float defaultAtmosphere,
            final float defaultAngle,
            final String defaultColor,
            final boolean defaultSeeThrough
    ) {
        this.shaderId = shaderId;
        this.animated = animated;
        this.usesDirection = usesDirection;
        this.usesAngle = usesAngle;
        this.defaultRadius = defaultRadius;
        this.defaultDistance = defaultDistance;
        this.defaultIntensity = defaultIntensity;
        this.defaultAtmosphere = defaultAtmosphere;
        this.defaultAngle = defaultAngle;
        this.defaultColor = defaultColor;
        this.defaultSeeThrough = defaultSeeThrough;
    }

    public int shaderId() {
        return this.shaderId;
    }

    public boolean isAnimated() {
        return this.animated;
    }

    public boolean usesDirection() {
        return this.usesDirection;
    }

    public boolean usesAngle() {
        return this.usesAngle;
    }

    public float defaultRadius() {
        return this.defaultRadius;
    }

    public float defaultDistance() {
        return this.defaultDistance;
    }

    public float defaultIntensity() {
        return this.defaultIntensity;
    }

    public float defaultAtmosphere() {
        return this.defaultAtmosphere;
    }

    public float defaultAngle() {
        return this.defaultAngle;
    }

    public String defaultColor() {
        return this.defaultColor;
    }

    public boolean defaultSeeThrough() {
        return this.defaultSeeThrough;
    }

    public boolean isVolumetricBeam() {
        return this == CONE || this == INVERTED_CONE || this == SPOTLIGHT
                || this == BEAM || this == FLASHLIGHT || this == SIREN;
    }

    public String serializedName() {
        return this.name().toLowerCase(Locale.ROOT);
    }

    public static LightShape byName(final String name) {
        if (name == null || name.isBlank()) {
            return SPHERE;
        }
        final String norm = name.trim().toLowerCase(Locale.ROOT).replace('-', '_');
        for (final LightShape s : values()) {
            if (s.serializedName().equals(norm)) {
                return s;
            }
        }
        return SPHERE;
    }

    public static boolean isKnownName(final String name) {
        if (name == null || name.isBlank()) {
            return false;
        }
        final String norm = name.trim().toLowerCase(Locale.ROOT).replace('-', '_');
        for (final LightShape s : values()) {
            if (s.serializedName().equals(norm)) {
                return true;
            }
        }
        return false;
    }

    public static LightShape byShaderId(final int shaderId) {
        for (final LightShape s : values()) {
            if (s.shaderId == shaderId) {
                return s;
            }
        }
        return SPHERE;
    }
}
