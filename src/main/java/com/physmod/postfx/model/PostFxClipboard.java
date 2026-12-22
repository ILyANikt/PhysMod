package com.physmod.postfx.model;

import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Compact one-line serializer/parser for {@link PostFxPreset} copy/paste and {@code /fm fx preset paste}.
 *
 * <p>Format: {@code frontmine-fx:v1:{k=v;k2=v2;...}} (max {@value #MAX_LEN} chars, only non-default
 * fields are emitted for compactness; special characters in display names are percent-escaped).
 */
public final class PostFxClipboard {

    public static final String PREFIX = "frontmine-fx:v1:{";
    public static final int MAX_LEN = 8192;

    private PostFxClipboard() {
    }

    /** Serializes a preset to a single compact clipboard string. */
    public static String serialize(final PostFxPreset p) {
        final StringBuilder sb = new StringBuilder(256);
        sb.append(PREFIX);
        final PostFxPreset def = PostFxPreset.builder(p.id()).build();
        appendStr(sb, "name", p.displayName(), p.id());
        if (p.renderLayer() != def.renderLayer()) append(sb, "layer", p.renderLayer().serializedName());
        if (p.blendMode() != def.blendMode()) append(sb, "blend", p.blendMode().serializedName());
        appendFloat(sb, "str", p.masterStrength(), def.masterStrength());

        if (p.tintEnabled()) {
            append(sb, "tint", "1");
            appendHex(sb, "tintCol", p.tintColor());
            appendFloat(sb, "tintOp", p.tintOpacity(), -1f);
            if (p.tintBlendMode() != def.tintBlendMode()) append(sb, "tintBlend", p.tintBlendMode().serializedName());
        }

        appendFloat(sb, "exp", p.exposure(), def.exposure());
        appendFloat(sb, "con", p.contrast(), def.contrast());
        appendFloat(sb, "sat", p.saturation(), def.saturation());
        appendFloat(sb, "temp", p.temperature(), def.temperature());
        appendFloat(sb, "tshift", p.tintShift(), def.tintShift());
        if (diff3(p.liftR(), p.liftG(), p.liftB(), 0f, 0f, 0f)) {
            append(sb, "lift", fmt3(p.liftR(), p.liftG(), p.liftB()));
        }
        if (diff3(p.gammaR(), p.gammaG(), p.gammaB(), 1f, 1f, 1f)) {
            append(sb, "gamma", fmt3(p.gammaR(), p.gammaG(), p.gammaB()));
        }
        if (diff3(p.gainR(), p.gainG(), p.gainB(), 1f, 1f, 1f)) {
            append(sb, "gain", fmt3(p.gainR(), p.gainG(), p.gainB()));
        }
        appendFloat(sb, "inv", p.invertAmount(), def.invertAmount());
        if (!p.lutId().isEmpty()) {
            append(sb, "lut", escape(p.lutId()));
            appendFloat(sb, "lutStr", p.lutStrength(), def.lutStrength());
        }

        if (p.vignetteEnabled()) {
            append(sb, "vig", "1");
            appendHex(sb, "vigCol", p.vignetteColor());
            appendFloat(sb, "vigRad", p.vignetteRadius(), def.vignetteRadius());
            appendFloat(sb, "vigSoft", p.vignetteSoftness(), def.vignetteSoftness());
            appendFloat(sb, "vigInt", p.vignetteIntensity(), -1f);
            if (p.vignetteBlendMode() != def.vignetteBlendMode()) {
                append(sb, "vigBlend", p.vignetteBlendMode().serializedName());
            }
        }

        for (final PostFxOverlayLayer ov : p.overlays()) {
            append(sb, "ov", escape(ov.overlayId()) + "," + fmt(ov.opacity()) + "," + ov.blendMode().serializedName()
                    + "," + fmt(ov.scale()) + "," + fmt(ov.scrollX()) + "," + fmt(ov.scrollY())
                    + "," + fmt(ov.pulseScale()) + "," + (ov.repeatTile() ? "1" : "0")
                    + "," + hex6(ov.tintRgb()));
        }

        appendFloat(sb, "scan", p.scanlineStrength(), def.scanlineStrength());
        appendFloat(sb, "scanDen", p.scanlineDensity(), def.scanlineDensity());
        appendFloat(sb, "grain", p.grainStrength(), def.grainStrength());
        appendFloat(sb, "barrel", p.barrelDistortion(), def.barrelDistortion());
        appendFloat(sb, "chroma", p.chromaticAberration(), def.chromaticAberration());
        appendFloat(sb, "glitch", p.glitchStrength(), def.glitchStrength());
        appendFloat(sb, "glitchSpd", p.glitchSpeed(), def.glitchSpeed());
        appendFloat(sb, "sepia", p.sepiaAmount(), def.sepiaAmount());
        appendFloat(sb, "blur", p.blurStrength(), def.blurStrength());
        if (p.dofEnabled()) {
            append(sb, "dof", "1");
            appendFloat(sb, "dofDist", p.dofFocusDist(), def.dofFocusDist());
            appendFloat(sb, "dofRng", p.dofFocusRange(), def.dofFocusRange());
        }
        appendFloat(sb, "px", p.pixelSize(), def.pixelSize());
        appendFloat(sb, "wave", p.waveDistortionStrength(), def.waveDistortionStrength());
        appendFloat(sb, "waveSpd", p.waveDistortionSpeed(), def.waveDistortionSpeed());
        if (p.depthFogEnabled()) {
            append(sb, "fog", "1");
            appendHex(sb, "fogCol", p.depthFogColor());
            appendFloat(sb, "fogStart", p.depthFogStart(), def.depthFogStart());
            appendFloat(sb, "fogDen", p.depthFogDensity(), -1f);
        }
        if (p.nightVisionStrength() > 0.0001f) {
            appendFloat(sb, "nvg", p.nightVisionStrength(), -1f);
            appendHex(sb, "nvgCol", p.nightVisionColor());
        }
        if (p.thermalStrength() > 0.0001f) {
            appendFloat(sb, "therm", p.thermalStrength(), -1f);
            appendFloat(sb, "thermRng", p.thermalRange(), def.thermalRange());
        }
        if (p.sonarEnabled()) {
            append(sb, "sonar", "1");
            appendHex(sb, "sonarCol", p.sonarColor());
            appendFloat(sb, "sonarSpd", p.sonarSpeed(), def.sonarSpeed());
            appendFloat(sb, "sonarRng", p.sonarRange(), def.sonarRange());
            appendFloat(sb, "sonarWid", p.sonarWidth(), def.sonarWidth());
        }
        if (p.edgeOutlineStrength() > 0.0001f) {
            appendFloat(sb, "edge", p.edgeOutlineStrength(), -1f);
            appendHex(sb, "edgeCol", p.edgeColor());
            appendFloat(sb, "edgeThr", p.edgeThreshold(), def.edgeThreshold());
        }

        for (final PostFxModulator m : p.modulators()) {
            append(sb, "mod", m.target().serializedName() + "," + m.waveform().serializedName()
                    + "," + fmt(m.speedHz()) + "," + fmt(m.minVal()) + "," + fmt(m.maxVal())
                    + "," + fmt(m.phase()) + "," + fmt(m.duty()));
        }

        if (!p.customShaderId().isEmpty()) {
            append(sb, "sh", escape(p.customShaderId()));
            appendFloat(sb, "p1", p.customParam1(), 0f);
            appendFloat(sb, "p2", p.customParam2(), 0f);
            appendFloat(sb, "p3", p.customParam3(), 0f);
            appendFloat(sb, "p4", p.customParam4(), 0f);
            appendHex(sb, "shCol", p.customColor());
        }

        if (sb.length() > PREFIX.length() && sb.charAt(sb.length() - 1) == ';') {
            sb.setLength(sb.length() - 1);
        }
        sb.append('}');
        return sb.length() <= MAX_LEN ? sb.toString() : sb.substring(0, MAX_LEN - 1) + "}";
    }

    /**
     * Parses a {@code frontmine-fx:v1:{...}} string into a sanitized {@link PostFxPreset} with the
     * given {@code targetId}. Returns {@code null} when malformed or oversized.
     */
    @Nullable
    public static PostFxPreset parse(final String targetId, final String raw) {
        if (raw == null) {
            return null;
        }
        final String trimmed = raw.trim();
        if (trimmed.length() > MAX_LEN || !trimmed.startsWith(PREFIX) || !trimmed.endsWith("}")) {
            return null;
        }
        final String cleanId = PostFxPreset.sanitizeId(targetId);
        if (cleanId.isEmpty()) {
            return null;
        }
        final String body = trimmed.substring(PREFIX.length(), trimmed.length() - 1);
        final PostFxPreset.Builder b = PostFxPreset.builder(cleanId).builtIn(false);

        if (!body.isEmpty()) {
            final List<String> pairs = split(body, ';');
            for (final String pair : pairs) {
                if (pair.isEmpty()) {
                    continue;
                }
                final int eq = pair.indexOf('=');
                if (eq <= 0) {
                    continue;
                }
                final String k = pair.substring(0, eq).trim();
                final String v = pair.substring(eq + 1).trim();
                applyEntry(b, k, v);
            }
        }
        return b.build();
    }

    private static void applyEntry(final PostFxPreset.Builder b, final String k, final String v) {
        switch (k) {
            case "name" -> b.displayName(unescape(v));
            case "layer" -> b.renderLayer(PostFxRenderLayer.byName(v));
            case "blend" -> b.blendMode(PostFxBlendMode.byName(v));
            case "str" -> b.masterStrength(parseFloat(v, 1.0f));

            case "tint" -> b.tintEnabled(parseBool(v));
            case "tintCol" -> b.tintColor(parseHex(v, 0xFFFFFF));
            case "tintOp" -> b.tintOpacity(parseFloat(v, 0.0f));
            case "tintBlend" -> b.tintBlendMode(PostFxBlendMode.byName(v));

            case "exp" -> b.exposure(parseFloat(v, 0.0f));
            case "con" -> b.contrast(parseFloat(v, 1.0f));
            case "sat" -> b.saturation(parseFloat(v, 1.0f));
            case "temp" -> b.temperature(parseFloat(v, 0.0f));
            case "tshift" -> b.tintShift(parseFloat(v, 0.0f));
            case "lift" -> {
                final float[] c = parseFloat3(v, 0f);
                b.lift(c[0], c[1], c[2]);
            }
            case "gamma" -> {
                final float[] c = parseFloat3(v, 1f);
                b.gamma(c[0], c[1], c[2]);
            }
            case "gain" -> {
                final float[] c = parseFloat3(v, 1f);
                b.gain(c[0], c[1], c[2]);
            }
            case "inv" -> b.invertAmount(parseFloat(v, 0.0f));
            case "lut" -> b.lutId(unescape(v));
            case "lutStr" -> b.lutStrength(parseFloat(v, 1.0f));

            case "vig" -> b.vignetteEnabled(parseBool(v));
            case "vigCol" -> b.vignetteColor(parseHex(v, 0x000000));
            case "vigRad" -> b.vignetteRadius(parseFloat(v, 0.75f));
            case "vigSoft" -> b.vignetteSoftness(parseFloat(v, 0.45f));
            case "vigInt" -> b.vignetteIntensity(parseFloat(v, 0.0f));
            case "vigBlend" -> b.vignetteBlendMode(PostFxBlendMode.byName(v));

            case "ov" -> {
                final List<String> parts = split(v, ',');
                if (parts.size() >= 3) {
                    b.addOverlay(new PostFxOverlayLayer(
                            unescape(parts.get(0)),
                            parseFloat(parts.get(1), 1.0f),
                            PostFxBlendMode.byName(parts.get(2)),
                            parts.size() > 3 ? parseFloat(parts.get(3), 1.0f) : 1.0f,
                            parts.size() > 4 ? parseFloat(parts.get(4), 0.0f) : 0.0f,
                            parts.size() > 5 ? parseFloat(parts.get(5), 0.0f) : 0.0f,
                            parts.size() > 6 ? parseFloat(parts.get(6), 0.0f) : 0.0f,
                            parts.size() > 7 && parseBool(parts.get(7)),
                            parts.size() > 8 ? parseHex(parts.get(8), 0xFFFFFF) : 0xFFFFFF
                    ));
                }
            }

            case "scan" -> b.scanlineStrength(parseFloat(v, 0.0f));
            case "scanDen" -> b.scanlineDensity(parseFloat(v, 360.0f));
            case "grain" -> b.grainStrength(parseFloat(v, 0.0f));
            case "barrel" -> b.barrelDistortion(parseFloat(v, 0.0f));
            case "chroma" -> b.chromaticAberration(parseFloat(v, 0.0f));
            case "glitch" -> b.glitchStrength(parseFloat(v, 0.0f));
            case "glitchSpd" -> b.glitchSpeed(parseFloat(v, 2.0f));
            case "sepia" -> b.sepiaAmount(parseFloat(v, 0.0f));
            case "blur" -> b.blurStrength(parseFloat(v, 0.0f));
            case "dof" -> b.dofEnabled(parseBool(v));
            case "dofDist" -> b.dofFocusDist(parseFloat(v, 12.0f));
            case "dofRng" -> b.dofFocusRange(parseFloat(v, 10.0f));
            case "px" -> b.pixelSize(parseFloat(v, 1.0f));
            case "wave" -> b.waveDistortionStrength(parseFloat(v, 0.0f));
            case "waveSpd" -> b.waveDistortionSpeed(parseFloat(v, 2.0f));
            case "fog" -> b.depthFogEnabled(parseBool(v));
            case "fogCol" -> b.depthFogColor(parseHex(v, 0x101820));
            case "fogStart" -> b.depthFogStart(parseFloat(v, 12.0f));
            case "fogDen" -> b.depthFogDensity(parseFloat(v, 0.0f));
            case "nvg" -> b.nightVisionStrength(parseFloat(v, 0.0f));
            case "nvgCol" -> b.nightVisionColor(parseHex(v, 0x39FF5A));
            case "therm" -> b.thermalStrength(parseFloat(v, 0.0f));
            case "thermRng" -> b.thermalRange(parseFloat(v, 64.0f));
            case "sonar" -> b.sonarEnabled(parseBool(v));
            case "sonarCol" -> b.sonarColor(parseHex(v, 0x33E6FF));
            case "sonarSpd" -> b.sonarSpeed(parseFloat(v, 24.0f));
            case "sonarRng" -> b.sonarRange(parseFloat(v, 64.0f));
            case "sonarWid" -> b.sonarWidth(parseFloat(v, 4.0f));
            case "edge" -> b.edgeOutlineStrength(parseFloat(v, 0.0f));
            case "edgeCol" -> b.edgeColor(parseHex(v, 0xFFFFFF));
            case "edgeThr" -> b.edgeThreshold(parseFloat(v, 0.15f));

            case "mod" -> {
                final List<String> parts = split(v, ',');
                if (parts.size() >= 5) {
                    b.addModulator(new PostFxModulator(
                            PostFxModulator.Target.byName(parts.get(0)),
                            PostFxModulator.Waveform.byName(parts.get(1)),
                            parseFloat(parts.get(2), 1.0f),
                            parseFloat(parts.get(3), 0.0f),
                            parseFloat(parts.get(4), 1.0f),
                            parts.size() > 5 ? parseFloat(parts.get(5), 0.0f) : 0.0f,
                            parts.size() > 6 ? parseFloat(parts.get(6), 0.5f) : 0.5f
                    ));
                }
            }

            case "sh" -> b.customShaderId(unescape(v));
            case "p1" -> b.customParam1(parseFloat(v, 0.0f));
            case "p2" -> b.customParam2(parseFloat(v, 0.0f));
            case "p3" -> b.customParam3(parseFloat(v, 0.0f));
            case "p4" -> b.customParam4(parseFloat(v, 0.0f));
            case "shCol" -> b.customColor(parseHex(v, 0xFFFFFF));
            default -> {
                // Unknown keys ignored for forward compatibility
            }
        }
    }

    private static void append(final StringBuilder sb, final String k, final String v) {
        sb.append(k).append('=').append(v).append(';');
    }

    private static void appendStr(final StringBuilder sb, final String k, final String v, final String def) {
        if (!v.equals(def)) {
            append(sb, k, escape(v));
        }
    }

    private static void appendFloat(final StringBuilder sb, final String k, final float v, final float def) {
        if (Math.abs(v - def) > 1e-5f) {
            append(sb, k, fmt(v));
        }
    }

    private static void appendHex(final StringBuilder sb, final String k, final int rgb) {
        append(sb, k, hex6(rgb));
    }

    private static String hex6(final int rgb) {
        return String.format(Locale.ROOT, "%06X", rgb & 0xFFFFFF);
    }

    private static String fmt(final float v) {
        if (Math.abs(v - Math.round(v)) < 1e-4f) {
            return Integer.toString(Math.round(v));
        }
        String s = String.format(Locale.ROOT, "%.4f", v);
        while (s.endsWith("0")) {
            s = s.substring(0, s.length() - 1);
        }
        if (s.endsWith(".")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    private static String fmt3(final float a, final float b, final float c) {
        return fmt(a) + "," + fmt(b) + "," + fmt(c);
    }

    private static boolean diff3(final float a, final float b, final float c,
                                 final float da, final float db, final float dc) {
        return Math.abs(a - da) > 1e-4f || Math.abs(b - db) > 1e-4f || Math.abs(c - dc) > 1e-4f;
    }

    private static String escape(final String s) {
        final StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            final char c = s.charAt(i);
            if (c == '%' || c == ';' || c == '=' || c == ',' || c == '{' || c == '}' || c == '\n' || c == '\r') {
                sb.append(String.format(Locale.ROOT, "%%%02X", (int) c & 0xFF));
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String unescape(final String s) {
        final StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            final char c = s.charAt(i);
            if (c == '%' && i + 2 < s.length()) {
                final int hi = Character.digit(s.charAt(i + 1), 16);
                final int lo = Character.digit(s.charAt(i + 2), 16);
                if (hi >= 0 && lo >= 0) {
                    final int code = (hi << 4) | lo;
                    i += 2;
                    if (code >= 0x20 && code != 0x7F) {
                        sb.append((char) code);
                    }
                    continue;
                }
            }
            if (c >= 0x20 && c != 0x7F) {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static List<String> split(final String s, final char sep) {
        final List<String> out = new ArrayList<>();
        int start = 0;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) == sep) {
                out.add(s.substring(start, i));
                start = i + 1;
            }
        }
        out.add(s.substring(start));
        return out;
    }

    private static boolean parseBool(final String v) {
        return "1".equals(v) || "true".equalsIgnoreCase(v);
    }

    private static float parseFloat(final String v, final float fallback) {
        try {
            final float f = Float.parseFloat(v);
            return Float.isFinite(f) ? f : fallback;
        } catch (final NumberFormatException e) {
            return fallback;
        }
    }

    private static float[] parseFloat3(final String v, final float def) {
        final List<String> parts = split(v, ',');
        return new float[] {
                parts.size() > 0 ? parseFloat(parts.get(0), def) : def,
                parts.size() > 1 ? parseFloat(parts.get(1), def) : def,
                parts.size() > 2 ? parseFloat(parts.get(2), def) : def
        };
    }

    public static int parseHex(final String v, final int fallback) {
        if (v == null || v.isBlank()) {
            return fallback;
        }
        String s = v.trim();
        if (s.startsWith("#")) {
            s = s.substring(1);
        } else if (s.startsWith("0x") || s.startsWith("0X")) {
            s = s.substring(2);
        }
        if (s.length() > 8) {
            return fallback;
        }
        try {
            return Integer.parseUnsignedInt(s, 16) & 0xFFFFFF;
        } catch (final NumberFormatException e) {
            return fallback;
        }
    }
}
