package com.physmod.postfx.model;

import org.jetbrains.annotations.Nullable;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Default pack of 40 production-tuned built-in PostFX presets (combining CC0/PD overlays and
 * 15 real-time procedural optical GLSL {@code #version 150} shaders; see {@code docs/postfx/DESIGN.md}).
 *
 * <p>Every preset has {@code builtIn = true} and can be assigned directly to zones or commands, or
 * cloned/overridden in {@link com.physmod.postfx.data.PostFxPresetSavedData}.
 */
public final class BuiltInPresets {

    private static final Map<String, PostFxPreset> PRESETS;

    static {
        final Map<String, PostFxPreset> map = new LinkedHashMap<>();

        // 1. tunnel_dark — cold dark underground tunnel grading, crushed shadows, blue-teal haze, soft vignette
        put(map, PostFxPreset.builder("tunnel_dark")
                .displayName("Tunnel Dark")
                .builtIn(true)
                .renderLayer(PostFxRenderLayer.BELOW_UI)
                .blendMode(PostFxBlendMode.OVERRIDE)
                .masterStrength(1.0f)
                .exposure(-0.45f)
                .contrast(1.18f)
                .saturation(0.72f)
                .temperature(-0.28f)
                .tintShift(-0.08f)
                .lift(-0.04f, -0.02f, 0.01f)
                .gamma(0.92f, 0.96f, 1.02f)
                .vignetteEnabled(true)
                .vignetteColor(0x04080E)
                .vignetteRadius(0.72f)
                .vignetteSoftness(0.55f)
                .vignetteIntensity(0.62f)
                .vignetteBlendMode(PostFxBlendMode.MULTIPLY)
                .depthFogEnabled(true)
                .depthFogColor(0x0A151B)
                .depthFogStart(10.0f)
                .depthFogDensity(0.28f)
                .grainStrength(0.06f)
                .build());

        // 2. bunker_gritty — heavy bunker grading, high contrast, desaturated, subtle film grain
        put(map, PostFxPreset.builder("bunker_gritty")
                .displayName("Bunker Gritty")
                .builtIn(true)
                .renderLayer(PostFxRenderLayer.BELOW_UI)
                .blendMode(PostFxBlendMode.OVERRIDE)
                .masterStrength(1.0f)
                .exposure(-0.22f)
                .contrast(1.34f)
                .saturation(0.48f)
                .temperature(-0.10f)
                .tintShift(0.06f)
                .lift(-0.03f, -0.03f, -0.04f)
                .gain(0.96f, 0.98f, 0.92f)
                .vignetteEnabled(true)
                .vignetteColor(0x080907)
                .vignetteRadius(0.76f)
                .vignetteSoftness(0.50f)
                .vignetteIntensity(0.52f)
                .vignetteBlendMode(PostFxBlendMode.MULTIPLY)
                .grainStrength(0.16f)
                .build());

        // 3. old_camera_vhs — authentic YIQ/NTSC analog VHS camcorder (chroma bleed, tracking bar, snow, procedural REC/viewfinder)
        put(map, PostFxPreset.builder("old_camera_vhs")
                .displayName("Old Camera VHS")
                .builtIn(true)
                .renderLayer(PostFxRenderLayer.BELOW_UI)
                .blendMode(PostFxBlendMode.OVERRIDE)
                .masterStrength(1.0f)
                .contrast(1.10f)
                .saturation(0.84f)
                .sepiaAmount(0.10f)
                .grainStrength(0.16f)
                .vignetteEnabled(true)
                .vignetteColor(0x060606)
                .vignetteRadius(0.82f)
                .vignetteSoftness(0.45f)
                .vignetteIntensity(0.42f)
                .customShaderId("builtin:analog_vhs")
                .customParams(0.95f, 0.65f, 0.45f, 0.14f)
                .build());

        // 4. cctv_green — live procedural green-phosphor security camera (crisp HUD/REC, scanlines, static, light vignette)
        put(map, PostFxPreset.builder("cctv_green")
                .displayName("CCTV Green")
                .builtIn(true)
                .renderLayer(PostFxRenderLayer.BELOW_UI)
                .blendMode(PostFxBlendMode.OVERRIDE)
                .masterStrength(1.0f)
                .contrast(1.18f)
                .saturation(0.22f)
                .barrelDistortion(0.04f)
                .vignetteEnabled(true)
                .vignetteColor(0x020A04)
                .vignetteRadius(0.76f)
                .vignetteSoftness(0.45f)
                .vignetteIntensity(0.48f)
                .customShaderId("builtin:cctv_cam")
                .customParams(0.40f, 0.58f, 1.0f, 0.90f)
                .customColor(0x88FF99)
                .build());

        // 5. film_noir — high-contrast black & white with subtle warm silver-halide grain
        put(map, PostFxPreset.builder("film_noir")
                .displayName("Film Noir")
                .builtIn(true)
                .renderLayer(PostFxRenderLayer.BELOW_UI)
                .blendMode(PostFxBlendMode.OVERRIDE)
                .masterStrength(1.0f)
                .exposure(-0.08f)
                .contrast(1.52f)
                .saturation(0.0f)
                .sepiaAmount(0.08f)
                .grainStrength(0.20f)
                .vignetteEnabled(true)
                .vignetteColor(0x050403)
                .vignetteRadius(0.70f)
                .vignetteSoftness(0.55f)
                .vignetteIntensity(0.65f)
                .build());

        // 6. monster_blood — roleplay monster vision: pulsing bloody edges overlay, crimson tint, heartbeat, contrast
        put(map, PostFxPreset.builder("monster_blood")
                .displayName("Monster Blood")
                .builtIn(true)
                .renderLayer(PostFxRenderLayer.ABOVE_HUD)
                .blendMode(PostFxBlendMode.NORMAL)
                .masterStrength(1.0f)
                .contrast(1.22f)
                .saturation(0.88f)
                .tintEnabled(true)
                .tintColor(0x880808)
                .tintOpacity(0.18f)
                .tintBlendMode(PostFxBlendMode.MULTIPLY)
                .vignetteEnabled(true)
                .vignetteColor(0x4A0000)
                .vignetteRadius(0.68f)
                .vignetteSoftness(0.52f)
                .vignetteIntensity(0.65f)
                .vignetteBlendMode(PostFxBlendMode.MULTIPLY)
                .addOverlay(new PostFxOverlayLayer(
                        PostFxOverlayLayer.BUILTIN_MONSTER_BLOOD, 0.82f, PostFxBlendMode.NORMAL,
                        1.0f, 0.0f, 0.0f, 0.06f, false, 0xCC1111))
                .addModulator(new PostFxModulator(
                        PostFxModulator.Target.OVERLAY_OPACITY, PostFxModulator.Waveform.PULSE_HEARTBEAT,
                        1.15f, 0.55f, 0.95f, 0.0f, 0.45f))
                .addModulator(new PostFxModulator(
                        PostFxModulator.Target.VIGNETTE_INTENSITY, PostFxModulator.Waveform.PULSE_HEARTBEAT,
                        1.15f, 0.48f, 0.78f, 0.0f, 0.45f))
                .build());

        // 7. monster_hunter — predatory hybrid night/thermal vision with crimson vignette
        put(map, PostFxPreset.builder("monster_hunter")
                .displayName("Monster Hunter")
                .builtIn(true)
                .renderLayer(PostFxRenderLayer.BELOW_UI)
                .blendMode(PostFxBlendMode.OVERRIDE)
                .masterStrength(1.0f)
                .contrast(1.30f)
                .saturation(0.45f)
                .nightVisionStrength(0.35f)
                .nightVisionColor(0xCC2222)
                .thermalStrength(0.42f)
                .thermalRange(48.0f)
                .vignetteEnabled(true)
                .vignetteColor(0x550000)
                .vignetteRadius(0.65f)
                .vignetteSoftness(0.48f)
                .vignetteIntensity(0.72f)
                .vignetteBlendMode(PostFxBlendMode.MULTIPLY)
                .grainStrength(0.14f)
                .build());

        // 8. night_vision — classic green-phosphor NVG with gain boost, noise, goggles mask
        put(map, PostFxPreset.builder("night_vision")
                .displayName("Night Vision")
                .builtIn(true)
                .renderLayer(PostFxRenderLayer.BELOW_UI)
                .blendMode(PostFxBlendMode.OVERRIDE)
                .masterStrength(1.0f)
                .exposure(0.85f)
                .contrast(1.20f)
                .saturation(0.15f)
                .nightVisionStrength(0.95f)
                .nightVisionColor(0x3CFF68)
                .grainStrength(0.22f)
                .scanlineStrength(0.16f)
                .scanlineDensity(540.0f)
                .vignetteEnabled(true)
                .vignetteColor(0x010902)
                .vignetteRadius(0.66f)
                .vignetteSoftness(0.35f)
                .vignetteIntensity(0.75f)
                .addOverlay(new PostFxOverlayLayer(
                        PostFxOverlayLayer.BUILTIN_NVG_GOGGLES, 0.90f, PostFxBlendMode.NORMAL,
                        1.0f, 0.0f, 0.0f, 0.0f, false, 0xFFFFFF))
                .build());

        // 9. thermal_vision — 4-stop depth + luminance FLIR palette
        put(map, PostFxPreset.builder("thermal_vision")
                .displayName("Thermal Vision")
                .builtIn(true)
                .renderLayer(PostFxRenderLayer.BELOW_UI)
                .blendMode(PostFxBlendMode.OVERRIDE)
                .masterStrength(1.0f)
                .thermalStrength(1.0f)
                .thermalRange(72.0f)
                .contrast(1.15f)
                .grainStrength(0.10f)
                .scanlineStrength(0.14f)
                .scanlineDensity(480.0f)
                .vignetteEnabled(true)
                .vignetteColor(0x040212)
                .vignetteRadius(0.78f)
                .vignetteSoftness(0.42f)
                .vignetteIntensity(0.55f)
                .build());

        // 10. sonar_pulse — expanding depth sonar wave with luminous edge outlines
        put(map, PostFxPreset.builder("sonar_pulse")
                .displayName("Sonar Pulse")
                .builtIn(true)
                .renderLayer(PostFxRenderLayer.BELOW_UI)
                .blendMode(PostFxBlendMode.OVERRIDE)
                .masterStrength(1.0f)
                .exposure(-0.35f)
                .saturation(0.25f)
                .sonarEnabled(true)
                .sonarColor(0x33EEFF)
                .sonarSpeed(26.0f)
                .sonarRange(80.0f)
                .sonarWidth(5.5f)
                .edgeOutlineStrength(0.55f)
                .edgeColor(0x44DDFF)
                .edgeThreshold(0.12f)
                .vignetteEnabled(true)
                .vignetteColor(0x020A12)
                .vignetteRadius(0.74f)
                .vignetteSoftness(0.50f)
                .vignetteIntensity(0.55f)
                .build());

        // 11. negative_anomaly — color inversion (NEGATIVE) with pulsing distortion & chromatic aberration
        put(map, PostFxPreset.builder("negative_anomaly")
                .displayName("Negative Anomaly")
                .builtIn(true)
                .renderLayer(PostFxRenderLayer.BELOW_UI)
                .blendMode(PostFxBlendMode.NEGATIVE)
                .masterStrength(1.0f)
                .invertAmount(0.92f)
                .chromaticAberration(0.014f)
                .waveDistortionStrength(0.16f)
                .waveDistortionSpeed(3.2f)
                .contrast(1.25f)
                .addModulator(new PostFxModulator(
                        PostFxModulator.Target.INVERT, PostFxModulator.Waveform.SINE,
                        0.65f, 0.72f, 1.0f, 0.0f, 0.5f))
                .addModulator(new PostFxModulator(
                        PostFxModulator.Target.CHROMATIC, PostFxModulator.Waveform.NOISE_1D,
                        1.4f, 0.006f, 0.022f, 0.25f, 0.5f))
                .build());

        // 12. flashbang — sharp white flash ABOVE_HUD + ADD with exponential decay & brief blur
        put(map, PostFxPreset.builder("flashbang")
                .displayName("Flashbang")
                .builtIn(true)
                .renderLayer(PostFxRenderLayer.ABOVE_HUD)
                .blendMode(PostFxBlendMode.ADD)
                .masterStrength(1.0f)
                .tintEnabled(true)
                .tintColor(0xFFFFFF)
                .tintOpacity(0.98f)
                .tintBlendMode(PostFxBlendMode.ADD)
                .blurStrength(0.65f)
                .exposure(1.2f)
                .addModulator(new PostFxModulator(
                        PostFxModulator.Target.TINT_OPACITY, PostFxModulator.Waveform.EXP_DECAY,
                        0.22f, 0.0f, 1.0f, 0.0f, 0.35f))
                .build());

        // 13. blackout — smooth full black screen fill ABOVE_HUD for cutscenes/transitions
        put(map, PostFxPreset.builder("blackout")
                .displayName("Blackout")
                .builtIn(true)
                .renderLayer(PostFxRenderLayer.ABOVE_HUD)
                .blendMode(PostFxBlendMode.NORMAL)
                .masterStrength(1.0f)
                .tintEnabled(true)
                .tintColor(0x000000)
                .tintOpacity(1.0f)
                .tintBlendMode(PostFxBlendMode.NORMAL)
                .build());

        // 14. frost_edges — refractive crystalline Voronoi ice facets + frosted border rime
        put(map, PostFxPreset.builder("frost_edges")
                .displayName("Frost Edges")
                .builtIn(true)
                .renderLayer(PostFxRenderLayer.BELOW_UI)
                .blendMode(PostFxBlendMode.NORMAL)
                .masterStrength(1.0f)
                .temperature(-0.42f)
                .saturation(0.86f)
                .exposure(0.05f)
                .tintEnabled(true)
                .tintColor(0x99D8FF)
                .tintOpacity(0.10f)
                .tintBlendMode(PostFxBlendMode.SCREEN)
                .customShaderId("builtin:frost_refract")
                .customParams(0.95f, 0.90f, 1.0f, 0.55f)
                .customColor(0xB8E8FF)
                .addOverlay(new PostFxOverlayLayer(
                        PostFxOverlayLayer.BUILTIN_FROST_EDGES, 0.48f, PostFxBlendMode.SCREEN,
                        1.0f, 0.0f, 0.0f, 0.0f, false, 0xE6F7FF))
                .build());

        // 15. heat_mirage — convective rising heat-haze refraction + warm golden grading
        put(map, PostFxPreset.builder("heat_mirage")
                .displayName("Heat Mirage")
                .builtIn(true)
                .renderLayer(PostFxRenderLayer.BELOW_UI)
                .blendMode(PostFxBlendMode.OVERRIDE)
                .masterStrength(1.0f)
                .exposure(0.14f)
                .contrast(1.10f)
                .saturation(1.16f)
                .temperature(0.48f)
                .tintEnabled(true)
                .tintColor(0xFFAA44)
                .tintOpacity(0.12f)
                .tintBlendMode(PostFxBlendMode.SOFT_LIGHT)
                .customShaderId("builtin:heat_shimmer")
                .customParams(1.0f, 1.1f, 0.45f, 0.45f)
                .customColor(0xFF9933)
                .vignetteEnabled(true)
                .vignetteColor(0x3A1804)
                .vignetteRadius(0.82f)
                .vignetteSoftness(0.55f)
                .vignetteIntensity(0.28f)
                .build());

        // 16. underwater_abyss — physical RGB depth water absorption + animated Voronoi caustics + fluid refraction
        put(map, PostFxPreset.builder("underwater_abyss")
                .displayName("Underwater Abyss")
                .builtIn(true)
                .renderLayer(PostFxRenderLayer.BELOW_UI)
                .blendMode(PostFxBlendMode.OVERRIDE)
                .masterStrength(1.0f)
                .exposure(-0.18f)
                .contrast(1.08f)
                .saturation(0.84f)
                .temperature(-0.45f)
                .customShaderId("builtin:underwater_caustics")
                .customParams(0.85f, 0.85f, 24.0f, 1.0f)
                .customColor(0x1477AA)
                .vignetteEnabled(true)
                .vignetteColor(0x020A18)
                .vignetteRadius(0.70f)
                .vignetteSoftness(0.52f)
                .vignetteIntensity(0.48f)
                .build());

        // 17. water_lens — real sliding refractive raindrops, wet trails & misty glass condensation (GLSL optical shader)
        put(map, PostFxPreset.builder("water_lens")
                .displayName("Water on Lens")
                .builtIn(true)
                .renderLayer(PostFxRenderLayer.BELOW_UI)
                .blendMode(PostFxBlendMode.NORMAL)
                .masterStrength(1.0f)
                .temperature(-0.10f)
                .customShaderId("builtin:rain_lens")
                .customParams(1.0f, 1.0f, 1.0f, 0.32f)
                .customColor(0xD8F2FF)
                .build());

        // 18. burning — molten fire & embers framing screen edges with flickering warm heat
        put(map, PostFxPreset.builder("burning")
                .displayName("Burning")
                .builtIn(true)
                .renderLayer(PostFxRenderLayer.BELOW_UI)
                .blendMode(PostFxBlendMode.NORMAL)
                .masterStrength(1.0f)
                .temperature(0.45f)
                .contrast(1.14f)
                .waveDistortionStrength(0.14f)
                .waveDistortionSpeed(7.5f)
                .vignetteEnabled(true)
                .vignetteColor(0xFF4500)
                .vignetteRadius(0.74f)
                .vignetteSoftness(0.50f)
                .vignetteIntensity(0.42f)
                .vignetteBlendMode(PostFxBlendMode.ADD)
                .addOverlay(new PostFxOverlayLayer(
                        PostFxOverlayLayer.BUILTIN_BURNING_EDGES, 0.85f, PostFxBlendMode.SCREEN,
                        1.02f, 0.0f, 0.0f, 0.05f, false, 0xFFAA44))
                .addModulator(new PostFxModulator(
                        PostFxModulator.Target.OVERLAY_OPACITY, PostFxModulator.Waveform.FLICKER,
                        2.8f, 0.62f, 0.96f, 0.0f, 0.5f))
                .build());

        // 19. hurt — sharp crimson damage impact pulse with brief vignette & chromatic kick
        put(map, PostFxPreset.builder("hurt")
                .displayName("Hurt")
                .builtIn(true)
                .renderLayer(PostFxRenderLayer.ABOVE_HUD)
                .blendMode(PostFxBlendMode.NORMAL)
                .masterStrength(1.0f)
                .chromaticAberration(0.012f)
                .tintEnabled(true)
                .tintColor(0xBB0808)
                .tintOpacity(0.24f)
                .tintBlendMode(PostFxBlendMode.MULTIPLY)
                .vignetteEnabled(true)
                .vignetteColor(0xCC0000)
                .vignetteRadius(0.62f)
                .vignetteSoftness(0.55f)
                .vignetteIntensity(0.75f)
                .vignetteBlendMode(PostFxBlendMode.NORMAL)
                .addModulator(new PostFxModulator(
                        PostFxModulator.Target.VIGNETTE_INTENSITY, PostFxModulator.Waveform.PULSE_HEARTBEAT,
                        1.35f, 0.45f, 0.85f, 0.0f, 0.35f))
                .build());

        // 20. poisoned — toxic green vignette, sickly tint shift & nauseous wave sway
        put(map, PostFxPreset.builder("poisoned")
                .displayName("Poisoned")
                .builtIn(true)
                .renderLayer(PostFxRenderLayer.BELOW_UI)
                .blendMode(PostFxBlendMode.NORMAL)
                .masterStrength(1.0f)
                .tintShift(0.32f)
                .saturation(0.88f)
                .waveDistortionStrength(0.14f)
                .waveDistortionSpeed(2.2f)
                .vignetteEnabled(true)
                .vignetteColor(0x227A14)
                .vignetteRadius(0.66f)
                .vignetteSoftness(0.52f)
                .vignetteIntensity(0.62f)
                .vignetteBlendMode(PostFxBlendMode.MULTIPLY)
                .addOverlay(new PostFxOverlayLayer(
                        PostFxOverlayLayer.BUILTIN_GOO_SLIME, 0.55f, PostFxBlendMode.NORMAL,
                        1.0f, 0.0f, 0.0f, 0.03f, false, 0x77EE33))
                .addModulator(new PostFxModulator(
                        PostFxModulator.Target.VIGNETTE_INTENSITY, PostFxModulator.Waveform.SINE,
                        0.75f, 0.42f, 0.72f, 0.0f, 0.5f))
                .build());

        // 21. scifi_shield — glowing holographic cyan energy shield hexagon grid
        put(map, PostFxPreset.builder("scifi_shield")
                .displayName("Sci-Fi Shield")
                .builtIn(true)
                .renderLayer(PostFxRenderLayer.BELOW_UI)
                .blendMode(PostFxBlendMode.NORMAL)
                .masterStrength(1.0f)
                .tintEnabled(true)
                .tintColor(0x18B8FF)
                .tintOpacity(0.08f)
                .tintBlendMode(PostFxBlendMode.SCREEN)
                .addOverlay(new PostFxOverlayLayer(
                        PostFxOverlayLayer.BUILTIN_SCIFI_SHIELD, 0.78f, PostFxBlendMode.ADD,
                        1.0f, 0.0f, 0.0f, 0.02f, false, 0x44EEFF))
                .addModulator(new PostFxModulator(
                        PostFxModulator.Target.OVERLAY_OPACITY, PostFxModulator.Waveform.SINE,
                        1.1f, 0.55f, 0.88f, 0.0f, 0.5f))
                .build());

        // 22. speed_lines — true GPU 8-tap radial zoom motion blur + subtle peripheral prism split
        put(map, PostFxPreset.builder("speed_lines")
                .displayName("Speed")
                .builtIn(true)
                .renderLayer(PostFxRenderLayer.BELOW_UI)
                .blendMode(PostFxBlendMode.NORMAL)
                .masterStrength(1.0f)
                .customShaderId("builtin:radial_speed")
                .customParams(1.0f, 0.28f, 0.65f, 0.0f)
                .build());

        // 23. anime_speed — dramatic high-contrast manga/anime rush lines + radial motion blur
        put(map, PostFxPreset.builder("anime_speed")
                .displayName("Anime Speed")
                .builtIn(true)
                .renderLayer(PostFxRenderLayer.ABOVE_HUD)
                .blendMode(PostFxBlendMode.NORMAL)
                .masterStrength(1.0f)
                .contrast(1.16f)
                .saturation(1.15f)
                .customShaderId("builtin:radial_speed")
                .customParams(0.65f, 0.34f, 0.45f, 0.0f)
                .addOverlay(new PostFxOverlayLayer(
                        PostFxOverlayLayer.BUILTIN_ANIME_SPEED, 0.78f, PostFxBlendMode.SCREEN,
                        1.0f, 0.0f, 0.0f, 0.08f, false, 0xFFFFFF))
                .addModulator(new PostFxModulator(
                        PostFxModulator.Target.OVERLAY_OPACITY, PostFxModulator.Waveform.FLICKER,
                        9.0f, 0.62f, 0.92f, 0.0f, 0.5f))
                .build());

        // 24. drunk — swaying camera roll + true dual-ghost double vision + breathing radial swirl
        put(map, PostFxPreset.builder("drunk")
                .displayName("Drunk")
                .builtIn(true)
                .renderLayer(PostFxRenderLayer.BELOW_UI)
                .blendMode(PostFxBlendMode.OVERRIDE)
                .masterStrength(1.0f)
                .temperature(0.16f)
                .saturation(1.10f)
                .customShaderId("builtin:drunk_double")
                .customParams(1.0f, 1.0f, 0.85f, 0.25f)
                .vignetteEnabled(true)
                .vignetteColor(0x1E1206)
                .vignetteRadius(0.76f)
                .vignetteSoftness(0.55f)
                .vignetteIntensity(0.38f)
                .build());

        // 25. charmed — dreamy rose-magenta glow, soft pastel contrast & gentle heartbeat bloom
        put(map, PostFxPreset.builder("charmed")
                .displayName("Charmed")
                .builtIn(true)
                .renderLayer(PostFxRenderLayer.BELOW_UI)
                .blendMode(PostFxBlendMode.NORMAL)
                .masterStrength(1.0f)
                .exposure(0.14f)
                .saturation(1.22f)
                .tintShift(-0.28f)
                .blurStrength(0.12f)
                .tintEnabled(true)
                .tintColor(0xFF77CC)
                .tintOpacity(0.16f)
                .tintBlendMode(PostFxBlendMode.SOFT_LIGHT)
                .vignetteEnabled(true)
                .vignetteColor(0xFF44AA)
                .vignetteRadius(0.68f)
                .vignetteSoftness(0.60f)
                .vignetteIntensity(0.56f)
                .vignetteBlendMode(PostFxBlendMode.SCREEN)
                .addModulator(new PostFxModulator(
                        PostFxModulator.Target.VIGNETTE_INTENSITY, PostFxModulator.Waveform.SINE,
                        0.85f, 0.38f, 0.68f, 0.0f, 0.5f))
                .build());

        // 26. glitch — balanced cyberpunk digital glitch with scanlines & chromatic tear
        put(map, PostFxPreset.builder("glitch")
                .displayName("Glitch")
                .builtIn(true)
                .renderLayer(PostFxRenderLayer.BELOW_UI)
                .blendMode(PostFxBlendMode.OVERRIDE)
                .masterStrength(1.0f)
                .glitchStrength(0.45f)
                .glitchSpeed(8.5f)
                .chromaticAberration(0.014f)
                .scanlineStrength(0.22f)
                .scanlineDensity(420.0f)
                .grainStrength(0.12f)
                .build());

        // 27. glitch_strong — severe animated cyber-glitch corruption, datamosh blocks & burst RGB split
        put(map, PostFxPreset.builder("glitch_strong")
                .displayName("Glitch - Strong")
                .builtIn(true)
                .renderLayer(PostFxRenderLayer.ABOVE_HUD)
                .blendMode(PostFxBlendMode.OVERRIDE)
                .masterStrength(1.0f)
                .scanlineStrength(0.32f)
                .scanlineDensity(320.0f)
                .grainStrength(0.22f)
                .contrast(1.18f)
                .customShaderId("builtin:cyber_glitch")
                .customParams(1.15f, 1.45f, 1.0f, 1.25f)
                .build());

        // 28. glitch_borders — live procedural RGB artifact blocks framing only screen borders
        put(map, PostFxPreset.builder("glitch_borders")
                .displayName("Glitch - Borders Only")
                .builtIn(true)
                .renderLayer(PostFxRenderLayer.ABOVE_HUD)
                .blendMode(PostFxBlendMode.NORMAL)
                .masterStrength(1.0f)
                .chromaticAberration(0.006f)
                .customShaderId("builtin:glitch_borders")
                .customParams(1.0f, 1.0f, 0.30f, 1.0f)
                .build());

        // 29. healed — uplifting emerald-gold restorative glow around screen edges
        put(map, PostFxPreset.builder("healed")
                .displayName("Healed")
                .builtIn(true)
                .renderLayer(PostFxRenderLayer.BELOW_UI)
                .blendMode(PostFxBlendMode.NORMAL)
                .masterStrength(1.0f)
                .exposure(0.16f)
                .saturation(1.15f)
                .tintEnabled(true)
                .tintColor(0x77FFAA)
                .tintOpacity(0.12f)
                .tintBlendMode(PostFxBlendMode.SCREEN)
                .vignetteEnabled(true)
                .vignetteColor(0x55FF99)
                .vignetteRadius(0.68f)
                .vignetteSoftness(0.62f)
                .vignetteIntensity(0.58f)
                .vignetteBlendMode(PostFxBlendMode.ADD)
                .addModulator(new PostFxModulator(
                        PostFxModulator.Target.VIGNETTE_INTENSITY, PostFxModulator.Waveform.SINE,
                        1.1f, 0.35f, 0.68f, 0.0f, 0.5f))
                .build());

        // 30. fear — claustrophobic breathing dolly-zoom tunnel warp, tremor & drained color
        put(map, PostFxPreset.builder("fear")
                .displayName("Fear")
                .builtIn(true)
                .renderLayer(PostFxRenderLayer.BELOW_UI)
                .blendMode(PostFxBlendMode.OVERRIDE)
                .masterStrength(1.0f)
                .exposure(-0.22f)
                .contrast(1.18f)
                .temperature(-0.24f)
                .grainStrength(0.18f)
                .customShaderId("builtin:psychosis_tunnel")
                .customParams(0.85f, 0.95f, 0.75f, 0.55f)
                .build());

        // 31. goo_slime — dripping acid/slime goo framing the camera edges
        put(map, PostFxPreset.builder("goo_slime")
                .displayName("Goo / Slime")
                .builtIn(true)
                .renderLayer(PostFxRenderLayer.BELOW_UI)
                .blendMode(PostFxBlendMode.NORMAL)
                .masterStrength(1.0f)
                .tintShift(0.16f)
                .addOverlay(new PostFxOverlayLayer(
                        PostFxOverlayLayer.BUILTIN_GOO_SLIME, 0.88f, PostFxBlendMode.NORMAL,
                        1.0f, 0.0f, 0.0f, 0.02f, false, 0x88FF44))
                .build());

        // 32. puke_nausea — sickly bile-yellow slime border + heavy queasy wave sway
        put(map, PostFxPreset.builder("puke_nausea")
                .displayName("Nausea / Puke")
                .builtIn(true)
                .renderLayer(PostFxRenderLayer.BELOW_UI)
                .blendMode(PostFxBlendMode.NORMAL)
                .masterStrength(1.0f)
                .tintShift(0.28f)
                .temperature(0.22f)
                .waveDistortionStrength(0.30f)
                .waveDistortionSpeed(2.6f)
                .blurStrength(0.14f)
                .addOverlay(new PostFxOverlayLayer(
                        PostFxOverlayLayer.BUILTIN_GOO_SLIME, 0.82f, PostFxBlendMode.NORMAL,
                        1.0f, 0.0f, 0.0f, 0.04f, false, 0xB8B82A))
                .build());

        // 33. muddy_lens — earthy mud & grime splattered around camera borders
        put(map, PostFxPreset.builder("muddy_lens")
                .displayName("Muddy Lens")
                .builtIn(true)
                .renderLayer(PostFxRenderLayer.BELOW_UI)
                .blendMode(PostFxBlendMode.NORMAL)
                .masterStrength(1.0f)
                .saturation(0.90f)
                .addOverlay(new PostFxOverlayLayer(
                        PostFxOverlayLayer.BUILTIN_MUDDY_LENS, 0.90f, PostFxBlendMode.NORMAL,
                        1.0f, 0.0f, 0.0f, 0.0f, false, 0xFFFFFF))
                .build());

        // 34. radiation — high-energy ionizing retinal phosphenes, Cherenkov flashes & cosmic-ray streaks
        put(map, PostFxPreset.builder("radiation")
                .displayName("Radiation")
                .builtIn(true)
                .renderLayer(PostFxRenderLayer.BELOW_UI)
                .blendMode(PostFxBlendMode.OVERRIDE)
                .masterStrength(1.0f)
                .exposure(0.03f)
                .contrast(1.08f)
                .saturation(0.86f)
                .tintShift(0.06f)
                .grainStrength(0.04f)
                .chromaticAberration(0.005f)
                .vignetteEnabled(true)
                .vignetteColor(0x0A1614)
                .vignetteRadius(0.78f)
                .vignetteSoftness(0.52f)
                .vignetteIntensity(0.32f)
                .customShaderId("builtin:radiation_particles")
                .customParams(1.15f, 1.15f, 1.10f, 0.14f)
                .addModulator(new PostFxModulator(
                        PostFxModulator.Target.EXPOSURE, PostFxModulator.Waveform.SINE,
                        1.8f, -0.02f, 0.06f, 0.0f, 0.5f))
                .build());

        // 35. cracked_visor — tactical helmet cracked glass overlay with subtle dark rim
        put(map, PostFxPreset.builder("cracked_visor")
                .displayName("Cracked Visor")
                .builtIn(true)
                .renderLayer(PostFxRenderLayer.ABOVE_HUD)
                .blendMode(PostFxBlendMode.NORMAL)
                .masterStrength(1.0f)
                .addOverlay(new PostFxOverlayLayer(
                        PostFxOverlayLayer.BUILTIN_CRACKED_VISOR, 0.92f, PostFxBlendMode.NORMAL,
                        1.0f, 0.0f, 0.0f, 0.0f, false, 0xFFFFFF))
                .build());

        // 36. dream_flashback — soft nostalgic pastel glow, warm sepia & gentle dreamy blur
        put(map, PostFxPreset.builder("dream_flashback")
                .displayName("Dream / Flashback")
                .builtIn(true)
                .renderLayer(PostFxRenderLayer.BELOW_UI)
                .blendMode(PostFxBlendMode.OVERRIDE)
                .masterStrength(1.0f)
                .exposure(0.24f)
                .contrast(0.92f)
                .saturation(0.62f)
                .sepiaAmount(0.45f)
                .blurStrength(0.18f)
                .vignetteEnabled(true)
                .vignetteColor(0xFFF4DC)
                .vignetteRadius(0.70f)
                .vignetteSoftness(0.65f)
                .vignetteIntensity(0.52f)
                .vignetteBlendMode(PostFxBlendMode.SCREEN)
                .build());

        // 37. camera_shake — trauma-noise XY + roll screen shake & impact chromatic kick
        put(map, PostFxPreset.builder("camera_shake")
                .displayName("Camera Shake")
                .builtIn(true)
                .renderLayer(PostFxRenderLayer.BELOW_UI)
                .blendMode(PostFxBlendMode.NORMAL)
                .masterStrength(1.0f)
                .customShaderId("builtin:camera_shake")
                .customParams(1.0f, 1.2f, 0.70f, 0.55f)
                .build());

        // 38. solarize_anomaly — Sabattier solarization + hue drift + expanding depth ripple
        put(map, PostFxPreset.builder("solarize_anomaly")
                .displayName("Solarize Anomaly")
                .builtIn(true)
                .renderLayer(PostFxRenderLayer.BELOW_UI)
                .blendMode(PostFxBlendMode.OVERRIDE)
                .masterStrength(1.0f)
                .customShaderId("builtin:solarize_anomaly")
                .customParams(0.82f, 0.45f, 0.65f, 0.45f)
                .customColor(0xBB66FF)
                .build());

        // 39. shockwave_pulse — expanding refractive shockwave ring with prism dispersion
        put(map, PostFxPreset.builder("shockwave_pulse")
                .displayName("Shockwave Pulse")
                .builtIn(true)
                .renderLayer(PostFxRenderLayer.BELOW_UI)
                .blendMode(PostFxBlendMode.NORMAL)
                .masterStrength(1.0f)
                .customShaderId("builtin:shockwave_pulse")
                .customParams(0.75f, 1.1f, 0.12f, 0.85f)
                .customColor(0x66EEFF)
                .build());

        // 40. cyber_glitch — rhythmic animated digital block glitch & burst RGB separation
        put(map, PostFxPreset.builder("cyber_glitch")
                .displayName("Cyber Glitch")
                .builtIn(true)
                .renderLayer(PostFxRenderLayer.BELOW_UI)
                .blendMode(PostFxBlendMode.OVERRIDE)
                .masterStrength(1.0f)
                .customShaderId("builtin:cyber_glitch")
                .customParams(0.75f, 0.95f, 1.0f, 0.85f)
                .build());

        PRESETS = Collections.unmodifiableMap(map);
    }

    private BuiltInPresets() {
    }

    private static void put(final Map<String, PostFxPreset> map, final PostFxPreset preset) {
        map.put(preset.id(), preset);
    }

    public static Map<String, PostFxPreset> allMap() {
        return PRESETS;
    }

    public static Collection<PostFxPreset> all() {
        return PRESETS.values();
    }

    @Nullable
    public static PostFxPreset get(final String id) {
        if (id == null) {
            return null;
        }
        return PRESETS.get(PostFxPreset.sanitizeId(id));
    }

    public static boolean contains(final String id) {
        return get(id) != null;
    }
}
