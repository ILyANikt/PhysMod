#version 150

uniform sampler2D Sampler0;
uniform vec4 ColorModulator;

in vec2 vUv;
in vec4 vColor;

out vec4 fragColor;

// Resolution-independent dust filaments: procedural fbm detail layered over the baked
// diffuse map so the Milky Way stays crisp under 20x binocular/telescope zoom.

float mwHash(vec2 p) {
    vec3 p3 = fract(vec3(p.xyx) * 0.1031);
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.x + p3.y) * p3.z);
}

float mwValueNoise(vec2 p) {
    vec2 i = floor(p);
    vec2 f = fract(p);
    vec2 u = f * f * (3.0 - 2.0 * f);
    float a = mwHash(i);
    float b = mwHash(i + vec2(1.0, 0.0));
    float c = mwHash(i + vec2(0.0, 1.0));
    float d = mwHash(i + vec2(1.0, 1.0));
    return mix(mix(a, b, u.x), mix(c, d, u.x), u.y);
}

float mwFbm(vec2 p) {
    float v = 0.0;
    float amp = 0.5;
    for (int i = 0; i < 4; i++) {
        v += amp * mwValueNoise(p);
        p = p * 2.03 + vec2(17.13, 9.27);
        amp *= 0.5;
    }
    return v;
}

void main() {
    vec4 tex = texture(Sampler0, vUv);
    vec3 mw = tex.rgb;
    float lum = dot(mw, vec3(0.299, 0.587, 0.114));

    float d1 = mwFbm(vUv * vec2(220.0, 110.0));
    float d2 = mwFbm(vUv * vec2(560.0, 280.0) + 7.31);
    float detail = mix(1.0, 0.62 + 0.75 * d1, 0.55) * mix(1.0, 0.75 + 0.5 * d2, 0.35);

    // Only modulate where the band actually has light (strictly ascending smoothstep edges)
    float mask = smoothstep(0.015, 0.22, lum);
    mw *= mix(1.0, detail, mask);
    // Subtle dark-lane sharpening along the great rift
    mw *= 1.0 + 0.18 * (d1 - 0.5) * mask;

    // Preserve the source texture alpha so the additive SRC_ALPHA,ONE pipeline
    // (shaderColor = mwAlpha) behaves exactly like the vanilla position_tex_color fallback.
    fragColor = vec4(mw, tex.a) * vColor * ColorModulator;
}