package com.physmod.postfx.model;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.FriendlyByteBuf;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Immutable configuration snapshot of a {@code frontmine:visual_field} block / zone anchor.
 *
 * <p>Supports stacking up to {@value ZoneEffectLayer#MAX_LAYERS} {@link ZoneEffectLayer}s inside a
 * single Visual Field block while keeping primary legacy accessors ({@link #presetId()},
 * {@link #priority()}, {@link #overrideBlendMode()}, {@link #overrideRenderLayer()},
 * {@link #strength()}) synchronized with {@code layers.get(0)} for full backward compatibility.
 */
public record VisualFieldConfig(
        String name,
        boolean enabled,
        int priority,
        String presetId,
        boolean useInlinePreset,
        @Nullable PostFxPreset inlinePreset,
        @Nullable PostFxBlendMode overrideBlendMode,
        @Nullable PostFxRenderLayer overrideRenderLayer,
        float strength,
        int fadeInTicks,
        int fadeOutTicks,
        float edgeFeatherBlocks,
        ZoneFilter filter,
        List<ZoneEffectLayer> layers,
        WorldAtmosphereConfig atmosphere,
        boolean vfxEnabled,
        boolean atmosphereEnabled,
        String anchorTarget,
        float anchorRadius,
        boolean affectAnchorSelf
) {
    public static final int MAX_NAME_LEN = 64;
    public static final int MAX_ANCHOR_TARGET_LEN = 64;
    public static final float DEFAULT_ANCHOR_RADIUS = 24.0f;
    public static final float MIN_ANCHOR_RADIUS = 1.0f;
    public static final float MAX_ANCHOR_RADIUS = 256.0f;
    public static final int MIN_PRIORITY = -1000;
    public static final int MAX_PRIORITY = 1000;
    public static final int MAX_FADE_TICKS = 400;
    public static final float MAX_FEATHER_BLOCKS = 32.0f;

    public static final VisualFieldConfig DEFAULT = new VisualFieldConfig(
            "",
            true,
            0,
            "tunnel_dark",
            false,
            null,
            null,
            null,
            1.0f,
            20,
            20,
            0.0f,
            ZoneFilter.EMPTY_BLACKLIST,
            List.of(ZoneEffectLayer.DEFAULT),
            WorldAtmosphereConfig.NONE,
            true,
            true,
            "",
            DEFAULT_ANCHOR_RADIUS,
            true
    );

    public VisualFieldConfig {
        List<ZoneEffectLayer> normalizedLayers;
        if (layers == null || layers.isEmpty()) {
            normalizedLayers = List.of(new ZoneEffectLayer(
                    presetId, priority, overrideBlendMode, overrideRenderLayer, strength).sanitized());
        } else {
            final int cap = Math.min(layers.size(), ZoneEffectLayer.MAX_LAYERS);
            final List<ZoneEffectLayer> copy = new ArrayList<>(cap);
            for (int i = 0; i < cap; i++) {
                final ZoneEffectLayer l = layers.get(i);
                copy.add(l != null ? l.sanitized() : ZoneEffectLayer.DEFAULT);
            }
            normalizedLayers = List.copyOf(copy);
        }
        final ZoneEffectLayer primary = normalizedLayers.get(0);
        priority = primary.priority();
        presetId = primary.presetId();
        overrideBlendMode = primary.blendOverride();
        overrideRenderLayer = primary.layerOverride();
        strength = primary.strength();
        layers = normalizedLayers;
        filter = filter != null ? filter : ZoneFilter.EMPTY_BLACKLIST;
        atmosphere = atmosphere != null ? atmosphere.sanitized() : WorldAtmosphereConfig.NONE;
        anchorTarget = sanitizeAnchorTarget(anchorTarget);
        anchorRadius = clampAnchorRadius(anchorRadius);
    }

    /** Backward-compatible 17-argument constructor (defaults entity anchor to disabled). */
    public VisualFieldConfig(
            final String name,
            final boolean enabled,
            final int priority,
            final String presetId,
            final boolean useInlinePreset,
            @Nullable final PostFxPreset inlinePreset,
            @Nullable final PostFxBlendMode overrideBlendMode,
            @Nullable final PostFxRenderLayer overrideRenderLayer,
            final float strength,
            final int fadeInTicks,
            final int fadeOutTicks,
            final float edgeFeatherBlocks,
            final ZoneFilter filter,
            final List<ZoneEffectLayer> layers,
            final WorldAtmosphereConfig atmosphere,
            final boolean vfxEnabled,
            final boolean atmosphereEnabled
    ) {
        this(name, enabled, priority, presetId, useInlinePreset, inlinePreset,
                overrideBlendMode, overrideRenderLayer, strength, fadeInTicks, fadeOutTicks,
                edgeFeatherBlocks, filter, layers, atmosphere, vfxEnabled, atmosphereEnabled,
                "", DEFAULT_ANCHOR_RADIUS, true);
    }

    /** Backward-compatible 15-argument constructor (defaults {@code vfxEnabled} and {@code atmosphereEnabled} to {@code true}). */
    public VisualFieldConfig(
            final String name,
            final boolean enabled,
            final int priority,
            final String presetId,
            final boolean useInlinePreset,
            @Nullable final PostFxPreset inlinePreset,
            @Nullable final PostFxBlendMode overrideBlendMode,
            @Nullable final PostFxRenderLayer overrideRenderLayer,
            final float strength,
            final int fadeInTicks,
            final int fadeOutTicks,
            final float edgeFeatherBlocks,
            final ZoneFilter filter,
            final List<ZoneEffectLayer> layers,
            final WorldAtmosphereConfig atmosphere
    ) {
        this(name, enabled, priority, presetId, useInlinePreset, inlinePreset,
                overrideBlendMode, overrideRenderLayer, strength, fadeInTicks, fadeOutTicks,
                edgeFeatherBlocks, filter, layers, atmosphere, true, true,
                "", DEFAULT_ANCHOR_RADIUS, true);
    }

    /** Backward-compatible 14-argument constructor (defaults atmosphere to {@link WorldAtmosphereConfig#NONE}). */
    public VisualFieldConfig(
            final String name,
            final boolean enabled,
            final int priority,
            final String presetId,
            final boolean useInlinePreset,
            @Nullable final PostFxPreset inlinePreset,
            @Nullable final PostFxBlendMode overrideBlendMode,
            @Nullable final PostFxRenderLayer overrideRenderLayer,
            final float strength,
            final int fadeInTicks,
            final int fadeOutTicks,
            final float edgeFeatherBlocks,
            final ZoneFilter filter,
            final List<ZoneEffectLayer> layers
    ) {
        this(name, enabled, priority, presetId, useInlinePreset, inlinePreset,
                overrideBlendMode, overrideRenderLayer, strength, fadeInTicks, fadeOutTicks,
                edgeFeatherBlocks, filter, layers, WorldAtmosphereConfig.NONE, true, true,
                "", DEFAULT_ANCHOR_RADIUS, true);
    }

    /** Backward-compatible 13-argument constructor (synthesizes a 1-layer stack and {@link WorldAtmosphereConfig#NONE}). */
    public VisualFieldConfig(
            final String name,
            final boolean enabled,
            final int priority,
            final String presetId,
            final boolean useInlinePreset,
            @Nullable final PostFxPreset inlinePreset,
            @Nullable final PostFxBlendMode overrideBlendMode,
            @Nullable final PostFxRenderLayer overrideRenderLayer,
            final float strength,
            final int fadeInTicks,
            final int fadeOutTicks,
            final float edgeFeatherBlocks,
            final ZoneFilter filter
    ) {
        this(name, enabled, priority, presetId, useInlinePreset, inlinePreset,
                overrideBlendMode, overrideRenderLayer, strength, fadeInTicks, fadeOutTicks,
                edgeFeatherBlocks, filter,
                List.of(new ZoneEffectLayer(presetId, priority, overrideBlendMode, overrideRenderLayer, strength).sanitized()),
                WorldAtmosphereConfig.NONE, true, true,
                "", DEFAULT_ANCHOR_RADIUS, true);
    }

    /**
     * Sanitizes a zone display name while preserving Unicode letters (Cyrillic, Latin, etc.),
     * digits, spaces, {@code _}, {@code -}, and {@code .}, stripping control characters and
     * clamping length to {@value #MAX_NAME_LEN}.
     */
    public static String sanitizeName(@Nullable final String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        final StringBuilder sb = new StringBuilder(Math.min(raw.length(), MAX_NAME_LEN));
        for (int i = 0; i < raw.length(); ) {
            final int cp = raw.codePointAt(i);
            final int charCount = Character.charCount(cp);
            i += charCount;
            if (Character.isISOControl(cp)) {
                continue;
            }
            if (Character.isLetterOrDigit(cp) || cp == ' ' || cp == '_' || cp == '-' || cp == '.') {
                if (sb.length() + charCount > MAX_NAME_LEN) {
                    break;
                }
                sb.appendCodePoint(cp);
            }
        }
        String trimmed = sb.toString().trim();
        if (trimmed.length() > MAX_NAME_LEN) {
            trimmed = trimmed.substring(0, MAX_NAME_LEN);
        }
        return trimmed;
    }

    /**
     * Sanitizes an entity/player anchor target expression ({@code ""}, username, UUID /
     * {@code uuid:<id>}, or {@code tag:<scoreboardTag>}), stripping control characters and clamping
     * length to {@value #MAX_ANCHOR_TARGET_LEN}.
     */
    public static String sanitizeAnchorTarget(@Nullable final String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        final StringBuilder sb = new StringBuilder(Math.min(raw.length(), MAX_ANCHOR_TARGET_LEN));
        for (int i = 0; i < raw.length(); ) {
            final int cp = raw.codePointAt(i);
            final int charCount = Character.charCount(cp);
            i += charCount;
            if (Character.isISOControl(cp)) {
                continue;
            }
            if (sb.length() + charCount > MAX_ANCHOR_TARGET_LEN) {
                break;
            }
            sb.appendCodePoint(cp);
        }
        String trimmed = sb.toString().trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        if (trimmed.length() > MAX_ANCHOR_TARGET_LEN) {
            trimmed = trimmed.substring(0, MAX_ANCHOR_TARGET_LEN);
        }
        final String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.startsWith("tag:")) {
            final String rest = trimmed.substring(4).trim();
            return rest.isEmpty() ? "" : "tag:" + rest;
        }
        if (lower.startsWith("uuid:")) {
            final String rest = trimmed.substring(5).trim().toLowerCase(Locale.ROOT);
            return rest.isEmpty() ? "" : "uuid:" + rest;
        }
        return trimmed;
    }

    private static float clampAnchorRadius(final float v) {
        if (!Float.isFinite(v)) {
            return DEFAULT_ANCHOR_RADIUS;
        }
        return Math.max(MIN_ANCHOR_RADIUS, Math.min(MAX_ANCHOR_RADIUS, v));
    }

    public VisualFieldConfig sanitized() {
        final String cleanName = sanitizeName(this.name);
        final PostFxPreset cleanInline = this.inlinePreset != null ? this.inlinePreset.sanitized() : null;
        final List<ZoneEffectLayer> cleanLayers;
        if (this.layers == null || this.layers.isEmpty()) {
            cleanLayers = List.of(new ZoneEffectLayer(
                    this.presetId, this.priority, this.overrideBlendMode, this.overrideRenderLayer, this.strength).sanitized());
        } else {
            final int cap = Math.min(this.layers.size(), ZoneEffectLayer.MAX_LAYERS);
            final List<ZoneEffectLayer> copy = new ArrayList<>(cap);
            for (int i = 0; i < cap; i++) {
                final ZoneEffectLayer l = this.layers.get(i);
                copy.add(l != null ? l.sanitized() : ZoneEffectLayer.DEFAULT);
            }
            cleanLayers = List.copyOf(copy);
        }
        final ZoneEffectLayer primary = cleanLayers.get(0);
        final WorldAtmosphereConfig cleanAtmo = this.atmosphere != null
                ? this.atmosphere.sanitized() : WorldAtmosphereConfig.NONE;
        return new VisualFieldConfig(
                cleanName,
                this.enabled,
                primary.priority(),
                primary.presetId(),
                this.useInlinePreset && cleanInline != null,
                cleanInline,
                primary.blendOverride(),
                primary.layerOverride(),
                primary.strength(),
                Math.max(0, Math.min(MAX_FADE_TICKS, this.fadeInTicks)),
                Math.max(0, Math.min(MAX_FADE_TICKS, this.fadeOutTicks)),
                clamp(this.edgeFeatherBlocks, 0.0f, MAX_FEATHER_BLOCKS),
                this.filter != null ? this.filter : ZoneFilter.EMPTY_BLACKLIST,
                cleanLayers,
                cleanAtmo,
                this.vfxEnabled,
                this.atmosphereEnabled,
                sanitizeAnchorTarget(this.anchorTarget),
                clampAnchorRadius(this.anchorRadius),
                this.affectAnchorSelf
        );
    }

    public VisualFieldConfig withEnabled(final boolean newEnabled) {
        return new VisualFieldConfig(this.name, newEnabled, this.priority, this.presetId,
                this.useInlinePreset, this.inlinePreset, this.overrideBlendMode, this.overrideRenderLayer,
                this.strength, this.fadeInTicks, this.fadeOutTicks, this.edgeFeatherBlocks,
                this.filter, this.layers, this.atmosphere, this.vfxEnabled, this.atmosphereEnabled,
                this.anchorTarget, this.anchorRadius, this.affectAnchorSelf).sanitized();
    }

    public VisualFieldConfig withVfxEnabled(final boolean newVfxEnabled) {
        return new VisualFieldConfig(this.name, this.enabled, this.priority, this.presetId,
                this.useInlinePreset, this.inlinePreset, this.overrideBlendMode, this.overrideRenderLayer,
                this.strength, this.fadeInTicks, this.fadeOutTicks, this.edgeFeatherBlocks,
                this.filter, this.layers, this.atmosphere, newVfxEnabled, this.atmosphereEnabled,
                this.anchorTarget, this.anchorRadius, this.affectAnchorSelf).sanitized();
    }

    public VisualFieldConfig withAtmosphereEnabled(final boolean newAtmoEnabled) {
        return new VisualFieldConfig(this.name, this.enabled, this.priority, this.presetId,
                this.useInlinePreset, this.inlinePreset, this.overrideBlendMode, this.overrideRenderLayer,
                this.strength, this.fadeInTicks, this.fadeOutTicks, this.edgeFeatherBlocks,
                this.filter, this.layers, this.atmosphere, this.vfxEnabled, newAtmoEnabled,
                this.anchorTarget, this.anchorRadius, this.affectAnchorSelf).sanitized();
    }

    public VisualFieldConfig withAnchor(@Nullable final String newAnchorTarget,
                                        final float newAnchorRadius,
                                        final boolean newAffectAnchorSelf) {
        return new VisualFieldConfig(this.name, this.enabled, this.priority, this.presetId,
                this.useInlinePreset, this.inlinePreset, this.overrideBlendMode, this.overrideRenderLayer,
                this.strength, this.fadeInTicks, this.fadeOutTicks, this.edgeFeatherBlocks,
                this.filter, this.layers, this.atmosphere, this.vfxEnabled, this.atmosphereEnabled,
                newAnchorTarget, newAnchorRadius, newAffectAnchorSelf).sanitized();
    }

    public VisualFieldConfig withPresetId(final String newPresetId) {
        final List<ZoneEffectLayer> updated = new ArrayList<>(this.layers);
        updated.set(0, updated.get(0).withPresetId(newPresetId));
        final ZoneEffectLayer primary = updated.get(0);
        return new VisualFieldConfig(this.name, this.enabled, primary.priority(), primary.presetId(),
                false, this.inlinePreset, primary.blendOverride(), primary.layerOverride(),
                primary.strength(), this.fadeInTicks, this.fadeOutTicks, this.edgeFeatherBlocks,
                this.filter, updated, this.atmosphere, this.vfxEnabled, this.atmosphereEnabled,
                this.anchorTarget, this.anchorRadius, this.affectAnchorSelf).sanitized();
    }

    public VisualFieldConfig withFilter(final ZoneFilter newFilter) {
        return new VisualFieldConfig(this.name, this.enabled, this.priority, this.presetId,
                this.useInlinePreset, this.inlinePreset, this.overrideBlendMode, this.overrideRenderLayer,
                this.strength, this.fadeInTicks, this.fadeOutTicks, this.edgeFeatherBlocks,
                newFilter, this.layers, this.atmosphere, this.vfxEnabled, this.atmosphereEnabled,
                this.anchorTarget, this.anchorRadius, this.affectAnchorSelf).sanitized();
    }

    public VisualFieldConfig withLayers(@Nullable final List<ZoneEffectLayer> newLayers) {
        final List<ZoneEffectLayer> effective = (newLayers == null || newLayers.isEmpty())
                ? List.of(ZoneEffectLayer.DEFAULT)
                : newLayers;
        final ZoneEffectLayer primary = effective.get(0) != null ? effective.get(0).sanitized() : ZoneEffectLayer.DEFAULT;
        return new VisualFieldConfig(this.name, this.enabled, primary.priority(), primary.presetId(),
                this.useInlinePreset, this.inlinePreset, primary.blendOverride(), primary.layerOverride(),
                primary.strength(), this.fadeInTicks, this.fadeOutTicks, this.edgeFeatherBlocks,
                this.filter, effective, this.atmosphere, this.vfxEnabled, this.atmosphereEnabled,
                this.anchorTarget, this.anchorRadius, this.affectAnchorSelf).sanitized();
    }

    public VisualFieldConfig withAtmosphere(@Nullable final WorldAtmosphereConfig newAtmosphere) {
        return new VisualFieldConfig(this.name, this.enabled, this.priority, this.presetId,
                this.useInlinePreset, this.inlinePreset, this.overrideBlendMode, this.overrideRenderLayer,
                this.strength, this.fadeInTicks, this.fadeOutTicks, this.edgeFeatherBlocks,
                this.filter, this.layers, newAtmosphere != null ? newAtmosphere : WorldAtmosphereConfig.NONE,
                this.vfxEnabled, this.atmosphereEnabled,
                this.anchorTarget, this.anchorRadius, this.affectAnchorSelf).sanitized();
    }

    public VisualFieldConfig withAddedLayer(@Nullable final ZoneEffectLayer layer) {
        if (layer == null || this.layers.size() >= ZoneEffectLayer.MAX_LAYERS) {
            return this;
        }
        final List<ZoneEffectLayer> next = new ArrayList<>(this.layers.size() + 1);
        next.addAll(this.layers);
        next.add(layer.sanitized());
        return withLayers(next);
    }

    public VisualFieldConfig withRemovedLayer(final int index) {
        if (this.layers.size() <= 1 || index < 0 || index >= this.layers.size()) {
            return this;
        }
        final List<ZoneEffectLayer> next = new ArrayList<>(this.layers.size() - 1);
        for (int i = 0; i < this.layers.size(); i++) {
            if (i != index) {
                next.add(this.layers.get(i));
            }
        }
        final ZoneEffectLayer primary = next.get(0);
        final boolean nextUseInline = index == 0 ? false : this.useInlinePreset;
        return new VisualFieldConfig(this.name, this.enabled, primary.priority(), primary.presetId(),
                nextUseInline, this.inlinePreset, primary.blendOverride(), primary.layerOverride(),
                primary.strength(), this.fadeInTicks, this.fadeOutTicks, this.edgeFeatherBlocks,
                this.filter, next, this.atmosphere, this.vfxEnabled, this.atmosphereEnabled,
                this.anchorTarget, this.anchorRadius, this.affectAnchorSelf).sanitized();
    }

    // ------------------------------------------------------------------
    // NBT
    // ------------------------------------------------------------------

    public CompoundTag toTag() {
        final VisualFieldConfig s = sanitized();
        final CompoundTag t = new CompoundTag();
        t.putString("Name", s.name);
        t.putBoolean("Enabled", s.enabled);
        // Legacy layer-0 mirror fields so downgrades / external tools remain readable
        t.putInt("Priority", s.priority);
        t.putString("PresetId", s.presetId);
        t.putBoolean("UseInline", s.useInlinePreset);
        if (s.inlinePreset != null) {
            t.put("InlinePreset", s.inlinePreset.toTag());
        }
        if (s.overrideBlendMode != null) {
            t.putString("OverrideBlend", s.overrideBlendMode.serializedName());
        }
        if (s.overrideRenderLayer != null) {
            t.putString("OverrideLayer", s.overrideRenderLayer.serializedName());
        }
        t.putFloat("Strength", s.strength);
        t.putInt("FadeInTicks", s.fadeInTicks);
        t.putInt("FadeOutTicks", s.fadeOutTicks);
        t.putFloat("EdgeFeather", s.edgeFeatherBlocks);
        t.put("Filter", s.filter.toTag());

        final ListTag layersTag = new ListTag();
        for (final ZoneEffectLayer layer : s.layers) {
            layersTag.add(layer.toTag());
        }
        t.put("Layers", layersTag);

        if (s.atmosphere != null && !s.atmosphere.equals(WorldAtmosphereConfig.NONE)) {
            t.put("Atmosphere", s.atmosphere.toTag());
        }
        t.putBoolean("VfxEnabled", s.vfxEnabled);
        t.putBoolean("AtmoEnabled", s.atmosphereEnabled);
        t.putString("AnchorTarget", s.anchorTarget);
        t.putFloat("AnchorRadius", s.anchorRadius);
        t.putBoolean("AffectAnchorSelf", s.affectAnchorSelf);
        return t;
    }

    public static VisualFieldConfig fromTag(final CompoundTag t) {
        if (t == null) {
            return DEFAULT;
        }
        final String name = t.getString("Name");
        final boolean enabled = !t.contains("Enabled") || t.getBoolean("Enabled");
        final boolean vfxEnabled = !t.contains("VfxEnabled") || t.getBoolean("VfxEnabled");
        final boolean atmoEnabled = !t.contains("AtmoEnabled") || t.getBoolean("AtmoEnabled");
        final String anchorTarget = t.contains("AnchorTarget", Tag.TAG_STRING) ? t.getString("AnchorTarget") : "";
        final float anchorRadius = t.contains("AnchorRadius") ? t.getFloat("AnchorRadius") : DEFAULT_ANCHOR_RADIUS;
        final boolean affectAnchorSelf = !t.contains("AffectAnchorSelf") || t.getBoolean("AffectAnchorSelf");
        final int priority = t.getInt("Priority");
        final String presetId = t.contains("PresetId") ? t.getString("PresetId") : "tunnel_dark";
        final boolean useInline = t.getBoolean("UseInline");
        final PostFxPreset inline = t.contains("InlinePreset", Tag.TAG_COMPOUND)
                ? PostFxPreset.fromTag(t.getCompound("InlinePreset")) : null;
        final PostFxBlendMode ovBlend = t.contains("OverrideBlend", Tag.TAG_STRING)
                ? PostFxBlendMode.byNameOrNull(t.getString("OverrideBlend")) : null;
        final PostFxRenderLayer ovLayer = t.contains("OverrideLayer", Tag.TAG_STRING)
                ? PostFxRenderLayer.byNameOrNull(t.getString("OverrideLayer")) : null;
        final float strength = t.contains("Strength") ? t.getFloat("Strength") : 1.0f;
        final int fadeIn = t.contains("FadeInTicks") ? t.getInt("FadeInTicks") : 20;
        final int fadeOut = t.contains("FadeOutTicks") ? t.getInt("FadeOutTicks") : 20;
        final float feather = t.getFloat("EdgeFeather");
        final ZoneFilter filter = t.contains("Filter", Tag.TAG_COMPOUND)
                ? ZoneFilter.fromTag(t.getCompound("Filter")) : ZoneFilter.EMPTY_BLACKLIST;

        List<ZoneEffectLayer> parsedLayers = null;
        if (t.contains("Layers", Tag.TAG_LIST)) {
            final ListTag list = t.getList("Layers", Tag.TAG_COMPOUND);
            final int count = Math.min(list.size(), ZoneEffectLayer.MAX_LAYERS);
            if (count > 0) {
                parsedLayers = new ArrayList<>(count);
                for (int i = 0; i < count; i++) {
                    parsedLayers.add(ZoneEffectLayer.fromTag(list.getCompound(i)));
                }
            }
        }
        if (parsedLayers == null || parsedLayers.isEmpty()) {
            parsedLayers = List.of(new ZoneEffectLayer(presetId, priority, ovBlend, ovLayer, strength).sanitized());
        }
        final WorldAtmosphereConfig atmosphere = t.contains("Atmosphere", Tag.TAG_COMPOUND)
                ? WorldAtmosphereConfig.fromTag(t.getCompound("Atmosphere"))
                : WorldAtmosphereConfig.NONE;
        return new VisualFieldConfig(name, enabled, priority, presetId, useInline, inline,
                ovBlend, ovLayer, strength, fadeIn, fadeOut, feather, filter, parsedLayers,
                atmosphere, vfxEnabled, atmoEnabled, anchorTarget, anchorRadius, affectAnchorSelf).sanitized();
    }

    // ------------------------------------------------------------------
    // Network
    // ------------------------------------------------------------------

    public void toBuf(final FriendlyByteBuf buf) {
        final VisualFieldConfig s = sanitized();
        buf.writeUtf(s.name, MAX_NAME_LEN);
        buf.writeBoolean(s.enabled);
        buf.writeVarInt(s.priority);
        buf.writeUtf(s.presetId, PostFxPreset.MAX_ID_LEN);
        buf.writeBoolean(s.useInlinePreset);
        buf.writeBoolean(s.inlinePreset != null);
        if (s.inlinePreset != null) {
            s.inlinePreset.toBuf(buf);
        }
        buf.writeBoolean(s.overrideBlendMode != null);
        if (s.overrideBlendMode != null) {
            buf.writeVarInt(s.overrideBlendMode.id());
        }
        buf.writeBoolean(s.overrideRenderLayer != null);
        if (s.overrideRenderLayer != null) {
            buf.writeVarInt(s.overrideRenderLayer.id());
        }
        buf.writeFloat(s.strength);
        buf.writeVarInt(s.fadeInTicks);
        buf.writeVarInt(s.fadeOutTicks);
        buf.writeFloat(s.edgeFeatherBlocks);
        s.filter.toBuf(buf);

        final int layerCount = Math.max(1, Math.min(ZoneEffectLayer.MAX_LAYERS, s.layers.size()));
        buf.writeVarInt(layerCount);
        for (int i = 0; i < layerCount; i++) {
            s.layers.get(i).toBuf(buf);
        }

        final boolean hasAtmo = s.atmosphere != null && !s.atmosphere.equals(WorldAtmosphereConfig.NONE);
        buf.writeBoolean(hasAtmo);
        if (hasAtmo) {
            s.atmosphere.toBuf(buf);
        }
        buf.writeBoolean(s.vfxEnabled);
        buf.writeBoolean(s.atmosphereEnabled);
        buf.writeUtf(s.anchorTarget, MAX_ANCHOR_TARGET_LEN);
        buf.writeFloat(s.anchorRadius);
        buf.writeBoolean(s.affectAnchorSelf);
    }

    public static VisualFieldConfig fromBuf(final FriendlyByteBuf buf) {
        final String name = buf.readUtf(MAX_NAME_LEN);
        final boolean enabled = buf.readBoolean();
        final int priority = buf.readVarInt();
        final String presetId = buf.readUtf(PostFxPreset.MAX_ID_LEN);
        final boolean useInline = buf.readBoolean();
        final PostFxPreset inline = buf.readBoolean() ? PostFxPreset.fromBuf(buf) : null;
        final PostFxBlendMode ovBlend = buf.readBoolean() ? PostFxBlendMode.fromId(buf.readVarInt()) : null;
        final PostFxRenderLayer ovLayer = buf.readBoolean() ? PostFxRenderLayer.fromId(buf.readVarInt()) : null;
        final float strength = buf.readFloat();
        final int fadeIn = buf.readVarInt();
        final int fadeOut = buf.readVarInt();
        final float feather = buf.readFloat();
        final ZoneFilter filter = ZoneFilter.fromBuf(buf);

        final int layerCount = buf.readVarInt();
        if (layerCount < 0 || layerCount > ZoneEffectLayer.MAX_LAYERS) {
            throw new IllegalArgumentException("Invalid visual field layer count: " + layerCount);
        }
        final List<ZoneEffectLayer> layers;
        if (layerCount == 0) {
            layers = List.of(new ZoneEffectLayer(presetId, priority, ovBlend, ovLayer, strength).sanitized());
        } else {
            layers = new ArrayList<>(layerCount);
            for (int i = 0; i < layerCount; i++) {
                layers.add(ZoneEffectLayer.fromBuf(buf));
            }
        }
        final WorldAtmosphereConfig atmosphere = buf.readBoolean()
                ? WorldAtmosphereConfig.fromBuf(buf)
                : WorldAtmosphereConfig.NONE;
        final boolean vfxEnabled = buf.readBoolean();
        final boolean atmoEnabled = buf.readBoolean();
        final String anchorTarget = buf.readUtf(MAX_ANCHOR_TARGET_LEN);
        final float anchorRadius = buf.readFloat();
        final boolean affectAnchorSelf = buf.readBoolean();
        return new VisualFieldConfig(name, enabled, priority, presetId, useInline, inline,
                ovBlend, ovLayer, strength, fadeIn, fadeOut, feather, filter, layers,
                atmosphere, vfxEnabled, atmoEnabled, anchorTarget, anchorRadius, affectAnchorSelf).sanitized();
    }

    private static float clamp(final float v, final float lo, final float hi) {
        if (!Float.isFinite(v)) {
            return lo;
        }
        return Math.max(lo, Math.min(hi, v));
    }

    @Override
    public boolean equals(final Object o) {
        if (this == o) return true;
        if (!(o instanceof VisualFieldConfig that)) return false;
        return this.enabled == that.enabled
                && this.vfxEnabled == that.vfxEnabled
                && this.atmosphereEnabled == that.atmosphereEnabled
                && this.priority == that.priority
                && this.useInlinePreset == that.useInlinePreset
                && Float.compare(that.strength, this.strength) == 0
                && this.fadeInTicks == that.fadeInTicks
                && this.fadeOutTicks == that.fadeOutTicks
                && Float.compare(that.edgeFeatherBlocks, this.edgeFeatherBlocks) == 0
                && Float.compare(that.anchorRadius, this.anchorRadius) == 0
                && this.affectAnchorSelf == that.affectAnchorSelf
                && Objects.equals(this.name, that.name)
                && Objects.equals(this.presetId, that.presetId)
                && Objects.equals(this.inlinePreset, that.inlinePreset)
                && this.overrideBlendMode == that.overrideBlendMode
                && this.overrideRenderLayer == that.overrideRenderLayer
                && Objects.equals(this.filter, that.filter)
                && Objects.equals(this.layers, that.layers)
                && Objects.equals(this.atmosphere, that.atmosphere)
                && Objects.equals(this.anchorTarget, that.anchorTarget);
    }

    @Override
    public int hashCode() {
        return Objects.hash(this.name, this.enabled, this.vfxEnabled, this.atmosphereEnabled,
                this.priority, this.presetId,
                this.useInlinePreset, this.inlinePreset, this.overrideBlendMode, this.overrideRenderLayer,
                this.strength, this.fadeInTicks, this.fadeOutTicks, this.edgeFeatherBlocks,
                this.filter, this.layers, this.atmosphere,
                this.anchorTarget, this.anchorRadius, this.affectAnchorSelf);
    }
}
