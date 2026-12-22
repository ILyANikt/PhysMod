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

    float blurStrength = clamp(abs(uParams.x) > 1.0e-4 ? uParams.x : 1.0, 0.0, 3.0);
    float clearRadius  = clamp(abs(uParams.y) > 1.0e-4 ? uParams.y : 0.25, 0.0, 0.72);
    float chromaSplit  = clamp(abs(uParams.z) > 1.0e-4 ? uParams.z : 0.6, 0.0, 3.0);
    float pulseSpeed   = clamp(abs(uParams.w) > 1.0e-4 ? uParams.w : 0.0, 0.0, 6.0);

    vec2 res = max(uScreenSize, vec2(1.0));
    float aspect = res.x / res.y;

    float pulse = (pulseSpeed > 1.0e-4)
        ? (0.78 + 0.22 * sin(uTime * pulseSpeed * 6.2831853))
        : 1.0;

    vec2 fromCenter = vUv - vec2(0.5);
    float radDist = length(fromCenter * vec2(min(aspect, 1.75), 1.0));
    // Keep center razor-sharp for aiming, ramp smoothly toward screen perimeter
    float edgeMask = smoothstep(clearRadius, min(clearRadius + 0.52, 1.15), radDist);

    if (edgeMask <= 0.0005) {
        fragColor = vec4(orig, 1.0);
        return;
    }

    // Subtle radial FOV pull toward edges
    float fovPull = 0.028 * blurStrength * pulse * strength * edgeMask;
    vec2 baseUv = vec2(0.5) + fromCenter * (1.0 - fovPull);

    // 8-tap IGN-jittered radial zoom motion blur with integrated peripheral chromatic dispersion
    float jitter = postfxIgn(gl_FragCoord.xy + vec2(fract(uTime * 19.3) * 173.0, fract(uTime * 11.7) * 97.0));
    vec2 raySpan = -fromCenter * (0.095 * blurStrength * pulse * edgeMask * strength);

    vec3 acc = vec3(0.0);
    vec3 wSum = vec3(0.0);
    const int TAPS = 8;
    float chromaBias = 0.34 * chromaSplit;

    for (int i = 0; i < TAPS; i++) {
        float frac = (float(i) + jitter) / float(TAPS);
        vec2 tapUv = clamp(baseUv + raySpan * frac, vec2(0.001), vec2(0.999));
        vec3 tapCol = texture(uSceneColor, tapUv).rgb;

        // Tapered weights with slight R/G/B offset along the radial streak (zero extra taps)
        float baseW = 1.0 - frac * 0.45;
        float wR = baseW * max(0.05, 1.0 + chromaBias * (0.5 - frac));
        float wG = baseW;
        float wB = baseW * max(0.05, 1.0 + chromaBias * (frac - 0.5));
        vec3 w = vec3(wR, wG, wB);

        acc += tapCol * w;
        wSum += w;
    }

    vec3 col = acc / max(wSum, vec3(1.0e-4));

    // Subtle high-velocity peripheral sheen tinted by uColor
    float sheen = edgeMask * edgeMask * 0.06 * blurStrength * pulse;
    col = clamp(col + uColor.rgb * sheen * 0.45, 0.0, 1.0);

    vec3 finalCol = mix(orig, col, strength);
    fragColor = vec4(finalCol, 1.0);
}
