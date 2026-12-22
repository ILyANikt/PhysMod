#version 150

uniform sampler2D Sampler0;
uniform vec4 ColorModulator;

in vec2 vUv;
in vec4 vColor;
in float vFovScale;

out vec4 fragColor;

void main() {
    vec2 d = vUv * 2.0 - 1.0;
    float r2 = dot(d, d);
    if (r2 > 0.96) {
        discard;
    }

    // Optical FOV-compensated Airy PSF: keeps stars razor-sharp pinpoint points of light even under
    // 20x binocular magnification (zero giant blurry discs, zero texture cutoff circle).
    float fov = clamp(vFovScale, 0.045, 1.0);
    float invZoom = 1.0 / fov;
    float r2Scaled = r2 * (invZoom * invZoom * 0.45 + 0.55);

    float edgeWin = 1.0 - smoothstep(0.45, 0.94, r2);
    float core = exp(-r2Scaled * 24.0);
    float halo = 0.20 * exp(-r2Scaled * 5.8) * edgeWin;
    float psf = (core + halo) * edgeWin;
    if (psf <= 0.001) {
        discard;
    }

    // Subtle aperture brightness boost when viewing through magnifying optics
    float apertureGain = mix(1.42, 1.0, fov);
    vec3 rgb = vColor.rgb * ColorModulator.rgb * (psf * apertureGain);
    float alpha = clamp(psf * vColor.a * ColorModulator.a, 0.0, 1.0);
    if (alpha <= 0.001) {
        discard;
    }
    fragColor = vec4(rgb, alpha);
}
