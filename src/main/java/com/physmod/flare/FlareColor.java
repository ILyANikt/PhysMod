package com.physmod.flare;

import org.jetbrains.annotations.Nullable;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Signal flare color palette for the native FrontMine Flare Gun ({@code frontmine:flare_gun})
 * and flare shells ({@code frontmine:<color>_flare_shell}).
 *
 * <p>Includes five visible pyrotechnic colors plus {@link #IR} ({@code #C8FFE0}, {@code infrared = true}),
 * which is invisible to the naked eye and illuminates the night battlefield only through NVG / IR optics.
 * Dedicated-server safe (pure data &amp; color math, zero client imports).
 */
public enum FlareColor {
    RED("red", 0xFF2A1A, false),
    GREEN("green", 0x24FF58, false),
    YELLOW("yellow", 0xFFE624, false),
    WHITE("white", 0xFFF8EA, false),
    BLUE("blue", 0x2E8BFF, false),
    IR("ir", 0xC8FFE0, true);

    private static final FlareColor[] VALUES = values();
    private static final Map<String, FlareColor> BY_NAME = new HashMap<>(VALUES.length * 2);

    static {
        for (final FlareColor color : VALUES) {
            BY_NAME.put(color.serializedName, color);
        }
    }

    private final String serializedName;
    private final int rgb;
    private final String hex;
    private final float red;
    private final float green;
    private final float blue;
    private final float smokeRed;
    private final float smokeGreen;
    private final float smokeBlue;
    private final boolean infrared;

    FlareColor(final String serializedName, final int rgb, final boolean infrared) {
        this.serializedName = serializedName;
        this.rgb = rgb & 0xFFFFFF;
        this.hex = String.format(Locale.ROOT, "#%06X", this.rgb);
        this.red = ((this.rgb >> 16) & 0xFF) / 255.0f;
        this.green = ((this.rgb >> 8) & 0xFF) / 255.0f;
        this.blue = (this.rgb & 0xFF) / 255.0f;
        // Softly lifted smoke tint so colored signal smoke reads clearly against both night and twilight skies
        this.smokeRed = this.red * 0.72f + 0.28f;
        this.smokeGreen = this.green * 0.72f + 0.28f;
        this.smokeBlue = this.blue * 0.72f + 0.28f;
        this.infrared = infrared;
    }

    /** Stable {@code 0..5} network/data index. */
    public int index() {
        return this.ordinal();
    }

    /** Lowercase serialized identifier ({@code "red"}, {@code "green"}, {@code "yellow"}, {@code "white"}, {@code "blue"}, {@code "ir"}). */
    public String serializedName() {
        return this.serializedName;
    }

    /** Registry path for the matching shell item (e.g. {@code "red_flare_shell"}, {@code "ir_flare_shell"}). */
    public String itemId() {
        return this.serializedName + "_flare_shell";
    }

    /** Translation key for the display name of this flare color (e.g. {@code "color.frontmine.flare.red"}). */
    public String translationKey() {
        return "color.frontmine.flare." + this.serializedName;
    }

    /** 24-bit {@code 0xRRGGBB} color used for shell hull tinting, dynamic lights, flame, and sky beacon. */
    public int rgb() {
        return this.rgb;
    }

    /** Uppercase {@code #RRGGBB} hex representation (e.g. {@code "#FF2A1A"}). */
    public String hex() {
        return this.hex;
    }

    public float red() {
        return this.red;
    }

    public float green() {
        return this.green;
    }

    public float blue() {
        return this.blue;
    }

    public float smokeRed() {
        return this.smokeRed;
    }

    public float smokeGreen() {
        return this.smokeGreen;
    }

    public float smokeBlue() {
        return this.smokeBlue;
    }

    /** Returns {@code true} for {@link #IR} flares (visible &amp; illuminating only through NVG / IR optics). */
    public boolean isInfrared() {
        return this.infrared;
    }

    public static FlareColor byIndex(final int index) {
        if (index >= 0 && index < VALUES.length) {
            return VALUES[index];
        }
        return RED;
    }

    /** Looks up a {@link FlareColor} by serialized name, returning {@code null} for empty/unknown strings. */
    @Nullable
    public static FlareColor byName(@Nullable final String name) {
        if (name == null || name.isEmpty()) {
            return null;
        }
        return BY_NAME.get(name.toLowerCase(Locale.ROOT));
    }

    public static FlareColor byNameOrDefault(@Nullable final String name, final FlareColor fallback) {
        final FlareColor found = byName(name);
        return found != null ? found : (fallback != null ? fallback : RED);
    }
}
