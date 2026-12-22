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

// Multi-cell Voronoi crystal facets: returns vec4(facetNormal.xy, edgeRidge, cellSeed)
vec4 voronoiCrystal(vec2 p) {
    vec2 n = floor(p);
    vec2 f = fract(p);

    float d1 = 8.0;
    float d2 = 8.0;
    vec2 bestCell = vec2(0.0);
    vec2 bestVec = vec2(0.0);

    for (int j = -1; j <= 1; j++) {
        for (int i = -1; i <= 1; i++) {
            vec2 g = vec2(float(i), float(j));
            vec2 cell = n + g;
            vec2 o = 0.12 + 0.76 * hash22(cell);
            vec2 r = g + o - f;
            float d = dot(r, r);
            if (d < d1) {
                d2 = d1;
                d1 = d;
                bestCell = cell;
                bestVec = r;
            } else if (d < d2) {
                d2 = d;
            }
        }
    }

    float dist1 = sqrt(max(d1, 0.0));
    float dist2 = sqrt(max(d2, 0.0));
    float edge = 1.0 - smoothstep(0.0, 0.13, dist2 - dist1);
    vec2 cellRand = hash22(bestCell + vec2(17.3, 41.9));
    // Flat crystal facet orientation + subtle beveled rim slope
    vec2 flatNormal = (cellRand - vec2(0.5)) * 1.45;
    vec2 bevel = bestVec * edge * 0.9;
    return vec4(flatNormal + bevel, edge, cellRand.x);
}

void main() {
    float strength = clamp(uStrength, 0.0, 1.0);
    vec3 orig = texture(uSceneColor, vUv).rgb;
    if (strength <= 0.0005) {
        fragColor = vec4(orig, 1.0);
        return;
    }

    float borderReach  = clamp(abs(uParams.x) > 1.0e-4 ? uParams.x : 1.0, 0.1, 2.0);
    float refractAmt   = clamp(abs(uParams.y) > 1.0e-4 ? uParams.y : 1.0, 0.0, 3.0);
    float crystalScale = clamp(abs(uParams.z) > 1.0e-4 ? uParams.z : 1.0, 0.25, 4.0);
    float iceTint      = clamp(abs(uParams.w) > 1.0e-4 ? uParams.w : 0.6, 0.0, 2.0);

    vec2 res = max(uScreenSize, vec2(1.0));
    float aspect = res.x / res.y;
    vec2 invRes = vec2(1.0) / res;

    // 1. Center-safe creeping frost border mask (center 48% stays completely clear at default)
    vec2 c = (vUv - vec2(0.5)) * 2.0;
    float radDist = length(c * vec2(0.88, 1.0));
    float boxDist = max(abs(c.x), abs(c.y));
    float edgeDist = mix(radDist, boxDist, 0.45);

    // 2. Two-scale crystalline Voronoi facets
    vec2 crystalUv = (vUv - vec2(0.5)) * vec2(aspect, 1.0);
    vec4 bigCrys   = voronoiCrystal(crystalUv * (12.5 * crystalScale));
    vec4 fineCrys  = voronoiCrystal(crystalUv * (28.0 * crystalScale) + vec2(4.7, 2.3));

    // Organic jagged crystalline edge intrusion (never breaches clear center)
    float jagged = (bigCrys.w - 0.5) * 0.16 + (fineCrys.w - 0.5) * 0.08;
    float clearLimit = clamp(1.0 - 0.52 * borderReach, 0.12, 0.92);
    float frostMask = smoothstep(clearLimit, min(clearLimit + 0.42, 1.25), edgeDist + jagged);

    if (frostMask <= 0.001) {
        fragColor = vec4(orig, 1.0);
        return;
    }

    vec2 facetNormal = bigCrys.xy * 0.72 + fineCrys.xy * 0.38;
    float ridgeMask = clamp(bigCrys.z * 0.75 + fineCrys.z * 0.45, 0.0, 1.0);

    // 3. Refract scene through frozen glass crystal facets
    vec2 refrOff = facetNormal * vec2(1.0 / max(aspect, 0.01), 1.0) * (0.026 * refractAmt * frostMask * strength);
    vec2 refrUv = clamp(vUv + refrOff, vec2(0.001), vec2(0.999));

    vec3 sharpRefr = texture(uSceneColor, refrUv).rgb;

    // 2-tap subtle frosted micro-scatter in thick outer ice
    vec2 scatterStep = invRes * (2.5 + frostMask * 4.5) * strength;
    vec3 sA = texture(uSceneColor, clamp(refrUv + scatterStep * vec2(1.0, 0.6), vec2(0.001), vec2(0.999))).rgb;
    vec3 sB = texture(uSceneColor, clamp(refrUv - scatterStep * vec2(0.6, 1.0), vec2(0.001), vec2(0.999))).rgb;
    vec3 frosted = sharpRefr * 0.52 + (sA + sB) * 0.24;
    vec3 col = mix(sharpRefr, frosted, clamp(frostMask * 0.78, 0.0, 0.85));

    // 4. Icy Fresnel crystal glint & pale-blue frost scatter
    float nLen = length(facetNormal);
    vec2 nDir = nLen > 1.0e-4 ? (facetNormal / nLen) : vec2(0.0);
    float shimmerPhase = 0.85 + 0.15 * sin(uTime * 1.1 + bigCrys.w * 6.2831853);
    float glint = max(0.0, dot(nDir, normalize(vec2(-0.55, 0.83))));
    float spec = pow(max(glint, 1.0e-6), 3.0) * shimmerPhase;

    vec3 iceBaseColor = vec3(0.76, 0.91, 1.0) * uColor.rgb;
    float scatterAmt = clamp(frostMask * frostMask * 0.34 * iceTint, 0.0, 0.68);
    col = mix(col, iceBaseColor, scatterAmt);
    col += iceBaseColor * (ridgeMask * 0.28 + spec * 0.32) * frostMask * clamp(iceTint, 0.2, 2.0);

    vec3 finalCol = mix(orig, clamp(col, 0.0, 1.0), strength);
    fragColor = vec4(finalCol, 1.0);
}
