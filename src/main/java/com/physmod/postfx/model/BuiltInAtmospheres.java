package com.physmod.postfx.model;

import org.jetbrains.annotations.Nullable;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Ten production-tuned built-in world atmosphere presets combining distance fog, sky zenith/horizon
 * tinting, equirectangular built-in skyboxes, and 3D ambient world particles.
 *
 * <p>Dedicated-server safe (zero client imports). Used by {@code /fm env apply}, {@code /fm env list},
 * and the Atmosphere &amp; Sky tab of {@code VisualFieldScreen}.
 */
public final class BuiltInAtmospheres {

    private static final Map<String, WorldAtmosphereConfig> PRESETS;
    private static final Map<String, String> DISPLAY_NAMES;
    private static final List<String> ORDERED_IDS;

    static {
        final Map<String, WorldAtmosphereConfig> map = new LinkedHashMap<>();
        final Map<String, String> names = new LinkedHashMap<>();

        // 1. silent_hill_fog — thick suffocating grey-white psychological horror fog + drifting ash + volumetric scatter
        put(map, names, "silent_hill_fog", "Silent Hill Fog",
                WorldAtmosphereConfig.builder()
                        .fogEnabled(true)
                        .fogColor(0xB8C0C4)
                        .fogNear(4.0f)
                        .fogFar(28.0f)
                        .fogDensity(0.95f)
                        .fogShape(WorldAtmosphereConfig.FOG_SHAPE_SPHERE)
                        .skyTintEnabled(true)
                        .skyZenithColor(0x7A8288)
                        .skyHorizonColor(0xB4BCC0)
                        .particlesEnabled(true)
                        .particleId("minecraft:ash")
                        .particleCount(10)
                        .particleRadius(18.0f)
                        .particleVelocity(0.01f, -0.02f, 0.01f)
                        .particleSpread(0.04f)
                        .volEnabled(true)
                        .volColor(0xBDC6CA)
                        .volDensity(0.38f)
                        .volHeightFalloff(0.18f)
                        .volShaftStrength(0.16f)
                        .volDustStrength(0.35f)
                        .volLightScatter(0.75f)
                        .build());

        // 2. toxic_wasteland — sickly yellow-green acid smog + floating toxic spores
        put(map, names, "toxic_wasteland", "Toxic Wasteland",
                WorldAtmosphereConfig.builder()
                        .fogEnabled(true)
                        .fogColor(0x5D6E2E)
                        .fogNear(6.0f)
                        .fogFar(48.0f)
                        .fogDensity(0.88f)
                        .fogShape(WorldAtmosphereConfig.FOG_SHAPE_SPHERE)
                        .skyTintEnabled(true)
                        .skyZenithColor(0x35421B)
                        .skyHorizonColor(0x6E7D34)
                        .particlesEnabled(true)
                        .particleId("minecraft:spore_blossom_air")
                        .particleCount(14)
                        .particleRadius(16.0f)
                        .particleVelocity(0.02f, -0.01f, 0.01f)
                        .particleSpread(0.05f)
                        .build());

        // 3. blizzard — dense freezing whiteout snowstorm + overcast skybox + wind-driven snowflakes
        put(map, names, "blizzard", "Blizzard",
                WorldAtmosphereConfig.builder()
                        .fogEnabled(true)
                        .fogColor(0xCFE0F2)
                        .fogNear(3.0f)
                        .fogFar(32.0f)
                        .fogDensity(0.92f)
                        .fogShape(WorldAtmosphereConfig.FOG_SHAPE_SPHERE)
                        .skyTintEnabled(true)
                        .skyZenithColor(0x6C84A0)
                        .skyHorizonColor(0xBFD4E8)
                        .skyboxId("builtin:stormy_overcast")
                        .skyboxOpacity(0.65f)
                        .skyboxRotationSpeed(0.01f)
                        .skyboxTint(0xDDEEFF)
                        .particlesEnabled(true)
                        .particleId("minecraft:snowflake")
                        .particleCount(28)
                        .particleRadius(16.0f)
                        .particleVelocity(0.22f, -0.14f, 0.10f)
                        .particleSpread(0.08f)
                        .build());

        // 4. ash_volcano — dark smoldering volcanic ash haze + glowing ember horizon + falling ash
        put(map, names, "ash_volcano", "Ash Volcano",
                WorldAtmosphereConfig.builder()
                        .fogEnabled(true)
                        .fogColor(0x3B251E)
                        .fogNear(8.0f)
                        .fogFar(56.0f)
                        .fogDensity(0.85f)
                        .fogShape(WorldAtmosphereConfig.FOG_SHAPE_SPHERE)
                        .skyTintEnabled(true)
                        .skyZenithColor(0x1E100E)
                        .skyHorizonColor(0x66301E)
                        .particlesEnabled(true)
                        .particleId("minecraft:ash")
                        .particleCount(22)
                        .particleRadius(18.0f)
                        .particleVelocity(0.03f, -0.04f, 0.02f)
                        .particleSpread(0.06f)
                        .build());

        // 5. deep_void — oppressive abyssal blackness + void skybox + drifting reverse portal motes
        put(map, names, "deep_void", "Deep Void",
                WorldAtmosphereConfig.builder()
                        .fogEnabled(true)
                        .fogColor(0x05030A)
                        .fogNear(2.0f)
                        .fogFar(24.0f)
                        .fogDensity(0.98f)
                        .fogShape(WorldAtmosphereConfig.FOG_SHAPE_SPHERE)
                        .skyTintEnabled(true)
                        .skyZenithColor(0x020105)
                        .skyHorizonColor(0x0B0616)
                        .skyboxId("builtin:abyss_void")
                        .skyboxOpacity(1.0f)
                        .skyboxRotationSpeed(0.008f)
                        .skyboxTint(0xC8B0FF)
                        .particlesEnabled(true)
                        .particleId("minecraft:reverse_portal")
                        .particleCount(10)
                        .particleRadius(14.0f)
                        .particleVelocity(0.0f, 0.02f, 0.0f)
                        .particleSpread(0.05f)
                        .build());

        // 6. cosmic_nebula — crisp deep-space starry nebula skybox + soft cosmic horizon + stardust
        put(map, names, "cosmic_nebula", "Cosmic Nebula",
                WorldAtmosphereConfig.builder()
                        .fogEnabled(true)
                        .fogColor(0x161233)
                        .fogNear(32.0f)
                        .fogFar(220.0f)
                        .fogDensity(0.45f)
                        .fogShape(WorldAtmosphereConfig.FOG_SHAPE_CYLINDER)
                        .skyTintEnabled(true)
                        .skyZenithColor(0x0B0820)
                        .skyHorizonColor(0x281B52)
                        .skyboxId("builtin:starry_nebula")
                        .skyboxOpacity(1.0f)
                        .skyboxRotationSpeed(0.012f)
                        .skyboxTint(0xFFFFFF)
                        .particlesEnabled(true)
                        .particleId("minecraft:end_rod")
                        .particleCount(6)
                        .particleRadius(22.0f)
                        .particleVelocity(0.0f, 0.01f, 0.0f)
                        .particleSpread(0.03f)
                        .build());

        // 7. blood_eclipse — ominous crimson moon skybox + crimson dread haze + crimson spores
        put(map, names, "blood_eclipse", "Blood Eclipse",
                WorldAtmosphereConfig.builder()
                        .fogEnabled(true)
                        .fogColor(0x3A0C10)
                        .fogNear(10.0f)
                        .fogFar(72.0f)
                        .fogDensity(0.78f)
                        .fogShape(WorldAtmosphereConfig.FOG_SHAPE_SPHERE)
                        .skyTintEnabled(true)
                        .skyZenithColor(0x180408)
                        .skyHorizonColor(0x591218)
                        .skyboxId("builtin:blood_moon")
                        .skyboxOpacity(1.0f)
                        .skyboxRotationSpeed(0.005f)
                        .skyboxTint(0xFFCCCC)
                        .particlesEnabled(true)
                        .particleId("minecraft:crimson_spore")
                        .particleCount(12)
                        .particleRadius(18.0f)
                        .particleVelocity(0.01f, 0.015f, 0.01f)
                        .particleSpread(0.05f)
                        .build());

        // 8. desert_storm — blinding ochre sandstorm fog + desert sunset sky + windblown dust
        put(map, names, "desert_storm", "Desert Storm",
                WorldAtmosphereConfig.builder()
                        .fogEnabled(true)
                        .fogColor(0xC49A5E)
                        .fogNear(4.0f)
                        .fogFar(38.0f)
                        .fogDensity(0.90f)
                        .fogShape(WorldAtmosphereConfig.FOG_SHAPE_CYLINDER)
                        .skyTintEnabled(true)
                        .skyZenithColor(0x8A6338)
                        .skyHorizonColor(0xCCA268)
                        .skyboxId("builtin:desert_sunset")
                        .skyboxOpacity(0.55f)
                        .skyboxRotationSpeed(0.004f)
                        .skyboxTint(0xFFE0B0)
                        .particlesEnabled(true)
                        .particleId("minecraft:white_ash")
                        .particleCount(24)
                        .particleRadius(16.0f)
                        .particleVelocity(0.28f, -0.02f, 0.08f)
                        .particleSpread(0.07f)
                        .build());

        // 9. stormy_apocalypse — dark rolling thunderclouds + slate fog + swirling smoke mist
        put(map, names, "stormy_apocalypse", "Stormy Apocalypse",
                WorldAtmosphereConfig.builder()
                        .fogEnabled(true)
                        .fogColor(0x262D38)
                        .fogNear(12.0f)
                        .fogFar(84.0f)
                        .fogDensity(0.75f)
                        .fogShape(WorldAtmosphereConfig.FOG_SHAPE_SPHERE)
                        .skyTintEnabled(true)
                        .skyZenithColor(0x121821)
                        .skyHorizonColor(0x323D4C)
                        .skyboxId("builtin:stormy_overcast")
                        .skyboxOpacity(0.95f)
                        .skyboxRotationSpeed(0.018f)
                        .skyboxTint(0xB0C0D8)
                        .particlesEnabled(true)
                        .particleId("minecraft:smoke")
                        .particleCount(10)
                        .particleRadius(18.0f)
                        .particleVelocity(0.08f, -0.05f, 0.04f)
                        .particleSpread(0.06f)
                        .build());

        // 10. alien_sunset — surreal magenta-violet horizon + tinted sunset skybox + warped spores
        put(map, names, "alien_sunset", "Alien Sunset",
                WorldAtmosphereConfig.builder()
                        .fogEnabled(true)
                        .fogColor(0x6B2E5C)
                        .fogNear(20.0f)
                        .fogFar(140.0f)
                        .fogDensity(0.60f)
                        .fogShape(WorldAtmosphereConfig.FOG_SHAPE_CYLINDER)
                        .skyTintEnabled(true)
                        .skyZenithColor(0x1C1448)
                        .skyHorizonColor(0xB84A6E)
                        .skyboxId("builtin:desert_sunset")
                        .skyboxOpacity(0.85f)
                        .skyboxRotationSpeed(0.010f)
                        .skyboxTint(0xFF88DD)
                        .particlesEnabled(true)
                        .particleId("minecraft:warped_spore")
                        .particleCount(10)
                        .particleRadius(20.0f)
                        .particleVelocity(0.01f, 0.02f, -0.01f)
                        .particleSpread(0.05f)
                        .build());

        // 11. city_night — procedural 360-deg nocturnal megacity skyline + lit windows + cool urban fog
        put(map, names, "city_night", "City Night",
                WorldAtmosphereConfig.builder()
                        .fogEnabled(true)
                        .fogColor(0x161828)
                        .fogNear(32.0f)
                        .fogFar(180.0f)
                        .fogDensity(0.58f)
                        .fogShape(WorldAtmosphereConfig.FOG_SHAPE_CYLINDER)
                        .skyboxId("procedural:city_night")
                        .skyboxOpacity(1.0f)
                        .build());

        // 12. city_postapoc — ruined industrial skyline + distant horizon fires + drifting ash
        put(map, names, "city_postapoc", "Post-Apoc City",
                WorldAtmosphereConfig.builder()
                        .fogEnabled(true)
                        .fogColor(0x302B26)
                        .fogNear(14.0f)
                        .fogFar(110.0f)
                        .fogDensity(0.75f)
                        .fogShape(WorldAtmosphereConfig.FOG_SHAPE_CYLINDER)
                        .skyboxId("procedural:city_postapoc")
                        .skyboxOpacity(1.0f)
                        .particlesEnabled(true)
                        .particleId("minecraft:ash")
                        .particleCount(10)
                        .particleRadius(22.0f)
                        .particleVelocity(0.02f, -0.015f, 0.01f)
                        .particleSpread(0.04f)
                        .build());

        // 13. city_day_smog — daytime concrete/industrial city horizon + overcast smog
        put(map, names, "city_day_smog", "City Day Smog",
                WorldAtmosphereConfig.builder()
                        .fogEnabled(true)
                        .fogColor(0x9EA2A6)
                        .fogNear(24.0f)
                        .fogFar(145.0f)
                        .fogDensity(0.65f)
                        .fogShape(WorldAtmosphereConfig.FOG_SHAPE_CYLINDER)
                        .skyboxId("procedural:city_day_smog")
                        .skyboxOpacity(1.0f)
                        .build());

        // 14. underground_complex — monumental subterranean facility dome + distant warning beacons + dusty air + volumetric scatter
        put(map, names, "underground_complex", "Underground Complex",
                WorldAtmosphereConfig.builder()
                        .fogEnabled(true)
                        .fogColor(0x101316)
                        .fogNear(12.0f)
                        .fogFar(95.0f)
                        .fogDensity(0.82f)
                        .fogShape(WorldAtmosphereConfig.FOG_SHAPE_SPHERE)
                        .skyboxId("procedural:underground_complex")
                        .skyboxOpacity(1.0f)
                        .particlesEnabled(true)
                        .particleId("minecraft:ash")
                        .particleCount(6)
                        .particleRadius(18.0f)
                        .particleVelocity(0.005f, -0.008f, 0.005f)
                        .particleSpread(0.02f)
                        .volEnabled(true)
                        .volColor(0x7A909E)
                        .volDensity(0.28f)
                        .volHeightFalloff(0.12f)
                        .volShaftStrength(0.42f)
                        .volDustStrength(0.62f)
                        .volLightScatter(0.82f)
                        .build());

        // 15. deep_cave — vast dark cavern ceiling + stalactite silhouette + bioluminescent specks
        put(map, names, "deep_cave", "Deep Cave",
                WorldAtmosphereConfig.builder()
                        .fogEnabled(true)
                        .fogColor(0x06070B)
                        .fogNear(8.0f)
                        .fogFar(72.0f)
                        .fogDensity(0.88f)
                        .fogShape(WorldAtmosphereConfig.FOG_SHAPE_SPHERE)
                        .skyboxId("procedural:deep_cave")
                        .skyboxOpacity(1.0f)
                        .particlesEnabled(true)
                        .particleId("minecraft:spore_blossom_air")
                        .particleCount(5)
                        .particleRadius(16.0f)
                        .particleVelocity(0.0f, -0.01f, 0.0f)
                        .particleSpread(0.025f)
                        .build());

        // 16. dynamic_sky — full procedural Rayleigh/Mie sky + animated clouds + stars + moving Sun & Moon
        put(map, names, "dynamic_sky", "Dynamic Sky",
                WorldAtmosphereConfig.builder()
                        .skyboxId("procedural:dynamic_sky")
                        .skyboxOpacity(1.0f)
                        .build());

        // 17. dusty_facility — underground industrial facility volumetric haze, shafts, 3D dust motes & light scatter
        put(map, names, "dusty_facility", "Dusty Facility",
                WorldAtmosphereConfig.builder()
                        .fogEnabled(true)
                        .fogColor(0x526470)
                        .fogNear(14.0f)
                        .fogFar(92.0f)
                        .fogDensity(0.48f)
                        .fogShape(WorldAtmosphereConfig.FOG_SHAPE_SPHERE)
                        .particlesEnabled(true)
                        .particleId("minecraft:ash")
                        .particleCount(6)
                        .particleRadius(16.0f)
                        .particleVelocity(0.006f, -0.008f, 0.004f)
                        .particleSpread(0.025f)
                        .volEnabled(true)
                        .volColor(0x9CB4C0)
                        .volDensity(0.35f)
                        .volHeightFalloff(0.15f)
                        .volShaftStrength(0.65f)
                        .volDustStrength(0.75f)
                        .volLightScatter(0.80f)
                        .build());

        // 18. swamp_mist — dense ground-hugging volumetric marsh mist with strong local light scattering
        put(map, names, "swamp_mist", "Swamp Mist",
                WorldAtmosphereConfig.builder()
                        .fogEnabled(true)
                        .fogColor(0x5A7265)
                        .fogNear(10.0f)
                        .fogFar(68.0f)
                        .fogDensity(0.55f)
                        .fogShape(WorldAtmosphereConfig.FOG_SHAPE_CYLINDER)
                        .volEnabled(true)
                        .volColor(0x8AA696)
                        .volDensity(0.68f)
                        .volHeightFalloff(0.72f)
                        .volShaftStrength(0.35f)
                        .volDustStrength(0.45f)
                        .volLightScatter(0.85f)
                        .build());

        // 19. northern_dark_sky — Northern Hemisphere (55°N) Bortle 1.5 summer Milky Way + Cygnus + Big Dipper/Polaris; native MC daytime & weather
        put(map, names, "northern_dark_sky", "Northern Dark Sky",
                WorldAtmosphereConfig.builder()
                        .astroEnabled(true)
                        .astroLatitude(55.0f)
                        .astroBortle(1.5f)
                        .astroStarBrightness(1.20f)
                        .astroMilkyWay(0.80f)
                        .astroDsoBrightness(0.95f)
                        .astroMoonScale(WorldAtmosphereConfig.DEFAULT_ASTRO_MOON_SCALE)
                        .astroSunScale(WorldAtmosphereConfig.DEFAULT_ASTRO_SUN_SCALE)
                        .astroSeasonDeg(180.0f)
                        .astroTwinkle(0.22f)
                        .build());

        // 20. northern_winter_sky — Northern Hemisphere (58°N) Bortle 1.2 winter sky: Orion + M42 + Pleiades + Andromeda overhead; native MC daytime & weather
        put(map, names, "northern_winter_sky", "Northern Winter Sky",
                WorldAtmosphereConfig.builder()
                        .astroEnabled(true)
                        .astroLatitude(58.0f)
                        .astroBortle(1.2f)
                        .astroStarBrightness(1.35f)
                        .astroMilkyWay(0.65f)
                        .astroDsoBrightness(1.10f)
                        .astroMoonScale(WorldAtmosphereConfig.DEFAULT_ASTRO_MOON_SCALE)
                        .astroSunScale(WorldAtmosphereConfig.DEFAULT_ASTRO_SUN_SCALE)
                        .astroSeasonDeg(15.0f)
                        .astroTwinkle(0.28f)
                        .build());

        PRESETS = Collections.unmodifiableMap(map);
        DISPLAY_NAMES = Collections.unmodifiableMap(names);
        ORDERED_IDS = List.copyOf(map.keySet());
    }

    private BuiltInAtmospheres() {
    }

    private static void put(final Map<String, WorldAtmosphereConfig> map,
                            final Map<String, String> names,
                            final String id,
                            final String displayName,
                            final WorldAtmosphereConfig cfg) {
        map.put(id, cfg.sanitized());
        names.put(id, displayName);
    }

    @Nullable
    public static WorldAtmosphereConfig get(@Nullable final String id) {
        if (id == null || id.isBlank()) {
            return null;
        }
        return PRESETS.get(PostFxPreset.sanitizeId(id));
    }

    public static boolean contains(@Nullable final String id) {
        return get(id) != null;
    }

    public static List<String> allIds() {
        return ORDERED_IDS;
    }

    public static Map<String, WorldAtmosphereConfig> all() {
        return PRESETS;
    }

    public static String displayName(@Nullable final String id) {
        if (id == null || id.isBlank()) {
            return "";
        }
        final String clean = PostFxPreset.sanitizeId(id);
        return DISPLAY_NAMES.getOrDefault(clean, clean);
    }
}
