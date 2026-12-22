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

// Smooth 2D value noise with analytical gradient: returns vec3(value, d/dx, d/dy)
vec3 valueNoiseGrad(vec2 p) {
    vec2 i = floor(p);
    vec2 f = fract(p);

    // Quintic Hermite interpolation & derivative for C2 smooth optical refraction
    vec2 u = f * f * f * (f * (f * 6.0 - 15.0) + 10.0);
    vec2 du = 30.0 * f * f * (f * (f - 2.0) + 1.0);

    float a = hash12(i + vec2(0.0, 0.0));
    float b = hash12(i + vec2(1.0, 0.0));
    float c = hash12(i + vec2(0.0, 1.0));
    float d = hash12(i + vec2(1.0, 1.0));

    float k0 = a;
    float k1 = b - a;
    float k2 = c - a;
    float k3 = a - b - c + d;

    float val = k0 + k1 * u.x + k2 * u.y + k3 * u.x * u.y;
    vec2 grad = du * vec2(k1 + k3 * u.y, k2 + k3 * u.x);
    return vec3(val, grad);
}

void main() {
    float strength = clamp(uStrength, 0.0, 1.0);
    vec3 orig = texture(uSceneColor, vUv).rgb;
    if (strength <= 0.0005) {
        fragColor = vec4(orig, 1.0);
        return;
    }

    float shimmerAmt = clamp(abs(uParams.x) > 1.0e-4 ? uParams.x : 1.0, 0.0, 3.0);
    float riseSpeed  = clamp(abs(uParams.y) > 1.0e-4 ? uParams.y : 1.0, 0.1, 4.0);
    float heatTint   = clamp(abs(uParams.z) > 1.0e-4 ? uParams.z : 0.45, 0.0, 2.0);
    float edgeBias   = clamp(abs(uParams.w) > 1.0e-4 ? uParams.w : 0.5, 0.0, 1.5);

    vec2 res = max(uScreenSize, vec2(1.0));
    float aspect = res.x / res.y;
    vec2 invRes = vec2(1.0) / res;
    float t = uTime * riseSpeed;

    // 1. Convective spatial mask: stronger near lower/outer screen, gentle shimmer everywhere
    float lowerWeight = pow(max(1.0 - vUv.y, 1.0e-6), 1.35);
    float outerWeight = smoothstep(0.25, 1.12, length((vUv - vec2(0.5)) * vec2(1.45, 1.35)));
    float spatialBias = mix(1.0, clamp(0.28 + lowerWeight * 0.65 + outerWeight * 0.55, 0.0, 1.35), clamp(edgeBias, 0.0, 1.0));

    // Smooth edge taper so refraction never causes border clamp streaks
    vec2 sinEdge = sin(clamp(vUv, vec2(0.0), vec2(1.0)) * 3.14159265);
    float edgeTaper = clamp(sinEdge.x * sinEdge.y * 2.5, 0.0, 1.0);

    // 2. Upward-scrolling 2-octave smooth noise gradient for rising heat mirage
    vec2 p1 = vec2(vUv.x * 7.0 * aspect, vUv.y * 4.5 - t * 1.45);
    vec2 p2 = vec2(vUv.x * 15.5 * aspect + 4.3, vUv.y * 10.5 - t * 2.85);
    vec3 n1 = valueNoiseGrad(p1);
    vec3 n2 = valueNoiseGrad(p2);

    vec2 grad = n1.yz * 0.68 + n2.yz * 0.36;
    vec2 disp = vec2(grad.x * 1.15, grad.y * 0.55) * (0.0085 * shimmerAmt * spatialBias * edgeTaper * strength);
    vec2 refrUv = clamp(vUv + disp, vec2(0.001), vec2(0.999));

    vec3 col = texture(uSceneColor, refrUv).rgb;

    // 3. Soft 4-tap rotated warm micro-bloom on bright fire/lava highlights
    float ang = postfxIgn(gl_FragCoord.xy) * 6.2831853;
    float ca = cos(ang);
    float sa = sin(ang);
    mat2 rot = mat2(ca, -sa, sa, ca);
    float bloomPx = (2.8 + shimmerAmt * 2.2) * strength;
    vec3 b0 = texture(uSceneColor, clamp(refrUv + (rot * vec2( 1.0,  0.0)) * bloomPx * invRes, vec2(0.001), vec2(0.999))).rgb;
    vec3 b1 = texture(uSceneColor, clamp(refrUv + (rot * vec2(-1.0,  0.0)) * bloomPx * invRes, vec2(0.001), vec2(0.999))).rgb;
    vec3 b2 = texture(uSceneColor, clamp(refrUv + (rot * vec2( 0.0,  1.0)) * bloomPx * invRes, vec2(0.001), vec2(0.999))).rgb;
    vec3 b3 = texture(uSceneColor, clamp(refrUv + (rot * vec2( 0.0, -1.0)) * bloomPx * invRes, vec2(0.001), vec2(0.999))).rgb;

    vec3 bloomAvg = 0.25 * (b0 + b1 + b2 + b3);
    vec3 brightExtract = max(bloomAvg - vec3(0.48), vec3(0.0));

    // 4. Flickering ember warm glow wash
    float flicker = 0.84 + 0.16 * sin(t * 7.3 + n1.x * 4.0) * cos(t * 4.1 + n2.x * 3.0);
    vec3 emberColor = vec3(1.0, 0.56, 0.20) * uColor.rgb;

    col += brightExtract * emberColor * (0.52 * heatTint * flicker);
    float edgeGlow = clamp((lowerWeight * 0.55 + outerWeight * 0.45) * (0.65 + 0.35 * n1.x), 0.0, 1.0);
    col = mix(col, col * vec3(1.08, 0.97, 0.86) + emberColor * 0.16, edgeGlow * clamp(heatTint * 0.38 * flicker, 0.0, 0.55));

    vec3 finalCol = mix(orig, clamp(col, 0.0, 1.0), strength);
    fragColor = vec4(finalCol, 1.0);
}
