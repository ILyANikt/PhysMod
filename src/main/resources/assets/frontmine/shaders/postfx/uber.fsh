#version 150

#include "blend.glsl"

uniform sampler2D uSceneColor;
uniform sampler2D uWorldDepth;
uniform sampler3D uLut3D;
uniform sampler2D uOverlay0;
uniform sampler2D uOverlay1;

uniform vec2  uScreenSize;
uniform float uTime;
uniform float uNear;
uniform float uFar;
uniform int   uHasDepth;

uniform float uLayerWeight;
uniform int   uLayerBlendMode;

// Block 1: Tint fill
uniform int   uTintEnabled;
uniform vec3  uTintColor;
uniform float uTintOpacity;
uniform int   uTintBlendMode;

// Block 2: Color grading & 3D LUT
uniform float uExposure;
uniform float uContrast;
uniform float uSaturation;
uniform float uTemperature;
uniform float uTintShift;
uniform vec3  uLift;
uniform vec3  uGamma;
uniform vec3  uGain;
uniform float uInvertAmount;
uniform int   uHasLut;
uniform float uLutStrength;
uniform float uLutSize;

// Block 3: Vignette
uniform int   uVignetteEnabled;
uniform vec3  uVignetteColor;
uniform float uVignetteRadius;
uniform float uVignetteSoftness;
uniform float uVignetteIntensity;
uniform int   uVignetteBlendMode;

// Block 4: Overlays (0 and 1)
uniform int   uOverlay0Enabled;
uniform float uOverlay0Opacity;
uniform int   uOverlay0BlendMode;
uniform float uOverlay0Scale;
uniform vec2  uOverlay0Scroll;
uniform float uOverlay0Pulse;
uniform int   uOverlay0Repeat;
uniform vec3  uOverlay0Tint;

uniform int   uOverlay1Enabled;
uniform float uOverlay1Opacity;
uniform int   uOverlay1BlendMode;
uniform float uOverlay1Scale;
uniform vec2  uOverlay1Scroll;
uniform float uOverlay1Pulse;
uniform int   uOverlay1Repeat;
uniform vec3  uOverlay1Tint;

// Block 5: Retro / Camera / Depth-aware FX
uniform float uScanlineStrength;
uniform float uScanlineDensity;
uniform float uGrainStrength;
uniform float uChromaticAberration;
uniform float uGlitchStrength;
uniform float uGlitchSpeed;
uniform float uSepiaAmount;

uniform int   uDepthFogEnabled;
uniform vec3  uDepthFogColor;
uniform float uDepthFogStart;
uniform float uDepthFogDensity;

uniform float uNvgStrength;
uniform vec3  uNvgColor;
uniform float uDarknessFloor;

uniform float uThermalStrength;
uniform float uThermalRange;

// Sun-blind glare: amplified NVG / IR / Thermal sensors blow out to white around the solar disc
uniform mat4  uInvProj;
uniform mat4  uViewToWorld;
uniform vec3  uSunDirWorld;
uniform float uSunGlare;

uniform int   uSonarEnabled;
uniform vec3  uSonarColor;
uniform float uSonarSpeed;
uniform float uSonarRange;
uniform float uSonarWidth;

uniform float uEdgeStrength;
uniform vec3  uEdgeColor;
uniform float uEdgeThreshold;

in vec2 vUv;
out vec4 fragColor;

float hash12(vec2 p) {
    vec3 p3 = fract(vec3(p.xyx) * 0.1031);
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.x + p3.y) * p3.z);
}

float luma709(vec3 c) {
    return dot(c, vec3(0.2126, 0.7152, 0.0722));
}

vec3 thermalPalette(float heat) {
    float t = clamp(heat, 0.0, 1.0);
    vec3 c0 = vec3(0.03, 0.04, 0.26); // cold deep blue
    vec3 c1 = vec3(0.48, 0.06, 0.58); // cool purple/magenta
    vec3 c2 = vec3(0.98, 0.42, 0.04); // warm orange
    vec3 c3 = vec3(1.00, 0.98, 0.86); // hot incandescent white
    if (t < 0.333) {
        return mix(c0, c1, t * 3.0);
    } else if (t < 0.666) {
        return mix(c1, c2, (t - 0.333) * 3.0);
    }
    return mix(c2, c3, (t - 0.666) * 3.0);
}

