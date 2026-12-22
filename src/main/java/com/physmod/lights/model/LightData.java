package com.physmod.lights.model;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.util.Mth;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Authoritative immutable specification of a single decorative light source, shared across server
 * storage ({@code LightSavedData}), network packets ({@code frontmine:lights} v8), and client
 * rendering. Dedicated-server safe (no client imports).
 */
public record LightData(
        String id,
        String dimension,
        String group,
        LightAnchorType anchorType,
        double x,
        double y,
        double z,
        long shipId,
        String target,
        double offsetX,
        double offsetY,
        double offsetZ,
        LightShape shape,
        String color,
        float radius,
        float distance,
        float intensity,
        float atmosphere,
        float luminosity,
        int fadeIn,
        int fadeOut,
        float yaw,
        float pitch,
        float roll,
        float angle,
        float stretchX,
        float stretchY,
        float stretchZ,
        float pivotX,
        float pivotY,
        float pivotZ,
        boolean visibleFirstPerson,
        boolean seeThrough,
        float cameraDelay,
        boolean vanillaGrid,
        String animPreset,
        float animSpeed,
        float animAmount,
        String color2,
        boolean enabled,
        List<LightKeyframe> keyframes,
        boolean keyframeLoop,
        boolean unloadWithChunk,
        boolean ignoreFog,
        boolean playerToggleable,
        boolean infrared
) {

    public static final int MAX_ID_LEN = 64;
    public static final int MAX_STR_LEN = 128;

    /** Backward-compatible constructor defaulting {@code infrared} to {@code false}. */
    public LightData(
            final String id,
            final String dimension,
            final String group,
            final LightAnchorType anchorType,
            final double x,
            final double y,
            final double z,
            final long shipId,
            final String target,
            final double offsetX,
            final double offsetY,
            final double offsetZ,
            final LightShape shape,
            final String color,
            final float radius,
            final float distance,
            final float intensity,
            final float atmosphere,
            final float luminosity,
            final int fadeIn,
            final int fadeOut,
            final float yaw,
            final float pitch,
            final float roll,
            final float angle,
            final float stretchX,
            final float stretchY,
            final float stretchZ,
            final float pivotX,
            final float pivotY,
            final float pivotZ,
            final boolean visibleFirstPerson,
            final boolean seeThrough,
            final float cameraDelay,
            final boolean vanillaGrid,
            final String animPreset,
            final float animSpeed,
            final float animAmount,
            final String color2,
            final boolean enabled,
            final List<LightKeyframe> keyframes,
            final boolean keyframeLoop,
            final boolean unloadWithChunk,
            final boolean ignoreFog,
            final boolean playerToggleable
    ) {
        this(
                id, dimension, group, anchorType, x, y, z, shipId, target,
                offsetX, offsetY, offsetZ, shape, color, radius, distance,
                intensity, atmosphere, luminosity, fadeIn, fadeOut,
                yaw, pitch, roll, angle, stretchX, stretchY, stretchZ,
                pivotX, pivotY, pivotZ, visibleFirstPerson, seeThrough,
                cameraDelay, vanillaGrid, animPreset, animSpeed, animAmount,
                color2, enabled, keyframes, keyframeLoop,
                unloadWithChunk, ignoreFog, playerToggleable, false
        );
    }

    public static Builder builder(final String id, final String dimension) {
        return new Builder(id, dimension);
    }

    public Builder toBuilder() {
        return new Builder(this);
    }

    public LightData withId(final String newId) {
        return toBuilder().id(newId).build();
    }

    public LightData withEnabled(final boolean enabledFlag) {
        return toBuilder().enabled(enabledFlag).build();
    }

    public LightData sanitized() {
        final String cleanId = sanitizeId(this.id);
        final String cleanDim = (this.dimension == null || this.dimension.isBlank())
                ? "minecraft:overworld" : truncate(this.dimension.trim(), MAX_STR_LEN);
        final String cleanGroup = this.group == null ? "" : truncate(this.group.trim(), MAX_ID_LEN);
        final LightAnchorType cleanAnchor = this.anchorType == null ? LightAnchorType.STATIC : this.anchorType;
        final String cleanTarget = this.target == null ? "" : truncate(this.target.trim(), MAX_STR_LEN);
        final LightShape cleanShape = this.shape == null ? LightShape.SPHERE : this.shape;
        final String cleanColor = (this.color == null || !LightColors.isValidColor(this.color))
                ? "white" : truncate(this.color.trim(), 32);
        final LightAnimation parsedAnim = LightAnimation.byName(this.animPreset);
        final String cleanAnimPreset = parsedAnim == LightAnimation.NONE
                ? "" : truncate(parsedAnim.serializedName(), 32);
        final String cleanColor2 = (this.color2 == null || this.color2.isBlank()
                || "none".equalsIgnoreCase(this.color2.trim()) || !LightColors.isValidColor(this.color2))
                ? "" : truncate(this.color2.trim(), 32);

        final List<LightKeyframe> cleanKeyframes;
        if (this.keyframes == null || this.keyframes.isEmpty()) {
            cleanKeyframes = List.of();
        } else {
            final int cap = Math.min(this.keyframes.size(), LightKeyframe.MAX_KEYFRAMES);
            final List<LightKeyframe> copy = new ArrayList<>(cap);
            for (int i = 0; i < cap; i++) {
                final LightKeyframe kf = this.keyframes.get(i);
                if (kf != null) {
                    copy.add(kf.sanitized());
                }
            }
            cleanKeyframes = List.copyOf(copy);
        }

        return new LightData(
                cleanId,
                cleanDim,
                cleanGroup,
                cleanAnchor,
                finiteClampedWorld(this.x),
                finiteClampedWorld(this.y),
                finiteClampedWorld(this.z),
                cleanAnchor == LightAnchorType.VS_SHIP ? this.shipId : -1L,
                cleanTarget,
                clampD(this.offsetX, -64.0, 64.0, 0.0),
                clampD(this.offsetY, -64.0, 64.0, 0.0),
                clampD(this.offsetZ, -64.0, 64.0, 0.0),
                cleanShape,
                cleanColor,
                clampF(this.radius, 0.05f, 128.0f, 1.5f),
                clampF(this.distance, 0.0f, 64.0f, 1.5f),
                clampF(this.intensity, -10.0f, 20.0f, 2.0f),
                clampF(this.atmosphere, 0.0f, 10.0f, 3.0f),
                clampF(this.luminosity, 0.0f, 10.0f, 0.0f),
                Mth.clamp(this.fadeIn, 0, 200),
                Mth.clamp(this.fadeOut, 0, 200),
                finiteF(this.yaw, 0.0f),
                clampF(this.pitch, -180.0f, 180.0f, 0.0f),
                finiteF(this.roll, 0.0f),
                (Float.isFinite(this.angle) && this.angle <= 0.0f) ? 0.0f : clampF(this.angle, 1.0f, 179.0f, 0.0f),
                clampStretch(this.stretchX),
                clampStretch(this.stretchY),
                clampStretch(this.stretchZ),
                clampF(this.pivotX, -64.0f, 64.0f, 0.0f),
                clampF(this.pivotY, -64.0f, 64.0f, 0.0f),
                clampF(this.pivotZ, -64.0f, 64.0f, 0.0f),
                this.visibleFirstPerson,
                this.seeThrough,
                clampF(this.cameraDelay, 0.0f, 20.0f, 2.0f),
                this.vanillaGrid,
                cleanAnimPreset,
                clampF(this.animSpeed, 0.05f, 10.0f, 1.0f),
                clampF(this.animAmount, 0.0f, 2.0f, 0.7f),
                cleanColor2,
                this.enabled,
                cleanKeyframes,
                this.keyframeLoop,
                this.unloadWithChunk,
                this.ignoreFog,
                this.playerToggleable,
                this.infrared
        );
    }

    private static float clampStretch(final float v) {
        if (!Float.isFinite(v)) {
            return 1.0f;
        }
        final float clamped = Mth.clamp(v, -64.0f, 64.0f);
        if (Math.abs(clamped) < 0.05f) {
            return clamped < 0.0f ? -0.05f : 0.05f;
        }
        return clamped;
    }

    public static String sanitizeId(final String raw) {
        if (raw == null || raw.isBlank()) {
            return "light";
        }
        final String cleaned = raw.trim().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_.+:-]", "_");
        return cleaned.isEmpty() ? "light" : truncate(cleaned, MAX_ID_LEN);
    }

    // ------------------------------------------------------------------
    // Network serialization (protocol v8)
    // ------------------------------------------------------------------

    public void toBuf(final FriendlyByteBuf buf) {
        buf.writeUtf(this.id, MAX_ID_LEN);
        buf.writeUtf(this.dimension, MAX_STR_LEN);
        buf.writeUtf(this.group, MAX_ID_LEN);
        buf.writeVarInt(this.anchorType.ordinal());
        buf.writeDouble(this.x);
        buf.writeDouble(this.y);
        buf.writeDouble(this.z);
        buf.writeLong(this.shipId);
        buf.writeUtf(this.target, MAX_STR_LEN);
        buf.writeDouble(this.offsetX);
        buf.writeDouble(this.offsetY);
        buf.writeDouble(this.offsetZ);
        buf.writeVarInt(this.shape.shaderId());
        buf.writeUtf(this.color, 32);
        buf.writeFloat(this.radius);
        buf.writeFloat(this.distance);
        buf.writeFloat(this.intensity);
        buf.writeFloat(this.atmosphere);
        buf.writeFloat(this.luminosity);
        buf.writeVarInt(this.fadeIn);
        buf.writeVarInt(this.fadeOut);
        buf.writeFloat(this.yaw);
        buf.writeFloat(this.pitch);
        buf.writeFloat(this.roll);
        buf.writeFloat(this.angle);
        buf.writeFloat(this.stretchX);
        buf.writeFloat(this.stretchY);
        buf.writeFloat(this.stretchZ);
        buf.writeFloat(this.pivotX);
        buf.writeFloat(this.pivotY);
        buf.writeFloat(this.pivotZ);
        buf.writeBoolean(this.visibleFirstPerson);
        buf.writeBoolean(this.seeThrough);
        buf.writeFloat(this.cameraDelay);
        buf.writeBoolean(this.vanillaGrid);
        buf.writeUtf(this.animPreset, 32);
        buf.writeFloat(this.animSpeed);
        buf.writeFloat(this.animAmount);
        buf.writeUtf(this.color2, 32);
        buf.writeBoolean(this.enabled);
        buf.writeBoolean(this.keyframeLoop);
        final int kfCount = Math.min(this.keyframes.size(), LightKeyframe.MAX_KEYFRAMES);
        buf.writeVarInt(kfCount);
        for (int i = 0; i < kfCount; i++) {
            this.keyframes.get(i).toBuf(buf);
        }
        buf.writeBoolean(this.unloadWithChunk);
        buf.writeBoolean(this.ignoreFog);
        buf.writeBoolean(this.playerToggleable);
        buf.writeBoolean(this.infrared);
    }

    public static LightData fromBuf(final FriendlyByteBuf buf) {
        final String id = buf.readUtf(MAX_ID_LEN);
        final String dimension = buf.readUtf(MAX_STR_LEN);
        final String group = buf.readUtf(MAX_ID_LEN);
        final LightAnchorType anchorType = LightAnchorType.byOrdinal(buf.readVarInt());
        final double x = buf.readDouble();
        final double y = buf.readDouble();
        final double z = buf.readDouble();
        final long shipId = buf.readLong();
        final String target = buf.readUtf(MAX_STR_LEN);
        final double offsetX = buf.readDouble();
        final double offsetY = buf.readDouble();
        final double offsetZ = buf.readDouble();
        final LightShape shape = LightShape.byShaderId(buf.readVarInt());
        final String color = buf.readUtf(32);
        final float radius = buf.readFloat();
        final float distance = buf.readFloat();
        final float intensity = buf.readFloat();
        final float atmosphere = buf.readFloat();
        final float luminosity = buf.readFloat();
        final int fadeIn = buf.readVarInt();
        final int fadeOut = buf.readVarInt();
        final float yaw = buf.readFloat();
        final float pitch = buf.readFloat();
        final float roll = buf.readFloat();
        final float angle = buf.readFloat();
        final float stretchX = buf.readFloat();
        final float stretchY = buf.readFloat();
        final float stretchZ = buf.readFloat();
        final float pivotX = buf.readFloat();
        final float pivotY = buf.readFloat();
        final float pivotZ = buf.readFloat();
        final boolean visibleFirstPerson = buf.readBoolean();
        final boolean seeThrough = buf.readBoolean();
        final float cameraDelay = buf.readFloat();
        final boolean vanillaGrid = buf.readBoolean();
        final String animPreset = buf.readUtf(32);
        final float animSpeed = buf.readFloat();
        final float animAmount = buf.readFloat();
        final String color2 = buf.readUtf(32);
        final boolean enabled = buf.readBoolean();
        final boolean keyframeLoop = buf.readBoolean();
        final int kfCount = Math.max(0, Math.min(buf.readVarInt(), LightKeyframe.MAX_KEYFRAMES));
        final List<LightKeyframe> keyframes;
        if (kfCount == 0) {
            keyframes = List.of();
        } else {
            final List<LightKeyframe> list = new ArrayList<>(kfCount);
            for (int i = 0; i < kfCount; i++) {
                list.add(LightKeyframe.fromBuf(buf));
            }
            keyframes = List.copyOf(list);
        }
        final boolean unloadWithChunk = buf.readBoolean();
        final boolean ignoreFog = buf.readBoolean();
        final boolean playerToggleable = buf.readBoolean();
        final boolean infrared = buf.readBoolean();
        return new LightData(
                id, dimension, group, anchorType, x, y, z, shipId, target,
                offsetX, offsetY, offsetZ, shape, color, radius, distance,
                intensity, atmosphere, luminosity, fadeIn, fadeOut,
                yaw, pitch, roll, angle, stretchX, stretchY, stretchZ,
                pivotX, pivotY, pivotZ, visibleFirstPerson, seeThrough,
                cameraDelay, vanillaGrid, animPreset, animSpeed, animAmount,
                color2, enabled, keyframes, keyframeLoop,
                unloadWithChunk, ignoreFog, playerToggleable, infrared
        ).sanitized();
    }

    // ------------------------------------------------------------------
    // NBT serialization (LightSavedData — 100% backward compatible with 0.1.12/0.1.13)
    // ------------------------------------------------------------------

    public CompoundTag toTag() {
        final CompoundTag tag = new CompoundTag();
        tag.putString("Id", this.id);
        tag.putString("Dimension", this.dimension);
        if (!this.group.isEmpty()) {
            tag.putString("Group", this.group);
        }
        tag.putString("Anchor", this.anchorType.serializedName());
        tag.putDouble("X", this.x);
        tag.putDouble("Y", this.y);
        tag.putDouble("Z", this.z);
        if (this.shipId >= 0L) {
            tag.putLong("ShipId", this.shipId);
        }
        if (!this.target.isEmpty()) {
            tag.putString("Target", this.target);
        }
        tag.putDouble("OffX", this.offsetX);
        tag.putDouble("OffY", this.offsetY);
        tag.putDouble("OffZ", this.offsetZ);
        tag.putString("Shape", this.shape.serializedName());
        tag.putString("Color", this.color);
        tag.putFloat("Radius", this.radius);
        tag.putFloat("Distance", this.distance);
        tag.putFloat("Intensity", this.intensity);
        tag.putFloat("Atmosphere", this.atmosphere);
        tag.putFloat("Luminosity", this.luminosity);
        tag.putInt("FadeIn", this.fadeIn);
        tag.putInt("FadeOut", this.fadeOut);
        tag.putFloat("Yaw", this.yaw);
        tag.putFloat("Pitch", this.pitch);
        tag.putFloat("Roll", this.roll);
        tag.putFloat("Angle", this.angle);
        tag.putFloat("StretchX", this.stretchX);
        tag.putFloat("StretchY", this.stretchY);
        tag.putFloat("StretchZ", this.stretchZ);
        tag.putFloat("PivotX", this.pivotX);
        tag.putFloat("PivotY", this.pivotY);
        tag.putFloat("PivotZ", this.pivotZ);
        tag.putBoolean("VisibleFP", this.visibleFirstPerson);
        tag.putBoolean("SeeThrough", this.seeThrough);
        tag.putFloat("CameraDelay", this.cameraDelay);
        tag.putBoolean("VanillaGrid", this.vanillaGrid);
        if (!this.animPreset.isEmpty()) {
            tag.putString("AnimPreset", this.animPreset);
        }
        tag.putFloat("AnimSpeed", this.animSpeed);
        tag.putFloat("AnimAmount", this.animAmount);
        if (!this.color2.isEmpty()) {
            tag.putString("Color2", this.color2);
        }
        tag.putBoolean("Enabled", this.enabled);
        tag.putBoolean("KeyframeLoop", this.keyframeLoop);
        tag.putBoolean("UnloadWithChunk", this.unloadWithChunk);
        tag.putBoolean("IgnoreFog", this.ignoreFog);
        if (this.playerToggleable) {
            tag.putBoolean("PlayerToggleable", true);
        }
        if (this.infrared) {
            tag.putBoolean("Infrared", true);
        }
        if (!this.keyframes.isEmpty()) {
            final ListTag kfList = new ListTag();
            for (final LightKeyframe kf : this.keyframes) {
                kfList.add(kf.toTag());
            }
            tag.put("Keyframes", kfList);
        }
        return tag;
    }

    public static LightData fromTag(final CompoundTag tag) {
        final List<LightKeyframe> keyframes;
        if (tag.contains("Keyframes", Tag.TAG_LIST)) {
            final ListTag list = tag.getList("Keyframes", Tag.TAG_COMPOUND);
            final int cap = Math.min(list.size(), LightKeyframe.MAX_KEYFRAMES);
            final List<LightKeyframe> parsed = new ArrayList<>(cap);
            for (int i = 0; i < cap; i++) {
                parsed.add(LightKeyframe.fromTag(list.getCompound(i)));
            }
            keyframes = List.copyOf(parsed);
        } else {
            keyframes = List.of();
        }
        return new LightData(
                tag.getString("Id"),
                tag.getString("Dimension"),
                tag.getString("Group"),
                LightAnchorType.byName(tag.getString("Anchor")),
                tag.getDouble("X"),
                tag.getDouble("Y"),
                tag.getDouble("Z"),
                tag.contains("ShipId") ? tag.getLong("ShipId") : -1L,
                tag.getString("Target"),
                tag.getDouble("OffX"),
                tag.getDouble("OffY"),
                tag.getDouble("OffZ"),
                LightShape.byName(tag.getString("Shape")),
                tag.contains("Color") ? tag.getString("Color") : "white",
                tag.contains("Radius") ? tag.getFloat("Radius") : 1.5f,
                tag.contains("Distance") ? tag.getFloat("Distance") : 1.5f,
                tag.contains("Intensity") ? tag.getFloat("Intensity") : 2.0f,
                tag.contains("Atmosphere") ? tag.getFloat("Atmosphere") : 3.0f,
                tag.getFloat("Luminosity"),
                tag.contains("FadeIn") ? tag.getInt("FadeIn") : 6,
                tag.contains("FadeOut") ? tag.getInt("FadeOut") : 6,
                tag.getFloat("Yaw"),
                tag.getFloat("Pitch"),
                tag.getFloat("Roll"),
                tag.contains("Angle") ? tag.getFloat("Angle") : 0.0f,
                tag.contains("StretchX") ? tag.getFloat("StretchX") : 1.0f,
                tag.contains("StretchY") ? tag.getFloat("StretchY") : 1.0f,
                tag.contains("StretchZ") ? tag.getFloat("StretchZ") : 1.0f,
                tag.getFloat("PivotX"),
                tag.getFloat("PivotY"),
                tag.getFloat("PivotZ"),
                !tag.contains("VisibleFP") || tag.getBoolean("VisibleFP"),
                !tag.contains("SeeThrough") || tag.getBoolean("SeeThrough"),
                tag.contains("CameraDelay") ? tag.getFloat("CameraDelay") : 2.0f,
                tag.getBoolean("VanillaGrid"),
                tag.contains("AnimPreset") ? tag.getString("AnimPreset") : "",
                tag.contains("AnimSpeed") ? tag.getFloat("AnimSpeed") : 1.0f,
                tag.contains("AnimAmount") ? tag.getFloat("AnimAmount") : 0.7f,
                tag.contains("Color2") ? tag.getString("Color2") : "",
                !tag.contains("Enabled") || tag.getBoolean("Enabled"),
                keyframes,
                !tag.contains("KeyframeLoop") || tag.getBoolean("KeyframeLoop"),
                !tag.contains("UnloadWithChunk") || tag.getBoolean("UnloadWithChunk"),
                tag.getBoolean("IgnoreFog"),
                tag.getBoolean("PlayerToggleable"),
                tag.getBoolean("Infrared")
        ).sanitized();
    }

    private static String truncate(final String s, final int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static double finite(final double v, final double fallback) {
        return Double.isFinite(v) ? v : fallback;
    }

    /** S6: vanilla world-bound clamp so BlockPos.containing / ship lookups never overflow. */
    private static double finiteClampedWorld(final double v) {
        return Double.isFinite(v) ? Mth.clamp(v, -30_000_000.0, 30_000_000.0) : 0.0;
    }

    private static double clampD(final double v, final double min, final double max, final double fallback) {
        return Double.isFinite(v) ? Mth.clamp(v, min, max) : fallback;
    }

    private static float finiteF(final float v, final float fallback) {
        return Float.isFinite(v) ? v : fallback;
    }

    private static float clampF(final float v, final float min, final float max, final float fallback) {
        return Float.isFinite(v) ? Mth.clamp(v, min, max) : fallback;
    }

    // ------------------------------------------------------------------
    // Mutable Builder
    // ------------------------------------------------------------------

    public static final class Builder {
        private String id;
        private String dimension;
        private String group = "";
        private LightAnchorType anchorType = LightAnchorType.STATIC;
        private double x;
        private double y;
        private double z;
        private long shipId = -1L;
        private String target = "";
        private double offsetX;
        private double offsetY;
        private double offsetZ;
        private LightShape shape = LightShape.SPHERE;
        private String color = "white";
        // Match official CustomLights 1.0.5+ sphere preset so every new light immediately has volumetric presence
        private float radius = LightShape.SPHERE.defaultRadius();
        private float distance = LightShape.SPHERE.defaultDistance();
        private float intensity = LightShape.SPHERE.defaultIntensity();
        private float atmosphere = LightShape.SPHERE.defaultAtmosphere();
        private float luminosity = 0.0f;
        private int fadeIn = 6;
        private int fadeOut = 6;
        private float yaw = 0.0f;
        private float pitch = 0.0f;
        private float roll = 0.0f;
        /** 0 = use per-shape default angle (LightShapeGeometry.defaultAngle). */
        private float angle = 0.0f;
        private float stretchX = 1.0f;
        private float stretchY = 1.0f;
        private float stretchZ = 1.0f;
        private float pivotX = 0.0f;
        private float pivotY = 0.0f;
        private float pivotZ = 0.0f;
        private boolean visibleFirstPerson = true;
        private boolean seeThrough = true;
        private float cameraDelay = 2.0f;
        private boolean vanillaGrid = false;
        private String animPreset = "";
        private float animSpeed = 1.0f;
        private float animAmount = 0.7f;
        private String color2 = "";
        private boolean enabled = true;
        private List<LightKeyframe> keyframes = List.of();
        private boolean keyframeLoop = true;
        private boolean unloadWithChunk = true;
        private boolean ignoreFog = false;
        private boolean playerToggleable = false;
        private boolean infrared = false;

        private Builder(final String id, final String dimension) {
            this.id = id;
            this.dimension = dimension;
        }

        private Builder(final LightData src) {
            this.id = src.id;
            this.dimension = src.dimension;
            this.group = src.group;
            this.anchorType = src.anchorType;
            this.x = src.x;
            this.y = src.y;
            this.z = src.z;
            this.shipId = src.shipId;
            this.target = src.target;
            this.offsetX = src.offsetX;
            this.offsetY = src.offsetY;
            this.offsetZ = src.offsetZ;
            this.shape = src.shape;
            this.color = src.color;
            this.radius = src.radius;
            this.distance = src.distance;
            this.intensity = src.intensity;
            this.atmosphere = src.atmosphere;
            this.luminosity = src.luminosity;
            this.fadeIn = src.fadeIn;
            this.fadeOut = src.fadeOut;
            this.yaw = src.yaw;
            this.pitch = src.pitch;
            this.roll = src.roll;
            this.angle = src.angle;
            this.stretchX = src.stretchX;
            this.stretchY = src.stretchY;
            this.stretchZ = src.stretchZ;
            this.pivotX = src.pivotX;
            this.pivotY = src.pivotY;
            this.pivotZ = src.pivotZ;
            this.visibleFirstPerson = src.visibleFirstPerson;
            this.seeThrough = src.seeThrough;
            this.cameraDelay = src.cameraDelay;
            this.vanillaGrid = src.vanillaGrid;
            this.animPreset = src.animPreset;
            this.animSpeed = src.animSpeed;
            this.animAmount = src.animAmount;
            this.color2 = src.color2;
            this.enabled = src.enabled;
            this.keyframes = src.keyframes;
            this.keyframeLoop = src.keyframeLoop;
            this.unloadWithChunk = src.unloadWithChunk;
            this.ignoreFog = src.ignoreFog;
            this.playerToggleable = src.playerToggleable;
            this.infrared = src.infrared;
        }

        public Builder id(final String v) { this.id = v; return this; }
        public Builder dimension(final String v) { this.dimension = v; return this; }
        public Builder group(final String v) { this.group = v; return this; }
        public Builder anchorType(final LightAnchorType v) { this.anchorType = v; return this; }
        public Builder pos(final double x, final double y, final double z) { this.x = x; this.y = y; this.z = z; return this; }
        public Builder shipId(final long v) { this.shipId = v; return this; }
        public Builder target(final String v) { this.target = v; return this; }
        public Builder offset(final double x, final double y, final double z) { this.offsetX = x; this.offsetY = y; this.offsetZ = z; return this; }
        public Builder shape(final LightShape v) { this.shape = v; return this; }
        public Builder color(final String v) { this.color = v; return this; }
        public Builder radius(final float v) { this.radius = v; return this; }
        public Builder distance(final float v) { this.distance = v; return this; }
        public Builder intensity(final float v) { this.intensity = v; return this; }
        public Builder atmosphere(final float v) { this.atmosphere = v; return this; }
        public Builder luminosity(final float v) { this.luminosity = v; return this; }
        public Builder fade(final int in, final int out) { this.fadeIn = in; this.fadeOut = out; return this; }
        public Builder fadeIn(final int in) { this.fadeIn = in; return this; }
        public Builder fadeOut(final int out) { this.fadeOut = out; return this; }
        public Builder rotation(final float yaw, final float pitch, final float roll) { this.yaw = yaw; this.pitch = pitch; this.roll = roll; return this; }
        public Builder yaw(final float v) { this.yaw = v; return this; }
        public Builder pitch(final float v) { this.pitch = v; return this; }
        public Builder roll(final float v) { this.roll = v; return this; }
        public Builder angle(final float v) { this.angle = v; return this; }
        public Builder stretch(final float x, final float y, final float z) { this.stretchX = x; this.stretchY = y; this.stretchZ = z; return this; }
        public Builder pivot(final float x, final float y, final float z) { this.pivotX = x; this.pivotY = y; this.pivotZ = z; return this; }
        public Builder visibleFirstPerson(final boolean v) { this.visibleFirstPerson = v; return this; }
        public Builder seeThrough(final boolean v) { this.seeThrough = v; return this; }
        public Builder cameraDelay(final float v) { this.cameraDelay = v; return this; }
        public Builder vanillaGrid(final boolean v) { this.vanillaGrid = v; return this; }
        public Builder animPreset(final String v) { this.animPreset = v; return this; }
        public Builder animSpeed(final float v) { this.animSpeed = v; return this; }
        public Builder animAmount(final float v) { this.animAmount = v; return this; }
        public Builder color2(final String v) { this.color2 = v; return this; }
        public Builder enabled(final boolean v) { this.enabled = v; return this; }
        public Builder keyframes(final List<LightKeyframe> v) { this.keyframes = v == null ? List.of() : v; return this; }
        public Builder keyframeLoop(final boolean v) { this.keyframeLoop = v; return this; }
        public Builder unloadWithChunk(final boolean v) { this.unloadWithChunk = v; return this; }
        public Builder ignoreFog(final boolean v) { this.ignoreFog = v; return this; }
        public Builder playerToggleable(final boolean v) { this.playerToggleable = v; return this; }
        public Builder infrared(final boolean v) { this.infrared = v; return this; }

        /** Applies a keyframe's spatial &amp; visual parameters onto this builder (for in-editor keyframe editing). */
        public Builder applyKeyframe(final LightKeyframe kf) {
            if (kf == null) {
                return this;
            }
            this.x = kf.x();
            this.y = kf.y();
            this.z = kf.z();
            this.yaw = kf.yaw();
            this.pitch = kf.pitch();
            this.roll = kf.roll();
            this.color = kf.color();
            this.radius = kf.radius();
            this.distance = kf.distance();
            this.intensity = kf.intensity();
            this.atmosphere = kf.atmosphere();
            this.luminosity = kf.luminosity();
            this.stretchX = kf.stretchX();
            this.stretchY = kf.stretchY();
            this.stretchZ = kf.stretchZ();
            this.angle = kf.angle();
            return this;
        }

        /** Applies official CustomLights 1.0.5+ starting defaults for {@code presetShape}. */
        public Builder applyShapePreset(final LightShape presetShape) {
            final LightShape s = presetShape == null ? LightShape.SPHERE : presetShape;
            this.shape = s;
            this.radius = s.defaultRadius();
            this.distance = s.defaultDistance();
            this.intensity = s.defaultIntensity();
            this.atmosphere = s.defaultAtmosphere();
            this.angle = s.defaultAngle();
            this.seeThrough = s.defaultSeeThrough();
            if (!s.defaultColor().isEmpty()) {
                this.color = s.defaultColor();
            }
            return this;
        }

        public LightData build() {
            return new LightData(
                    this.id, this.dimension, this.group, this.anchorType,
                    this.x, this.y, this.z, this.shipId, this.target,
                    this.offsetX, this.offsetY, this.offsetZ,
                    this.shape, this.color, this.radius, this.distance,
                    this.intensity, this.atmosphere, this.luminosity,
                    this.fadeIn, this.fadeOut, this.yaw, this.pitch, this.roll,
                    this.angle, this.stretchX, this.stretchY, this.stretchZ,
                    this.pivotX, this.pivotY, this.pivotZ,
                    this.visibleFirstPerson, this.seeThrough, this.cameraDelay,
                    this.vanillaGrid, this.animPreset, this.animSpeed,
                    this.animAmount, this.color2, this.enabled,
                    this.keyframes, this.keyframeLoop,
                    this.unloadWithChunk, this.ignoreFog,
                    this.playerToggleable, this.infrared
            ).sanitized();
        }
    }
}
