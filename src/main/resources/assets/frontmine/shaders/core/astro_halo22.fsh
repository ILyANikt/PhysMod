#version 150

// Procedural 22° ice-crystal halo ring (cirrostratus refraction) around the Sun or Moon.
// A DISTINCT thin ring — red inner edge at 22°, cool outer fade to ~24°, slightly darker
// sky inside the ring — NOT a soft glow/bloom. vColor.a carries the CPU halo strength
// (cirrostratus proxy * weather * altitude gates). Convex alpha blend, no texture.
uniform vec4 ColorModulator;
uniform vec3 SkyTint;
uniform float TanHalf;

in vec2 vUv;
in vec4 vColor;

out vec4 fragColor;

void main() {
    vec2 p = vUv * 2.0 - 1.0;
    float r = length(p);
    if (r > 1.0) {
        discard;
    }

    // True angular distance from the disc center (quad half-angle = atan(TanHalf) = 24°).
    float ang = degrees(atan(r * TanHalf));

    // Thin ring: sharp-ish red inner edge at 22°, smooth cool fade outward to ~24°.
    float ring = smoothstep(21.55, 22.05, ang) * (1.0 - smoothstep(22.5, 23.9, ang));
    vec3 ringCol = mix(vec3(1.0, 0.55, 0.35), vec3(0.82, 0.88, 1.0), smoothstep(22.0, 23.4, ang));
    float ringA = ring * vColor.a;

    // Ice crystals refract light away from angles < 22°: the sky inside the halo reads
    // slightly darker than outside (convex mix toward a darkened sky tint).
    float inner = 1.0 - smoothstep(20.5, 22.0, ang);
    float innerA = inner * vColor.a * 0.45;
    vec3 innerCol = SkyTint * 0.86;

    // Composite ring over the interior darkening (over-operator, single convex output).
    float a = innerA + ringA * (1.0 - innerA);
    if (a <= 0.002) {
        discard;
    }
    vec3 col = (innerCol * innerA + ringCol * ringA * (1.0 - innerA)) / max(a, 1.0e-5);
    fragColor = vec4(col * ColorModulator.rgb, a * ColorModulator.a);
}