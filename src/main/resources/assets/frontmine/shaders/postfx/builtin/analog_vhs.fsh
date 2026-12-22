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

// Authentic NTSC RGB <-> YIQ conversion matrices
vec3 rgbToYiq(vec3 c) {
    return vec3(
        dot(c, vec3( 0.299,  0.587,  0.114)),
        dot(c, vec3( 0.5959, -0.2746, -0.3213)),
        dot(c, vec3( 0.2115, -0.5227,  0.3112))
    );
}

vec3 yiqToRgb(vec3 yiq) {
    return vec3(
        dot(yiq, vec3(1.0,  0.9563,  0.6210)),
        dot(yiq, vec3(1.0, -0.2721, -0.6474)),
        dot(yiq, vec3(1.0, -1.1070,  1.7046))
    );
}

void main() {
    float strength = clamp(uStrength, 0.0, 1.0);
    vec3 orig = texture(uSceneColor, vUv).rgb;
    if (strength <= 0.0005) {
        fragColor = vec4(orig, 1.0);
        return;
    }

    float chromaBleed  = clamp(abs(uParams.x) > 1.0e-4 ? uParams.x : 1.0, 0.0, 3.0);
    float trackingAmt  = clamp(abs(uParams.y) > 1.0e-4 ? uParams.y : 0.6, 0.0, 2.0);
    float tapeNoise    = clamp(abs(uParams.z) > 1.0e-4 ? uParams.z : 0.45, 0.0, 2.0);
    float crtCurvature = clamp(abs(uParams.w) > 1.0e-4 ? uParams.w : 0.15, 0.0, 1.0);

    vec2 res = max(uScreenSize, vec2(1.0));

    // 1. Subtle CRT glass barrel curvature
    vec2 cc = vUv - vec2(0.5);
    float r2 = dot(cc, cc);
    float k = crtCurvature * strength * 0.55;
    vec2 uv = vec2(0.5) + cc * (1.0 + k * r2 * 2.4) / (1.0 + k * 0.32);

    if (uv.x < 0.0 || uv.x > 1.0 || uv.y < 0.0 || uv.y > 1.0) {
        fragColor = vec4(mix(orig, vec3(0.015, 0.015, 0.018), strength), 1.0);
        return;
    }

    // 2. Rolling vertical VHS tracking noise bar + bottom head-switch tear
    float barCenter = fract(1.0 - uTime * 0.085);
    float barDist = abs(uv.y - barCenter);
    barDist = min(barDist, 1.0 - barDist);
    float trackingBar = (1.0 - smoothstep(0.0, 0.065, barDist)) * trackingAmt;
    float headSwitch = (1.0 - smoothstep(0.0, 0.038, uv.y)) * trackingAmt;

    // 3. Per-scanline horizontal tape jitter (amplified inside tracking bar)
    float lineIdx = floor(uv.y * 240.0);
    float frameTick = floor(uTime * 29.97);
    float lineRnd = hash12(vec2(lineIdx, frameTick)) - 0.5;
    float waveJitter = sin(uv.y * 190.0 + uTime * 23.0) * 0.00055;
    float barJitter = lineRnd * (0.0012 + trackingBar * 0.018 + headSwitch * 0.026);
    vec2 jitterUv = uv;
    jitterUv.x = clamp(jitterUv.x + (waveJitter + barJitter) * strength, 0.001, 0.999);

    // 4. Authentic YIQ luma-sharp / chroma-smeared VHS sampling (5 taps)
    vec3 sharpSample = texture(uSceneColor, jitterUv).rgb;
    float sharpY = rgbToYiq(sharpSample).x;

    float chromaShift = (0.0045 + trackingBar * 0.005) * chromaBleed * strength;
    float chromaSpread = 0.0038 * chromaBleed * strength;
    vec3 c0 = rgbToYiq(texture(uSceneColor, clamp(jitterUv + vec2(chromaShift - chromaSpread * 1.5, 0.0), vec2(0.001), vec2(0.999))).rgb);
    vec3 c1 = rgbToYiq(texture(uSceneColor, clamp(jitterUv + vec2(chromaShift - chromaSpread * 0.5, 0.0), vec2(0.001), vec2(0.999))).rgb);
    vec3 c2 = rgbToYiq(texture(uSceneColor, clamp(jitterUv + vec2(chromaShift + chromaSpread * 0.5, 0.0), vec2(0.001), vec2(0.999))).rgb);
    vec3 c3 = rgbToYiq(texture(uSceneColor, clamp(jitterUv + vec2(chromaShift + chromaSpread * 1.5, 0.0), vec2(0.001), vec2(0.999))).rgb);

    vec2 smearedIQ = (c0.yz * 0.18 + c1.yz * 0.32 + c2.yz * 0.32 + c3.yz * 0.18);
    // Subtle VHS chroma saturation warmth + slight YIQ phase wobble in tracking bar
    float phaseAngle = trackingBar * lineRnd * 1.4;
    float cp = cos(phaseAngle);
    float sp = sin(phaseAngle);
    smearedIQ = mat2(cp, -sp, sp, cp) * smearedIQ;

    vec3 col = clamp(yiqToRgb(vec3(sharpY, smearedIQ)), 0.0, 1.0);

    // 5. Crisp white horizontal tape-dropout snow streaks + analog grain
    float grain = (postfxIgn(gl_FragCoord.xy + vec2(fract(uTime * 37.3) * 409.0, fract(uTime * 19.7) * 283.0)) - 0.5);
    col += vec3(grain * (0.085 * tapeNoise + trackingBar * 0.18));

    float streakRow = floor(uv.y * 300.0);
    float streakSeed = hash12(vec2(streakRow, frameTick * 1.13));
    float streakThreshold = 0.993 - clamp(tapeNoise * 0.006 + trackingBar * 0.09 + headSwitch * 0.14, 0.0, 0.25);
    if (streakSeed > streakThreshold) {
        float segStart = hash12(vec2(streakRow + 7.1, frameTick * 2.31));
        float segLen = mix(0.04, 0.28, hash12(vec2(streakRow + 19.4, frameTick * 0.71)));
        float inSeg = step(segStart, uv.x) * step(uv.x, segStart + segLen);
        float streakSparkle = 0.65 + 0.35 * hash12(vec2(floor(uv.x * 160.0), streakRow + frameTick));
        col = mix(col, vec3(streakSparkle) * uColor.rgb, inSeg * clamp(0.65 + trackingBar * 0.35, 0.0, 1.0));
    }

    // 6. Soft CRT scanlines & subtle analog vignette
    float scanFreq = min(res.y * 0.5, 360.0);
    float scan = 0.5 + 0.5 * sin(uv.y * scanFreq * 6.2831853);
    col *= mix(1.0, 0.84 + 0.16 * scan, clamp(0.55 + crtCurvature * 0.45, 0.0, 1.0));

    // Subtle analog phosphor tint & black-level lift
    col = col * mix(vec3(1.0), vec3(1.01, 0.99, 0.97) * uColor.rgb, 0.35);
    float vig = 1.0 - smoothstep(0.28, 0.95, length(cc * vec2(1.45, 1.25)));
    col *= mix(0.68, 1.0, vig);

    // 7. Crisp procedural camcorder viewfinder corner brackets + blinking red REC LED dot
    float aspect = res.x / res.y;
    vec2 q = vec2(uv.x * aspect, uv.y);
    float aa = 1.15 / res.y;
    float margin = 0.058;
    float arm = 0.052;
    float stroke = max(1.25 / res.y, 0.0014);

    vec2 e = vec2(min(q.x, aspect - q.x), min(q.y, 1.0 - q.y)) - vec2(margin);
    float hArm = (1.0 - smoothstep(stroke, stroke + aa, abs(e.y)))
            * smoothstep(-aa, aa, e.x + stroke)
            * (1.0 - smoothstep(arm, arm + aa, e.x));
    float vArm = (1.0 - smoothstep(stroke, stroke + aa, abs(e.x)))
            * smoothstep(-aa, aa, e.y + stroke)
            * (1.0 - smoothstep(arm, arm + aa, e.y));
    float cornerMask = max(hArm, vArm);
    float hudAlpha = smoothstep(0.05, 0.35, strength);
    col = mix(col, vec3(0.92, 0.94, 0.89), cornerMask * 0.58 * hudAlpha);

    // Blinking red REC LED dot + soft red phosphor bloom in upper-left
    vec2 recPos = vec2(margin + 0.030, 1.0 - margin - 0.026);
    float recDist = length(q - recPos);
    float dotR = 0.0088;
    float recOn = step(0.45, fract(uTime * 0.85));
    float ledCore = 1.0 - smoothstep(dotR * 0.72, dotR + aa, recDist);
    float ledHot  = 1.0 - smoothstep(0.0, dotR * 0.58, recDist);
    float ledBloom = (1.0 - smoothstep(dotR * 0.55, dotR * 3.2, recDist)) * 0.52;
    if (recOn > 0.5) {
        vec3 ledColor = mix(vec3(1.0, 0.12, 0.08), vec3(1.0, 0.60, 0.50), ledHot * 0.42);
        col = min(vec3(1.0), col + vec3(0.95, 0.09, 0.06) * ledBloom * hudAlpha);
        col = mix(col, ledColor, ledCore * 0.92 * hudAlpha);
    } else {
        col = mix(col, vec3(0.24, 0.05, 0.05), ledCore * 0.45 * hudAlpha);
    }

    vec3 finalCol = mix(orig, clamp(col, 0.0, 1.0), strength);
    fragColor = vec4(finalCol, 1.0);
}
