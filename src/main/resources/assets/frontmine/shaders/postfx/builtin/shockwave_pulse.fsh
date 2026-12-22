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

    float waveSpeed       = clamp(abs(uParams.x) > 1.0e-4 ? uParams.x : 0.65, 0.05, 4.0);
    float refractStrength = clamp(abs(uParams.y) > 1.0e-4 ? uParams.y : 1.0, 0.0, 3.0);
    float ringWidth       = clamp(abs(uParams.z) > 1.0e-4 ? uParams.z : 0.12, 0.02, 0.5);
    float chromaSplit     = clamp(abs(uParams.w) > 1.0e-4 ? uParams.w : 0.8, 0.0, 3.0);

    vec2 res = max(uScreenSize, vec2(1.0));
    float aspect = res.x / res.y;

    vec2 delta = (vUv - vec2(0.5)) * vec2(aspect, 1.0);
    float dist = length(delta);
    vec2 dir = dist > 1.0e-5 ? (delta / dist) : vec2(0.0);

    // Expanding periodic shockwave ring from screen center
    float maxRadius = length(vec2(0.5 * aspect, 0.5)) + ringWidth * 2.2;
    float cycle = fract(uTime * waveSpeed);
    float radius = cycle * maxRadius;

    // Smooth lifecycle envelope (soft birth at origin, clean dissipation past screen corners)
    float lifeEnv = smoothstep(0.0, 0.08, cycle) * (1.0 - smoothstep(0.74, 1.0, cycle));

    // Gaussian-derivative pressure profile:
    // Pushes outward ahead of the shock front (x > 0) and pulls inward behind it (x < 0)
    float invW = 1.0 / max(ringWidth, 0.02);
    float xPrimary = (dist - radius) * invW;
    float gaussPrimary = exp(-xPrimary * xPrimary);
    float derivPrimary = -2.0 * xPrimary * gaussPrimary;

    // Subtle secondary trailing rarefaction echo behind the main pressure wave
    float xEcho = (dist - (radius - ringWidth * 1.45)) * (invW * 1.35);
    float gaussEcho = exp(-xEcho * xEcho);
    float derivEcho = -2.0 * xEcho * gaussEcho * 0.30;

    float waveDisp = (derivPrimary + derivEcho) * 0.036 * refractStrength * lifeEnv * strength;
    vec2 uvDir = dir * vec2(1.0 / max(aspect, 0.01), 1.0);

    // Subtle RGB dispersion across the refractive ring crest
    float splitRatio = 0.24 * chromaSplit;
    vec2 uvR = clamp(vUv + uvDir * waveDisp * (1.0 + splitRatio), vec2(0.001), vec2(0.999));
    vec2 uvG = clamp(vUv + uvDir * waveDisp, vec2(0.001), vec2(0.999));
    vec2 uvB = clamp(vUv + uvDir * waveDisp * (1.0 - splitRatio), vec2(0.001), vec2(0.999));

    float r = texture(uSceneColor, uvR).r;
    float g = texture(uSceneColor, uvG).g;
    float b = texture(uSceneColor, uvB).b;
    vec3 col = vec3(r, g, b);

    // Crisp optical compression glint along the Gaussian crest
    float crestHighlight = gaussPrimary * gaussPrimary * lifeEnv * strength;
    col += uColor.rgb * vec3(0.85, 0.94, 1.0) * crestHighlight * 0.14 * clamp(refractStrength, 0.0, 2.0);

    vec3 finalCol = mix(orig, clamp(col, 0.0, 1.0), strength);
    fragColor = vec4(finalCol, 1.0);
}
