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

vec2 hash22(vec2 p) {
    vec3 p3 = fract(vec3(p.xyx) * vec3(0.1031, 0.1030, 0.0973));
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.xx + p3.yz) * p3.zy);
}

// Smooth animated Voronoi caustic web (returns bright thin ridge intensity in 0..1)
float causticVoronoi(vec2 p, float t) {
    vec2 n = floor(p);
    vec2 f = fract(p);
    float f1 = 8.0;
    float f2 = 8.0;
    for (int j = -1; j <= 1; j++) {
        for (int i = -1; i <= 1; i++) {
            vec2 g = vec2(float(i), float(j));
            vec2 o = hash22(n + g);
            o = 0.5 + 0.42 * sin(t + 6.2831853 * o);
            vec2 r = g + o - f;
            float d = dot(r, r);
            if (d < f1) {
                f2 = f1;
                f1 = d;
            } else if (d < f2) {
                f2 = d;
            }
        }
    }
    float d1 = sqrt(max(f1, 0.0));
    float d2 = sqrt(max(f2, 0.0));
    float ridge = 1.0 - smoothstep(0.0, 0.30, d2 - d1);
    float bright = pow(max(ridge, 1.0e-6), 1.65);
    return bright;
}

void main() {
    float strength = clamp(uStrength, 0.0, 1.0);
    vec3 orig = texture(uSceneColor, vUv).rgb;
    if (strength <= 0.0005) {
        fragColor = vec4(orig, 1.0);
        return;
    }

    float refractAmt      = clamp(abs(uParams.x) > 1.0e-4 ? uParams.x : 1.0, 0.0, 3.0);
    float causticStrength = clamp(abs(uParams.y) > 1.0e-4 ? uParams.y : 0.85, 0.0, 3.0);
    float absorptionDepth = clamp(abs(uParams.z) > 1.0e-4 ? uParams.z : 24.0, 2.0, 128.0);
    float waveSpeed       = clamp(abs(uParams.w) > 1.0e-4 ? uParams.w : 1.0, 0.1, 4.0);

    vec2 res = max(uScreenSize, vec2(1.0));
    float aspect = res.x / res.y;
    float t = uTime * waveSpeed;

    // 1. Smooth aquatic lens wave refraction (tapered near edges so zero clamp streaks)
    vec2 edgeTaper = sin(clamp(vUv, vec2(0.0), vec2(1.0)) * 3.14159265);
    float taper = clamp(edgeTaper.x * edgeTaper.y * 2.2, 0.0, 1.0);
    vec2 waveOff = vec2(
        sin(vUv.y * 16.0 + t * 2.1) * 0.65 + cos(vUv.x * 11.0 - t * 1.6) * 0.35,
        cos(vUv.x * 14.0 + t * 1.8) * 0.65 + sin(vUv.y * 19.0 + t * 2.4) * 0.35
    ) * (0.0068 * refractAmt * strength * taper);

    vec2 refrUv = clamp(vUv + waveOff, vec2(0.001), vec2(0.999));
    vec3 sceneCol = texture(uSceneColor, refrUv).rgb;

    // 2. Physical Beer-Lambert depth-aware light absorption (DH-safe sky mask)
    float rawDepth = texture(uWorldDepth, refrUv).r;
    float worldMask = 1.0 - smoothstep(0.9990, 0.9999, rawDepth);
    float linDist = postfxLinearizeDepth(rawDepth, uNear, uFar);

    float opticalDepth = clamp(linDist / max(absorptionDepth, 1.0), 0.0, 6.0);
    // Physical water absorption: red attenuates rapidly, green medium, blue slowly
    vec3 transmittance = exp(-vec3(1.05, 0.38, 0.14) * opticalDepth * 2.1);
    vec3 deepScatter = vec3(0.025, 0.19, 0.30) * uColor.rgb;
    vec3 absorbedWorld = sceneCol * transmittance + deepScatter * (vec3(1.0) - transmittance);

    // Gentle aquatic tint for sky/surface pixels (and Oculus depth-fallback safety)
    vec3 surfaceWater = mix(sceneCol * vec3(0.76, 0.95, 1.05), deepScatter * 1.65, 0.24);
    vec3 col = mix(surfaceWater, absorbedWorld, worldMask);

    // 3. Dual-layer animated Voronoi caustics projected onto shallow-to-mid surfaces
    vec2 causticCoord;
    if (worldMask > 0.01) {
        vec4 ndc = vec4(refrUv * 2.0 - vec2(1.0), rawDepth * 2.0 - 1.0, 1.0);
        vec4 viewPos = uInvProj * ndc;
        float vw = abs(viewPos.w) > 1.0e-5 ? viewPos.w : 1.0;
        vec3 vp = viewPos.xyz / vw;
        vec3 worldDir = (uViewToWorld * vec4(vp, 0.0)).xyz;
        causticCoord = worldDir.xz * 0.42 + vec2(worldDir.y * 0.18, -worldDir.y * 0.14);
    } else {
        causticCoord = (refrUv - vec2(0.5)) * vec2(aspect, 1.0) * 6.0;
    }

    float c1 = causticVoronoi(causticCoord + vec2(t * 0.28, -t * 0.21), t * 1.35);
    float c2 = causticVoronoi(causticCoord * 1.48 - vec2(t * 0.19, t * 0.26) + vec2(3.7, 1.9), t * 1.12);
    float causticWeb = clamp(c1 * 0.62 + c2 * 0.55, 0.0, 1.25);

    // Caustics peak on shallow-to-mid surfaces and fade smoothly with depth
    float shallowFade = exp(-linDist / max(absorptionDepth * 0.68, 1.0)) * smoothstep(0.3, 1.8, linDist);
    float skyShimmer = (1.0 - worldMask) * smoothstep(0.15, 0.95, vUv.y) * 0.28;
    float causticMask = worldMask * shallowFade + skyShimmer;

    vec3 causticColor = vec3(0.42, 0.88, 1.0) * uColor.rgb;
    col += causticColor * causticWeb * causticMask * causticStrength * 0.42;

    // Soft underwater depth-vignette rim
    float vig = 1.0 - smoothstep(0.28, 1.05, length((vUv - vec2(0.5)) * vec2(1.35, 1.2)));
    col *= mix(vec3(0.72, 0.88, 0.96), vec3(1.0), vig);

    vec3 finalCol = mix(orig, clamp(col, 0.0, 1.0), strength);
    fragColor = vec4(finalCol, 1.0);
}