float robertsDepthEdge(vec2 uv, vec2 texel) {
    float d00 = postfxLinearizeDepth(texture(uWorldDepth, clamp(uv + vec2(-texel.x, -texel.y), 0.0, 1.0)).r, uNear, uFar);
    float d11 = postfxLinearizeDepth(texture(uWorldDepth, clamp(uv + vec2( texel.x,  texel.y), 0.0, 1.0)).r, uNear, uFar);
    float d10 = postfxLinearizeDepth(texture(uWorldDepth, clamp(uv + vec2( texel.x, -texel.y), 0.0, 1.0)).r, uNear, uFar);
    float d01 = postfxLinearizeDepth(texture(uWorldDepth, clamp(uv + vec2(-texel.x,  texel.y), 0.0, 1.0)).r, uNear, uFar);
    float avg = max(0.25 * (d00 + d11 + d10 + d01), 0.5);
    float gx = (d00 - d11) / avg;
    float gy = (d10 - d01) / avg;
    return length(vec2(gx, gy));
}

float robertsLumaEdge(vec2 uv, vec2 texel) {
    float l00 = luma709(texture(uSceneColor, clamp(uv + vec2(-texel.x, -texel.y), 0.0, 1.0)).rgb);
    float l11 = luma709(texture(uSceneColor, clamp(uv + vec2( texel.x,  texel.y), 0.0, 1.0)).rgb);
    float l10 = luma709(texture(uSceneColor, clamp(uv + vec2( texel.x, -texel.y), 0.0, 1.0)).rgb);
    float l01 = luma709(texture(uSceneColor, clamp(uv + vec2(-texel.x,  texel.y), 0.0, 1.0)).rgb);
    return length(vec2(l00 - l11, l10 - l01));
}

vec3 applyOverlaySlot(
    vec3 col,
    sampler2D texSampler,
    float opacity,
    int blendMode,
    float scale,
    vec2 scroll,
    float pulse,
    int repeatTile,
    vec3 tint
) {
    if (opacity <= 0.001) {
        return col;
    }
    float baseScale = max(scale, 0.05);
    float effScale = (repeatTile == 1)
        ? max(baseScale * (1.0 + pulse * sin(uTime * 3.14159)), 0.05)
        : (abs(pulse) > 0.0001
            ? (max(baseScale, 1.02) + abs(pulse) * (0.5 + 0.5 * sin(uTime * 3.14159)))
            : baseScale);
    vec2 ovUv = (vUv - vec2(0.5)) / effScale + vec2(0.5) + scroll * uTime;
    if (repeatTile == 1) {
        ovUv = fract(ovUv);
    } else if (ovUv.x < 0.0 || ovUv.x > 1.0 || ovUv.y < 0.0 || ovUv.y > 1.0) {
        return col;
    }
    vec4 sampleCol = texture(texSampler, ovUv);
    float alpha = clamp(sampleCol.a * opacity, 0.0, 1.0);
    if (alpha <= 0.0005) {
        return col;
    }
    return applyBlendMode(col, sampleCol.rgb * tint, alpha, blendMode);
}

