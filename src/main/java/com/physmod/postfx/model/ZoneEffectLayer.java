package com.physmod.postfx.model;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.FriendlyByteBuf;
import org.jetbrains.annotations.Nullable;

/**
 * Single stacked PostFX preset layer inside a {@link VisualFieldConfig}.
 *
 * <p>Up to {@value #MAX_LAYERS} layers can be stacked inside one {@code frontmine:visual_field}
 * block, each with its own preset, priority, strength, and optional blend/render-layer overrides.
 */
public record ZoneEffectLayer(
        String presetId,
        int priority,
        @Nullable PostFxBlendMode blendOverride,
        @Nullable PostFxRenderLayer layerOverride,
        float strength
) {
    public static final int MAX_LAYERS = 8;

    public static final ZoneEffectLayer DEFAULT = new ZoneEffectLayer(
            "tunnel_dark",
            0,
            null,
            null,
            1.0f
    );

    public ZoneEffectLayer sanitized() {
        String cleanPresetId = PostFxPreset.sanitizeId(this.presetId);
        if (cleanPresetId.isEmpty()) {
            cleanPresetId = "tunnel_dark";
        }
        final int cleanPriority = Math.max(VisualFieldConfig.MIN_PRIORITY,
                Math.min(VisualFieldConfig.MAX_PRIORITY, this.priority));
        final float cleanStrength = clamp01(this.strength);
        return new ZoneEffectLayer(cleanPresetId, cleanPriority, this.blendOverride, this.layerOverride, cleanStrength);
    }

    public ZoneEffectLayer withPresetId(final String newPresetId) {
        return new ZoneEffectLayer(newPresetId, this.priority, this.blendOverride, this.layerOverride, this.strength).sanitized();
    }

    public ZoneEffectLayer withPriority(final int newPriority) {
        return new ZoneEffectLayer(this.presetId, newPriority, this.blendOverride, this.layerOverride, this.strength).sanitized();
    }

    public ZoneEffectLayer withBlendOverride(@Nullable final PostFxBlendMode newBlend) {
        return new ZoneEffectLayer(this.presetId, this.priority, newBlend, this.layerOverride, this.strength).sanitized();
    }

    public ZoneEffectLayer withLayerOverride(@Nullable final PostFxRenderLayer newLayer) {
        return new ZoneEffectLayer(this.presetId, this.priority, this.blendOverride, newLayer, this.strength).sanitized();
    }

    public ZoneEffectLayer withStrength(final float newStrength) {
        return new ZoneEffectLayer(this.presetId, this.priority, this.blendOverride, this.layerOverride, newStrength).sanitized();
    }

    // ------------------------------------------------------------------
    // NBT
    // ------------------------------------------------------------------

    public CompoundTag toTag() {
        final ZoneEffectLayer s = sanitized();
        final CompoundTag t = new CompoundTag();
        t.putString("PresetId", s.presetId);
        t.putInt("Priority", s.priority);
        if (s.blendOverride != null) {
            t.putString("OverrideBlend", s.blendOverride.serializedName());
        }
        if (s.layerOverride != null) {
            t.putString("OverrideLayer", s.layerOverride.serializedName());
        }
        t.putFloat("Strength", s.strength);
        return t;
    }

    public static ZoneEffectLayer fromTag(@Nullable final CompoundTag t) {
        if (t == null) {
            return DEFAULT;
        }
        final String presetId = t.contains("PresetId", Tag.TAG_STRING) ? t.getString("PresetId") : "tunnel_dark";
        final int priority = t.getInt("Priority");
        final PostFxBlendMode ovBlend = t.contains("OverrideBlend", Tag.TAG_STRING)
                ? PostFxBlendMode.byNameOrNull(t.getString("OverrideBlend")) : null;
        final PostFxRenderLayer ovLayer = t.contains("OverrideLayer", Tag.TAG_STRING)
                ? PostFxRenderLayer.byNameOrNull(t.getString("OverrideLayer")) : null;
        final float strength = t.contains("Strength") ? t.getFloat("Strength") : 1.0f;
        return new ZoneEffectLayer(presetId, priority, ovBlend, ovLayer, strength).sanitized();
    }

    // ------------------------------------------------------------------
    // Network
    // ------------------------------------------------------------------

    public void toBuf(final FriendlyByteBuf buf) {
        final ZoneEffectLayer s = sanitized();
        buf.writeUtf(s.presetId, PostFxPreset.MAX_ID_LEN);
        buf.writeVarInt(s.priority);
        buf.writeBoolean(s.blendOverride != null);
        if (s.blendOverride != null) {
            buf.writeVarInt(s.blendOverride.id());
        }
        buf.writeBoolean(s.layerOverride != null);
        if (s.layerOverride != null) {
            buf.writeVarInt(s.layerOverride.id());
        }
        buf.writeFloat(s.strength);
    }

    public static ZoneEffectLayer fromBuf(final FriendlyByteBuf buf) {
        final String presetId = buf.readUtf(PostFxPreset.MAX_ID_LEN);
        final int priority = buf.readVarInt();
        final PostFxBlendMode ovBlend = buf.readBoolean() ? PostFxBlendMode.fromId(buf.readVarInt()) : null;
        final PostFxRenderLayer ovLayer = buf.readBoolean() ? PostFxRenderLayer.fromId(buf.readVarInt()) : null;
        final float strength = buf.readFloat();
        return new ZoneEffectLayer(presetId, priority, ovBlend, ovLayer, strength).sanitized();
    }

    private static float clamp01(final float v) {
        if (!Float.isFinite(v)) {
            return 0.0f;
        }
        return Math.max(0.0f, Math.min(1.0f, v));
    }
}
