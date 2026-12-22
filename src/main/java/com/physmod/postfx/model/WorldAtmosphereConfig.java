package com.physmod.postfx.model;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.FriendlyByteBuf;
import org.jetbrains.annotations.Nullable;

import java.util.List;

/**
 * Immutable per-zone / per-player / per-dimension world atmosphere configuration: volumetric
 * distance fog, sky zenith/horizon tint, custom equirectangular skybox dome, 3D ambient world
 * particles, zone-scoped raymarched volumetric local fog / light shafts / 3D dust motes / light
 * scattering, and realistic astronomical night sky mode (catalog stars, Milky Way, DSOs, NASA
 * SDO Sun, and 3D sphere-shaded LRO/LOLA Moon).
 *
 * <p>Dedicated-server safe (zero client imports). All setters and decoders sanitize NaN/Inf,
 * out-of-range values, and asset/particle IDs strictly.
 */
public record WorldAtmosphereConfig(
        boolean fogEnabled,
        int fogColor,
        float fogNear,
        float fogFar,
        float fogDensity,
        int fogShape, // 0 = SPHERE, 1 = CYLINDER
        boolean skyTintEnabled,
        int skyZenithColor,
        int skyHorizonColor,
        String skyboxId,
        float skyboxOpacity,
        float skyboxRotationSpeed,
        int skyboxTint,
        boolean particlesEnabled,
        String particleId,
        int particleCount,
        float particleRadius,
        float particleVx,
        float particleVy,
        float particleVz,
        float particleSpread,
        boolean volEnabled,
        int volColor,
        float volDensity,
        float volHeightFalloff,
        float volShaftStrength,
        float volDustStrength,
        float volLightScatter,
        boolean astroEnabled,
        float astroLatitude,
        float astroBortle,
        float astroStarBrightness,
        float astroMilkyWay,
        float astroDsoBrightness,
        float astroMoonScale,
        float astroSunScale,
        float astroSeasonDeg,
        float astroTwinkle,
        float astroMoonDayVisibility,
        float astroMoonGlareFadeDeg,
        boolean astroHaloEnabled,
        boolean astroLibration,
        boolean astroMoonSynodic
) {
    public static final int FOG_SHAPE_SPHERE = 0;
    public static final int FOG_SHAPE_CYLINDER = 1;

    public static final int MAX_ID_LEN = 96;
    public static final float MIN_FOG_NEAR = 0.0f;
    public static final float MAX_FOG_NEAR = 512.0f;
    public static final float MIN_FOG_FAR = 2.0f;
    public static final float MAX_FOG_FAR = 1024.0f;
    public static final float MAX_ROTATION_SPEED = 10.0f;
    public static final int MIN_PARTICLE_COUNT = 0;
    public static final int MAX_PARTICLE_COUNT = 80;
    public static final float MIN_PARTICLE_RADIUS = 1.0f;
    public static final float MAX_PARTICLE_RADIUS = 64.0f;
    public static final float MAX_PARTICLE_VEL = 2.0f;
    public static final float MAX_PARTICLE_SPREAD = 1.0f;

    public static final int DEFAULT_VOL_COLOR = 0xB8C8D8;
    public static final float DEFAULT_VOL_DENSITY = 0.40f;
    public static final float DEFAULT_VOL_HEIGHT_FALLOFF = 0.25f;
    public static final float DEFAULT_VOL_SHAFT_STRENGTH = 0.45f;
    public static final float DEFAULT_VOL_DUST_STRENGTH = 0.50f;
    public static final float DEFAULT_VOL_LIGHT_SCATTER = 0.65f;

    public static final float MIN_ASTRO_LATITUDE = -90.0f;
    public static final float MAX_ASTRO_LATITUDE = 90.0f;
    public static final float DEFAULT_ASTRO_LATITUDE = 55.0f;
    public static final float MIN_ASTRO_BORTLE = 1.0f;
    public static final float MAX_ASTRO_BORTLE = 9.0f;
    public static final float DEFAULT_ASTRO_BORTLE = 1.5f;
    public static final float MIN_ASTRO_STAR_BRIGHTNESS = 0.0f;
    public static final float MAX_ASTRO_STAR_BRIGHTNESS = 2.5f;
    public static final float DEFAULT_ASTRO_STAR_BRIGHTNESS = 1.15f;
    public static final float MIN_ASTRO_MILKY_WAY = 0.0f;
    public static final float MAX_ASTRO_MILKY_WAY = 1.5f;
    public static final float DEFAULT_ASTRO_MILKY_WAY = 0.75f;
    public static final float MIN_ASTRO_DSO_BRIGHTNESS = 0.0f;
    public static final float MAX_ASTRO_DSO_BRIGHTNESS = 2.0f;
    public static final float DEFAULT_ASTRO_DSO_BRIGHTNESS = 0.90f;
    public static final float MIN_ASTRO_MOON_SCALE = 1.0f;
    public static final float MAX_ASTRO_MOON_SCALE = 15.0f;
    /**
     * Visual lunar disc scale over the TRUE angular radius 0.259° (~0.518° full diameter at 1×).
     * Default 3.9× -> ~2.02° full diameter, matching the Sun's default ~2.03° so the Sun:Moon
     * apparent ratio ≈1:1 — the REAL ratio for an Earth observer (both ~0.5°, which is why
     * total solar eclipses work). Range 1.0× (~0.52°, true) .. 15.0× (~7.8°).
     */
    public static final float DEFAULT_ASTRO_MOON_SCALE = 3.9f;
    /** Legacy lunar default (1.25× ≈0.65°) migrated up to {@link #DEFAULT_ASTRO_MOON_SCALE}. */
    public static final float LEGACY_ASTRO_MOON_SCALE = 1.25f;
    public static final float MIN_ASTRO_SUN_SCALE = 1.0f;
    public static final float MAX_ASTRO_SUN_SCALE = 15.0f;
    /**
     * Visual solar disc scale over the TRUE angular radius 0.2665° (~0.533° full diameter at 1×).
     * Default 3.8× -> ~2.0° full diameter (~27 px at 1080p/FOV70): a clearly visible disc without
     * zoom, between physical sims (0.53°) and stylized shader packs (4-8°). Glare/bloom makes the
     * apparent size exceed the geometric disc (irradiation illusion). Range 1.0× (~0.53°, true)
     * .. 15.0× (~8° full diameter).
     */
    public static final float DEFAULT_ASTRO_SUN_SCALE = 3.8f;
    /**
     * Legacy defaults persisted by earlier builds (1.2× micro-dot; 12× oversized interim default).
     * {@link #fromTag} migrates the stored legacy default {@code == 1.2} or equal to the interim 12.0 default
     * to {@link #DEFAULT_ASTRO_SUN_SCALE}; other user-custom values are preserved untouched.
     * See {@link #readSunScaleMigrated}.
     */
    public static final float LEGACY_ASTRO_SUN_SCALE = 1.2f;
    public static final float LEGACY_INTERIM_ASTRO_SUN_SCALE = 12.0f;
    public static final float MIN_ASTRO_SEASON_DEG = 0.0f;
    public static final float MAX_ASTRO_SEASON_DEG = 360.0f;
    public static final float DEFAULT_ASTRO_SEASON_DEG = 15.0f;
    public static final float MIN_ASTRO_TWINKLE = 0.0f;
    public static final float MAX_ASTRO_TWINKLE = 1.0f;
    public static final float DEFAULT_ASTRO_TWINKLE = 0.25f;
    public static final float MIN_ASTRO_MOON_DAY_VISIBILITY = 0.0f;
    public static final float MAX_ASTRO_MOON_DAY_VISIBILITY = 1.0f;
    public static final float DEFAULT_ASTRO_MOON_DAY_VISIBILITY = 0.58f;
    public static final float MIN_ASTRO_MOON_GLARE_FADE_DEG = 0.0f;
    public static final float MAX_ASTRO_MOON_GLARE_FADE_DEG = 60.0f;
    public static final float DEFAULT_ASTRO_MOON_GLARE_FADE_DEG = 25.0f;
    public static final boolean DEFAULT_ASTRO_HALO_ENABLED = false;
    public static final boolean DEFAULT_ASTRO_LIBRATION = true;
    /**
     * Default FALSE: the Moon follows vanilla's 8-MC-day lunar month ({@code getMoonPhase() = day % 8},
     * 0 = Full) so the visual phase matches True Darkness night lighting. TRUE switches to the
     * realistic 29.53-day simulated synodic cycle (desyncs from True Darkness / vanilla).
     */
    public static final boolean DEFAULT_ASTRO_MOON_SYNODIC = false;

    public static final String DEFAULT_PARTICLE_ID = "minecraft:ash";

    /**
     * Built-in equirectangular PNG skyboxes ({@code builtin:*}) and real-time GLSL procedural
     * skyboxes ({@code procedural:*}, including city skylines, underground complex, cave, and
     * dynamic time-of-day sky with moving Sun &amp; Moon).
     */
    public static final List<String> BUILTIN_SKYBOX_IDS = List.of(
            "builtin:starry_nebula",
            "builtin:stormy_overcast",
            "builtin:blood_moon",
            "builtin:desert_sunset",
            "builtin:abyss_void",
            "procedural:city_night",
            "procedural:city_postapoc",
            "procedural:city_day_smog",
            "procedural:underground_complex",
            "procedural:deep_cave",
            "procedural:dynamic_sky"
    );

    public static final WorldAtmosphereConfig NONE = new WorldAtmosphereConfig(
            false,
            0x8899AA,
            8.0f,
            96.0f,
            0.85f,
            FOG_SHAPE_SPHERE,
            false,
            0x1A2444,
            0x556688,
            "",
            1.0f,
            0.0f,
            0xFFFFFF,
            false,
            DEFAULT_PARTICLE_ID,
            6,
            16.0f,
            0.0f,
            0.0f,
            0.0f,
            0.04f,
            false,
            DEFAULT_VOL_COLOR,
            DEFAULT_VOL_DENSITY,
            DEFAULT_VOL_HEIGHT_FALLOFF,
            DEFAULT_VOL_SHAFT_STRENGTH,
            DEFAULT_VOL_DUST_STRENGTH,
            DEFAULT_VOL_LIGHT_SCATTER,
            false,
            DEFAULT_ASTRO_LATITUDE,
            DEFAULT_ASTRO_BORTLE,
            DEFAULT_ASTRO_STAR_BRIGHTNESS,
            DEFAULT_ASTRO_MILKY_WAY,
            DEFAULT_ASTRO_DSO_BRIGHTNESS,
            DEFAULT_ASTRO_MOON_SCALE,
            DEFAULT_ASTRO_SUN_SCALE,
            DEFAULT_ASTRO_SEASON_DEG,
            DEFAULT_ASTRO_TWINKLE,
            DEFAULT_ASTRO_MOON_DAY_VISIBILITY,
            DEFAULT_ASTRO_MOON_GLARE_FADE_DEG,
            DEFAULT_ASTRO_HALO_ENABLED,
            DEFAULT_ASTRO_LIBRATION,
            DEFAULT_ASTRO_MOON_SYNODIC
    );

    public WorldAtmosphereConfig {
        skyboxId = skyboxId == null ? "" : skyboxId;
        particleId = particleId == null || particleId.isBlank() ? DEFAULT_PARTICLE_ID : particleId;
    }

    /** Backward-compatible 21-argument constructor (defaults volumetric &amp; astronomical sky to disabled). */
    public WorldAtmosphereConfig(
            final boolean fogEnabled,
            final int fogColor,
            final float fogNear,
            final float fogFar,
            final float fogDensity,
            final int fogShape,
            final boolean skyTintEnabled,
            final int skyZenithColor,
            final int skyHorizonColor,
            final String skyboxId,
            final float skyboxOpacity,
            final float skyboxRotationSpeed,
            final int skyboxTint,
            final boolean particlesEnabled,
            final String particleId,
            final int particleCount,
            final float particleRadius,
            final float particleVx,
            final float particleVy,
            final float particleVz,
            final float particleSpread
    ) {
        this(
                fogEnabled, fogColor, fogNear, fogFar, fogDensity, fogShape,
                skyTintEnabled, skyZenithColor, skyHorizonColor,
                skyboxId, skyboxOpacity, skyboxRotationSpeed, skyboxTint,
                particlesEnabled, particleId, particleCount, particleRadius,
                particleVx, particleVy, particleVz, particleSpread,
                false, DEFAULT_VOL_COLOR, DEFAULT_VOL_DENSITY, DEFAULT_VOL_HEIGHT_FALLOFF,
                DEFAULT_VOL_SHAFT_STRENGTH, DEFAULT_VOL_DUST_STRENGTH, DEFAULT_VOL_LIGHT_SCATTER,
                false, DEFAULT_ASTRO_LATITUDE, DEFAULT_ASTRO_BORTLE, DEFAULT_ASTRO_STAR_BRIGHTNESS,
                DEFAULT_ASTRO_MILKY_WAY, DEFAULT_ASTRO_DSO_BRIGHTNESS, DEFAULT_ASTRO_MOON_SCALE,
                DEFAULT_ASTRO_SUN_SCALE, DEFAULT_ASTRO_SEASON_DEG, DEFAULT_ASTRO_TWINKLE,
                DEFAULT_ASTRO_MOON_DAY_VISIBILITY, DEFAULT_ASTRO_MOON_GLARE_FADE_DEG,
                DEFAULT_ASTRO_HALO_ENABLED, DEFAULT_ASTRO_LIBRATION, DEFAULT_ASTRO_MOON_SYNODIC
        );
    }

    /** Backward-compatible 28-argument constructor (defaults astronomical sky to disabled). */
    public WorldAtmosphereConfig(
            final boolean fogEnabled,
            final int fogColor,
            final float fogNear,
            final float fogFar,
            final float fogDensity,
            final int fogShape,
            final boolean skyTintEnabled,
            final int skyZenithColor,
            final int skyHorizonColor,
            final String skyboxId,
            final float skyboxOpacity,
            final float skyboxRotationSpeed,
            final int skyboxTint,
            final boolean particlesEnabled,
            final String particleId,
            final int particleCount,
            final float particleRadius,
            final float particleVx,
            final float particleVy,
            final float particleVz,
            final float particleSpread,
            final boolean volEnabled,
            final int volColor,
            final float volDensity,
            final float volHeightFalloff,
            final float volShaftStrength,
            final float volDustStrength,
            final float volLightScatter
    ) {
        this(
                fogEnabled, fogColor, fogNear, fogFar, fogDensity, fogShape,
                skyTintEnabled, skyZenithColor, skyHorizonColor,
                skyboxId, skyboxOpacity, skyboxRotationSpeed, skyboxTint,
                particlesEnabled, particleId, particleCount, particleRadius,
                particleVx, particleVy, particleVz, particleSpread,
                volEnabled, volColor, volDensity, volHeightFalloff,
                volShaftStrength, volDustStrength, volLightScatter,
                false, DEFAULT_ASTRO_LATITUDE, DEFAULT_ASTRO_BORTLE, DEFAULT_ASTRO_STAR_BRIGHTNESS,
                DEFAULT_ASTRO_MILKY_WAY, DEFAULT_ASTRO_DSO_BRIGHTNESS, DEFAULT_ASTRO_MOON_SCALE,
                DEFAULT_ASTRO_SUN_SCALE, DEFAULT_ASTRO_SEASON_DEG, DEFAULT_ASTRO_TWINKLE,
                DEFAULT_ASTRO_MOON_DAY_VISIBILITY, DEFAULT_ASTRO_MOON_GLARE_FADE_DEG,
                DEFAULT_ASTRO_HALO_ENABLED, DEFAULT_ASTRO_LIBRATION, DEFAULT_ASTRO_MOON_SYNODIC
        );
    }

    /** True if the volumetric local fog / shafts / dust / light-scattering sub-feature is active. */
    public boolean isVolumetricActive() {
        return this.volEnabled
                && (this.volDensity > 0.002f
                || this.volShaftStrength > 0.002f
                || this.volDustStrength > 0.002f
                || this.volLightScatter > 0.002f);
    }

    /** True if any atmosphere sub-feature (fog, sky tint, skybox, ambient particles, volumetric, or astro sky) is active. */
    public boolean isActive() {
        return this.fogEnabled
                || this.skyTintEnabled
                || !this.skyboxId.isEmpty()
                || this.particlesEnabled
                || isVolumetricActive()
                || this.astroEnabled;
    }

    /**
     * Returns a copy with ALL astronomical-sky parameters reset to the built-in defaults
     * (including the enlarged {@link #DEFAULT_ASTRO_SUN_SCALE} sun disc). The {@code astroEnabled}
     * ON/OFF state and every non-astro sub-feature (fog, sky tint, skybox, particles, volumetric)
     * are preserved. Used by the VisualField GUI "Reset defaults" button; dedicated-server safe.
     */
    public WorldAtmosphereConfig withAstroDefaults() {
        return this.toBuilder()
                .astroLatitude(DEFAULT_ASTRO_LATITUDE)
                .astroBortle(DEFAULT_ASTRO_BORTLE)
                .astroStarBrightness(DEFAULT_ASTRO_STAR_BRIGHTNESS)
                .astroMilkyWay(DEFAULT_ASTRO_MILKY_WAY)
                .astroDsoBrightness(DEFAULT_ASTRO_DSO_BRIGHTNESS)
                .astroMoonScale(DEFAULT_ASTRO_MOON_SCALE)
                .astroSunScale(DEFAULT_ASTRO_SUN_SCALE)
                .astroSeasonDeg(DEFAULT_ASTRO_SEASON_DEG)
                .astroTwinkle(DEFAULT_ASTRO_TWINKLE)
                .astroMoonDayVisibility(DEFAULT_ASTRO_MOON_DAY_VISIBILITY)
                .astroMoonGlareFadeDeg(DEFAULT_ASTRO_MOON_GLARE_FADE_DEG)
                .astroHaloEnabled(DEFAULT_ASTRO_HALO_ENABLED)
                .astroLibration(DEFAULT_ASTRO_LIBRATION)
                .astroMoonSynodic(DEFAULT_ASTRO_MOON_SYNODIC)
                .build();
    }

    public WorldAtmosphereConfig sanitized() {
        final float cleanNear = clamp(this.fogNear, MIN_FOG_NEAR, MAX_FOG_NEAR);
        final float cleanFar = Math.max(cleanNear + 1.0f, clamp(this.fogFar, MIN_FOG_FAR, MAX_FOG_FAR));
        final float cleanDensity = clamp(this.fogDensity, 0.0f, 1.0f);
        final int cleanShape = this.fogShape == FOG_SHAPE_CYLINDER ? FOG_SHAPE_CYLINDER : FOG_SHAPE_SPHERE;

        final String cleanSkybox = sanitizeAssetRef(this.skyboxId);
        final String cleanParticle = sanitizeParticleRef(this.particleId);

        return new WorldAtmosphereConfig(
                this.fogEnabled,
                this.fogColor & 0xFFFFFF,
                cleanNear,
                cleanFar,
                cleanDensity,
                cleanShape,
                this.skyTintEnabled,
                this.skyZenithColor & 0xFFFFFF,
                this.skyHorizonColor & 0xFFFFFF,
                cleanSkybox,
                clamp(this.skyboxOpacity, 0.0f, 1.0f),
                clamp(this.skyboxRotationSpeed, -MAX_ROTATION_SPEED, MAX_ROTATION_SPEED),
                this.skyboxTint & 0xFFFFFF,
                this.particlesEnabled,
                cleanParticle,
                clampInt(this.particleCount, MIN_PARTICLE_COUNT, MAX_PARTICLE_COUNT),
                clamp(this.particleRadius, MIN_PARTICLE_RADIUS, MAX_PARTICLE_RADIUS),
                clamp(this.particleVx, -MAX_PARTICLE_VEL, MAX_PARTICLE_VEL),
                clamp(this.particleVy, -MAX_PARTICLE_VEL, MAX_PARTICLE_VEL),
                clamp(this.particleVz, -MAX_PARTICLE_VEL, MAX_PARTICLE_VEL),
                clamp(this.particleSpread, 0.0f, MAX_PARTICLE_SPREAD),
                this.volEnabled,
                this.volColor & 0xFFFFFF,
                clamp(this.volDensity, 0.0f, 1.0f),
                clamp(this.volHeightFalloff, 0.0f, 1.0f),
                clamp(this.volShaftStrength, 0.0f, 1.0f),
                clamp(this.volDustStrength, 0.0f, 1.0f),
                clamp(this.volLightScatter, 0.0f, 1.0f),
                this.astroEnabled,
                clampOrDefault(this.astroLatitude, MIN_ASTRO_LATITUDE, MAX_ASTRO_LATITUDE, DEFAULT_ASTRO_LATITUDE),
                clampOrDefault(this.astroBortle, MIN_ASTRO_BORTLE, MAX_ASTRO_BORTLE, DEFAULT_ASTRO_BORTLE),
                clampOrDefault(this.astroStarBrightness, MIN_ASTRO_STAR_BRIGHTNESS, MAX_ASTRO_STAR_BRIGHTNESS, DEFAULT_ASTRO_STAR_BRIGHTNESS),
                clampOrDefault(this.astroMilkyWay, MIN_ASTRO_MILKY_WAY, MAX_ASTRO_MILKY_WAY, DEFAULT_ASTRO_MILKY_WAY),
                clampOrDefault(this.astroDsoBrightness, MIN_ASTRO_DSO_BRIGHTNESS, MAX_ASTRO_DSO_BRIGHTNESS, DEFAULT_ASTRO_DSO_BRIGHTNESS),
                clampOrDefault(this.astroMoonScale, MIN_ASTRO_MOON_SCALE, MAX_ASTRO_MOON_SCALE, DEFAULT_ASTRO_MOON_SCALE),
                clampOrDefault(this.astroSunScale, MIN_ASTRO_SUN_SCALE, MAX_ASTRO_SUN_SCALE, DEFAULT_ASTRO_SUN_SCALE),
                clampOrDefault(this.astroSeasonDeg, MIN_ASTRO_SEASON_DEG, MAX_ASTRO_SEASON_DEG, DEFAULT_ASTRO_SEASON_DEG),
                clampOrDefault(this.astroTwinkle, MIN_ASTRO_TWINKLE, MAX_ASTRO_TWINKLE, DEFAULT_ASTRO_TWINKLE),
                clampOrDefault(this.astroMoonDayVisibility, MIN_ASTRO_MOON_DAY_VISIBILITY, MAX_ASTRO_MOON_DAY_VISIBILITY, DEFAULT_ASTRO_MOON_DAY_VISIBILITY),
                clampOrDefault(this.astroMoonGlareFadeDeg, MIN_ASTRO_MOON_GLARE_FADE_DEG, MAX_ASTRO_MOON_GLARE_FADE_DEG, DEFAULT_ASTRO_MOON_GLARE_FADE_DEG),
                this.astroHaloEnabled,
                this.astroLibration,
                this.astroMoonSynodic
        );
    }

    /** Smoothly interpolates between two atmosphere configs ({@code t} clamped to {@code [0, 1]}). */
    public static WorldAtmosphereConfig lerp(
            @Nullable final WorldAtmosphereConfig from,
            @Nullable final WorldAtmosphereConfig to,
            final float rawT
    ) {
        final WorldAtmosphereConfig a = from != null ? from.sanitized() : NONE;
        final WorldAtmosphereConfig b = to != null ? to.sanitized() : NONE;
        final float t = clamp(rawT, 0.0f, 1.0f);
        if (t <= 0.0005f) {
            return a;
        }
        if (t >= 0.9995f) {
            return b;
        }
        final boolean fogOn = a.fogEnabled || b.fogEnabled;
        final float aFogDens = a.fogEnabled ? a.fogDensity : 0.0f;
        final float bFogDens = b.fogEnabled ? b.fogDensity : 0.0f;
        final boolean volOn = a.volEnabled || b.volEnabled;
        final float aVolDens = a.volEnabled ? a.volDensity : 0.0f;
        final float bVolDens = b.volEnabled ? b.volDensity : 0.0f;
        final float aVolShaft = a.volEnabled ? a.volShaftStrength : 0.0f;
        final float bVolShaft = b.volEnabled ? b.volShaftStrength : 0.0f;
        final float aVolDust = a.volEnabled ? a.volDustStrength : 0.0f;
        final float bVolDust = b.volEnabled ? b.volDustStrength : 0.0f;
        final float aVolScatter = a.volEnabled ? a.volLightScatter : 0.0f;
        final float bVolScatter = b.volEnabled ? b.volLightScatter : 0.0f;

        final boolean astroOn = a.astroEnabled || b.astroEnabled;
        final float astroLat;
        final float astroBortle;
        final float astroStars;
        final float astroMw;
        final float astroDso;
        final float astroMoon;
        final float astroSun;
        final float astroSeason;
        final float astroTwinkle;
        final float astroMoonDayVis;
        final float astroMoonGlare;
        final boolean astroHalo;
        final boolean astroLib;
        final boolean astroSynodic;
        if (a.astroEnabled && b.astroEnabled) {
            astroLat = lerpFloat(a.astroLatitude, b.astroLatitude, t);
            astroBortle = lerpFloat(a.astroBortle, b.astroBortle, t);
            astroStars = lerpFloat(a.astroStarBrightness, b.astroStarBrightness, t);
            astroMw = lerpFloat(a.astroMilkyWay, b.astroMilkyWay, t);
            astroDso = lerpFloat(a.astroDsoBrightness, b.astroDsoBrightness, t);
            astroMoon = lerpFloat(a.astroMoonScale, b.astroMoonScale, t);
            astroSun = lerpFloat(a.astroSunScale, b.astroSunScale, t);
            astroSeason = lerpFloat(a.astroSeasonDeg, b.astroSeasonDeg, t);
            astroTwinkle = lerpFloat(a.astroTwinkle, b.astroTwinkle, t);
            astroMoonDayVis = lerpFloat(a.astroMoonDayVisibility, b.astroMoonDayVisibility, t);
            astroMoonGlare = lerpFloat(a.astroMoonGlareFadeDeg, b.astroMoonGlareFadeDeg, t);
            astroHalo = t < 0.5f ? a.astroHaloEnabled : b.astroHaloEnabled;
            astroLib = t < 0.5f ? a.astroLibration : b.astroLibration;
            astroSynodic = t < 0.5f ? a.astroMoonSynodic : b.astroMoonSynodic;
        } else if (b.astroEnabled) {
            astroLat = b.astroLatitude;
            astroBortle = b.astroBortle;
            astroStars = lerpFloat(0.0f, b.astroStarBrightness, t);
            astroMw = lerpFloat(0.0f, b.astroMilkyWay, t);
            astroDso = lerpFloat(0.0f, b.astroDsoBrightness, t);
            astroMoon = b.astroMoonScale;
            astroSun = b.astroSunScale;
            astroSeason = b.astroSeasonDeg;
            astroTwinkle = b.astroTwinkle;
            astroMoonDayVis = lerpFloat(0.0f, b.astroMoonDayVisibility, t);
            astroMoonGlare = b.astroMoonGlareFadeDeg;
            astroHalo = t >= 0.5f && b.astroHaloEnabled;
            astroLib = t < 0.5f ? DEFAULT_ASTRO_LIBRATION : b.astroLibration;
            astroSynodic = t >= 0.5f && b.astroMoonSynodic;
        } else if (a.astroEnabled) {
            astroLat = a.astroLatitude;
            astroBortle = a.astroBortle;
            astroStars = lerpFloat(a.astroStarBrightness, 0.0f, t);
            astroMw = lerpFloat(a.astroMilkyWay, 0.0f, t);
            astroDso = lerpFloat(a.astroDsoBrightness, 0.0f, t);
            astroMoon = a.astroMoonScale;
            astroSun = a.astroSunScale;
            astroSeason = a.astroSeasonDeg;
            astroTwinkle = a.astroTwinkle;
            astroMoonDayVis = lerpFloat(a.astroMoonDayVisibility, 0.0f, t);
            astroMoonGlare = a.astroMoonGlareFadeDeg;
            astroHalo = t < 0.5f && a.astroHaloEnabled;
            astroLib = t < 0.5f ? a.astroLibration : DEFAULT_ASTRO_LIBRATION;
            astroSynodic = t < 0.5f && a.astroMoonSynodic;
        } else {
            astroLat = DEFAULT_ASTRO_LATITUDE;
            astroBortle = DEFAULT_ASTRO_BORTLE;
            astroStars = DEFAULT_ASTRO_STAR_BRIGHTNESS;
            astroMw = DEFAULT_ASTRO_MILKY_WAY;
            astroDso = DEFAULT_ASTRO_DSO_BRIGHTNESS;
            astroMoon = DEFAULT_ASTRO_MOON_SCALE;
            astroSun = DEFAULT_ASTRO_SUN_SCALE;
            astroSeason = DEFAULT_ASTRO_SEASON_DEG;
            astroTwinkle = DEFAULT_ASTRO_TWINKLE;
            astroMoonDayVis = DEFAULT_ASTRO_MOON_DAY_VISIBILITY;
            astroMoonGlare = DEFAULT_ASTRO_MOON_GLARE_FADE_DEG;
            astroHalo = DEFAULT_ASTRO_HALO_ENABLED;
            astroLib = DEFAULT_ASTRO_LIBRATION;
            astroSynodic = DEFAULT_ASTRO_MOON_SYNODIC;
        }

        return new WorldAtmosphereConfig(
                fogOn,
                lerpRgb(a.fogColor, b.fogColor, t),
                lerpFloat(a.fogNear, b.fogNear, t),
                lerpFloat(a.fogFar, b.fogFar, t),
                lerpFloat(aFogDens, bFogDens, t),
                t < 0.5f ? a.fogShape : b.fogShape,
                t < 0.5f ? a.skyTintEnabled : b.skyTintEnabled,
                lerpRgb(a.skyZenithColor, b.skyZenithColor, t),
                lerpRgb(a.skyHorizonColor, b.skyHorizonColor, t),
                t < 0.5f ? a.skyboxId : b.skyboxId,
                lerpFloat(a.skyboxOpacity, b.skyboxOpacity, t),
                lerpFloat(a.skyboxRotationSpeed, b.skyboxRotationSpeed, t),
                lerpRgb(a.skyboxTint, b.skyboxTint, t),
                t < 0.5f ? a.particlesEnabled : b.particlesEnabled,
                t < 0.5f ? a.particleId : b.particleId,
                Math.round(lerpFloat(a.particleCount, b.particleCount, t)),
                lerpFloat(a.particleRadius, b.particleRadius, t),
                lerpFloat(a.particleVx, b.particleVx, t),
                lerpFloat(a.particleVy, b.particleVy, t),
                lerpFloat(a.particleVz, b.particleVz, t),
                lerpFloat(a.particleSpread, b.particleSpread, t),
                volOn,
                lerpRgb(a.volColor, b.volColor, t),
                lerpFloat(aVolDens, bVolDens, t),
                lerpFloat(a.volHeightFalloff, b.volHeightFalloff, t),
                lerpFloat(aVolShaft, bVolShaft, t),
                lerpFloat(aVolDust, bVolDust, t),
                lerpFloat(aVolScatter, bVolScatter, t),
                astroOn,
                astroLat,
                astroBortle,
                astroStars,
                astroMw,
                astroDso,
                astroMoon,
                astroSun,
                astroSeason,
                astroTwinkle,
                astroMoonDayVis,
                astroMoonGlare,
                astroHalo,
                astroLib,
                astroSynodic
        ).sanitized();
    }

    public static Builder builder() {
        return new Builder(NONE);
    }

    public Builder toBuilder() {
        return new Builder(this);
    }

    // ------------------------------------------------------------------
    // NBT
    // ------------------------------------------------------------------

    public CompoundTag toTag() {
        final WorldAtmosphereConfig s = sanitized();
        final CompoundTag t = new CompoundTag();
        t.putBoolean("FogEnabled", s.fogEnabled);
        t.putInt("FogColor", s.fogColor);
        t.putFloat("FogNear", s.fogNear);
        t.putFloat("FogFar", s.fogFar);
        t.putFloat("FogDensity", s.fogDensity);
        t.putInt("FogShape", s.fogShape);

        t.putBoolean("SkyTintEnabled", s.skyTintEnabled);
        t.putInt("SkyZenithColor", s.skyZenithColor);
        t.putInt("SkyHorizonColor", s.skyHorizonColor);

        if (!s.skyboxId.isEmpty()) {
            t.putString("SkyboxId", s.skyboxId);
        }
        t.putFloat("SkyboxOpacity", s.skyboxOpacity);
        t.putFloat("SkyboxRotSpeed", s.skyboxRotationSpeed);
        t.putInt("SkyboxTint", s.skyboxTint);

        t.putBoolean("ParticlesEnabled", s.particlesEnabled);
        t.putString("ParticleId", s.particleId);
        t.putInt("ParticleCount", s.particleCount);
        t.putFloat("ParticleRadius", s.particleRadius);
        t.putFloat("ParticleVx", s.particleVx);
        t.putFloat("ParticleVy", s.particleVy);
        t.putFloat("ParticleVz", s.particleVz);
        t.putFloat("ParticleSpread", s.particleSpread);

        t.putBoolean("VolEnabled", s.volEnabled);
        t.putInt("VolColor", s.volColor);
        t.putFloat("VolDensity", s.volDensity);
        t.putFloat("VolHeight", s.volHeightFalloff);
        t.putFloat("VolShafts", s.volShaftStrength);
        t.putFloat("VolDust", s.volDustStrength);
        t.putFloat("VolScatter", s.volLightScatter);

        t.putBoolean("AstroEnabled", s.astroEnabled);
        t.putFloat("AstroLat", s.astroLatitude);
        t.putFloat("AstroBortle", s.astroBortle);
        t.putFloat("AstroStars", s.astroStarBrightness);
        t.putFloat("AstroMilkyWay", s.astroMilkyWay);
        t.putFloat("AstroDso", s.astroDsoBrightness);
        t.putFloat("AstroMoonScale", s.astroMoonScale);
        t.putFloat("AstroSunScale", s.astroSunScale);
        t.putFloat("AstroSeasonDeg", s.astroSeasonDeg);
        t.putFloat("AstroTwinkle", s.astroTwinkle);
        t.putFloat("AstroMoonDayVis", s.astroMoonDayVisibility);
        t.putFloat("AstroMoonGlareDeg", s.astroMoonGlareFadeDeg);
        t.putBoolean("AstroHalo", s.astroHaloEnabled);
        t.putBoolean("AstroLibration", s.astroLibration);
        t.putBoolean("AstroMoonSynodic", s.astroMoonSynodic);
        return t;
    }

    public static WorldAtmosphereConfig fromTag(@Nullable final CompoundTag t) {
        if (t == null || t.isEmpty()) {
            return NONE;
        }
        return new WorldAtmosphereConfig(
                t.getBoolean("FogEnabled"),
                t.contains("FogColor") ? t.getInt("FogColor") : NONE.fogColor,
                t.contains("FogNear") ? t.getFloat("FogNear") : NONE.fogNear,
                t.contains("FogFar") ? t.getFloat("FogFar") : NONE.fogFar,
                t.contains("FogDensity") ? t.getFloat("FogDensity") : NONE.fogDensity,
                t.contains("FogShape") ? t.getInt("FogShape") : NONE.fogShape,
                t.getBoolean("SkyTintEnabled"),
                t.contains("SkyZenithColor") ? t.getInt("SkyZenithColor") : NONE.skyZenithColor,
                t.contains("SkyHorizonColor") ? t.getInt("SkyHorizonColor") : NONE.skyHorizonColor,
                t.contains("SkyboxId") ? t.getString("SkyboxId") : NONE.skyboxId,
                t.contains("SkyboxOpacity") ? t.getFloat("SkyboxOpacity") : NONE.skyboxOpacity,
                t.contains("SkyboxRotSpeed") ? t.getFloat("SkyboxRotSpeed") : NONE.skyboxRotationSpeed,
                t.contains("SkyboxTint") ? t.getInt("SkyboxTint") : NONE.skyboxTint,
                t.getBoolean("ParticlesEnabled"),
                t.contains("ParticleId") ? t.getString("ParticleId") : NONE.particleId,
                t.contains("ParticleCount") ? t.getInt("ParticleCount") : NONE.particleCount,
                t.contains("ParticleRadius") ? t.getFloat("ParticleRadius") : NONE.particleRadius,
                t.contains("ParticleVx") ? t.getFloat("ParticleVx") : NONE.particleVx,
                t.contains("ParticleVy") ? t.getFloat("ParticleVy") : NONE.particleVy,
                t.contains("ParticleVz") ? t.getFloat("ParticleVz") : NONE.particleVz,
                t.contains("ParticleSpread") ? t.getFloat("ParticleSpread") : NONE.particleSpread,
                t.getBoolean("VolEnabled"),
                t.contains("VolColor") ? t.getInt("VolColor") : NONE.volColor,
                t.contains("VolDensity") ? t.getFloat("VolDensity") : NONE.volDensity,
                t.contains("VolHeight") ? t.getFloat("VolHeight") : NONE.volHeightFalloff,
                t.contains("VolShafts") ? t.getFloat("VolShafts") : NONE.volShaftStrength,
                t.contains("VolDust") ? t.getFloat("VolDust") : NONE.volDustStrength,
                t.contains("VolScatter") ? t.getFloat("VolScatter") : NONE.volLightScatter,
                t.getBoolean("AstroEnabled"),
                t.contains("AstroLat") ? t.getFloat("AstroLat") : NONE.astroLatitude,
                t.contains("AstroBortle") ? t.getFloat("AstroBortle") : NONE.astroBortle,
                t.contains("AstroStars") ? t.getFloat("AstroStars") : NONE.astroStarBrightness,
                t.contains("AstroMilkyWay") ? t.getFloat("AstroMilkyWay") : NONE.astroMilkyWay,
                t.contains("AstroDso") ? t.getFloat("AstroDso") : NONE.astroDsoBrightness,
                readMoonScaleMigrated(t),
                readSunScaleMigrated(t),
                t.contains("AstroSeasonDeg") ? t.getFloat("AstroSeasonDeg") : NONE.astroSeasonDeg,
                t.contains("AstroTwinkle") ? t.getFloat("AstroTwinkle") : NONE.astroTwinkle,
                t.contains("AstroMoonDayVis") ? t.getFloat("AstroMoonDayVis") : NONE.astroMoonDayVisibility,
                t.contains("AstroMoonGlareDeg") ? t.getFloat("AstroMoonGlareDeg") : NONE.astroMoonGlareFadeDeg,
                t.contains("AstroHalo") ? t.getBoolean("AstroHalo") : NONE.astroHaloEnabled,
                t.contains("AstroLibration") ? t.getBoolean("AstroLibration") : NONE.astroLibration,
                t.contains("AstroMoonSynodic") ? t.getBoolean("AstroMoonSynodic") : NONE.astroMoonSynodic
        ).sanitized();
    }

    /**
     * Sun-scale load migration. Worlds saved by pre-enlargement builds persisted the OLD default
     * {@code astroSunScale = 1.2} (~0.64° — a micro-dot at MC FOV), and interim builds persisted the
     * oversized 12.0 default (~6.4°); a raised default alone would never reach them because the NBT
     * key is present. Rule:
     * <ul>
     *   <li>key absent or non-finite -> {@link #DEFAULT_ASTRO_SUN_SCALE} (3.8, ~2.0° full disc);</li>
     *   <li>stored value {@code == LEGACY_ASTRO_SUN_SCALE} (1.2) -> treated as the legacy default
     *       and upgraded to {@link #DEFAULT_ASTRO_SUN_SCALE};</li>
     *   <li>stored value {@code == LEGACY_INTERIM_ASTRO_SUN_SCALE} (12.0) -> treated as the interim
     *       default and upgraded to {@link #DEFAULT_ASTRO_SUN_SCALE};</li>
     *   <li>any other stored value -> user-custom, kept untouched (only range-clamped
     *       by {@link #sanitized()}).</li>
     * </ul>
     * Applied ONLY on NBT load ({@link #fromTag}, which serves both the per-dimension global
     * config and zone/VisualField configs) — never in {@code sanitized()}, {@code lerp()} or
     * {@code fromBuf()}, so live GUI edits, zone blends and network sync are unaffected. The
     * upgraded value is re-persisted by the next normal save. An explicit
     * {@code /fm env astro reset ...} removes the persisted legacy values entirely, so fresh
     * built-in defaults apply without ever needing this migration.
     */
    private static float readSunScaleMigrated(final CompoundTag t) {
        if (!t.contains("AstroSunScale")) {
            return DEFAULT_ASTRO_SUN_SCALE;
        }
        final float stored = t.getFloat("AstroSunScale");
        if (!Float.isFinite(stored) || stored == LEGACY_ASTRO_SUN_SCALE
                || stored == LEGACY_INTERIM_ASTRO_SUN_SCALE) {
            return DEFAULT_ASTRO_SUN_SCALE;
        }
        return stored;
    }

    /**
     * Moon-scale load migration mirroring {@link #readSunScaleMigrated}: worlds saved with the exact
     * old lunar default (1.25× ≈0.65°) are upgraded to {@link #DEFAULT_ASTRO_MOON_SCALE} (3.9× ≈2.02°)
     * so the Moon matches the Sun's apparent size (real Sun:Moon ratio ≈1:1). Only the EXACT legacy
     * default is migrated — user-custom low values (e.g. 1.0× true size) are preserved, since the new
     * MIN (1.0) overlaps the old default. Only on NBT load; reset removes persisted values entirely.
     */
    private static float readMoonScaleMigrated(final CompoundTag t) {
        if (!t.contains("AstroMoonScale")) {
            return DEFAULT_ASTRO_MOON_SCALE;
        }
        final float stored = t.getFloat("AstroMoonScale");
        if (!Float.isFinite(stored) || stored == LEGACY_ASTRO_MOON_SCALE) {
            return DEFAULT_ASTRO_MOON_SCALE;
        }
        return stored;
    }

    // ------------------------------------------------------------------
    // Network
    // ------------------------------------------------------------------

    public void toBuf(final FriendlyByteBuf buf) {
        final WorldAtmosphereConfig s = sanitized();
        buf.writeBoolean(s.fogEnabled);
        buf.writeInt(s.fogColor);
        buf.writeFloat(s.fogNear);
        buf.writeFloat(s.fogFar);
        buf.writeFloat(s.fogDensity);
        buf.writeByte(s.fogShape);

        buf.writeBoolean(s.skyTintEnabled);
        buf.writeInt(s.skyZenithColor);
        buf.writeInt(s.skyHorizonColor);

        buf.writeUtf(s.skyboxId, MAX_ID_LEN);
        buf.writeFloat(s.skyboxOpacity);
        buf.writeFloat(s.skyboxRotationSpeed);
        buf.writeInt(s.skyboxTint);

        buf.writeBoolean(s.particlesEnabled);
        buf.writeUtf(s.particleId, MAX_ID_LEN);
        buf.writeVarInt(s.particleCount);
        buf.writeFloat(s.particleRadius);
        buf.writeFloat(s.particleVx);
        buf.writeFloat(s.particleVy);
        buf.writeFloat(s.particleVz);
        buf.writeFloat(s.particleSpread);

        buf.writeBoolean(s.volEnabled);
        buf.writeInt(s.volColor);
        buf.writeFloat(s.volDensity);
        buf.writeFloat(s.volHeightFalloff);
        buf.writeFloat(s.volShaftStrength);
        buf.writeFloat(s.volDustStrength);
        buf.writeFloat(s.volLightScatter);

        buf.writeBoolean(s.astroEnabled);
        buf.writeFloat(s.astroLatitude);
        buf.writeFloat(s.astroBortle);
        buf.writeFloat(s.astroStarBrightness);
        buf.writeFloat(s.astroMilkyWay);
        buf.writeFloat(s.astroDsoBrightness);
        buf.writeFloat(s.astroMoonScale);
        buf.writeFloat(s.astroSunScale);
        buf.writeFloat(s.astroSeasonDeg);
        buf.writeFloat(s.astroTwinkle);
        buf.writeFloat(s.astroMoonDayVisibility);
        buf.writeFloat(s.astroMoonGlareFadeDeg);
        buf.writeBoolean(s.astroHaloEnabled);
        buf.writeBoolean(s.astroLibration);
        buf.writeBoolean(s.astroMoonSynodic);
    }

    public static WorldAtmosphereConfig fromBuf(final FriendlyByteBuf buf) {
        final boolean fogEnabled = buf.readBoolean();
        final int fogColor = buf.readInt();
        final float fogNear = buf.readFloat();
        final float fogFar = buf.readFloat();
        final float fogDensity = buf.readFloat();
        final int fogShape = buf.readByte();

        final boolean skyTintEnabled = buf.readBoolean();
        final int skyZenithColor = buf.readInt();
        final int skyHorizonColor = buf.readInt();

        final String skyboxId = buf.readUtf(MAX_ID_LEN);
        final float skyboxOpacity = buf.readFloat();
        final float skyboxRotationSpeed = buf.readFloat();
        final int skyboxTint = buf.readInt();

        final boolean particlesEnabled = buf.readBoolean();
        final String particleId = buf.readUtf(MAX_ID_LEN);
        final int particleCount = buf.readVarInt();
        final float particleRadius = buf.readFloat();
        final float particleVx = buf.readFloat();
        final float particleVy = buf.readFloat();
        final float particleVz = buf.readFloat();
        final float particleSpread = buf.readFloat();

        final boolean volEnabled = buf.readBoolean();
        final int volColor = buf.readInt();
        final float volDensity = buf.readFloat();
        final float volHeightFalloff = buf.readFloat();
        final float volShaftStrength = buf.readFloat();
        final float volDustStrength = buf.readFloat();
        final float volLightScatter = buf.readFloat();

        final boolean astroEnabled = buf.readBoolean();
        final float astroLatitude = buf.readFloat();
        final float astroBortle = buf.readFloat();
        final float astroStarBrightness = buf.readFloat();
        final float astroMilkyWay = buf.readFloat();
        final float astroDsoBrightness = buf.readFloat();
        final float astroMoonScale = buf.readFloat();
        final float astroSunScale = buf.readFloat();
        final float astroSeasonDeg = buf.readFloat();
        final float astroTwinkle = buf.readFloat();
        final float astroMoonDayVisibility = buf.readFloat();
        final float astroMoonGlareFadeDeg = buf.readFloat();
        final boolean astroHaloEnabled = buf.readBoolean();
        final boolean astroLibration = buf.readBoolean();
        final boolean astroMoonSynodic = buf.readBoolean();

        return new WorldAtmosphereConfig(
                fogEnabled, fogColor, fogNear, fogFar, fogDensity, fogShape,
                skyTintEnabled, skyZenithColor, skyHorizonColor,
                skyboxId, skyboxOpacity, skyboxRotationSpeed, skyboxTint,
                particlesEnabled, particleId, particleCount, particleRadius,
                particleVx, particleVy, particleVz, particleSpread,
                volEnabled, volColor, volDensity, volHeightFalloff,
                volShaftStrength, volDustStrength, volLightScatter,
                astroEnabled, astroLatitude, astroBortle, astroStarBrightness,
                astroMilkyWay, astroDsoBrightness, astroMoonScale,
                astroSunScale, astroSeasonDeg, astroTwinkle,
                astroMoonDayVisibility, astroMoonGlareFadeDeg, astroHaloEnabled, astroLibration,
                astroMoonSynodic
        ).sanitized();
    }

    // ------------------------------------------------------------------
    // Sanitizers
    // ------------------------------------------------------------------

    public static String sanitizeAssetRef(@Nullable final String raw) {
        final String clean = PostFxPreset.sanitizeAssetId(raw);
        return clean.length() > MAX_ID_LEN ? clean.substring(0, MAX_ID_LEN) : clean;
    }

    public static String sanitizeParticleRef(@Nullable final String raw) {
        final String clean = sanitizeAssetRef(raw);
        return clean.isEmpty() ? DEFAULT_PARTICLE_ID : clean;
    }

    private static float clamp(final float v, final float lo, final float hi) {
        if (!Float.isFinite(v)) {
            return lo;
        }
        return Math.max(lo, Math.min(hi, v));
    }

    private static float clampOrDefault(final float v, final float lo, final float hi, final float fallback) {
        if (!Float.isFinite(v)) {
            return fallback;
        }
        return Math.max(lo, Math.min(hi, v));
    }

    private static int clampInt(final int v, final int lo, final int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static float lerpFloat(final float a, final float b, final float t) {
        return a + (b - a) * t;
    }

    private static int lerpRgb(final int a, final int b, final float t) {
        final int ar = (a >> 16) & 0xFF;
        final int ag = (a >> 8) & 0xFF;
        final int ab = a & 0xFF;
        final int br = (b >> 16) & 0xFF;
        final int bg = (b >> 8) & 0xFF;
        final int bb = b & 0xFF;
        final int r = clampInt(Math.round(ar + (br - ar) * t), 0, 255);
        final int g = clampInt(Math.round(ag + (bg - ag) * t), 0, 255);
        final int bl = clampInt(Math.round(ab + (bb - ab) * t), 0, 255);
        return (r << 16) | (g << 8) | bl;
    }

    // ------------------------------------------------------------------
    // Builder
    // ------------------------------------------------------------------

    public static final class Builder {
        private boolean fogEnabled;
        private int fogColor;
        private float fogNear;
        private float fogFar;
        private float fogDensity;
        private int fogShape;
        private boolean skyTintEnabled;
        private int skyZenithColor;
        private int skyHorizonColor;
        private String skyboxId;
        private float skyboxOpacity;
        private float skyboxRotationSpeed;
        private int skyboxTint;
        private boolean particlesEnabled;
        private String particleId;
        private int particleCount;
        private float particleRadius;
        private float particleVx;
        private float particleVy;
        private float particleVz;
        private float particleSpread;
        private boolean volEnabled;
        private int volColor;
        private float volDensity;
        private float volHeightFalloff;
        private float volShaftStrength;
        private float volDustStrength;
        private float volLightScatter;
        private boolean astroEnabled;
        private float astroLatitude;
        private float astroBortle;
        private float astroStarBrightness;
        private float astroMilkyWay;
        private float astroDsoBrightness;
        private float astroMoonScale;
        private float astroSunScale;
        private float astroSeasonDeg;
        private float astroTwinkle;
        private float astroMoonDayVisibility;
        private float astroMoonGlareFadeDeg;
        private boolean astroHaloEnabled;
        private boolean astroLibration;
        private boolean astroMoonSynodic;

        private Builder(final WorldAtmosphereConfig base) {
            final WorldAtmosphereConfig b = base != null ? base : NONE;
            this.fogEnabled = b.fogEnabled;
            this.fogColor = b.fogColor;
            this.fogNear = b.fogNear;
            this.fogFar = b.fogFar;
            this.fogDensity = b.fogDensity;
            this.fogShape = b.fogShape;
            this.skyTintEnabled = b.skyTintEnabled;
            this.skyZenithColor = b.skyZenithColor;
            this.skyHorizonColor = b.skyHorizonColor;
            this.skyboxId = b.skyboxId;
            this.skyboxOpacity = b.skyboxOpacity;
            this.skyboxRotationSpeed = b.skyboxRotationSpeed;
            this.skyboxTint = b.skyboxTint;
            this.particlesEnabled = b.particlesEnabled;
            this.particleId = b.particleId;
            this.particleCount = b.particleCount;
            this.particleRadius = b.particleRadius;
            this.particleVx = b.particleVx;
            this.particleVy = b.particleVy;
            this.particleVz = b.particleVz;
            this.particleSpread = b.particleSpread;
            this.volEnabled = b.volEnabled;
            this.volColor = b.volColor;
            this.volDensity = b.volDensity;
            this.volHeightFalloff = b.volHeightFalloff;
            this.volShaftStrength = b.volShaftStrength;
            this.volDustStrength = b.volDustStrength;
            this.volLightScatter = b.volLightScatter;
            this.astroEnabled = b.astroEnabled;
            this.astroLatitude = b.astroLatitude;
            this.astroBortle = b.astroBortle;
            this.astroStarBrightness = b.astroStarBrightness;
            this.astroMilkyWay = b.astroMilkyWay;
            this.astroDsoBrightness = b.astroDsoBrightness;
            this.astroMoonScale = b.astroMoonScale;
            this.astroSunScale = b.astroSunScale;
            this.astroSeasonDeg = b.astroSeasonDeg;
            this.astroTwinkle = b.astroTwinkle;
            this.astroMoonDayVisibility = b.astroMoonDayVisibility;
            this.astroMoonGlareFadeDeg = b.astroMoonGlareFadeDeg;
            this.astroHaloEnabled = b.astroHaloEnabled;
            this.astroLibration = b.astroLibration;
            this.astroMoonSynodic = b.astroMoonSynodic;
        }

        public Builder fogEnabled(final boolean v) { this.fogEnabled = v; return this; }
        public Builder fogColor(final int rgb) { this.fogColor = rgb & 0xFFFFFF; return this; }
        public Builder fogNear(final float v) { this.fogNear = v; return this; }
        public Builder fogFar(final float v) { this.fogFar = v; return this; }
        public Builder fogDensity(final float v) { this.fogDensity = v; return this; }
        public Builder fogShape(final int v) { this.fogShape = v; return this; }
        public Builder skyTintEnabled(final boolean v) { this.skyTintEnabled = v; return this; }
        public Builder skyZenithColor(final int rgb) { this.skyZenithColor = rgb & 0xFFFFFF; return this; }
        public Builder skyHorizonColor(final int rgb) { this.skyHorizonColor = rgb & 0xFFFFFF; return this; }
        public Builder skyboxId(@Nullable final String v) { this.skyboxId = v == null ? "" : v; return this; }
        public Builder skyboxOpacity(final float v) { this.skyboxOpacity = v; return this; }
        public Builder skyboxRotationSpeed(final float v) { this.skyboxRotationSpeed = v; return this; }
        public Builder skyboxTint(final int rgb) { this.skyboxTint = rgb & 0xFFFFFF; return this; }
        public Builder particlesEnabled(final boolean v) { this.particlesEnabled = v; return this; }
        public Builder particleId(@Nullable final String v) { this.particleId = v == null ? DEFAULT_PARTICLE_ID : v; return this; }
        public Builder particleCount(final int v) { this.particleCount = v; return this; }
        public Builder particleRadius(final float v) { this.particleRadius = v; return this; }
        public Builder particleVx(final float v) { this.particleVx = v; return this; }
        public Builder particleVy(final float v) { this.particleVy = v; return this; }
        public Builder particleVz(final float v) { this.particleVz = v; return this; }
        public Builder particleVelocity(final float vx, final float vy, final float vz) {
            this.particleVx = vx;
            this.particleVy = vy;
            this.particleVz = vz;
            return this;
        }
        public Builder particleSpread(final float v) { this.particleSpread = v; return this; }
        public Builder volEnabled(final boolean v) { this.volEnabled = v; return this; }
        public Builder volColor(final int rgb) { this.volColor = rgb & 0xFFFFFF; return this; }
        public Builder volDensity(final float v) { this.volDensity = v; return this; }
        public Builder volHeightFalloff(final float v) { this.volHeightFalloff = v; return this; }
        public Builder volShaftStrength(final float v) { this.volShaftStrength = v; return this; }
        public Builder volDustStrength(final float v) { this.volDustStrength = v; return this; }
        public Builder volLightScatter(final float v) { this.volLightScatter = v; return this; }
        public Builder astroEnabled(final boolean v) { this.astroEnabled = v; return this; }
        public Builder astroLatitude(final float v) { this.astroLatitude = v; return this; }
        public Builder astroBortle(final float v) { this.astroBortle = v; return this; }
        public Builder astroStarBrightness(final float v) { this.astroStarBrightness = v; return this; }
        public Builder astroMilkyWay(final float v) { this.astroMilkyWay = v; return this; }
        public Builder astroDsoBrightness(final float v) { this.astroDsoBrightness = v; return this; }
        public Builder astroMoonScale(final float v) { this.astroMoonScale = v; return this; }
        public Builder astroSunScale(final float v) { this.astroSunScale = v; return this; }
        public Builder astroSeasonDeg(final float v) { this.astroSeasonDeg = v; return this; }
        public Builder astroTwinkle(final float v) { this.astroTwinkle = v; return this; }
        public Builder astroMoonDayVisibility(final float v) { this.astroMoonDayVisibility = v; return this; }
        public Builder astroMoonGlareFadeDeg(final float v) { this.astroMoonGlareFadeDeg = v; return this; }
        public Builder astroHaloEnabled(final boolean v) { this.astroHaloEnabled = v; return this; }
        public Builder astroLibration(final boolean v) { this.astroLibration = v; return this; }
        public Builder astroMoonSynodic(final boolean v) { this.astroMoonSynodic = v; return this; }

        public WorldAtmosphereConfig build() {
            return new WorldAtmosphereConfig(
                    this.fogEnabled,
                    this.fogColor,
                    this.fogNear,
                    this.fogFar,
                    this.fogDensity,
                    this.fogShape,
                    this.skyTintEnabled,
                    this.skyZenithColor,
                    this.skyHorizonColor,
                    this.skyboxId,
                    this.skyboxOpacity,
                    this.skyboxRotationSpeed,
                    this.skyboxTint,
                    this.particlesEnabled,
                    this.particleId,
                    this.particleCount,
                    this.particleRadius,
                    this.particleVx,
                    this.particleVy,
                    this.particleVz,
                    this.particleSpread,
                    this.volEnabled,
                    this.volColor,
                    this.volDensity,
                    this.volHeightFalloff,
                    this.volShaftStrength,
                    this.volDustStrength,
                    this.volLightScatter,
                    this.astroEnabled,
                    this.astroLatitude,
                    this.astroBortle,
                    this.astroStarBrightness,
                    this.astroMilkyWay,
                    this.astroDsoBrightness,
                    this.astroMoonScale,
                    this.astroSunScale,
                    this.astroSeasonDeg,
                    this.astroTwinkle,
                    this.astroMoonDayVisibility,
                    this.astroMoonGlareFadeDeg,
                    this.astroHaloEnabled,
                    this.astroLibration,
                    this.astroMoonSynodic
            ).sanitized();
        }
    }
}
