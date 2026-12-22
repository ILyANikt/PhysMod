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

float luma709(vec3 c) {
    return dot(c, vec3(0.2126, 0.7152, 0.0722));
}

// Anti-aliased axis-aligned rectangle mask in [lo, hi]
float boxMask(vec2 p, vec2 lo, vec2 hi, float aa) {
    vec2 a = smoothstep(lo - vec2(aa), lo + vec2(aa), p);
    vec2 b = vec2(1.0) - smoothstep(hi - vec2(aa), hi + vec2(aa), p);
    return a.x * a.y * b.x * b.y;
}

// Crisp procedural vector glyphs for "R", "E", "C" in local [0,1]x[0,1] cell
float glyphR(vec2 p, float aa) {
    float t = 0.22;
    float stem  = boxMask(p, vec2(0.0, 0.0), vec2(t, 1.0), aa);
    float top   = boxMask(p, vec2(0.0, 1.0 - t), vec2(0.82, 1.0), aa);
    float mid   = boxMask(p, vec2(0.0, 0.44), vec2(0.82, 0.44 + t), aa);
    float bowlR = boxMask(p, vec2(0.82 - t, 0.44), vec2(0.82, 1.0), aa);
    // Diagonal leg from (0.42, 0.44) to (0.86, 0.0)
    vec2 pa = p - vec2(0.42, 0.46);
    vec2 ba = vec2(0.44, -0.46);
    float h = clamp(dot(pa, ba) / dot(ba, ba), 0.0, 1.0);
    float leg = 1.0 - smoothstep(0.10, 0.10 + aa, length(pa - ba * h));
    float legClip = step(0.0, p.y) * step(p.y, 0.50);
    return max(max(stem, top), max(max(mid, bowlR), leg * legClip));
}

float glyphE(vec2 p, float aa) {
    float t = 0.22;
    float stem = boxMask(p, vec2(0.0, 0.0), vec2(t, 1.0), aa);
    float top  = boxMask(p, vec2(0.0, 1.0 - t), vec2(0.85, 1.0), aa);
    float mid  = boxMask(p, vec2(0.0, 0.42), vec2(0.72, 0.42 + t), aa);
    float bot  = boxMask(p, vec2(0.0, 0.0), vec2(0.85, t), aa);
    return max(max(stem, top), max(mid, bot));
}

float glyphC(vec2 p, float aa) {
    float t = 0.22;
    float stem = boxMask(p, vec2(0.0, 0.0), vec2(t, 1.0), aa);
    float top  = boxMask(p, vec2(0.0, 1.0 - t), vec2(0.85, 1.0), aa);
    float bot  = boxMask(p, vec2(0.0, 0.0), vec2(0.85, t), aa);
    return max(stem, max(top, bot));
}

