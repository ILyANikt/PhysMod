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

// Animated falling raindrop layer with sinusoidal wiggle & trailing micro-beads.
// Returns vec4(refractNormal.x, refractNormal.y, dropMask, wipedTrailMask).
vec4 slidingDropLayer(vec2 aspectUv, float t, float scale, float seedOffset) {
    vec2 cellScale = vec2(6.0, 1.0) * scale;
    vec2 uv = aspectUv * cellScale;
    uv.y += t * 0.72;

    float colId = floor(uv.x);
    float colRand = hash12(vec2(colId, 19.37 + seedOffset));
    uv.y += colRand * 6.2831853;

    vec2 cellId = floor(uv);
    vec2 gv = fract(uv) - vec2(0.5);
    vec2 rnd = hash22(cellId + vec2(seedOffset * 13.1, seedOffset * 7.7));

    // Smooth periodic wiggle along vertical descent
    float wPhase = (aspectUv.y * scale * 2.1 + colRand * 6.2831853) * 3.14159265;
    float s = sin(wPhase);
    float wiggle = sin(wPhase * 2.6 + rnd.x * 6.2831853) * s * s * s * s;
    float xPos = (rnd.x - 0.5) * 0.58 + wiggle * (0.28 - abs(rnd.x - 0.5) * 0.35);

    // Non-linear gravity pulse: drops pause slightly then slide quickly
    float yCycle = fract(t * 0.38 + rnd.y);
    float yPos = -sin(yCycle * 6.2831853 + sin(yCycle * 6.2831853) * 0.5) * 0.42;

    vec2 dropPos = vec2(xPos, yPos);
    vec2 toDrop = (gv - dropPos) * vec2(1.0, 5.2);
    // Subtle teardrop elongation at top of bulb
    toDrop.y *= (toDrop.y > 0.0) ? 0.76 : 1.08;
    float distDrop = length(toDrop);
    float radius = mix(0.24, 0.38, rnd.y);
    float dropMask = 1.0 - smoothstep(radius * 0.25, radius, distDrop);
    vec2 dropNormal = toDrop * dropMask * (1.15 / max(radius, 0.05));

    // Trailing micro-beads left behind the sliding drop
    vec2 trailGrid = gv;
    trailGrid.y = (fract(gv.y * 8.0) - 0.5) / 8.0;
    vec2 toBead = (trailGrid - vec2(xPos, 0.0)) * vec2(1.0, 5.5);
    float distBead = length(toBead);
    float aboveDrop = smoothstep(yPos - 0.02, yPos + 0.06, gv.y);
    float fadeTop = 1.0 - smoothstep(yPos, 0.5, gv.y);
    float beadRadius = 0.085 * fadeTop;
    float beadMask = (1.0 - smoothstep(0.001, max(beadRadius, 0.005), distBead)) * aboveDrop * fadeTop;
    vec2 beadNormal = toBead * beadMask * 3.2;

    // Wiped condensation streak behind the drop
    float streakX = 1.0 - smoothstep(radius * 0.12, radius * 0.72, abs(gv.x - xPos));
    float wipedTrail = clamp(streakX * aboveDrop * fadeTop * 0.85 + dropMask, 0.0, 1.0);

    vec2 totalNormal = dropNormal + beadNormal;
    float totalDrop = clamp(dropMask + beadMask * 0.8, 0.0, 1.0);
    return vec4(totalNormal, totalDrop, wipedTrail);
}

// Static fine condensation micro-droplets on the lens.
// Returns vec3(normal.x, normal.y, mask).
vec3 staticCondensationLayer(vec2 aspectUv, float t, float scale) {
    vec2 uv = aspectUv * (14.0 * scale);
    vec2 id = floor(uv);
    vec2 gv = fract(uv) - vec2(0.5);
    vec2 rnd = hash22(id + vec2(41.7, 93.2));

    vec2 center = (rnd - vec2(0.5)) * 0.62;
    vec2 d = gv - center;
    float life = 0.5 + 0.5 * sin(t * 0.45 + rnd.x * 12.56637 + rnd.y * 6.28318);
    float radius = mix(0.06, 0.19, rnd.y) * (0.45 + 0.55 * life);
    float dist = length(d);
    float mask = (1.0 - smoothstep(radius * 0.25, radius, dist)) * smoothstep(0.12, 0.45, life);
    vec2 normal = d * mask * (0.75 / max(radius, 0.05));
    return vec3(normal, mask);
}

