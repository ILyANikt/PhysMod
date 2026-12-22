package com.physmod.postfx.model;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.FriendlyByteBuf;
import org.jetbrains.annotations.Nullable;

/**
 * Immutable configuration for a placeable 3D world-space volumetric fog, dust, and light-shaft
 * emitter block ({@code frontmine:fog_emitter}).
 *
 * <p>Dedicated-server safe (zero client imports). All constructors, NBT decoders, and network
 * decoders strictly sanitize NaN/Inf and out-of-range values.</p>
 */
public record FogEmitterConfig(
        boolean enabled,
        int shape,
        float sizeX,
        float sizeY,
        float sizeZ,
        float offsetX,
        float offsetY,
        float offsetZ,
        float yawDeg,
        float pitchDeg,
        int color,
        float density,
        float edgeSoftness,
        float groundHug,
        float lightScatter,
        float noiseSpeed,
        boolean dustEnabled,
        float dustDensity,
        int dustFadeInTicks,
        int dustFadeOutTicks,
        float dustSpeed
) {
    public static final int SHAPE_BOX = 0;
    public static final int SHAPE_ELLIPSOID = 1;
    public static final int SHAPE_CYLINDER = 2;
    public static final int SHAPE_LIGHT_SHAFT = 3;
    public static final int SHAPE_COUNT = 4;

    public static final float MIN_SIZE = 0.5f;
    public static final float MAX_SIZE = 64.0f;
    public static final float MIN_OFFSET = -32.0f;
    public static final float MAX_OFFSET = 32.0f;
    public static final float MIN_YAW = -180.0f;
    public static final float MAX_YAW = 180.0f;
    public static final float MIN_PITCH = -90.0f;
    public static final float MAX_PITCH = 90.0f;
    public static final float MIN_EDGE_SOFTNESS = 0.05f;
    public static final float MAX_NOISE_SPEED = 2.0f;
    public static final int MIN_DUST_FADE_TICKS = 2;
    public static final int MAX_DUST_FADE_TICKS = 100;

    /** Default configuration: immediately visible low creeping floor mist out of the box. */
    public static final FogEmitterConfig DEFAULT = new FogEmitterConfig(
            true,
            SHAPE_BOX,
            10.0f, 2.0f, 10.0f,
            0.0f, 1.0f, 0.0f,
            0.0f, 0.0f,
            0xB8C8D8,
            0.55f,
            0.45f,
            0.50f,
            0.75f,
            0.35f,
            true,
            0.45f,
            20,
            25,
            0.25f
    );

    // ------------------------------------------------------------------
    // 5 Built-in One-Click Creative Presets
    // ------------------------------------------------------------------

    /** Creeping 1-block floor mist visible from both outside and inside. */
    public static final FogEmitterConfig PRESET_FLOOR_MIST = new FogEmitterConfig(
            true,
            SHAPE_BOX,
            14.0f, 1.3f, 14.0f,
            0.0f, 0.65f, 0.0f,
            0.0f, 0.0f,
            0xC6D6E2,
            0.65f,
            0.45f,
            0.85f,
            0.75f,
            0.35f,
            true,
            0.25f,
            20,
            25,
            0.20f
    );

    /** Soft interior room haze with strong light scattering and floating dust. */
    public static final FogEmitterConfig PRESET_ROOM_HAZE = new FogEmitterConfig(
            true,
            SHAPE_BOX,
            16.0f, 6.0f, 16.0f,
            0.0f, 3.0f, 0.0f,
            0.0f, 0.0f,
            0xB8C8D8,
            0.35f,
            0.50f,
            0.20f,
            0.85f,
            0.30f,
            true,
            0.55f,
            22,
            28,
            0.22f
    );

    /** Crisp angled volumetric sunbeam / skylight shaft with dancing dust motes. */
    public static final FogEmitterConfig PRESET_LIGHT_SHAFT = new FogEmitterConfig(
            true,
            SHAPE_LIGHT_SHAFT,
            2.6f, 12.0f, 2.6f,
            0.0f, 6.0f, 0.0f,
            0.0f, 22.0f,
            0xFFF2D6,
            0.72f,
            0.55f,
            0.15f,
            0.50f,
            0.25f,
            true,
            0.70f,
            18,
            24,
            0.28f
    );

    /** Vertical dusty ventilation column with brisk drifting dust. */
    public static final FogEmitterConfig PRESET_DUSTY_VENT = new FogEmitterConfig(
            true,
            SHAPE_CYLINDER,
            3.5f, 8.0f, 3.5f,
            0.0f, 4.0f, 0.0f,
            0.0f, 0.0f,
            0xC8D0D6,
            0.45f,
            0.50f,
            0.10f,
            0.70f,
            0.55f,
            true,
            0.80f,
            12,
            18,
            0.55f
    );

    /** Swirling green toxic gas cloud with ground-hugging density. */
    public static final FogEmitterConfig PRESET_TOXIC_CLOUD = new FogEmitterConfig(
            true,
            SHAPE_ELLIPSOID,
            10.0f, 4.0f, 10.0f,
            0.0f, 2.0f, 0.0f,
            0.0f, 0.0f,
            0x58B848,
            0.70f,
            0.55f,
            0.60f,
            0.65f,
            0.45f,
            true,
            0.40f,
            20,
            28,
            0.30f
    );

    public FogEmitterConfig sanitized() {
        return new FogEmitterConfig(
                this.enabled,
                clampInt(this.shape, SHAPE_BOX, SHAPE_LIGHT_SHAFT),
                clamp(this.sizeX, MIN_SIZE, MAX_SIZE),
                clamp(this.sizeY, MIN_SIZE, MAX_SIZE),
                clamp(this.sizeZ, MIN_SIZE, MAX_SIZE),
                clamp(this.offsetX, MIN_OFFSET, MAX_OFFSET),
                clamp(this.offsetY, MIN_OFFSET, MAX_OFFSET),
                clamp(this.offsetZ, MIN_OFFSET, MAX_OFFSET),
                clamp(this.yawDeg, MIN_YAW, MAX_YAW),
                clamp(this.pitchDeg, MIN_PITCH, MAX_PITCH),
                this.color & 0xFFFFFF,
                clamp(this.density, 0.0f, 1.0f),
                clamp(this.edgeSoftness, MIN_EDGE_SOFTNESS, 1.0f),
                clamp(this.groundHug, 0.0f, 1.0f),
                clamp(this.lightScatter, 0.0f, 1.0f),
                clamp(this.noiseSpeed, 0.0f, MAX_NOISE_SPEED),
                this.dustEnabled,
                clamp(this.dustDensity, 0.0f, 1.0f),
                clampInt(this.dustFadeInTicks, MIN_DUST_FADE_TICKS, MAX_DUST_FADE_TICKS),
                clampInt(this.dustFadeOutTicks, MIN_DUST_FADE_TICKS, MAX_DUST_FADE_TICKS),
                clamp(this.dustSpeed, 0.0f, 1.0f)
        );
    }

    /** Half-diagonal bounding sphere radius of this volume in blocks. */
    public float boundingRadius() {
        final float hx = this.sizeX * 0.5f;
        final float hy = this.sizeY * 0.5f;
        final float hz = this.sizeZ * 0.5f;
        return (float) Math.sqrt(hx * hx + hy * hy + hz * hz);
    }

    /** True if this emitter contributes visible volumetric fog/shaft radiance. */
    public boolean hasVisibleVolume() {
        return this.enabled && this.density > 0.002f;
    }

    /** True if this emitter should spawn floating 3D dust motes. */
    public boolean hasVisibleDust() {
        return this.enabled && this.dustEnabled && this.dustDensity > 0.005f;
    }

    public static String shapeLangKey(final int shape) {
        return switch (shape) {
            case SHAPE_ELLIPSOID -> "gui.frontmine.fog_emitter.shape.ellipsoid";
            case SHAPE_CYLINDER -> "gui.frontmine.fog_emitter.shape.cylinder";
            case SHAPE_LIGHT_SHAFT -> "gui.frontmine.fog_emitter.shape.light_shaft";
            default -> "gui.frontmine.fog_emitter.shape.box";
        };
    }

    @Nullable
    public static FogEmitterConfig byPresetId(@Nullable final String id) {
        if (id == null) {
            return null;
        }
        return switch (id) {
            case "floor_mist" -> PRESET_FLOOR_MIST;
            case "room_haze" -> PRESET_ROOM_HAZE;
            case "light_shaft" -> PRESET_LIGHT_SHAFT;
            case "dusty_vent" -> PRESET_DUSTY_VENT;
            case "toxic_cloud" -> PRESET_TOXIC_CLOUD;
            default -> null;
        };
    }

    public static Builder builder() {
        return new Builder(DEFAULT);
    }

    public Builder toBuilder() {
        return new Builder(this);
    }

    // ------------------------------------------------------------------
    // NBT Serialization (backward-compatible defaults for missing tags)
    // ------------------------------------------------------------------

    public CompoundTag toTag() {
        final FogEmitterConfig s = sanitized();
        final CompoundTag t = new CompoundTag();
        t.putBoolean("Enabled", s.enabled);
        t.putInt("Shape", s.shape);
        t.putFloat("SizeX", s.sizeX);
        t.putFloat("SizeY", s.sizeY);
        t.putFloat("SizeZ", s.sizeZ);
        t.putFloat("OffsetX", s.offsetX);
        t.putFloat("OffsetY", s.offsetY);
        t.putFloat("OffsetZ", s.offsetZ);
        t.putFloat("Yaw", s.yawDeg);
        t.putFloat("Pitch", s.pitchDeg);
        t.putInt("Color", s.color);
        t.putFloat("Density", s.density);
        t.putFloat("EdgeSoft", s.edgeSoftness);
        t.putFloat("GroundHug", s.groundHug);
        t.putFloat("LightScatter", s.lightScatter);
        t.putFloat("NoiseSpeed", s.noiseSpeed);
        t.putBoolean("DustEnabled", s.dustEnabled);
        t.putFloat("DustDensity", s.dustDensity);
        t.putInt("DustFadeIn", s.dustFadeInTicks);
        t.putInt("DustFadeOut", s.dustFadeOutTicks);
        t.putFloat("DustSpeed", s.dustSpeed);
        return t;
    }

    public static FogEmitterConfig fromTag(@Nullable final CompoundTag t) {
        if (t == null || t.isEmpty()) {
            return DEFAULT;
        }
        return new FogEmitterConfig(
                t.contains("Enabled") ? t.getBoolean("Enabled") : DEFAULT.enabled,
                t.contains("Shape") ? t.getInt("Shape") : DEFAULT.shape,
                t.contains("SizeX") ? t.getFloat("SizeX") : DEFAULT.sizeX,
                t.contains("SizeY") ? t.getFloat("SizeY") : DEFAULT.sizeY,
                t.contains("SizeZ") ? t.getFloat("SizeZ") : DEFAULT.sizeZ,
                t.contains("OffsetX") ? t.getFloat("OffsetX") : DEFAULT.offsetX,
                t.contains("OffsetY") ? t.getFloat("OffsetY") : DEFAULT.offsetY,
                t.contains("OffsetZ") ? t.getFloat("OffsetZ") : DEFAULT.offsetZ,
                t.contains("Yaw") ? t.getFloat("Yaw") : DEFAULT.yawDeg,
                t.contains("Pitch") ? t.getFloat("Pitch") : DEFAULT.pitchDeg,
                t.contains("Color") ? t.getInt("Color") : DEFAULT.color,
                t.contains("Density") ? t.getFloat("Density") : DEFAULT.density,
                t.contains("EdgeSoft") ? t.getFloat("EdgeSoft") : DEFAULT.edgeSoftness,
                t.contains("GroundHug") ? t.getFloat("GroundHug") : DEFAULT.groundHug,
                t.contains("LightScatter") ? t.getFloat("LightScatter") : DEFAULT.lightScatter,
                t.contains("NoiseSpeed") ? t.getFloat("NoiseSpeed") : DEFAULT.noiseSpeed,
                t.contains("DustEnabled") ? t.getBoolean("DustEnabled") : DEFAULT.dustEnabled,
                t.contains("DustDensity") ? t.getFloat("DustDensity") : DEFAULT.dustDensity,
                t.contains("DustFadeIn") ? t.getInt("DustFadeIn") : DEFAULT.dustFadeInTicks,
                t.contains("DustFadeOut") ? t.getInt("DustFadeOut") : DEFAULT.dustFadeOutTicks,
                t.contains("DustSpeed") ? t.getFloat("DustSpeed") : DEFAULT.dustSpeed
        ).sanitized();
    }

    // ------------------------------------------------------------------
    // Network Serialization
    // ------------------------------------------------------------------

    public void toBuf(final FriendlyByteBuf buf) {
        final FogEmitterConfig s = sanitized();
        buf.writeBoolean(s.enabled);
        buf.writeByte(s.shape);
        buf.writeFloat(s.sizeX);
        buf.writeFloat(s.sizeY);
        buf.writeFloat(s.sizeZ);
        buf.writeFloat(s.offsetX);
        buf.writeFloat(s.offsetY);
        buf.writeFloat(s.offsetZ);
        buf.writeFloat(s.yawDeg);
        buf.writeFloat(s.pitchDeg);
        buf.writeInt(s.color);
        buf.writeFloat(s.density);
        buf.writeFloat(s.edgeSoftness);
        buf.writeFloat(s.groundHug);
        buf.writeFloat(s.lightScatter);
        buf.writeFloat(s.noiseSpeed);
        buf.writeBoolean(s.dustEnabled);
        buf.writeFloat(s.dustDensity);
        buf.writeVarInt(s.dustFadeInTicks);
        buf.writeVarInt(s.dustFadeOutTicks);
        buf.writeFloat(s.dustSpeed);
    }

    public static FogEmitterConfig fromBuf(final FriendlyByteBuf buf) {
        final boolean enabled = buf.readBoolean();
        final int shape = buf.readByte();
        final float sizeX = buf.readFloat();
        final float sizeY = buf.readFloat();
        final float sizeZ = buf.readFloat();
        final float offsetX = buf.readFloat();
        final float offsetY = buf.readFloat();
        final float offsetZ = buf.readFloat();
        final float yawDeg = buf.readFloat();
        final float pitchDeg = buf.readFloat();
        final int color = buf.readInt();
        final float density = buf.readFloat();
        final float edgeSoftness = buf.readFloat();
        final float groundHug = buf.readFloat();
        final float lightScatter = buf.readFloat();
        final float noiseSpeed = buf.readFloat();
        final boolean dustEnabled = buf.readBoolean();
        final float dustDensity = buf.readFloat();
        final int dustFadeInTicks = buf.readVarInt();
        final int dustFadeOutTicks = buf.readVarInt();
        final float dustSpeed = buf.readFloat();
        return new FogEmitterConfig(
                enabled, shape,
                sizeX, sizeY, sizeZ,
                offsetX, offsetY, offsetZ,
                yawDeg, pitchDeg,
                color, density, edgeSoftness, groundHug, lightScatter, noiseSpeed,
                dustEnabled, dustDensity, dustFadeInTicks, dustFadeOutTicks, dustSpeed
        ).sanitized();
    }

    private static float clamp(final float v, final float lo, final float hi) {
        if (!Float.isFinite(v)) {
            return lo;
        }
        return Math.max(lo, Math.min(hi, v));
    }

    private static int clampInt(final int v, final int lo, final int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    public static final class Builder {
        private boolean enabled;
        private int shape;
        private float sizeX, sizeY, sizeZ;
        private float offsetX, offsetY, offsetZ;
        private float yawDeg, pitchDeg;
        private int color;
        private float density;
        private float edgeSoftness;
        private float groundHug;
        private float lightScatter;
        private float noiseSpeed;
        private boolean dustEnabled;
        private float dustDensity;
        private int dustFadeInTicks;
        private int dustFadeOutTicks;
        private float dustSpeed;

        private Builder(final FogEmitterConfig base) {
            final FogEmitterConfig b = base != null ? base : DEFAULT;
            this.enabled = b.enabled;
            this.shape = b.shape;
            this.sizeX = b.sizeX;
            this.sizeY = b.sizeY;
            this.sizeZ = b.sizeZ;
            this.offsetX = b.offsetX;
            this.offsetY = b.offsetY;
            this.offsetZ = b.offsetZ;
            this.yawDeg = b.yawDeg;
            this.pitchDeg = b.pitchDeg;
            this.color = b.color;
            this.density = b.density;
            this.edgeSoftness = b.edgeSoftness;
            this.groundHug = b.groundHug;
            this.lightScatter = b.lightScatter;
            this.noiseSpeed = b.noiseSpeed;
            this.dustEnabled = b.dustEnabled;
            this.dustDensity = b.dustDensity;
            this.dustFadeInTicks = b.dustFadeInTicks;
            this.dustFadeOutTicks = b.dustFadeOutTicks;
            this.dustSpeed = b.dustSpeed;
        }

        public Builder enabled(final boolean v) { this.enabled = v; return this; }
        public Builder shape(final int v) { this.shape = v; return this; }
        public Builder sizeX(final float v) { this.sizeX = v; return this; }
        public Builder sizeY(final float v) { this.sizeY = v; return this; }
        public Builder sizeZ(final float v) { this.sizeZ = v; return this; }
        public Builder offsetX(final float v) { this.offsetX = v; return this; }
        public Builder offsetY(final float v) { this.offsetY = v; return this; }
        public Builder offsetZ(final float v) { this.offsetZ = v; return this; }
        public Builder yawDeg(final float v) { this.yawDeg = v; return this; }
        public Builder pitchDeg(final float v) { this.pitchDeg = v; return this; }
        public Builder color(final int rgb) { this.color = rgb & 0xFFFFFF; return this; }
        public Builder density(final float v) { this.density = v; return this; }
        public Builder edgeSoftness(final float v) { this.edgeSoftness = v; return this; }
        public Builder groundHug(final float v) { this.groundHug = v; return this; }
        public Builder lightScatter(final float v) { this.lightScatter = v; return this; }
        public Builder noiseSpeed(final float v) { this.noiseSpeed = v; return this; }
        public Builder dustEnabled(final boolean v) { this.dustEnabled = v; return this; }
        public Builder dustDensity(final float v) { this.dustDensity = v; return this; }
        public Builder dustFadeInTicks(final int v) { this.dustFadeInTicks = v; return this; }
        public Builder dustFadeOutTicks(final int v) { this.dustFadeOutTicks = v; return this; }
        public Builder dustSpeed(final float v) { this.dustSpeed = v; return this; }

        public FogEmitterConfig build() {
            return new FogEmitterConfig(
                    this.enabled, this.shape,
                    this.sizeX, this.sizeY, this.sizeZ,
                    this.offsetX, this.offsetY, this.offsetZ,
                    this.yawDeg, this.pitchDeg,
                    this.color, this.density, this.edgeSoftness, this.groundHug,
                    this.lightScatter, this.noiseSpeed,
                    this.dustEnabled, this.dustDensity,
                    this.dustFadeInTicks, this.dustFadeOutTicks, this.dustSpeed
            ).sanitized();
        }
    }
}
