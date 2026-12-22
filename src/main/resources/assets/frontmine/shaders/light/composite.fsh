#version 150
#include "common.glsl"

// FrontMine Custom Lights: final bilateral-upsample composite pass (derived from cotiipriv/customlights, CC0-1.0).
// Supports isolated full-res pass (LightingFull) for shadowed/animated lights alongside half-res Lighting.
// Writes the final color of lit pixels (no blending); unlit pixels are discarded.

uniform sampler2D Lighting;
uniform sampler2D LightingFull;
uniform sampler2D Atmosphere;
uniform sampler2D SceneColor;
// The game's own light where the camera is (0..1): a smooth stand-in for how lit the area already is
uniform float AreaLight;
// > 0 when True Darkness compatibility lifted the vanilla lightmap floor to preserve block/entity albedo
uniform float DarknessFloor;
// 1 when PostFX Night Vision is active so lifted True Darkness floor stays intact for uber.fsh AGC
uniform int SkipDarkRestore;
uniform sampler2D WorldDepth;
uniform sampler2D HandDepth;
uniform int HasHand;
uniform int HasLights;
uniform int HasAtmosphere;
uniform int HasFullLighting;
// Size of the lighting + G-buffer target, and of the atmosphere target
uniform vec2 TargetSize;
uniform vec2 HazeSize;

out vec4 fragColor;

bool isEmpty(vec4 value) {
    return value.a <= 0.0005 && max(value.r, max(value.g, value.b)) <= 0.0005;
}

// Depth at a point of the G-buffer (the sky is far away)
float lowDepth(vec2 uv) {
    float storedDepth = texture(GBuffer, uv).a;
    return storedDepth == 0.0 ? 1.0e5 : abs(storedDepth);
}

// Full resolution depth of this pixel
float pixelDepth(vec2 uv) {
    float depth;
    if (HasHand == 1 && farness(texture(HandDepth, uv).r) < 1.0) {
        return -viewPosition(HandDepth, InvHandProjection, uv, depth).z;
    }
    vec3 view = viewPosition(WorldDepth, InvWorldProjection, uv, depth);
    return depth >= 1.0 ? 1.0e5 : -view.z;
}

float peakOf(vec3 color) {
    return max(max(color.r, color.g), color.b);
}

// Depth-aware 4x4 bilateral blend of low-resolution texels around this pixel
vec4 upsample(sampler2D source, vec2 size, float depth, bool sharp, out bool empty) {
    if (all(greaterThanEqual(size, ScreenSize - 0.5))) {
        // Full resolution: every pixel has its own value, nothing to blend
        vec4 own = texelFetch(source, ivec2(gl_FragCoord.xy), 0);
        empty = isEmpty(own);
        return own;
    }
    vec2 coord = gl_FragCoord.xy * (size / ScreenSize) - 0.5;
    ivec2 base = ivec2(floor(coord));
    vec2 fraction = coord - vec2(base);
    ivec2 limit = ivec2(size) - 1;
    vec4 sum = vec4(0.0);
    float weights = 0.0;
    vec4 nearest = vec4(0.0);
    float nearestDifference = 1.0e9;
    for (int y = -1; y <= 2; y++) {
        for (int x = -1; x <= 2; x++) {
            vec2 offset = vec2(x, y) - fraction;
            float spatial = max(0.0, 1.0 - length(offset) / 1.9);
            if (spatial <= 0.0) {
                continue;
            }
            ivec2 texel = clamp(base + ivec2(x, y), ivec2(0), limit);
            vec4 value = texelFetch(source, texel, 0);
            float difference = abs(lowDepth((vec2(texel) + 0.5) / size) - depth);
            float slack = sharp ? 0.01 + depth * depth * 0.0002 : 0.12 + depth * depth * 0.0025;
            float similar = 1.0 / (1.0 + difference * difference / slack);
            float weight = spatial * similar;
            sum += value * weight;
            weights += weight;
            if (difference < nearestDifference) {
                nearestDifference = difference;
                nearest = value;
            }
        }
    }
    // Nothing near enough in depth: leave the pixel alone instead of borrowing light from behind an edge
    vec4 result = weights > 0.05 ? sum / weights : (!sharp || nearestDifference < max(0.25, depth * 0.05) ? nearest : vec4(0.0));
    empty = isEmpty(result);
    return result;
}

