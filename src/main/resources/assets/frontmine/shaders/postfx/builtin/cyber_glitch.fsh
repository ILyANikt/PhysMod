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

float hash12(vec2 p) {
    vec3 p3 = fract(vec3(p.xyx) * 0.1031);
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.x + p3.y) * p3.z);
}

vec2 hash22(vec2 p) {
    vec3 p3 = fract(vec3(p.xyx) * vec3(0.1031, 0.1030, 0.0973));
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.xx + p3.yz) * p3.zy);
}

void main() {
    float strength = clamp(uStrength, 0.0, 1.0);
    vec3 orig = texture(uSceneColor, vUv).rgb;
    if (strength <= 0.0005) {
        fragColor = vec4(orig, 1.0);
        return;
    }

    float intensity  = clamp(abs(uParams.x) > 1.0e-4 ? uParams.x : 1.0, 0.0, 3.0);
    float burstSpeed = clamp(abs(uParams.y) > 1.0e-4 ? uParams.y : 1.0, 0.1, 4.0);
    float blockScale = clamp(abs(uParams.z) > 1.0e-4 ? uParams.z : 1.0, 0.25, 4.0);
    float rgbSplit   = clamp(abs(uParams.w) > 1.0e-4 ? uParams.w : 1.0, 0.0, 3.0);

    float t = uTime * burstSpeed;

    // 1. Periodic glitch burst envelope + baseline continuous cyber micro-jitter
    float macroStep = floor(t * 2.2);
    float macroRnd = hash12(vec2(macroStep, 5.13));
    float burstPulse = smoothstep(0.58, 0.92, macroRnd) * (0.55 + 0.45 * sin(fract(t * 2.2) * 3.14159265));
    float rapidStep = floor(t * 14.0);
    float burstEnv = clamp(0.24 + burstPulse * 0.95, 0.0, 1.25) * intensity;

    vec2 uv = vUv;

    // 2. Quantized multi-scale horizontal tear strips
    float coarseBand = floor(uv.y * (14.0 * blockScale));
    float coarseRnd = hash12(vec2(coarseBand, rapidStep * 0.5 + 3.7));
    float coarseTrig = step(1.0 - clamp(0.22 * burstEnv, 0.02, 0.65), coarseRnd);
    float coarseShift = (hash12(vec2(coarseBand + 29.1, rapidStep)) - 0.5) * 0.12 * burstEnv * coarseTrig;

    float fineBand = floor(uv.y * (68.0 * blockScale));
    float fineRnd = hash12(vec2(fineBand, rapidStep + 11.3));
    float fineTrig = step(1.0 - clamp(0.18 * burstEnv, 0.02, 0.55), fineRnd);
    float fineShift = (hash12(vec2(fineBand + 71.3, rapidStep * 1.3)) - 0.5) * 0.065 * burstEnv * fineTrig;

    uv.x += (coarseShift + fineShift) * strength;

    // 3. Datamosh-style random corrupted 2D block shifts
    vec2 blockGrid = floor(vUv * vec2(12.0, 8.0) * blockScale);
    float blockTick = floor(t * 9.0);
    float blockRnd = hash12(blockGrid + vec2(blockTick * 1.7, blockTick * 0.31));
    float blockCorrupt = step(1.0 - clamp(0.14 * burstEnv, 0.01, 0.48), blockRnd);
    vec2 blockDisp = (hash22(blockGrid + vec2(blockTick * 3.1, 17.9)) - vec2(0.5)) * vec2(0.11, 0.055) * burstEnv * blockCorrupt;

    uv = clamp(uv + blockDisp * strength, vec2(0.001), vec2(0.999));

    // 4. Directional RGB channel separation
    float splitMag = (0.0038 + 0.014 * max(coarseTrig, max(fineTrig, blockCorrupt))) * rgbSplit * burstEnv * strength;
    float splitDirY = (hash12(vec2(coarseBand, rapidStep + 41.0)) - 0.5) * 0.45;
    vec2 rgbOff = vec2(splitMag, splitMag * splitDirY);

    float r = texture(uSceneColor, clamp(uv + rgbOff, vec2(0.001), vec2(0.999))).r;
    float g = texture(uSceneColor, uv).g;
    float b = texture(uSceneColor, clamp(uv - rgbOff, vec2(0.001), vec2(0.999))).b;
    vec3 col = vec3(r, g, b);

    // 5. Momentary inverted / cyan-magenta scanline flash on corrupted regions
    float flashRow = floor(vUv.y * 96.0);
    float flashRnd = hash12(vec2(flashRow, rapidStep + 83.2));
    float flashMask = step(1.0 - clamp(0.065 * burstEnv, 0.0, 0.25), flashRnd) * step(0.45, burstPulse);
    vec3 cyberTint = (hash12(vec2(flashRow + 3.0, rapidStep)) > 0.5)
        ? vec3(0.08, 0.96, 1.0)
        : vec3(1.0, 0.14, 0.72);
    cyberTint *= uColor.rgb;

    // Brief partial inversion inside rare corrupted blocks
    float invertBlock = blockCorrupt * step(0.84, hash12(blockGrid + vec2(blockTick, 91.7))) * step(0.35, burstPulse);
    col = mix(col, vec3(1.0) - col, invertBlock * 0.78);
    col = mix(col, mix(col, cyberTint, 0.62), flashMask);

    // Subtle digital scanline quantization flicker
    float scan = 0.5 + 0.5 * sin(vUv.y * 420.0 + uTime * 35.0);
    float microNoise = (postfxIgn(gl_FragCoord.xy + vec2(fract(uTime * 47.0) * 313.0, 0.0)) - 0.5) * 0.08 * burstEnv;
    col = col * (1.0 - 0.08 * scan * clamp(burstEnv, 0.0, 1.0)) + vec3(microNoise);

    vec3 finalCol = mix(orig, clamp(col, 0.0, 1.0), strength);
    fragColor = vec4(finalCol, 1.0);
}
