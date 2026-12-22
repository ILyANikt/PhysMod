#version 150

// FrontMine v0.1.24: True Screen-Space World-Distance Environment Fog
// Works consistently across Vanilla, Embeddium, Distant Horizons LODs, and Oculus 1.8.0.
// Preserves custom Skyboxes & Sky Gradient Domes above the horizon while fading DH horizon LODs.
// Strictly OpenGL 3.2 Core / GLSL #version 150, zero inverted smoothstep(lo, hi, x).

in vec2 vUv;

uniform sampler2D uSceneColor;
uniform sampler2D uWorldDepth;
uniform sampler2D uHandDepth;
uniform int       uHasHandDepth;
uniform vec3  uFogColor;
uniform float uFogNear;
uniform float uFogFar;
uniform float uFogDensity;
uniform int   uFogShape;     // 0 = SPHERE, 1 = CYLINDER
uniform int   uHasCustomSky; // 1 = custom skybox or custom sky tint active
uniform mat4  uInvProj;
uniform mat4  uViewToWorld;

out vec4 fragColor;

void main() {
    vec4 sceneSample = texture(uSceneColor, vUv);
    if (uHasHandDepth == 1 && texture(uHandDepth, vUv).r < 0.9999) {
        fragColor = sceneSample;
        return;
    }
    vec3 sceneCol = sceneSample.rgb;
    float density = clamp(uFogDensity, 0.0, 1.0);
    if (density <= 0.001) {
        fragColor = sceneSample;
        return;
    }

    float rawD = texture(uWorldDepth, vUv).r;
    float factor = 0.0;

    if (rawD >= 0.99985) {
        // Sky or Distant Horizons LOD terrain beyond vanilla chunk depth buffer.
        if (uFogFar < 512.0) {
            float farRollOff = 1.0 - smoothstep(384.0, 512.0, uFogFar);
            vec4 clipFar = vec4(vUv * 2.0 - 1.0, 1.0, 1.0);
            vec4 viewFar = uInvProj * clipFar;
            vec3 viewDir = normalize(viewFar.xyz / max(abs(viewFar.w), 1.0e-5));
            vec3 worldDir = normalize((uViewToWorld * vec4(viewDir, 0.0)).xyz);

            float skyMask;
            if (uHasCustomSky == 1) {
                // Keep custom Skybox & Sky Color Dome 100% crisp above the horizon while still
                // fading Distant Horizons LOD mountains along the horizon into fog.
                float horizonBand = 1.0 - smoothstep(0.02, 0.18, worldDir.y);
                // Only gently veil the upper sky during extreme Silent Hill pea-soup fog (uFogFar <= 28).
                float peaSoup = 1.0 - smoothstep(8.0, 28.0, uFogFar);
                float upperVeil = peaSoup * 0.65;
                skyMask = max(horizonBand, upperVeil);
            } else {
                skyMask = 1.0;
                if (uFogFar > 64.0) {
                    float zenithSoft = smoothstep(64.0, 256.0, uFogFar);
                    float horizonKeep = 1.0 - smoothstep(0.20, 0.85, max(worldDir.y, 0.0));
                    skyMask = mix(1.0, mix(0.08, 1.0, horizonKeep), zenithSoft);
                }
            }
            factor = density * skyMask * farRollOff;
        }
    } else {
        // World geometry, entities, DecorMod props, and Oculus-shaded terrain.
        vec4 vp = uInvProj * vec4(vUv * 2.0 - 1.0, rawD * 2.0 - 1.0, 1.0);
        vec3 viewPos = vp.xyz / max(abs(vp.w), 1.0e-5);
        float dist = (uFogShape == 1)
                ? length((uViewToWorld * vec4(viewPos, 0.0)).xz)
                : length(viewPos);
        float safeNear = max(uFogNear, 0.0);
        float safeFar = max(safeNear + 1.0, uFogFar);
        factor = smoothstep(safeNear, safeFar, dist) * density;
    }

    vec3 outCol = mix(sceneCol, uFogColor, clamp(factor, 0.0, 1.0));
    fragColor = vec4(outCol, sceneSample.a);
}