void main() {
    float strength = clamp(uStrength, 0.0, 1.0);
    vec3 orig = texture(uSceneColor, vUv).rgb;
    if (strength <= 0.0005) {
        fragColor = vec4(orig, 1.0);
        return;
    }

    float density    = clamp(abs(uParams.x) > 1.0e-4 ? uParams.x : 1.0, 0.2, 3.0);
    float speed      = clamp(abs(uParams.y) > 1.0e-4 ? uParams.y : 1.0, 0.1, 4.0);
    float refractAmt = clamp(abs(uParams.z) > 1.0e-4 ? uParams.z : 1.0, 0.0, 3.0);
    float mistBlur   = clamp(abs(uParams.w) > 1.0e-4 ? uParams.w : 0.35, 0.0, 1.5);

    vec2 res = max(uScreenSize, vec2(1.0));
    float aspect = res.x / res.y;
    vec2 invRes = vec2(1.0) / res;
    vec2 aspectUv = (vUv - vec2(0.5)) * vec2(aspect, 1.0);

    float t = uTime * speed;

    // 2 parallax layers of sliding raindrops + 1 static condensation layer
    vec4 layer1 = slidingDropLayer(aspectUv, t * 0.62, 1.05 * density, 1.0);
    vec4 layer2 = slidingDropLayer(aspectUv + vec2(0.37, 0.19), t * 0.41, 1.75 * density, 7.0);
    vec3 micro  = staticCondensationLayer(aspectUv + vec2(0.11, 0.63), t, density);

    vec2 totalNormal = (layer1.xy * 1.15 + layer2.xy * 0.72 + micro.xy * 0.36) * refractAmt;
    float dropMask = clamp(max(layer1.z, layer2.z * 0.85) + micro.z * 0.45, 0.0, 1.0);
    float clearTrail = clamp(max(layer1.w, layer2.w * 0.85), 0.0, 1.0);

    // Real 2D lens refraction (dome inverts/bends incoming rays)
    vec2 uvOffset = totalNormal * vec2(1.0 / max(aspect, 0.01), 1.0) * 0.055 * strength;
    vec2 refrUv = clamp(vUv - uvOffset, vec2(0.001), vec2(0.999));

    vec3 sharpCol = texture(uSceneColor, refrUv).rgb;

    // Soft 4-tap IGN-rotated condensation mist blur in unwiped dry areas
    float mistWeight = clamp((1.0 - clearTrail) * mistBlur * strength, 0.0, 0.92);
    vec3 col = sharpCol;
    if (mistWeight > 0.01) {
        float ang = postfxIgn(gl_FragCoord.xy) * 6.2831853;
        float ca = cos(ang);
        float sa = sin(ang);
        mat2 rot = mat2(ca, -sa, sa, ca);
        float blurPx = (1.6 + mistBlur * 3.4) * strength;
        vec2 o0 = (rot * vec2( 0.85,  0.52)) * blurPx * invRes;
        vec2 o1 = (rot * vec2(-0.52,  0.85)) * blurPx * invRes;
        vec2 o2 = (rot * vec2(-0.85, -0.52)) * blurPx * invRes;
        vec2 o3 = (rot * vec2( 0.52, -0.85)) * blurPx * invRes;
        vec3 mistCol = 0.25 * (
            texture(uSceneColor, clamp(refrUv + o0, vec2(0.001), vec2(0.999))).rgb +
            texture(uSceneColor, clamp(refrUv + o1, vec2(0.001), vec2(0.999))).rgb +
            texture(uSceneColor, clamp(refrUv + o2, vec2(0.001), vec2(0.999))).rgb +
            texture(uSceneColor, clamp(refrUv + o3, vec2(0.001), vec2(0.999))).rgb
        );
        // Subtle cool damp condensation veil
        mistCol = mix(mistCol, mistCol * vec3(0.94, 0.97, 1.02) + vec3(0.015, 0.02, 0.03) * uColor.rgb, mistWeight * 0.35);
        col = mix(sharpCol, mistCol, mistWeight);
    }

    // Wet specular rim highlight on upper-left drop dome
    float nLen = length(totalNormal);
    vec2 nDir = nLen > 1.0e-4 ? (totalNormal / nLen) : vec2(0.0);
    float keyLight = max(0.0, dot(nDir, normalize(vec2(-0.62, 0.78))));
    float rimSpec = keyLight * keyLight * keyLight * smoothstep(0.15, 0.85, nLen) * dropMask;
    float edgeDarken = smoothstep(0.1, 0.75, nLen) * max(0.0, dot(nDir, normalize(vec2(0.62, -0.78)))) * dropMask;

    col *= (1.0 - edgeDarken * 0.14 * strength);
    col += uColor.rgb * vec3(0.85, 0.94, 1.0) * rimSpec * 0.42 * strength;

    vec3 finalCol = mix(orig, clamp(col, 0.0, 1.0), strength);
    fragColor = vec4(finalCol, 1.0);
}
