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

float hash11(float p) {
    p = fract(p * 0.1031);
    p *= p + 33.33;
    p *= p + p;
    return fract(p);
}

void main() {
    float strength = clamp(uStrength, 0.0, 1.0);
    vec3 orig = texture(uSceneColor, vUv).rgb;
    if (strength <= 0.0005) {
        fragColor = vec4(orig, 1.0);
        return;
    }

    float warpAmt        = clamp(abs(uParams.x) > 1.0e-4 ? uParams.x : 1.0, 0.0, 2.5);
    float breathSpeed    = clamp(abs(uParams.y) > 1.0e-4 ? uParams.y : 1.0, 0.1, 4.0);
    float tunnelDarkness = clamp(abs(uParams.z) > 1.0e-4 ? uParams.z : 0.75, 0.0, 2.0);
    float tremor         = clamp(abs(uParams.w) > 1.0e-4 ? uParams.w : 0.5, 0.0, 2.5);

    vec2 res = max(uScreenSize, vec2(1.0));
    float aspect = res.x / res.y;
    float t = uTime * breathSpeed;

    // 1. Anxious breathing + heartbeat pulse driving dolly-zoom barrel/pincushion warp
    float breath = sin(t * 1.35) * 0.7 + sin(t * 2.17 + 1.2) * 0.3;
    float beatSin = max(0.0, sin(t * 3.14159265));
    float heartbeat = beatSin * beatSin * beatSin * beatSin * beatSin * beatSin;

    vec2 cc = vUv - vec2(0.5);
    float r2 = dot(cc * vec2(min(aspect, 1.5), 1.0), cc * vec2(min(aspect, 1.5), 1.0));
    float dist = sqrt(max(r2, 0.0));

    // Dolly-zoom pull: zoom center slightly while warping outer edges into a claustrophobic tunnel
    float dollyZoom = 1.0 + (0.045 + 0.025 * breath + 0.03 * heartbeat) * warpAmt * strength;
    float warpK = (-0.24 - 0.12 * breath - 0.08 * heartbeat) * warpAmt * strength;
    vec2 warpedCc = (cc / max(dollyZoom, 0.5)) * (1.0 + warpK * r2);

    // 2. High-frequency nervous eye/hand micro-tremor
    float tremorStep = floor(uTime * 34.0);
    vec2 microJitter = vec2(
        hash11(tremorStep + 3.17) - 0.5,
        hash11(tremorStep + 47.9) - 0.5
    ) * (0.0038 * tremor * (0.65 + 0.35 * heartbeat) * strength);

    vec2 warpUv = clamp(vec2(0.5) + warpedCc + microJitter, vec2(0.001), vec2(0.999));

    // Subtle peripheral chromatic split for perceptual dread
    vec2 chromaOff = cc * (0.0075 * warpAmt * smoothstep(0.15, 0.85, dist) * strength);
    float r = texture(uSceneColor, clamp(warpUv + chromaOff, vec2(0.001), vec2(0.999))).r;
    float g = texture(uSceneColor, warpUv).g;
    float b = texture(uSceneColor, clamp(warpUv - chromaOff, vec2(0.001), vec2(0.999))).b;
    vec3 col = vec3(r, g, b);

    // 3. Peripheral radial desaturation (center stays stark, color drains at outer tunnel)
    float luma = dot(col, vec3(0.2126, 0.7152, 0.0722));
    float periphMask = smoothstep(0.20, 0.82, dist);
    // Stark high-contrast tension in center, drained desaturated periphery
    vec3 starkCenter = clamp((col - vec3(0.5)) * (1.0 + 0.16 * strength) + vec3(0.5), 0.0, 1.0);
    vec3 drainedCol = vec3(luma) * mix(vec3(0.88, 0.91, 0.96), uColor.rgb, 0.25);
    col = mix(starkCenter, drainedCol, clamp(periphMask * 0.92, 0.0, 0.95));

    // 4. Shadow-crushing claustrophobic tunnel vignette + dread grain
    float tunnelPulse = clamp(tunnelDarkness * (0.90 + 0.14 * breath + 0.16 * heartbeat), 0.0, 2.2);
    float tunnelMask = smoothstep(0.26, 0.96, dist * (0.85 + 0.30 * clamp(tunnelPulse, 0.0, 1.5)));

    // Crush dark shadows non-linearly before fading to near-black tunnel rim
    float gammaCrush = 1.0 + tunnelMask * 1.45 * clamp(tunnelDarkness, 0.0, 1.5);
    col = mix(vec3(0.0), pow(max(col, vec3(1.0e-6)), vec3(gammaCrush)), step(vec3(1.0e-6), col));

    vec3 shadowTint = vec3(0.025, 0.018, 0.035) * uColor.rgb;
    col = mix(col, shadowTint, clamp(tunnelMask * tunnelPulse * 0.82, 0.0, 0.96));

    // Fine visceral film grain strongest in the peripheral shadows
    float grain = (postfxIgn(gl_FragCoord.xy + vec2(fract(uTime * 41.3) * 317.0, fract(uTime * 23.1) * 199.0)) - 0.5);
    col += vec3(grain * (0.04 + 0.09 * tunnelMask) * strength);

    vec3 finalCol = mix(orig, clamp(col, 0.0, 1.0), strength);
    fragColor = vec4(finalCol, 1.0);
}