// Whether the low resolution texels around this pixel hold something (one filtered read of the 2x2 nearest)
bool nearbyLight(sampler2D source) {
    return !isEmpty(texture(source, gl_FragCoord.xy / ScreenSize) * 4.0);
}

// Hue-preserving proportional restore: collapses all lifted pitch-black True Darkness pixels
// (peak <= floorVal * 1.02, incl. white snow/quartz at exact 8/255) strictly to 0.000 while leaving
// dim moonlit wood / dark blocks (peak >= floorVal * 1.45, ~11.6/255) 100% untouched!
vec3 restoreTrueDarkness(vec3 scene, float floorVal) {
    float p = peakOf(scene);
    float keep = smoothstep(floorVal * 1.02, floorVal * 1.45, p);
    return scene * keep;
}

void main() {
    // Most of the screen has no light at all: stop before any real work (unless restoring True Darkness floor)
    bool lit = HasLights == 1 && nearbyLight(Lighting);
    vec4 fullLight = HasFullLighting == 1 ? texelFetch(LightingFull, ivec2(gl_FragCoord.xy), 0) : vec4(0.0);
    bool fullLit = HasFullLighting == 1 && !isEmpty(fullLight);
    bool hazy = HasAtmosphere == 1 && nearbyLight(Atmosphere);
    vec2 uv = gl_FragCoord.xy / ScreenSize;
    if (!lit && !fullLit && !hazy) {
        if (DarknessFloor <= 0.0001 || SkipDarkRestore == 1) {
            discard;
        }
        bool isHandPx = HasHand == 1 && farness(texture(HandDepth, uv).r) < 1.0;
        if (!isHandPx && farness(texture(WorldDepth, uv).r) >= 1.0) {
            discard; // sky / stars / moon are never darkened by the lightmap
        }
        vec3 rawScene = texture(SceneColor, uv).rgb;
        fragColor = vec4(restoreTrueDarkness(rawScene, DarknessFloor), 1.0);
        return;
    }
    float depth = pixelDepth(uv);
    bool noLight = true;
    bool noHaze = true;
    vec4 light = lit ? upsample(Lighting, TargetSize, depth, true, noLight) : vec4(0.0);
    if (fullLit) {
        light.rgb += fullLight.rgb;
        light.a = 1.0 - (1.0 - clamp(light.a, 0.0, 1.0)) * (1.0 - clamp(fullLight.a, 0.0, 1.0));
        noLight = false;
    }
    vec4 haze = hazy ? upsample(Atmosphere, HazeSize, depth, false, noHaze) : vec4(0.0);
    vec3 rawScene = texture(SceneColor, uv).rgb;
    vec3 scene = (DarknessFloor > 0.0001 && SkipDarkRestore == 0 && depth < 1.0e4)
            ? restoreTrueDarkness(rawScene, DarknessFloor)
            : rawScene;
    if (noLight && noHaze) {
        if (DarknessFloor > 0.0001 && SkipDarkRestore == 0 && depth < 1.0e4) {
            fragColor = vec4(scene, 1.0);
            return;
        }
        discard;
    }

    vec3 smoothArriving = vec3(0.0);
    vec3 surface = vec3(0.0);
    float surfaceSolid = 0.0;
    vec3 surfaceSolidColor = vec3(0.0);
    if (!noLight && peakOf(light.rgb) > 0.0005 && depth < 1.0e4) {
        // Several strong lights together ease off instead of burning to white (a single light is left as it is)
        vec3 rawArriving = max(light.rgb, 0.0);
        float rawArrPeak = peakOf(rawArriving);
        vec3 arriving = rawArriving * (1.15 / (1.0 + rawArrPeak * 0.15));
        smoothArriving = arriving;
        vec3 albedoLit;
        if (DarknessFloor > 0.0001) {
            // Strictly monotonic scalar scaling preserves RGB hue (zero per-channel inversion!)
            // p <= 1.0: pitch-black True Darkness -> exact true albedo (rawScene / DarknessFloor)
            // p >  1.0: vanilla torchlit block -> gently saturates near 1.0 + 0.11*log(p) so
            //           shining a flashlight onto a distant campfire/torch NEVER blows out to white/pink!
            float p = peakOf(rawScene) / max(DarknessFloor, 1.0e-3);
            float scale = (p <= 1.0)
                    ? (1.0 / max(DarknessFloor, 1.0e-3))
                    : ((1.0 + 0.11 * log(max(p, 1.0))) / max(peakOf(rawScene), 1.0e-4));
            albedoLit = rawScene * scale;
        } else {
            albedoLit = rawScene;
        }
        vec3 litAdd = albedoLit * arriving;
        // Protect already blazing-emissive pixels (e.g. Point Blank muzzle flash, fire, lava) from light washout
        float headroom = mix(1.0, 0.08, smoothstep(0.55, 0.96, peakOf(scene)));
        surface = litAdd * headroom;
        // Soft filmic highlight roll-off at normal light intensities (releases cleanly for extreme rawArrPeak > 8.0)
        vec3 rolledSurface = surface / (vec3(1.0) + max(surface - vec3(1.2), vec3(0.0)) * 0.45);
        surface = mix(rolledSurface, surface, smoothstep(6.5, 10.0, rawArrPeak));
        // Extreme surface lighting (intensity 12..20 or high luminosity, even with atmosphere == 0)
        // blows out cleanly toward full vivid/white-hot brightness instead of getting crushed by area roll-off.
        vec3 rawSurface = albedoLit * rawArriving * headroom;
        float rawSurfPeak = peakOf(rawSurface);
        float surfaceDrive = max(rawSurfPeak, max(0.0, rawArrPeak - 18.0) * 0.35);
        if (surfaceDrive > 3.5) {
            surfaceSolid = smoothstep(3.5, 11.0, surfaceDrive);
            vec3 vividArr = rawArrPeak > 1.0e-4 ? rawArriving / rawArrPeak : vec3(0.0);
            vec3 vividSurf = rawSurfPeak > 1.0e-4 ? rawSurface / rawSurfPeak : vividArr;
            float arrDominance = smoothstep(5.0, 18.0, surfaceDrive);
            vec3 baseBlowout = mix(vividSurf, vividArr, arrDominance);
            float surfHotWhite = smoothstep(10.0, 36.0, surfaceDrive) * 0.80;
            surfaceSolidColor = mix(baseBlowout, vec3(1.0), surfHotWhite);
        }
    }
    // Volumetric atmosphere: stays soft & translucent at normal settings (airPeak <= 1.4),
    // smoothly transitioning to genuinely 100% opaque blinding light at high intensity/atmosphere/luminosity.
    vec3 rawAir = max(haze.rgb, 0.0);
    float airPeak = peakOf(rawAir);
    float solidAlpha = smoothstep(1.4, 5.2, airPeak);
    vec3 vividAir = airPeak > 1.0e-4 ? rawAir / airPeak : vec3(0.0);
    float hotWhite = smoothstep(12.0, 48.0, airPeak) * 0.78;
    vec3 solidColor = mix(vividAir, vec3(1.0), hotWhite);
    // Translucent volumetric layer (unchanged for normal/moderate lights)
    vec3 air = rawAir / (1.0 + airPeak * 0.6);
    float hazeAlpha = clamp(haze.a, 0.0, 0.95);
    float lightAlpha = clamp(light.a, 0.0, 1.0);
    float darkness = 1.0 - (1.0 - hazeAlpha) * (1.0 - lightAlpha);
    vec3 result = scene * (1.0 - darkness) + air + (1.0 - hazeAlpha) * surface;
    // Strong light rolls off softly towards white based on area brightness so texture contrast is preserved
    float areaBefore = AreaLight * 0.6;
    float area = areaBefore * (1.0 - darkness) + peakOf(air) + (1.0 - hazeAlpha) * 0.6 * peakOf(smoothArriving) * max(AreaLight, 1.0 / 6.0);
    float start = max(0.75, areaBefore);
    if (area > start) {
        float room = max(1.0 - start, 1.0e-3);
        result *= (start + room * (1.0 - exp(-(area - start) / room))) / area;
    }
    // Pixels still too bright ease into white softly (keeping their hue and some texture)
    float peak = peakOf(result);
    float shoulder = min(max(0.8, peakOf(scene)), 0.999);
    if (peak > shoulder) {
        float room = 1.0 - shoulder;
        result *= (shoulder + room * (1.0 - exp(-(peak - shoulder) / room))) / peak;
    }
    // Extreme lit surfaces and high-brightness volumetric cores bypass area darkening and occlude the background
    result = mix(result, surfaceSolidColor, surfaceSolid * (1.0 - hazeAlpha));
    result = mix(result, solidColor, solidAlpha);
    fragColor = vec4(result, 1.0);
}
