#version 150
#include "blend.glsl"

in vec2 vUv;

uniform sampler2D uSceneColor;
uniform sampler2D uWorldDepth;
uniform sampler2D uOverlayTex;
uniform vec2  uScreenSize;
uniform float uTime;
uniform float uStrength;
uniform vec4  uColor;
uniform vec4  uParams;
uniform float uNear;
uniform float uFar;
uniform mat4  uInvProj;
uniform mat4  uViewToWorld;

out vec4 fragColor;

// Exact Rodrigues rotation around the achromatic (1, 1, 1) axis (preserves perceptual luminance)
vec3 rotateHue(vec3 col, float angle) {
    const vec3 k = vec3(0.57735027);
    float c = cos(angle);
    float s = sin(angle);
    return col * c + cross(k, col) * s + k * dot(k, col) * (1.0 - c);
}

void main() {
    float strength = clamp(uStrength, 0.0, 1.0);
    vec3 orig = texture(uSceneColor, vUv).rgb;
    if (strength <= 0.0005) {
        fragColor = vec4(orig, 1.0);
        return;
    }

    float solarizeAmt   = clamp(abs(uParams.x) > 1.0e-4 ? uParams.x : 0.8, 0.0, 2.0);
    float hueShiftSpeed = clamp(abs(uParams.y) > 1.0e-4 ? uParams.y : 0.4, 0.0, 4.0);
    float rippleAmt     = clamp(abs(uParams.z) > 1.0e-4 ? uParams.z : 0.6, 0.0, 2.5);
    float glowBoost     = clamp(abs(uParams.w) > 1.0e-4 ? uParams.w : 0.4, 0.0, 2.0);

    vec2 res = max(uScreenSize, vec2(1.0));
    float aspect = res.x / res.y;

    // 1. Expanding depth-aware spatial ripple wave (with screen-space radial complement/fallback)
    float rawDepth = texture(uWorldDepth, vUv).r;
    float worldMask = 1.0 - smoothstep(0.9990, 0.9999, rawDepth);
    float linDist = postfxLinearizeDepth(rawDepth, uNear, uFar);

    vec2 fromCenter = (vUv - vec2(0.5)) * vec2(aspect, 1.0);
    float radDist = length(fromCenter);
    vec2 radDir = radDist > 1.0e-5 ? (fromCenter / radDist) : vec2(0.0);

    float depthWave  = sin(linDist * 0.48 - uTime * 2.55);
    float radialWave = sin(radDist * 13.0 - uTime * 2.25);
    float combinedWave = mix(radialWave, depthWave * 0.72 + radialWave * 0.28, worldMask);
    float waveCrest = smoothstep(0.45, 0.98, combinedWave);

    // Subtle spatial refraction perpendicular to expanding anomaly fronts
    vec2 rippleOff = radDir * vec2(1.0 / max(aspect, 0.01), 1.0) * (combinedWave * 0.0055 * rippleAmt * strength);
    vec2 sampleUv = clamp(vUv + rippleOff, vec2(0.001), vec2(0.999));
    vec3 sceneCol = texture(uSceneColor, sampleUv).rgb;

    // 2. Smooth Sabattier solarization curve (keeps world geometry readable while looking alien)
    float luma = dot(sceneCol, vec3(0.2126, 0.7152, 0.0722));
    float sabLuma = 1.0 - abs(2.0 * clamp(luma, 0.0, 1.0) - 1.0);
    // Smooth fold keeps midtones luminous and deep shadows crisp
    float shapedSab = smoothstep(0.02, 0.96, sabLuma);
    float targetLuma = mix(luma, shapedSab, clamp(solarizeAmt * 0.72, 0.0, 0.92));

    // Apply solarized luminance curve while preserving chromatic contrast
    vec3 chroma = sceneCol - vec3(luma);
    vec3 solarCol = vec3(targetLuma) + chroma * (1.15 + 0.35 * clamp(solarizeAmt, 0.0, 1.5));

    // Subtle channel-folded Sabattier edge sheen on bright highlights
    vec3 chanSab = vec3(1.0) - abs(2.0 * clamp(sceneCol, 0.0, 1.0) - vec3(1.0));
    solarCol = mix(solarCol, chanSab, clamp(solarizeAmt * 0.35, 0.0, 0.55));

    // 3. Smooth spectrum hue shift modulated by the expanding depth ripple
    float hueAngle = uTime * hueShiftSpeed * 1.15 + combinedWave * 0.55 * rippleAmt + luma * 0.75 * solarizeAmt;
    vec3 shifted = clamp(rotateHue(clamp(solarCol, 0.0, 1.0), hueAngle), 0.0, 1.0);

    // 4. Anomaly crest & midtone inflection glow boost
    float midDelta = (luma - 0.5) * 4.2;
    float midBand = exp(-(midDelta * midDelta));
    vec3 anomalyTint = mix(vec3(0.65, 0.92, 1.0), vec3(1.0, 0.55, 0.95), 0.5 + 0.5 * sin(uTime * 0.9 + radDist * 3.0)) * uColor.rgb;
    float glowAmt = (waveCrest * 0.45 * rippleAmt + midBand * 0.32) * glowBoost;
    vec3 col = shifted + anomalyTint * glowAmt * 0.38;

    vec3 finalCol = mix(orig, clamp(col, 0.0, 1.0), strength);
    fragColor = vec4(finalCol, 1.0);
}
