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

// Smooth cubic Hermite 1D value noise in [-1, 1]
float noise1D(float x, float seed) {
    float i = floor(x);
    float f = fract(x);
    float u = f * f * (3.0 - 2.0 * f);
    float a = hash11(i + seed) * 2.0 - 1.0;
    float b = hash11(i + 1.0 + seed) * 2.0 - 1.0;
    return mix(a, b, u);
}

// 3-octave trauma noise in approximately [-1, 1]
float traumaNoise(float t, float seed) {
    float n = 0.56 * noise1D(t, seed)
            + 0.30 * noise1D(t * 2.31 + 13.7, seed + 19.1)
            + 0.14 * noise1D(t * 5.17 + 41.3, seed + 53.7);
    return clamp(n, -1.0, 1.0);
}

vec2 sampleShakeOffset(float t, float maxTrans) {
    return vec2(
        traumaNoise(t * 7.5, 11.3),
        traumaNoise(t * 7.9, 73.1)
    ) * maxTrans;
}

void main() {
    float strength = clamp(uStrength, 0.0, 1.0);
    vec3 orig = texture(uSceneColor, vUv).rgb;
    if (strength <= 0.0005) {
        fragColor = vec4(orig, 1.0);
        return;
    }

    float amplitude     = clamp(abs(uParams.x) > 1.0e-4 ? uParams.x : 1.0, 0.0, 3.0);
    float frequency     = clamp(abs(uParams.y) > 1.0e-4 ? uParams.y : 1.0, 0.1, 5.0);
    float rollAmt       = clamp(abs(uParams.z) > 1.0e-4 ? uParams.z : 0.6, 0.0, 3.0);
    float chromaticKick = clamp(abs(uParams.w) > 1.0e-4 ? uParams.w : 0.5, 0.0, 3.0);

    vec2 res = max(uScreenSize, vec2(1.0));
    float aspect = res.x / res.y;
    float t = uTime * frequency;

    float maxTrans = 0.022 * amplitude * strength;
    float maxRoll  = 0.036 * amplitude * rollAmt * strength;

    vec2 offsetNow  = sampleShakeOffset(t, maxTrans);
    vec2 offsetPrev = sampleShakeOffset(t - 0.025, maxTrans);
    vec2 velocity   = (offsetNow - offsetPrev) * 14.0;
    float roll      = traumaNoise(t * 6.4, 137.9) * maxRoll;

    // Conservative auto-zoom so camera shake NEVER reveals black borders or edge clamp streaks
    float chromaMargin = 0.012 * chromaticKick * amplitude * strength;
    float safeZoom = 1.0
        + maxTrans * 2.25
        + abs(maxRoll) * (aspect + 1.0 / max(aspect, 0.1)) * 0.58
        + chromaMargin * 2.0;

    vec2 cc = (vUv - vec2(0.5)) / max(safeZoom, 1.0);
    vec2 ac = vec2(cc.x * aspect, cc.y);
    float cr = cos(roll);
    float sr = sin(roll);
    ac = mat2(cr, -sr, sr, cr) * ac;

    vec2 shakeUv = vec2(ac.x / max(aspect, 0.01), ac.y) + vec2(0.5) + offsetNow;
    shakeUv = clamp(shakeUv, vec2(0.001), vec2(0.999));

    // Velocity-linked impact chromatic kick
    float speedMag = length(velocity);
    vec2 radialBias = (vUv - vec2(0.5)) * 0.004 * chromaticKick * amplitude * strength;
    vec2 chromaVec = clamp(velocity * (0.28 * chromaticKick) + radialBias, vec2(-0.025), vec2(0.025));

    float r = texture(uSceneColor, clamp(shakeUv + chromaVec, vec2(0.001), vec2(0.999))).r;
    float g = texture(uSceneColor, shakeUv).g;
    float b = texture(uSceneColor, clamp(shakeUv - chromaVec, vec2(0.001), vec2(0.999))).b;
    vec3 col = vec3(r, g, b);

    // Subtle concussive edge vignette on peak jerk velocity
    float jerkPulse = clamp(speedMag * 8.0, 0.0, 1.0);
    float vig = 1.0 - smoothstep(0.35, 1.05, length((vUv - vec2(0.5)) * vec2(1.4, 1.3)));
    col *= mix(vec3(1.0) - (vec3(1.0) - uColor.rgb * 0.65) * 0.22 * jerkPulse, vec3(1.0), vig);

    vec3 finalCol = mix(orig, clamp(col, 0.0, 1.0), strength);
    fragColor = vec4(finalCol, 1.0);
}
