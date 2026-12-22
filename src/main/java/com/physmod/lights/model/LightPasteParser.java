package com.physmod.lights.model;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Bidirectional serializer/parser for the official CustomLights paste format:
 * {@code {(type:static,id:lamp,pos:[0.5,70,8.5],shape:spotlight,color:#FFE0A0,...)}}
 * (supports single or multiple {@code (...)} blocks inside {@code {...}}).
 * Dedicated-server safe (no client imports).
 */
public final class LightPasteParser {

    private LightPasteParser() {
    }

    /** Formats a single {@link LightData} into a {@code /fm light paste {(...)}} command string. */
    public static String toCommand(final LightData d) {
        return "/fm light paste {" + toEntry(d) + "}";
    }

    /** Formats a single {@link LightData} as {@code (key:value,...)}. */
    public static String toEntry(final LightData d) {
        final StringBuilder sb = new StringBuilder(256);
        sb.append('(');
        sb.append("type:").append(d.anchorType().serializedName());
        sb.append(",id:").append(d.id());
        if (d.anchorType() == LightAnchorType.STATIC || d.anchorType() == LightAnchorType.VS_SHIP) {
            sb.append(",pos:[").append(fmt(d.x())).append(',').append(fmt(d.y())).append(',').append(fmt(d.z())).append(']');
            if (d.anchorType() == LightAnchorType.VS_SHIP && d.shipId() >= 0L) {
                sb.append(",ship:").append(d.shipId());
            }
        } else {
            if (!d.target().isEmpty()) {
                sb.append(",target:").append(quoteIfNeeded(d.target()));
            }
            if (d.offsetX() != 0.0 || d.offsetY() != 0.0 || d.offsetZ() != 0.0) {
                sb.append(",offset:[").append(fmt(d.offsetX())).append(',').append(fmt(d.offsetY())).append(',').append(fmt(d.offsetZ())).append(']');
            }
            if (!d.visibleFirstPerson()) {
                sb.append(",firstperson:false");
            }
            if (d.anchorType() == LightAnchorType.FLASHLIGHT && d.cameraDelay() != 0.0f) {
                sb.append(",delay:").append(fmt(d.cameraDelay()));
            }
        }
        sb.append(",shape:").append(d.shape().serializedName());
        sb.append(",color:").append(d.color());
        sb.append(",radius:").append(fmt(d.radius()));
        sb.append(",distance:").append(fmt(d.distance()));
        sb.append(",intensity:").append(fmt(d.intensity()));
        if (d.atmosphere() > 0.0f) {
            sb.append(",atmosphere:").append(fmt(d.atmosphere()));
        }
        if (d.luminosity() > 0.0f) {
            sb.append(",luminosity:").append(fmt(d.luminosity()));
        }
        if (d.fadeIn() != 0) {
            sb.append(",fadein:").append(d.fadeIn());
        }
        if (d.fadeOut() != 0) {
            sb.append(",fadeout:").append(d.fadeOut());
        }
        if (d.yaw() != 0.0f) {
            sb.append(",yaw:").append(fmt(d.yaw()));
        }
        if (d.pitch() != 0.0f) {
            sb.append(",pitch:").append(fmt(d.pitch()));
        }
        if (d.roll() != 0.0f) {
            sb.append(",roll:").append(fmt(d.roll()));
        }
        if (d.angle() > 0.0f) {
            sb.append(",angle:").append(fmt(d.angle()));
        }
        if (d.stretchX() != 1.0f || d.stretchY() != 1.0f || d.stretchZ() != 1.0f) {
            sb.append(",stretch:[").append(fmt(d.stretchX())).append(',').append(fmt(d.stretchY())).append(',').append(fmt(d.stretchZ())).append(']');
        }
        if (d.pivotX() != 0.0f || d.pivotY() != 0.0f || d.pivotZ() != 0.0f) {
            sb.append(",pivot:[").append(fmt(d.pivotX())).append(',').append(fmt(d.pivotY())).append(',').append(fmt(d.pivotZ())).append(']');
        }
        if (!d.seeThrough()) {
            sb.append(",seethrough:false");
        }
        if (d.vanillaGrid()) {
            sb.append(",vanillagrid:true");
        }
        if (!d.unloadWithChunk()) {
            sb.append(",unloadwithchunk:false");
        }
        if (d.ignoreFog()) {
            sb.append(",ignorefog:true");
        }
        if (d.playerToggleable()) {
            sb.append(",playertoggleable:true");
        }
        if (!d.enabled()) {
            sb.append(",enabled:false");
        }
        if (!d.group().isEmpty()) {
            sb.append(",group:").append(quoteIfNeeded(d.group()));
        }
        if (!d.animPreset().isEmpty()) {
            sb.append(",anim:").append(d.animPreset());
            if (d.animSpeed() != 1.0f) {
                sb.append(",animspeed:").append(fmt(d.animSpeed()));
            }
            if (d.animAmount() != 0.7f) {
                sb.append(",animamount:").append(fmt(d.animAmount()));
            }
        }
        if (!d.color2().isEmpty()) {
            sb.append(",color2:").append(d.color2());
        }
        if (!d.keyframes().isEmpty()) {
            if (!d.keyframeLoop()) {
                sb.append(",kfloop:false");
            }
            sb.append(",kf:[");
            for (int i = 0; i < d.keyframes().size(); i++) {
                if (i > 0) sb.append('|');
                final LightKeyframe k = d.keyframes().get(i);
                sb.append(k.durationTicks()).append(';')
                        .append(k.easing()).append(';')
                        .append(fmt(k.x())).append(';').append(fmt(k.y())).append(';').append(fmt(k.z())).append(';')
                        .append(fmt(k.yaw())).append(';').append(fmt(k.pitch())).append(';').append(fmt(k.roll())).append(';')
                        .append(k.color()).append(';')
                        .append(fmt(k.radius())).append(';').append(fmt(k.distance())).append(';')
                        .append(fmt(k.intensity())).append(';').append(fmt(k.atmosphere())).append(';').append(fmt(k.luminosity())).append(';')
                        .append(fmt(k.stretchX())).append(';').append(fmt(k.stretchY())).append(';').append(fmt(k.stretchZ())).append(';')
                        .append(fmt(k.angle()));
            }
            sb.append(']');
        }
        sb.append(')');
        return sb.toString();
    }

    /**
     * Parses a paste string (either full command {@code /fm light paste {(...)}}, {@code /light paste {(...)}},
     * raw {@code {(...)(...)}} or single {@code (...)}) into a list of {@link LightData}.
     */
    public static List<LightData> parse(final String rawInput, final String dimension) {
        final List<LightData> result = new ArrayList<>();
        if (rawInput == null || rawInput.isBlank()) {
            return result;
        }
        String text = rawInput.trim();
        final int braceStart = text.indexOf('{');
        final int braceEnd = text.lastIndexOf('}');
        if (braceStart >= 0 && braceEnd > braceStart) {
            text = text.substring(braceStart + 1, braceEnd).trim();
        }
        // Split top-level (...) blocks; cap entries (S8) so a hostile clipboard cannot flood packets.
        int depthParen = 0;
        int depthBracket = 0;
        int start = -1;
        for (int i = 0; i < text.length() && result.size() < 32; i++) {
            final char c = text.charAt(i);
            if (c == '[') {
                depthBracket++;
            } else if (c == ']' && depthBracket > 0) {
                depthBracket--;
            } else if (c == '(' && depthBracket == 0) {
                if (depthParen == 0) {
                    start = i + 1;
                }
                depthParen++;
            } else if (c == ')' && depthBracket == 0 && depthParen > 0) {
                depthParen--;
                if (depthParen == 0 && start >= 0) {
                    final LightData parsed = parseEntry(text.substring(start, i), dimension);
                    if (parsed != null) {
                        result.add(parsed);
                    }
                    start = -1;
                }
            }
        }
        // Fallback: bare key:value list without parens
        if (result.isEmpty() && text.contains("id:")) {
            final LightData parsed = parseEntry(text, dimension);
            if (parsed != null) {
                result.add(parsed);
            }
        }
        return result;
    }

    private static LightData parseEntry(final String body, final String dimension) {
        final Map<String, String> kv = splitKeyValues(body);
        final String id = kv.get("id");
        if (id == null || id.isBlank()) {
            return null;
        }
        final LightData.Builder b = LightData.builder(id, dimension)
                .radius(1.0f).distance(0.0f).intensity(1.0f).atmosphere(0.0f).fade(0, 0);

        for (final Map.Entry<String, String> entry : kv.entrySet()) {
            final String k = entry.getKey().toLowerCase(Locale.ROOT);
            final String v = entry.getValue().trim();
            switch (k) {
                case "type", "anchor" -> b.anchorType(LightAnchorType.byName(v));
                case "pos", "position" -> {
                    final double[] vec = parseVec3(v);
                    if (vec != null) {
                        b.pos(vec[0], vec[1], vec[2]);
                    }
                }
                case "ship", "shipid" -> b.shipId(parseLong(v, -1L));
                case "offset" -> {
                    final double[] vec = parseVec3(v);
                    if (vec != null) {
                        b.offset(vec[0], vec[1], vec[2]);
                    }
                }
                case "target" -> b.target(v);
                case "firstperson", "visible_firstperson", "visiblefp" -> b.visibleFirstPerson(parseBool(v, true));
                case "seethrough", "see_through" -> b.seeThrough(parseBool(v, true));
                case "vanillagrid", "vanilla_grid" -> b.vanillaGrid(parseBool(v, false));
                case "unloadwithchunk", "chunkunload" -> b.unloadWithChunk(parseBool(v, true));
                case "distant", "keepbeyondchunks" -> b.unloadWithChunk(!parseBool(v, false));
                case "ignorefog", "nofog" -> b.ignoreFog(parseBool(v, false));
                case "playertoggleable", "player_toggleable", "playertoggle" -> b.playerToggleable(parseBool(v, false));
                case "enabled" -> b.enabled(parseBool(v, true));
                case "shape" -> b.shape(LightShape.byName(v));
                case "color" -> b.color(v);
                case "color2" -> b.color2(v);
                case "radius" -> b.radius(parseFloat(v, 1.0f));
                case "distance", "blur" -> b.distance(parseFloat(v, 0.0f));
                case "intensity", "light" -> b.intensity(parseFloat(v, 1.0f));
                case "atmosphere" -> b.atmosphere(parseFloat(v, 0.0f));
                case "luminosity" -> b.luminosity(parseFloat(v, 0.0f));
                case "fadein" -> b.fadeIn(parseInt(v, 0));
                case "fadeout" -> b.fadeOut(parseInt(v, 0));
                case "yaw" -> b.yaw(parseFloat(v, 0.0f));
                case "pitch" -> b.pitch(parseFloat(v, 0.0f));
                case "roll" -> b.roll(parseFloat(v, 0.0f));
                case "angle" -> b.angle(parseFloat(v, 0.0f));
                case "group" -> b.group(v);
                case "delay", "cameradelay" -> b.cameraDelay(parseFloat(v, 0.0f));
                case "stretch" -> {
                    final double[] vec = parseVec3(v);
                    if (vec != null) {
                        b.stretch((float) vec[0], (float) vec[1], (float) vec[2]);
                    }
                }
                case "pivot" -> {
                    final double[] vec = parseVec3(v);
                    if (vec != null) {
                        b.pivot((float) vec[0], (float) vec[1], (float) vec[2]);
                    }
                }
                case "anim", "preset" -> b.animPreset(v);
                case "presets" -> {
                    // Format: [pulse:60:0.9,...] — take first preset
                    final String inner = stripBrackets(v);
                    final String first = inner.split(",")[0].trim();
                    final String[] parts = first.split(":");
                    if (parts.length >= 1 && !parts[0].isBlank()) {
                        b.animPreset(parts[0].trim());
                    }
                    if (parts.length >= 2) {
                        final float ticks = parseFloat(parts[1], 60.0f);
                        if (ticks > 0.0f) {
                            b.animSpeed(60.0f / ticks);
                        }
                    }
                    if (parts.length >= 3) {
                        b.animAmount(parseFloat(parts[2], 0.7f));
                    }
                }
                case "animspeed" -> b.animSpeed(parseFloat(v, 1.0f));
                case "animamount" -> b.animAmount(parseFloat(v, 0.7f));
                case "kfloop" -> b.keyframeLoop(parseBool(v, true));
                case "kf", "keyframes" -> {
                    final List<LightKeyframe> kfs = parseKeyframes(v);
                    if (!kfs.isEmpty()) {
                        b.keyframes(kfs);
                    }
                }
                default -> {
                    // ignore forward-compatible keys
                }
            }
        }
        LightData built = b.build();
        // Original CustomLights paste compatibility: colors:[warm:20,magenta:40] & size:[r,d,ticks]
        if (built.keyframes().isEmpty()) {
            String colorsRaw = null;
            String sizeRaw = null;
            for (final Map.Entry<String, String> e : kv.entrySet()) {
                if ("colors".equalsIgnoreCase(e.getKey())) {
                    colorsRaw = e.getValue();
                } else if ("size".equalsIgnoreCase(e.getKey())) {
                    sizeRaw = e.getValue();
                }
            }
            if (colorsRaw != null && !colorsRaw.isBlank()) {
                final String[] pairs = stripBrackets(colorsRaw).split(",");
                final List<LightKeyframe> kfs = new ArrayList<>();
                for (int i = 0; i < pairs.length && kfs.size() < LightKeyframe.MAX_KEYFRAMES; i++) {
                    final String[] parts = pairs[i].trim().split(":");
                    if (parts.length >= 1 && LightColors.isValidColor(parts[0].trim())) {
                        final int ticks = parts.length >= 2 ? Math.max(1, parseInt(parts[1], 20)) : 20;
                        kfs.add(LightKeyframe.fromLight(built.toBuilder().color(parts[0].trim()).build(), ticks, "smooth"));
                    }
                }
                if (kfs.size() >= 2) {
                    built = built.toBuilder().keyframes(kfs).keyframeLoop(true).build();
                }
            } else if (sizeRaw != null && !sizeRaw.isBlank()) {
                final String[] parts = stripBrackets(sizeRaw).split(",");
                if (parts.length >= 3) {
                    final float r2 = parseFloat(parts[0], built.radius());
                    final float d2 = parseFloat(parts[1], built.distance());
                    final int ticks = Math.max(1, parseInt(parts[2], 40));
                    final LightKeyframe k1 = LightKeyframe.fromLight(built, ticks, "smooth");
                    final LightKeyframe k2 = LightKeyframe.fromLight(built.toBuilder().radius(r2).distance(d2).build(), ticks, "smooth");
                    built = built.toBuilder().keyframes(List.of(k1, k2)).keyframeLoop(false).build();
                }
            }
        }
        return built;
    }

    private static List<LightKeyframe> parseKeyframes(final String raw) {
        final String inner = stripBrackets(raw);
        if (inner.isEmpty()) {
            return List.of();
        }
        final String[] entries = inner.split("\\|");
        final List<LightKeyframe> out = new ArrayList<>();
        for (int i = 0; i < entries.length && out.size() < LightKeyframe.MAX_KEYFRAMES; i++) {
            final String[] p = entries[i].trim().split(";");
            if (p.length < 18) {
                continue;
            }
            out.add(new LightKeyframe(
                    parseInt(p[0], LightKeyframe.DEFAULT_DURATION_TICKS),
                    p[1].trim(),
                    parseDouble(p[2], 0.0), parseDouble(p[3], 0.0), parseDouble(p[4], 0.0),
                    parseFloat(p[5], 0.0f), parseFloat(p[6], 0.0f), parseFloat(p[7], 0.0f),
                    p[8].trim(),
                    parseFloat(p[9], 1.5f), parseFloat(p[10], 1.5f), parseFloat(p[11], 2.0f),
                    parseFloat(p[12], 3.0f), parseFloat(p[13], 0.0f),
                    parseFloat(p[14], 1.0f), parseFloat(p[15], 1.0f), parseFloat(p[16], 1.0f),
                    parseFloat(p[17], 0.0f)
            ).sanitized());
        }
        return out;
    }

    private static double parseDouble(final String s, final double fallback) {
        try {
            final double v = Double.parseDouble(s.trim());
            return Double.isFinite(v) ? v : fallback;
        } catch (final NumberFormatException ignored) {
            return fallback;
        }
    }

    private static Map<String, String> splitKeyValues(final String body) {
        final Map<String, String> map = new LinkedHashMap<>();
        int bracket = 0;
        int start = 0;
        for (int i = 0; i <= body.length(); i++) {
            final char c = i < body.length() ? body.charAt(i) : ',';
            if (c == '[') {
                bracket++;
            } else if (c == ']' && bracket > 0) {
                bracket--;
            } else if (c == ',' && bracket == 0) {
                final String token = body.substring(start, i).trim();
                final int colon = token.indexOf(':');
                if (colon > 0) {
                    map.put(token.substring(0, colon).trim(), unquote(token.substring(colon + 1).trim()));
                }
                start = i + 1;
            }
        }
        return map;
    }

    private static String quoteIfNeeded(final String v) {
        return v.indexOf(',') >= 0 ? '"' + v + '"' : v;
    }

    private static String unquote(final String v) {
        if (v.length() >= 2 && v.startsWith("\"") && v.endsWith("\"")) {
            return v.substring(1, v.length() - 1);
        }
        return v;
    }

    private static String stripBrackets(final String s) {
        String t = s.trim();
        if (t.startsWith("[") && t.endsWith("]")) {
            t = t.substring(1, t.length() - 1).trim();
        }
        return t;
    }

    private static double[] parseVec3(final String raw) {
        final String[] parts = stripBrackets(raw).split(",");
        if (parts.length != 3) {
            return null;
        }
        try {
            return new double[]{
                    Double.parseDouble(parts[0].trim()),
                    Double.parseDouble(parts[1].trim()),
                    Double.parseDouble(parts[2].trim())
            };
        } catch (final NumberFormatException ignored) {
            return null;
        }
    }

    private static float parseFloat(final String s, final float fallback) {
        try {
            final float v = Float.parseFloat(s.trim());
            return Float.isFinite(v) ? v : fallback;
        } catch (final NumberFormatException ignored) {
            return fallback;
        }
    }

    private static int parseInt(final String s, final int fallback) {
        try {
            return Integer.parseInt(s.trim());
        } catch (final NumberFormatException ignored) {
            return fallback;
        }
    }

    private static long parseLong(final String s, final long fallback) {
        try {
            return Long.parseLong(s.trim());
        } catch (final NumberFormatException ignored) {
            return fallback;
        }
    }

    private static boolean parseBool(final String s, final boolean fallback) {
        if ("true".equalsIgnoreCase(s) || "1".equals(s) || "on".equalsIgnoreCase(s)) {
            return true;
        }
        if ("false".equalsIgnoreCase(s) || "0".equals(s) || "off".equalsIgnoreCase(s)) {
            return false;
        }
        return fallback;
    }

    private static String fmt(final double v) {
        final double rounded = Math.round(v * 100.0d) / 100.0d;
        if (rounded == (long) rounded) {
            return Long.toString((long) rounded);
        }
        return String.format(Locale.ROOT, "%.2f", rounded).replaceAll("0+$", "").replaceAll("\\.$", "");
    }
}
