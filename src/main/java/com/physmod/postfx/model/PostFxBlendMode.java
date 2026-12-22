package com.physmod.postfx.model;

import java.util.Locale;

/**
 * Compositing / blend modes for PostFX layers, screen tints, vignettes, and texture overlays.
 *
 * <p>Dedicated-server safe (pure data enum). Numeric {@link #id()} matches GLSL shader switch ids
 * planned for Phase 8.2.
 */
public enum PostFxBlendMode {
    OVERRIDE(0, "override"),
    NORMAL(1, "normal"),
    ADD(2, "add"),
    SUBTRACT(3, "subtract"),
    NEGATIVE(4, "negative"),
    MULTIPLY(5, "multiply"),
    SCREEN(6, "screen"),
    OVERLAY(7, "overlay"),
    SOFT_LIGHT(8, "soft_light"),
    HARD_LIGHT(9, "hard_light"),
    DIFFERENCE(10, "difference"),
    EXCLUSION(11, "exclusion"),
    DARKEN(12, "darken"),
    LIGHTEN(13, "lighten"),
    COLOR_BURN(14, "color_burn"),
    COLOR_DODGE(15, "color_dodge");

    private static final PostFxBlendMode[] BY_ID = values();

    private final int id;
    private final String serializedName;
    private final String langKey;

    PostFxBlendMode(final int id, final String serializedName) {
        this.id = id;
        this.serializedName = serializedName;
        this.langKey = "postfx.frontmine.blend." + serializedName;
    }

    public int id() {
        return this.id;
    }

    public String serializedName() {
        return this.serializedName;
    }

    public String langKey() {
        return this.langKey;
    }

    public static PostFxBlendMode fromId(final int id) {
        if (id >= 0 && id < BY_ID.length) {
            return BY_ID[id];
        }
        return OVERRIDE;
    }

    /** Case-insensitive lookup by serialized name or enum name; defaults to {@link #OVERRIDE}. */
    public static PostFxBlendMode byName(final String name) {
        final PostFxBlendMode parsed = byNameOrNull(name);
        return parsed != null ? parsed : OVERRIDE;
    }

    /** Case-insensitive lookup returning {@code null} when unknown (useful for command validation). */
    public static PostFxBlendMode byNameOrNull(final String name) {
        if (name == null || name.isBlank()) {
            return null;
        }
        final String norm = name.trim().toLowerCase(Locale.ROOT);
        for (final PostFxBlendMode mode : BY_ID) {
            if (mode.serializedName.equals(norm)) {
                return mode;
            }
        }
        return null;
    }
}
