// Shared GLSL #version 150 helpers & all 16 PostFxBlendMode compositing formulas.
// IDs strictly match com.physmod.postfx.model.PostFxBlendMode#id() (0..15).

float postfxIgn(vec2 pixelCoord) {
    return fract(52.9829189 * fract(dot(pixelCoord, vec2(0.06711056, 0.00583715))));
}

float postfxLinearizeDepth(float rawDepth, float nearPlane, float farPlane) {
    float zNdc = rawDepth * 2.0 - 1.0;
    float denom = max(farPlane + nearPlane - zNdc * (farPlane - nearPlane), 0.0001);
    return (2.0 * nearPlane * farPlane) / denom;
}

vec3 postfxOverlayChannel(vec3 base, vec3 src) {
    vec3 lo = 2.0 * base * src;
    vec3 hi = vec3(1.0) - 2.0 * (vec3(1.0) - base) * (vec3(1.0) - src);
    return mix(lo, hi, step(vec3(0.5), base));
}

vec3 postfxSoftLight(vec3 base, vec3 src) {
    vec3 b = clamp(base, 0.0, 1.0);
    vec3 s = clamp(src, 0.0, 1.0);
    vec3 dPoly = ((16.0 * b - 12.0) * b + 4.0) * b;
    vec3 dSqrt = sqrt(max(b, vec3(0.0)));
    vec3 d = mix(dPoly, dSqrt, step(vec3(0.25), b));
    vec3 lo = b - (vec3(1.0) - 2.0 * s) * b * (vec3(1.0) - b);
    vec3 hi = b + (2.0 * s - vec3(1.0)) * (d - b);
    return mix(lo, hi, step(vec3(0.5), s));
}

vec3 applyBlendMode(vec3 base, vec3 src, float alpha, int mode) {
    float a = clamp(alpha, 0.0, 1.0);
    if (a <= 0.0001) {
        return base;
    }
    vec3 b = clamp(base, 0.0, 1.0);
    vec3 s = clamp(src, 0.0, 1.0);

    if (mode == 0 || mode == 1) {
        // 0 OVERRIDE, 1 NORMAL
        return mix(b, s, a);
    }
    if (mode == 2) {
        // 2 ADD
        return min(vec3(1.0), b + s * a);
    }
    if (mode == 3) {
        // 3 SUBTRACT
        return max(vec3(0.0), b - s * a);
    }
    if (mode == 4) {
        // 4 NEGATIVE (tint/overlay formula: pure 1.0 - b when src is white)
        return mix(b, (vec3(1.0) - b) * s, a);
    }
    if (mode == 5) {
        // 5 MULTIPLY
        return mix(b, b * s, a);
    }
    if (mode == 6) {
        // 6 SCREEN
        return mix(b, vec3(1.0) - (vec3(1.0) - b) * (vec3(1.0) - s), a);
    }
    if (mode == 7) {
        // 7 OVERLAY
        return mix(b, postfxOverlayChannel(b, s), a);
    }
    if (mode == 8) {
        // 8 SOFT_LIGHT (W3C, NaN-safe)
        return mix(b, postfxSoftLight(b, s), a);
    }
    if (mode == 9) {
        // 9 HARD_LIGHT
        return mix(b, postfxOverlayChannel(s, b), a);
    }
    if (mode == 10) {
        // 10 DIFFERENCE
        return mix(b, abs(b - s), a);
    }
    if (mode == 11) {
        // 11 EXCLUSION
        return mix(b, b + s - 2.0 * b * s, a);
    }
    if (mode == 12) {
        // 12 DARKEN
        return mix(b, min(b, s), a);
    }
    if (mode == 13) {
        // 13 LIGHTEN
        return mix(b, max(b, s), a);
    }
    if (mode == 14) {
        // 14 COLOR_BURN (div-by-zero guarded)
        vec3 burned = vec3(1.0) - min(vec3(1.0), (vec3(1.0) - b) / max(s, vec3(0.001)));
        return mix(b, burned, a);
    }
    if (mode == 15) {
        // 15 COLOR_DODGE (div-by-zero guarded)
        vec3 dodged = min(vec3(1.0), b / max(vec3(1.0) - s, vec3(0.001)));
        return mix(b, dodged, a);
    }
    return mix(b, s, a);
}