void main() {
    vec2 texel = vec2(1.0) / max(uScreenSize, vec2(1.0));
    vec3 origScene = texture(uSceneColor, vUv).rgb;

    // 1. Glitch horizontal row shift + Chromatic Aberration
    vec2 sampleUv = vUv;
    float extraChroma = 0.0;
    if (uGlitchStrength > 0.001) {
        float tStep = floor(uTime * uGlitchSpeed * 7.0);
        float band = floor(vUv.y * 42.0);
        float rnd = hash12(vec2(band, tStep));
        float burst = step(1.0 - clamp(uGlitchStrength * 0.55, 0.02, 0.85), rnd);
        float shift = (hash12(vec2(band + 13.7, tStep * 1.37)) - 0.5) * 0.09 * uGlitchStrength * burst;
        sampleUv.x = clamp(sampleUv.x + shift, 0.0, 1.0);
        extraChroma = burst * uGlitchStrength * 0.012;
    }

    vec3 col;
    float totalChroma = uChromaticAberration + extraChroma;
    if (totalChroma > 0.0001) {
        vec2 dir = (sampleUv - vec2(0.5)) * totalChroma;
        float r = texture(uSceneColor, clamp(sampleUv + dir, 0.0, 1.0)).r;
        float g = texture(uSceneColor, sampleUv).g;
        float b = texture(uSceneColor, clamp(sampleUv - dir, 0.0, 1.0)).b;
        col = vec3(r, g, b);
    } else if (uGlitchStrength > 0.001) {
        col = texture(uSceneColor, sampleUv).rgb;
    } else {
        col = origScene;
    }

    // 2. Depth linearization + Distant-Horizons-safe soft sky mask
    float rawDepth = 1.0;
    float linearDist = uFar;
    float worldMask = 0.0;
    bool needDepth = (uHasDepth == 1) && (
        uDepthFogEnabled == 1 ||
        uThermalStrength > 0.001 ||
        uSonarEnabled == 1 ||
        uEdgeStrength > 0.001 ||
        (uNvgStrength > 0.001 && uDarknessFloor > 0.0001)
    );
    if (needDepth) {
        rawDepth = texture(uWorldDepth, sampleUv).r;
        worldMask = 1.0 - smoothstep(0.9990, 0.9999, rawDepth);
        linearDist = postfxLinearizeDepth(rawDepth, uNear, uFar);
    }

    // 3. Depth-aware FX
    if (uDepthFogEnabled == 1 && worldMask > 0.001) {
        float fogDist = max(0.0, linearDist - uDepthFogStart);
        float fogAmt = (1.0 - exp(-fogDist * uDepthFogDensity * 0.06)) * worldMask;
        col = mix(col, uDepthFogColor, clamp(fogAmt, 0.0, 1.0));
    }

    if (uNvgStrength > 0.001) {
        vec3 nvgSrc = col;
        if (uDarknessFloor > 0.0001) {
            float nvgMask = (uHasDepth == 1) ? worldMask : 1.0;
            if (nvgMask > 0.001) {
                float recoverGain = mix(0.45, 0.78, clamp(uNvgStrength, 0.0, 1.0));
                vec3 recovered = col / max(uDarknessFloor, 1.0e-3);
                recovered = recovered / (1.0 + max(0.0, max(recovered.r, max(recovered.g, recovered.b)) - 1.0) * 0.85);
                nvgSrc = mix(col, recovered, nvgMask * recoverGain);
            }
        }
        float rawLuma = luma709(nvgSrc);
        // Realistic photon-starved low-light curve: pitch-black areas (rawLuma ~0.04..0.10) stay dim &
        // grainy so IR illuminators dramatically reveal dark interiors, while moonlit/IR-lit surfaces shine crisply.
        float photonLuma = pow(max(rawLuma, 1.0e-5), 1.38);
        float boosted = (photonLuma / (0.34 + photonLuma)) * 1.12;
        float nvgNoise = (postfxIgn(gl_FragCoord.xy + vec2(fract(uTime * 29.3) * 311.0, fract(uTime * 17.9) * 197.0)) - 0.5) * 0.14;
        vec3 nvg = clamp((boosted + nvgNoise) * uNvgColor, 0.0, 1.0);
        col = mix(col, nvg, uNvgStrength);
    }

    if (uThermalStrength > 0.001) {
        float luma = luma709(col);
        float prox = (uHasDepth == 1)
            ? clamp(1.0 - linearDist / max(uThermalRange, 1.0), 0.0, 1.0) * worldMask
            : 0.0;
        // Cold terrain stays deep icy blue/indigo even up close, while fullbright thermal entities
        // (ThermalEntityRenderMixin) and fire/lava blaze incandescent yellow/white-hot at all ranges.
        float heat = (uHasDepth == 1)
            ? clamp(mix(luma * 0.18, luma * 0.96 + prox * 0.14, worldMask), 0.0, 1.0)
            : clamp(luma * 0.96 + 0.04, 0.0, 1.0);
        col = mix(col, thermalPalette(heat), uThermalStrength);
    }

    // Sun-blind glare (after NVG + Thermal so it washes their amplified output, before sonar/edge/grading).
    // Real NVGs/thermal bloom badly on the sun: tight white-hot core + wide halo around the solar disc.
    // ONLY on actual sky pixels: never bleed the sun through blocks / underground (depth == far).
    if (uSunGlare > 0.001 && uHasDepth == 1) {
        float glareDepth = texture(uWorldDepth, vUv).r;
        if (glareDepth >= 0.9999) {
            vec2 ndc = vUv * 2.0 - 1.0;
            vec4 vp = uInvProj * vec4(ndc, 1.0, 1.0);
            vec3 viewDir = normalize(vp.xyz / max(abs(vp.w), 1.0e-5));
            vec3 worldDir = normalize((uViewToWorld * vec4(viewDir, 0.0)).xyz);
            float sunLen = length(uSunDirWorld);
            vec3 sunD = sunLen > 1.0e-5 ? uSunDirWorld / sunLen : vec3(0.0, 1.0, 0.0);
            float align = max(dot(worldDir, sunD), 0.0);
            float core = pow(align, 900.0);
            float bloom = pow(align, 60.0) * 0.45;
            float glare = clamp((core + bloom) * uSunGlare, 0.0, 1.0);
            col = mix(col, vec3(1.0), glare);
            col += vec3(glare * 0.5);
        }
    }

    if (uSonarEnabled == 1 && worldMask > 0.001) {
        float range = max(uSonarRange, 1.0);
        float wavePos = mod(uTime * uSonarSpeed, range);
        float distToWave = abs(linearDist - wavePos);
        float ring = 1.0 - smoothstep(0.0, max(uSonarWidth, 0.25), distToWave);
        float rangeFade = 1.0 - smoothstep(range * 0.72, range, wavePos);
        float edge = clamp(robertsDepthEdge(sampleUv, texel) * 2.2, 0.0, 1.0);
        float pulse = ring * rangeFade * worldMask;
        col = min(vec3(1.0), col + uSonarColor * pulse * (0.42 + edge * 1.45));
    }

    if (uEdgeStrength > 0.001) {
        float lumaGrad = robertsLumaEdge(sampleUv, texel);
        float grad = lumaGrad;
        if (uHasDepth == 1 && worldMask > 0.001) {
            float depthGrad = robertsDepthEdge(sampleUv, texel) * 1.8 * worldMask;
            grad = max(depthGrad, lumaGrad * 0.65);
        }
        float edgeMask = smoothstep(uEdgeThreshold, uEdgeThreshold + 0.14, grad);
        col = mix(col, uEdgeColor, clamp(edgeMask * uEdgeStrength, 0.0, 1.0));
    }

    // 4. Color Grading & 3D LUT
    if (abs(uExposure) > 0.0005) {
        col *= exp2(uExposure);
    }
    if (abs(uTemperature) > 0.0005 || abs(uTintShift) > 0.0005) {
        vec3 wb = vec3(
            1.0 + uTemperature * 0.18 + uTintShift * 0.06,
            1.0 - uTintShift * 0.12,
            1.0 - uTemperature * 0.18 + uTintShift * 0.06
        );
        col *= max(wb, vec3(0.1));
    }
    // ASC CDL Lift / Gamma / Gain (NaN-safe pow guard for pure-black pixels)
    col = max(col * uGain + uLift, vec3(0.0));
    if (any(greaterThan(abs(uGamma - vec3(1.0)), vec3(0.0005)))) {
        col = mix(vec3(0.0), pow(max(col, vec3(1.0e-6)), vec3(1.0) / max(uGamma, vec3(0.05))), step(vec3(1.0e-6), col));
    }

    if (abs(uContrast - 1.0) > 0.0005) {
        col = (col - vec3(0.5)) * uContrast + vec3(0.5);
    }
    if (abs(uSaturation - 1.0) > 0.0005) {
        float l = luma709(col);
        col = mix(vec3(l), col, uSaturation);
    }
    if (uSepiaAmount > 0.001) {
        vec3 sep = vec3(
            dot(col, vec3(0.393, 0.769, 0.189)),
            dot(col, vec3(0.349, 0.686, 0.168)),
            dot(col, vec3(0.272, 0.534, 0.131))
        );
        col = mix(col, sep, uSepiaAmount);
    }
    if (uInvertAmount > 0.001) {
        col = mix(col, vec3(1.0) - clamp(col, 0.0, 1.0), uInvertAmount);
    }
    if (uHasLut == 1 && uLutStrength > 0.001 && uLutSize >= 2.0) {
        vec3 cClamped = clamp(col, 0.0, 1.0);
        float inset = 0.5 / uLutSize;
        float span = (uLutSize - 1.0) / uLutSize;
        vec3 lutCol = texture(uLut3D, cClamped * span + vec3(inset)).rgb;
        col = mix(col, lutCol, uLutStrength);
    }

    col = clamp(col, 0.0, 1.0);

    // 5. Scanlines & IGN Film Grain
    if (uScanlineStrength > 0.001) {
        float scan = 0.5 + 0.5 * sin(vUv.y * uScanlineDensity * 6.2831853);
        col *= mix(1.0, 0.62 + 0.38 * scan, uScanlineStrength);
    }
    if (uGrainStrength > 0.001) {
        vec2 seed = vec2(fract(uTime * 31.7) * 521.0, fract(uTime * 19.3) * 389.0);
        float n = postfxIgn(gl_FragCoord.xy + seed) - 0.5;
        col = clamp(col + vec3(n * uGrainStrength * 0.36), 0.0, 1.0);
    }

    // 6. Vignette
    if (uVignetteEnabled == 1 && uVignetteIntensity > 0.001) {
        vec2 centered = (vUv - vec2(0.5)) * 2.0;
        float aspect = uScreenSize.x / max(uScreenSize.y, 1.0);
        centered.x *= mix(1.0, aspect, 0.35);
        float dist = length(centered);
        float vig = smoothstep(uVignetteRadius, uVignetteRadius + max(uVignetteSoftness, 0.01), dist);
        float vigAlpha = clamp(vig * uVignetteIntensity, 0.0, 1.0);
        col = applyBlendMode(col, uVignetteColor, vigAlpha, uVignetteBlendMode);
    }

    // 7. Texture Overlays 0 & 1
    if (uOverlay0Enabled == 1) {
        col = applyOverlaySlot(
            col, uOverlay0, uOverlay0Opacity, uOverlay0BlendMode,
            uOverlay0Scale, uOverlay0Scroll, uOverlay0Pulse, uOverlay0Repeat, uOverlay0Tint
        );
    }
    if (uOverlay1Enabled == 1) {
        col = applyOverlaySlot(
            col, uOverlay1, uOverlay1Opacity, uOverlay1BlendMode,
            uOverlay1Scale, uOverlay1Scroll, uOverlay1Pulse, uOverlay1Repeat, uOverlay1Tint
        );
    }

    // 8. Tint Fill
    if (uTintEnabled == 1 && uTintOpacity > 0.001) {
        col = applyBlendMode(col, uTintColor, uTintOpacity, uTintBlendMode);
    }

    // 9. Final Layer Composite onto origScene
    // W3: during NVG fade-in/out under True Darkness, restore pitch-black True Darkness on origScene
    // so the transition fades smoothly from true black <-> NVG green without passing through 24/255 gray.
    vec3 baseScene = origScene;
    if (uDarknessFloor > 0.0001 && uNvgStrength > 0.001 && uLayerWeight < 0.999 && worldMask > 0.001) {
        float peak = max(origScene.r, max(origScene.g, origScene.b));
        float bright = smoothstep(uDarknessFloor * 0.85, uDarknessFloor * 3.8, peak);
        vec3 darkRestored = clamp((origScene - vec3(uDarknessFloor)) / max(1.0 - uDarknessFloor, 0.01), 0.0, 1.0);
        baseScene = mix(origScene, mix(darkRestored, origScene, bright), worldMask);
    }
    vec3 finalCol;
    if (uLayerBlendMode == 4) {
        // Avoid double-inversion when a preset already specifies both NEGATIVE layer blend and invertAmount > 0
        // (e.g. built-in negative_anomaly which modulates invertAmount).
        if (uInvertAmount > 0.001) {
            finalCol = mix(baseScene, col, clamp(uLayerWeight, 0.0, 1.0));
        } else {
            finalCol = mix(baseScene, vec3(1.0) - col, clamp(uLayerWeight, 0.0, 1.0));
        }
    } else {
        finalCol = applyBlendMode(baseScene, col, uLayerWeight, uLayerBlendMode);
    }

    fragColor = vec4(clamp(finalCol, 0.0, 1.0), 1.0);
}
