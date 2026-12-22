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

void main() {
    float strength = clamp(uStrength, 0.0, 1.0);
    vec3 orig = texture(uSceneColor, vUv).rgb;
    if (strength <= 0.0005) {
        fragColor = vec4(orig, 1.0);
        return;
    }

    float swayAmt      = clamp(abs(uParams.x) > 1.0e-4 ? uParams.x : 1.0, 0.0, 2.5);
    float swaySpeed    = clamp(abs(uParams.y) > 1.0e-4 ? uParams.y : 1.0, 0.1, 4.0);
    float doubleVision = clamp(abs(uParams.z) > 1.0e-4 ? uParams.z : 0.85, 0.0, 2.5);
    float swirlAmt     = clamp(abs(uParams.w) > 1.0e-4 ? uParams.w : 0.25, 0.0, 1.5);

    vec2 res = max(uScreenSize, vec2(1.0));
    float aspect = res.x / res.y;
    float t = uTime * swaySpeed;

    // 1. Lissajous drunken camera sway (tilt/roll + irrational-ratio XY drift)
    float maxRoll  = 0.048 * swayAmt * strength;
    float maxDrift = 0.016 * swayAmt * strength;
    float roll = (sin(t * 0.87) * 0.65 + sin(t * 1.43 + 1.1) * 0.35) * maxRoll;
    vec2 drift = vec2(
        sin(t * 1.13 + 0.4) * 0.7 + cos(t * 0.61) * 0.3,
        cos(t * 0.91 + 0.9) * 0.65 + sin(t * 1.57) * 0.35
    ) * maxDrift;

    // Conservative auto-zoom so rotated/drifted UVs NEVER expose black borders or clamp streaks
    float safeZoom = 1.0
        + maxDrift * 2.2
        + abs(maxRoll) * (aspect + 1.0 / max(aspect, 0.1)) * 0.55
        + 0.03 * doubleVision * strength;
    vec2 cc = (vUv - vec2(0.5)) / max(safeZoom, 1.0);

    // Aspect-correct roll rotation around center
    vec2 ac = vec2(cc.x * aspect, cc.y);
    float cr = cos(roll);
    float sr = sin(roll);
    ac = mat2(cr, -sr, sr, cr) * ac;

    // 2. Gentle breathing radial swirl
    float r = length(ac);
    float breath = sin(t * 0.74) * 0.65 + sin(t * 1.29 + 2.0) * 0.35;
    float swirlAngle = breath * swirlAmt * 0.24 * strength * exp(-r * 1.35);
    float cs = cos(swirlAngle);
    float ss = sin(swirlAngle);
    ac = mat2(cs, -ss, ss, cs) * ac;

    // Subtle sinusoidal wobble
    vec2 swayUv = vec2(ac.x / max(aspect, 0.01), ac.y) + vec2(0.5) + drift;
    swayUv.x += sin(vUv.y * 5.0 + t * 1.7) * 0.004 * swayAmt * strength;
    swayUv.y += cos(vUv.x * 4.5 + t * 1.3) * 0.003 * swayAmt * strength;
    swayUv = clamp(swayUv, vec2(0.001), vec2(0.999));

    // 3. True dual-ghost double vision (diverging ocular offset)
    float ghostPulse = 0.65 + 0.35 * sin(t * 1.18 + 0.7);
    vec2 ghostDir = vec2(cos(t * 0.67), sin(t * 0.51) * 0.42);
    vec2 ghostOff = ghostDir * (0.022 * doubleVision * ghostPulse * strength);

    vec3 mainCol  = texture(uSceneColor, swayUv).rgb;
    vec3 ghostPos = texture(uSceneColor, clamp(swayUv + ghostOff, vec2(0.001), vec2(0.999))).rgb;
    vec3 ghostNeg = texture(uSceneColor, clamp(swayUv - ghostOff, vec2(0.001), vec2(0.999))).rgb;

    // Slight complementary warm/cool ocular tint split on peripheral ghosts
    float ghostMix = clamp(doubleVision * 0.32, 0.0, 0.34);
    vec3 col = mainCol * (1.0 - 2.0 * ghostMix)
             + ghostPos * vec3(1.04, 0.99, 0.96) * ghostMix
             + ghostNeg * vec3(0.96, 1.00, 1.04) * ghostMix;

    // Subtle warm woozy vignette tinted with uColor
    float vig = 1.0 - smoothstep(0.30, 0.98, length((vUv - vec2(0.5)) * vec2(1.4, 1.25)));
    col *= mix(vec3(0.76, 0.74, 0.72) * uColor.rgb, vec3(1.0), vig);

    vec3 finalCol = mix(orig, clamp(col, 0.0, 1.0), strength);
    fragColor = vec4(finalCol, 1.0);
}
