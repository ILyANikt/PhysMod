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

    float intensity   = clamp(abs(uParams.x) > 1.0e-4 ? uParams.x : 1.0, 0.0, 3.0);
    float speed       = clamp(abs(uParams.y) > 1.0e-4 ? uParams.y : 1.0, 0.1, 4.0);
    float borderWidth = clamp(abs(uParams.z) > 1.0e-4 ? uParams.z : 0.32, 0.05, 0.85);
    float rgbSplit    = clamp(abs(uParams.w) > 1.0e-4 ? uParams.w : 1.0, 0.0, 3.0);

    // 1. Smooth border-only mask (center stays 100% pixel-exact crisp & clear!)
    vec2 n = vUv * 2.0 - vec2(1.0);
    float rectEdge = max(abs(n.x), abs(n.y));
    float innerEdge = clamp(1.0 - borderWidth * 1.4, 0.15, 0.86);
    float outerEdge = max(innerEdge + 0.08, 0.96);
    float edgeMask = smoothstep(innerEdge, outerEdge, rectEdge);
    if (edgeMask <= 0.0005) {
        fragColor = vec4(orig, 1.0);
        return;
    }

    float t = uTime * speed;
    float rapidTick = floor(t * 15.0);
    float blockTick = floor(t * 8.5);
    float surgeTick = floor(t * 2.4);

    // Dynamic glitch energy envelope: always alive on borders, surging rhythmically
    float surgeRnd = hash12(vec2(surgeTick, 4.19));
    float surgeWave = smoothstep(0.42, 0.90, surgeRnd) * (0.55 + 0.45 * sin(fract(t * 2.4) * 3.14159265));
    float glitchAmt = clamp((0.42 + surgeWave * 0.78) * intensity, 0.0, 2.5);
    float localDrive = edgeMask * glitchAmt;

    // 2. Live-morphing quantized corrupted macroblocks inside the border ring
    vec2 coarseCell = floor(vUv * vec2(18.0, 11.0));
    float coarseRnd = hash12(coarseCell + vec2(blockTick * 2.31, blockTick * 0.73));
    float coarseMask = step(1.0 - clamp(0.28 * localDrive, 0.02, 0.78), coarseRnd);
    vec2 coarseDisp = (hash22(coarseCell + vec2(blockTick * 5.1, 13.7)) - vec2(0.5))
            * vec2(0.085, 0.038) * coarseMask * localDrive;

    vec2 fineCell = floor(vUv * vec2(44.0, 28.0));
    float fineRnd = hash12(fineCell + vec2(rapidTick * 1.17, 19.3));
    float fineMask = step(1.0 - clamp(0.22 * localDrive, 0.02, 0.68), fineRnd);
    vec2 fineDisp = (hash22(fineCell + vec2(rapidTick * 3.7, 71.1)) - vec2(0.5))
            * vec2(0.045, 0.020) * fineMask * localDrive;

    // 3. Horizontal tear strips along the edges refracting uSceneColor
    float tearBand = floor(vUv.y * 56.0);
    float tearRnd = hash12(vec2(tearBand, rapidTick + 27.4));
    float tearTrig = step(1.0 - clamp(0.26 * localDrive, 0.02, 0.72), tearRnd);
    float tearShift = (hash12(vec2(tearBand + 43.9, rapidTick * 1.7)) - 0.5)
            * 0.095 * tearTrig * localDrive;

    // Subtle inward jagged edge jitter so the glitch boundary breathes organically
    vec2 sampleUv = vUv;
    sampleUv.x += (tearShift + coarseDisp.x + fineDisp.x) * strength;
    sampleUv.y += (coarseDisp.y + fineDisp.y) * strength;
    sampleUv = clamp(sampleUv, vec2(0.001), vec2(0.999));

    // 4. Dynamic directional RGB channel split
    float activeHit = max(tearTrig, max(coarseMask, fineMask));
    float splitMag = (0.0045 + 0.0145 * activeHit) * rgbSplit * localDrive * strength;
    float splitY = (hash12(vec2(tearBand, rapidTick + 61.2)) - 0.5) * 0.35;
    vec2 rgbOff = vec2(splitMag, splitMag * splitY);

    float r = texture(uSceneColor, clamp(sampleUv + rgbOff, vec2(0.001), vec2(0.999))).r;
    float g = texture(uSceneColor, sampleUv).g;
    float b = texture(uSceneColor, clamp(sampleUv - rgbOff, vec2(0.001), vec2(0.999))).b;
    vec3 col = vec3(r, g, b);

    // 5. Sporadic vibrant cyan / magenta / white scanline & corrupted block artifacts
    float scanRow = floor(vUv.y * 120.0);
    float scanRnd = hash12(vec2(scanRow, rapidTick + 97.1));
    float scanFlash = step(1.0 - clamp(0.11 * localDrive, 0.0, 0.38), scanRnd);

    float huePick = hash12(vec2(scanRow + coarseCell.x * 3.0, rapidTick * 0.7 + 5.3));
    vec3 artifactCol;
    if (huePick < 0.42) {
        artifactCol = vec3(0.05, 0.96, 1.00); // electric cyan
    } else if (huePick < 0.80) {
        artifactCol = vec3(1.00, 0.12, 0.78); // neon magenta
    } else {
        artifactCol = vec3(0.98, 0.99, 1.00); // crisp white digital static
    }
    artifactCol *= mix(vec3(1.0), uColor.rgb, 0.45);

    // Apply vibrant scanline flashes and occasional block tinting / partial inversion
    col = mix(col, mix(col, artifactCol, 0.72), scanFlash * edgeMask);
    float blockTint = fineMask * step(0.68, hash12(fineCell + vec2(blockTick, 83.4)));
    col = mix(col, artifactCol, blockTint * 0.42 * edgeMask);
    float invertHit = coarseMask * step(0.84, hash12(coarseCell + vec2(blockTick * 2.1, 39.7)));
    col = mix(col, vec3(1.0) - col, invertHit * 0.65 * edgeMask);

    // 6. Crisp digital edge scanlines + subtle static noise restricted to border ring
    float scanWave = 0.5 + 0.5 * sin(vUv.y * 460.0 + uTime * 42.0);
    float noise = (postfxIgn(gl_FragCoord.xy + vec2(fract(uTime * 53.7) * 349.0, 0.0)) - 0.5) * 0.12 * localDrive;
    col = col * (1.0 - 0.14 * scanWave * edgeMask) + vec3(noise * edgeMask);

    vec3 finalCol = mix(orig, clamp(col, 0.0, 1.0), edgeMask * strength);
    fragColor = vec4(finalCol, 1.0);
}
