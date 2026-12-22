package com.physmod.chemlight;

import net.minecraft.world.item.DyeColor;

import java.util.EnumMap;
import java.util.Map;

/**
 * Palette of all 16 {@link DyeColor} throwable chemlight variants.
 *
 * <p>Uses vibrant neon glowstick colors tailored for dark / True Darkness environments,
 * with {@link #BLACK} emitting a deep ultraviolet / IR glow ({@code #5522AA}).
 * Dedicated-server safe (pure data &amp; color math, zero client imports).
 */
public enum ChemlightVariant {
    WHITE(DyeColor.WHITE, 0xF4F8FF),
    ORANGE(DyeColor.ORANGE, 0xFF7A14),
    MAGENTA(DyeColor.MAGENTA, 0xF238E6),
    LIGHT_BLUE(DyeColor.LIGHT_BLUE, 0x4CD4FF),
    YELLOW(DyeColor.YELLOW, 0xFFEE28),
    LIME(DyeColor.LIME, 0x6BFF2E),
    PINK(DyeColor.PINK, 0xFF66B8),
    GRAY(DyeColor.GRAY, 0x9AA8B8),
    LIGHT_GRAY(DyeColor.LIGHT_GRAY, 0xD0DCE8),
    CYAN(DyeColor.CYAN, 0x18FFEE),
    PURPLE(DyeColor.PURPLE, 0xA63CFF),
    BLUE(DyeColor.BLUE, 0x2E6BFF),
    BROWN(DyeColor.BROWN, 0xD97D32),
    GREEN(DyeColor.GREEN, 0x1EE858),
    RED(DyeColor.RED, 0xFF2B2B),
    BLACK(DyeColor.BLACK, 0x5522AA);

    private static final ChemlightVariant[] BY_INDEX = new ChemlightVariant[16];
    private static final Map<DyeColor, ChemlightVariant> BY_DYE = new EnumMap<>(DyeColor.class);

    static {
        for (final ChemlightVariant variant : values()) {
            BY_INDEX[variant.index] = variant;
            BY_DYE.put(variant.dyeColor, variant);
        }
    }

    private final DyeColor dyeColor;
    private final int index;
    private final int rgb;
    private final String hex;
    private final float red;
    private final float green;
    private final float blue;

    ChemlightVariant(final DyeColor dyeColor, final int rgb) {
        this.dyeColor = dyeColor;
        this.index = dyeColor.getId();
        this.rgb = rgb & 0xFFFFFF;
        this.hex = String.format("#%06X", this.rgb);
        this.red = ((this.rgb >> 16) & 0xFF) / 255.0f;
        this.green = ((this.rgb >> 8) & 0xFF) / 255.0f;
        this.blue = (this.rgb & 0xFF) / 255.0f;
    }

    public DyeColor dyeColor() {
        return this.dyeColor;
    }

    /** Stable {@code 0..15} index matching {@link DyeColor#getId()}. */
    public int index() {
        return this.index;
    }

    /** Vanilla dye name (e.g. {@code "lime"}, {@code "light_blue"}, {@code "black"}). */
    public String serializedName() {
        return this.dyeColor.getName();
    }

    /** Registry path for the matching item (e.g. {@code "lime_chemlight"}). */
    public String itemId() {
        return this.dyeColor.getName() + "_chemlight";
    }

    /** Vibrant 24-bit {@code 0xRRGGBB} color used for both item tinting and light emission. */
    public int rgb() {
        return this.rgb;
    }

    /** Uppercase {@code #RRGGBB} hex representation (e.g. {@code "#5522AA"}). */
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

    public static ChemlightVariant byDye(final DyeColor dye) {
        if (dye == null) {
            return LIME;
        }
        return BY_DYE.getOrDefault(dye, LIME);
    }

    public static ChemlightVariant byIndex(final int index) {
        if (index >= 0 && index < BY_INDEX.length && BY_INDEX[index] != null) {
            return BY_INDEX[index];
        }
        return LIME;
    }
}