void main() {
    float strength = clamp(uStrength, 0.0, 1.0);
    vec3 orig = texture(uSceneColor, vUv).rgb;
    if (strength <= 0.0005) {
        fragColor = vec4(orig, 1.0);
        return;
    }

    float staticAmt = clamp(abs(uParams.x) > 1.0e-4 ? uParams.x : 0.4, 0.0, 2.0);
    float scanlines = clamp(abs(uParams.y) > 1.0e-4 ? uParams.y : 0.6, 0.0, 2.0);
    float hudScale  = clamp(abs(uParams.z) > 1.0e-4 ? uParams.z : 1.0, 0.4, 2.5);
    float blinkHz   = clamp(abs(uParams.w) > 1.0e-4 ? uParams.w : 0.9, 0.1, 5.0);

    vec2 res = max(uScreenSize, vec2(1.0));
    float aspect = res.x / res.y;

    // 1. Faint CCTV lens barrel curvature
    vec2 cc = vUv - vec2(0.5);
    float r2 = dot(cc, cc);
    float k = 0.11 * strength;
    vec2 uv = vec2(0.5) + cc * (1.0 + k * r2 * 2.2) / (1.0 + k * 0.28);

    if (uv.x < 0.0 || uv.x > 1.0 || uv.y < 0.0 || uv.y > 1.0) {
        fragColor = vec4(mix(orig, vec3(0.015, 0.018, 0.018), strength), 1.0);
        return;
    }

    // 2. Subtle animated horizontal sync bar + slight scanline wobble
    float syncCenter = fract(1.0 - uTime * 0.11);
    float syncDist = abs(uv.y - syncCenter);
    syncDist = min(syncDist, 1.0 - syncDist);
    float syncBar = 1.0 - smoothstep(0.0, 0.048, syncDist);

    float lineIdx = floor(uv.y * 280.0);
    float frameTick = floor(uTime * 24.0);
    float syncJitter = (hash12(vec2(lineIdx, frameTick)) - 0.5) * 0.010 * syncBar * strength;
    vec2 sampleUv = vec2(clamp(uv.x + syncJitter, 0.001, 0.999), uv.y);

    // 3. Monochrome security phosphor conversion with crisp surveillance contrast
    vec3 sceneRgb = texture(uSceneColor, sampleUv).rgb;
    float luma = luma709(sceneRgb);
    float contrasted = clamp((luma - 0.5) * 1.18 + 0.52, 0.0, 1.0);
    vec3 phosphorTint = mix(vec3(0.84, 0.92, 0.88), uColor.rgb, 0.82);
    vec3 col = vec3(contrasted) * phosphorTint;

    // 4. Animated rolling scanlines + live static grain + subtle sync bar hum
    float scanFreq = min(res.y * 0.45, 320.0);
    float scanWave = 0.5 + 0.5 * sin(uv.y * scanFreq * 6.2831853 + uTime * 9.0);
    col *= mix(1.0, 0.72 + 0.28 * scanWave, clamp(scanlines * 0.75, 0.0, 1.0));

    float grain = postfxIgn(gl_FragCoord.xy + vec2(fract(uTime * 41.3) * 431.0, fract(uTime * 23.7) * 293.0)) - 0.5;
    col += vec3(grain * (0.16 * staticAmt + 0.12 * syncBar));
    col += vec3(0.045 * syncBar) * phosphorTint;

    // Occasional faint white CCTV signal fleck (true 3D decorrelated per-frame hash — zero sliding/repeating pattern!)
    vec2 fleckCell = floor(gl_FragCoord.xy / 2.5);
    vec3 fSeed = fract(vec3(fleckCell.x * 0.1031, fleckCell.y * 0.1030, frameTick * 0.0973));
    fSeed += dot(fSeed, fSeed.yzx + 33.33);
    float fleckRnd = fract((fSeed.x + fSeed.y) * fSeed.z);
    float fleck = step(1.0 - clamp(0.0014 * staticAmt, 0.0, 0.010), fleckRnd);
    col = mix(col, phosphorTint, fleck * 0.58);

    // 5. Dark security-lens corner vignette
    float vig = 1.0 - smoothstep(0.30, 0.96, length(cc * vec2(1.38, 1.18)));
    col *= mix(0.46, 1.0, vig);

    // 6. Crisp procedural CCTV HUD in uniform height-normalized aspect space
    vec2 q = vec2(uv.x * aspect, uv.y);
    float aa = 1.15 / res.y;
    float margin = 0.055;
    float arm = 0.056 * hudScale;
    float stroke = max(1.25 / res.y, 0.0015 * hudScale);

    // 6a. Four crisp corner L-brackets (mirrored quadrant symmetry)
    vec2 e = vec2(min(q.x, aspect - q.x), min(q.y, 1.0 - q.y)) - vec2(margin);
    float hArm = (1.0 - smoothstep(stroke, stroke + aa, abs(e.y)))
            * smoothstep(-aa, aa, e.x + stroke)
            * (1.0 - smoothstep(arm, arm + aa, e.x));
    float vArm = (1.0 - smoothstep(stroke, stroke + aa, abs(e.x)))
            * smoothstep(-aa, aa, e.y + stroke)
            * (1.0 - smoothstep(arm, arm + aa, e.y));
    float cornerMask = max(hArm, vArm);

    // 6b. Subtle center cross ticks with clean central crosshair gap
    vec2 c = q - vec2(aspect * 0.5, 0.5);
    float tickIn = 0.022 * hudScale;
    float tickOut = 0.044 * hudScale;
    float tickW = max(1.0 / res.y, 0.0011 * hudScale);
    float hTick = (1.0 - smoothstep(tickW, tickW + aa, abs(c.y)))
            * smoothstep(tickIn - aa, tickIn + aa, abs(c.x))
            * (1.0 - smoothstep(tickOut, tickOut + aa, abs(c.x)));
    float vTick = (1.0 - smoothstep(tickW, tickW + aa, abs(c.x)))
            * smoothstep(tickIn - aa, tickIn + aa, abs(c.y))
            * (1.0 - smoothstep(tickOut, tickOut + aa, abs(c.y)));
    float crossMask = max(hTick, vTick);

    vec3 hudWhite = mix(vec3(0.88, 0.96, 0.92), vec3(1.0), 0.35);
    col = mix(col, hudWhite, cornerMask * 0.78);
    col = mix(col, hudWhite, crossMask * 0.42);

    // 6c. Blinking red REC indicator LED + soft red LED bloom + crisp "REC" label in upper-left
    vec2 recDotPos = vec2(margin + 0.032 * hudScale, 1.0 - margin - 0.028 * hudScale);
    float recDist = length(q - recDotPos);
    float dotR = 0.0095 * hudScale;
    float recOn = step(0.45, fract(uTime * blinkHz));
    float ledCore = 1.0 - smoothstep(dotR * 0.75, dotR + aa, recDist);
    float ledHot  = 1.0 - smoothstep(0.0, dotR * 0.60, recDist);
    float ledBloom = (1.0 - smoothstep(dotR * 0.55, dotR * 3.4, recDist)) * 0.55;

    if (recOn > 0.5) {
        vec3 ledColor = mix(vec3(1.0, 0.10, 0.08), vec3(1.0, 0.62, 0.55), ledHot * 0.45);
        col = min(vec3(1.0), col + vec3(0.95, 0.08, 0.06) * ledBloom);
        col = mix(col, ledColor, ledCore * 0.96);
    } else {
        col = mix(col, vec3(0.24, 0.05, 0.05), ledCore * 0.55);
    }

    // Crisp procedural "REC" text right beside the blinking LED
    float charH = 0.020 * hudScale;
    float charW = 0.015 * hudScale;
    float charStep = 0.0185 * hudScale;
    vec2 textOrigin = recDotPos + vec2(dotR * 1.9, -charH * 0.5);
    float gAa = aa / max(charH, 1.0e-4);
    float recText = 0.0;
    vec2 pR = (q - textOrigin) / vec2(charW, charH);
    vec2 pE = (q - (textOrigin + vec2(charStep, 0.0))) / vec2(charW, charH);
    vec2 pC = (q - (textOrigin + vec2(charStep * 2.0, 0.0))) / vec2(charW, charH);
    recText = max(recText, glyphR(pR, gAa));
    recText = max(recText, glyphE(pE, gAa));
    recText = max(recText, glyphC(pC, gAa));
    col = mix(col, hudWhite, recText * mix(0.52, 0.88, recOn));

    vec3 finalCol = mix(orig, clamp(col, 0.0, 1.0), strength);
    fragColor = vec4(finalCol, 1.0);
}
