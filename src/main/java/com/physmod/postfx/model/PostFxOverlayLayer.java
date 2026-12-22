package com.physmod.postfx.model;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.FriendlyByteBuf;

import java.util.List;
import java.util.Locale;

/**
 * Single fullscreen texture overlay layer (built-in resource or server-delivered PNG).
 */
public record PostFxOverlayLayer(
        String overlayId,
        float opacity,
        PostFxBlendMode blendMode,
        float scale,
        float scrollX,
        float scrollY,
        float pulseScale,
        boolean repeatTile,
        int tintRgb
) {
    public static final int MAX_OVERLAYS = 2;
    public static final int MAX_ID_LEN = 96;

    // Built-in overlay IDs matching assets/frontmine/textures/postfx/*.png (12 AAA overlays)
    public static final String BUILTIN_MONSTER_BLOOD = "builtin:monster_blood";
    public static final String BUILTIN_FROST_EDGES = "builtin:frost_edges";
    public static final String BUILTIN_CAMERA_FRAME = "builtin:camera_frame";
    public static final String BUILTIN_NVG_GOGGLES = "builtin:nvg_goggles";
    public static final String BUILTIN_CRACKED_VISOR = "builtin:cracked_visor";
    public static final String BUILTIN_WATER_LENS = "builtin:water_lens";
    public static final String BUILTIN_BURNING_EDGES = "builtin:burning_edges";
    public static final String BUILTIN_SCIFI_SHIELD = "builtin:scifi_shield";
    public static final String BUILTIN_ANIME_SPEED = "builtin:anime_speed";
    public static final String BUILTIN_GOO_SLIME = "builtin:goo_slime";
    public static final String BUILTIN_MUDDY_LENS = "builtin:muddy_lens";
    public static final String BUILTIN_GLITCH_BORDERS = "builtin:glitch_borders";

    public static final List<String> BUILTIN_OVERLAY_IDS = List.of(
            BUILTIN_MONSTER_BLOOD,
            BUILTIN_FROST_EDGES,
            BUILTIN_CAMERA_FRAME,
            BUILTIN_NVG_GOGGLES,
            BUILTIN_CRACKED_VISOR,
            BUILTIN_WATER_LENS,
            BUILTIN_BURNING_EDGES,
            BUILTIN_SCIFI_SHIELD,
            BUILTIN_ANIME_SPEED,
            BUILTIN_GOO_SLIME,
            BUILTIN_MUDDY_LENS,
            BUILTIN_GLITCH_BORDERS
    );

    public PostFxOverlayLayer sanitized() {
        return new PostFxOverlayLayer(
                sanitizeOverlayId(this.overlayId),
                clamp(this.opacity, 0.0f, 1.0f),
                this.blendMode != null ? this.blendMode : PostFxBlendMode.NORMAL,
                clamp(this.scale, 0.25f, 4.0f),
                clamp(this.scrollX, -10.0f, 10.0f),
                clamp(this.scrollY, -10.0f, 10.0f),
                clamp(this.pulseScale, 0.0f, 1.0f),
                this.repeatTile,
                this.tintRgb & 0xFFFFFF
        );
    }

    public static String sanitizeOverlayId(final String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        final String trimmed = raw.trim().toLowerCase(Locale.ROOT);
        final StringBuilder sb = new StringBuilder(Math.min(trimmed.length(), MAX_ID_LEN));
        for (int i = 0; i < trimmed.length() && sb.length() < MAX_ID_LEN; i++) {
            final char c = trimmed.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || c == '_' || c == '-' || c == '/' || c == ':' || c == '.') {
                sb.append(c);
            }
        }
        // Reject path traversal
        final String out = sb.toString();
        if (out.contains("..")) {
            return "";
        }
        return out;
    }

    public CompoundTag toTag() {
        final PostFxOverlayLayer s = sanitized();
        final CompoundTag tag = new CompoundTag();
        tag.putString("OverlayId", s.overlayId);
        tag.putFloat("Opacity", s.opacity);
        tag.putString("BlendMode", s.blendMode.serializedName());
        tag.putFloat("Scale", s.scale);
        tag.putFloat("ScrollX", s.scrollX);
        tag.putFloat("ScrollY", s.scrollY);
        tag.putFloat("PulseScale", s.pulseScale);
        tag.putBoolean("RepeatTile", s.repeatTile);
        tag.putInt("TintRgb", s.tintRgb);
        return tag;
    }

    public static PostFxOverlayLayer fromTag(final CompoundTag tag) {
        if (tag == null) {
            return new PostFxOverlayLayer("", 0.0f, PostFxBlendMode.NORMAL, 1.0f, 0.0f, 0.0f, 0.0f, false, 0xFFFFFF);
        }
        return new PostFxOverlayLayer(
                tag.getString("OverlayId"),
                tag.contains("Opacity") ? tag.getFloat("Opacity") : 1.0f,
                PostFxBlendMode.byName(tag.getString("BlendMode")),
                tag.contains("Scale") ? tag.getFloat("Scale") : 1.0f,
                tag.getFloat("ScrollX"),
                tag.getFloat("ScrollY"),
                tag.getFloat("PulseScale"),
                tag.getBoolean("RepeatTile"),
                tag.contains("TintRgb") ? tag.getInt("TintRgb") : 0xFFFFFF
        ).sanitized();
    }

    public void toBuf(final FriendlyByteBuf buf) {
        final PostFxOverlayLayer s = sanitized();
        buf.writeUtf(s.overlayId, MAX_ID_LEN);
        buf.writeFloat(s.opacity);
        buf.writeVarInt(s.blendMode.id());
        buf.writeFloat(s.scale);
        buf.writeFloat(s.scrollX);
        buf.writeFloat(s.scrollY);
        buf.writeFloat(s.pulseScale);
        buf.writeBoolean(s.repeatTile);
        buf.writeInt(s.tintRgb);
    }

    public static PostFxOverlayLayer fromBuf(final FriendlyByteBuf buf) {
        return new PostFxOverlayLayer(
                buf.readUtf(MAX_ID_LEN),
                buf.readFloat(),
                PostFxBlendMode.fromId(buf.readVarInt()),
                buf.readFloat(),
                buf.readFloat(),
                buf.readFloat(),
                buf.readFloat(),
                buf.readBoolean(),
                buf.readInt()
        ).sanitized();
    }

    private static float clamp(final float v, final float lo, final float hi) {
        if (!Float.isFinite(v)) {
            return lo;
        }
        return Math.max(lo, Math.min(hi, v));
    }
}
