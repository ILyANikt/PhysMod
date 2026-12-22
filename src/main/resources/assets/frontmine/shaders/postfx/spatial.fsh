#version 150

#include "blend.glsl"

uniform sampler2D uSceneColor;
uniform sampler2D uWorldDepth;

uniform vec2  uScreenSize;
uniform float uTime;
uniform float uNear;
uniform float uFar;
uniform int   uHasDepth;
uniform float uLayerWeight;

uniform float uBarrelDistortion;
uniform float uWaveStrength;
uniform float uWaveSpeed;
uniform float uPixelSize;
uniform float uBlurStrength;
uniform int   uDofEnabled;
uniform float uDofFocusDist;
uniform float uDofFocusRange;

in vec2 vUv;
out vec4 fragColor;

void main() {
    float w = clamp(uLayerWeight, 0.0, 1.0);
    vec2 uv = vUv;

    // 1. Barrel distortion (CRT curvature with clean black border outside [0, 1])
    if (abs(uBarrelDistortion) > 0.001) {
        vec2 cc = uv - vec2(0.5);
        float r2 = dot(cc, cc);
        float k = uBarrelDistortion * w;
        uv = vec2(0.5) + cc * (1.0 + k * r2 * 2.2) / (1.0 + max(k, 0.0) * 0.35);
        if (uv.x < 0.0 || uv.x > 1.0 || uv.y < 0.0 || uv.y > 1.0) {
            fragColor = vec4(0.0, 0.0, 0.0, 1.0);
            return;
        }
    }

    // 2. Heat / underwater wave distortion
    if (uWaveStrength > 0.001) {
        float amp = uWaveStrength * w * 0.015;
        float t = uTime * uWaveSpeed;
        uv.x += sin(uv.y * 22.0 + t * 2.7) * amp;
        uv.y += cos(uv.x * 18.0 + t * 2.1) * amp * 0.75;
        uv = clamp(uv, vec2(0.0005), vec2(0.9995));
    }

    // 3. Screen-space pixelation
    if (uPixelSize > 1.05) {
        float effPx = mix(1.0, uPixelSize, w);
        vec2 stepUv = vec2(effPx) / max(uScreenSize, vec2(1.0));
        uv = (floor(uv / stepUv) + vec2(0.5)) * stepUv;
        uv = clamp(uv, vec2(0.0005), vec2(0.9995));
    }

    // 4. 10-tap Vogel Disk Blur / Depth-of-Field with per-pixel IGN rotation jitter
    float radiusPx = uBlurStrength * 14.0;
    if (uDofEnabled == 1 && uHasDepth == 1) {
        float rawDepth = texture(uWorldDepth, uv).r;
        float linDist = postfxLinearizeDepth(rawDepth, uNear, uFar);
        float coc = clamp(abs(linDist - uDofFocusDist) / max(uDofFocusRange, 0.5), 0.0, 1.0);
        radiusPx = max(radiusPx, coc * 12.0);
    }
    radiusPx *= w;

    vec3 col;
    if (radiusPx > 0.25) {
        vec2 invSize = vec2(1.0) / max(uScreenSize, vec2(1.0));
        float rot = postfxIgn(gl_FragCoord.xy) * 6.2831853;
        vec3 acc = vec3(0.0);
        const int TAPS = 10;
        const float GOLDEN_ANGLE = 2.39996323;
        for (int i = 0; i < TAPS; i++) {
            float fi = float(i);
            float r = sqrt((fi + 0.5) / float(TAPS)) * radiusPx;
            float theta = fi * GOLDEN_ANGLE + rot;
            vec2 offset = vec2(cos(theta), sin(theta)) * r * invSize;
            acc += texture(uSceneColor, clamp(uv + offset, vec2(0.0), vec2(1.0))).rgb;
        }
        col = acc / float(TAPS);
    } else {
        col = texture(uSceneColor, uv).rgb;
    }

    fragColor = vec4(clamp(col, 0.0, 1.0), 1.0);
}
