package com.physmod.lights.model;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Named color palette (24 entries), {@code #RRGGBB} hex parsing, animated {@code "party"} rainbow,
 * and dark-light detection ({@code "black"} / {@code "shadow"}). Dedicated-server safe (pure math).
 */
public final class LightColors {

    private static final Pattern HEX_PATTERN = Pattern.compile("[0-9a-f]{6}");
    private static final Map<String, float[]> RGB_CACHE = new ConcurrentHashMap<>();
    private static final float[] WHITE = {1.0f, 1.0f, 1.0f};

    private static final Map<String, Integer> NAMED;

    static {
        final Map<String, Integer> m = new LinkedHashMap<>();
        m.put("white", 0xFFFFFF);
        m.put("warm", 0xFFD28A);
        m.put("warm_white", 0xFFF1D6);
        m.put("cool_white", 0xDCEBFF);
        m.put("red", 0xFF3333);
        m.put("orange", 0xFF8822);
        m.put("yellow", 0xFFEE44);
        m.put("lime", 0x88FF33);
        m.put("green", 0x33DD55);
        m.put("cyan", 0x33FFEE);
        m.put("aqua", 0x44DDFF);
        m.put("light_blue", 0x66BBFF);
        m.put("blue", 0x3366FF);
        m.put("indigo", 0x5533FF);
        m.put("purple", 0xAA44FF);
        m.put("magenta", 0xEE44DD);
        m.put("pink", 0xFF77BB);
        m.put("gold", 0xFFBB22);
        m.put("amber", 0xFF9911);
        m.put("crimson", 0xDC143C);
        m.put("emerald", 0x10B981);
        m.put("teal", 0x14B8A6);
        m.put("black", 0x000000);
        m.put("shadow", 0x000000);
        NAMED = Collections.unmodifiableMap(m);
    }

    private LightColors() {
    }

    public static Set<String> namedColors() {
        return NAMED.keySet();
    }

    public static boolean isDark(final String color) {
        if (color == null) {
            return false;
        }
        final String norm = color.trim().toLowerCase(Locale.ROOT);
        return "black".equals(norm) || "shadow".equals(norm) || "#000000".equals(norm) || "000000".equals(norm);
    }

    public static boolean isValidColor(final String color) {
        if (color == null || color.isBlank()) {
            return false;
        }
        final String norm = color.trim().toLowerCase(Locale.ROOT);
        if ("party".equals(norm) || NAMED.containsKey(norm)) {
            return true;
        }
        final String hex = norm.startsWith("#") ? norm.substring(1) : norm;
        return HEX_PATTERN.matcher(hex).matches();
    }

    /**
     * Parses a color name, {@code #RRGGBB} hex, or {@code "party"} rainbow into linear-ish
     * {@code float[3]} RGB in {@code [0, 1]}. Named/hex results are cached (read-only arrays)
     * so the per-frame light hot path never recompiles regexes or allocates.
     */
    public static float[] parseRgb(final String color, final double timeSec) {
        if (color == null || color.isBlank()) {
            return WHITE;
        }
        final String norm = color.trim().toLowerCase(Locale.ROOT);
        if ("party".equals(norm)) {
            final float hue = (float) ((timeSec * 0.25) % 1.0);
            return hsvToRgb(hue < 0.0f ? hue + 1.0f : hue, 0.92f, 1.0f);
        }
        final float[] cached = RGB_CACHE.get(norm);
        if (cached != null) {
            return cached;
        }
        final Integer named = NAMED.get(norm);
        if (named != null) {
            final float[] rgb = rgbIntToFloats(named);
            cache(norm, rgb);
            return rgb;
        }
        final String hex = norm.startsWith("#") ? norm.substring(1) : norm;
        if (HEX_PATTERN.matcher(hex).matches()) {
            final float[] rgb = rgbIntToFloats(Integer.parseInt(hex, 16));
            cache(norm, rgb);
            return rgb;
        }
        return WHITE;
    }

    private static void cache(final String key, final float[] rgb) {
        if (RGB_CACHE.size() > 128) {
            RGB_CACHE.clear();
        }
        RGB_CACHE.put(key, rgb);
    }

    private static float[] rgbIntToFloats(final int rgb) {
        return new float[]{
                ((rgb >> 16) & 0xFF) / 255.0f,
                ((rgb >> 8) & 0xFF) / 255.0f,
                (rgb & 0xFF) / 255.0f
        };
    }

    private static float[] hsvToRgb(final float h, final float s, final float v) {
        final float h6 = h * 6.0f;
        final int sector = (int) Math.floor(h6) % 6;
        final float f = h6 - (float) Math.floor(h6);
        final float p = v * (1.0f - s);
        final float q = v * (1.0f - f * s);
        final float t = v * (1.0f - (1.0f - f) * s);
        return switch (sector) {
            case 0 -> new float[]{v, t, p};
            case 1 -> new float[]{q, v, p};
            case 2 -> new float[]{p, v, t};
            case 3 -> new float[]{p, q, v};
            case 4 -> new float[]{t, p, v};
            default -> new float[]{v, p, q};
        };
    }
}
