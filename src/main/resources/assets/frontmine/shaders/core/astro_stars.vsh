#version 150

in vec3 Position;
in vec2 UV0;
in vec4 Color;

uniform mat4 ModelViewMat;
uniform mat4 ProjMat;
uniform float Time;
uniform float TwinkleStrength;
uniform vec3 CelestialUp;

out vec2 vUv;
out vec4 vColor;
out float vFovScale;

float starHash(vec2 p) {
    vec3 p3 = fract(vec3(p.xyx) * 0.1031);
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.x + p3.y) * p3.z);
}

void main() {
    // Each star quad encodes a coherent integer cell ID in floor(UV0) and local PSF UV in [0.02..0.98],
    // guaranteeing all 4 corners of a star share identical scintillation phase & frequency.
    vec2 starCell = floor(UV0);
    vUv = UV0 - starCell;

    float h1 = starHash(starCell + vec2(1.0, 3.0));
    float h2 = starHash(starCell + vec2(17.0, 29.0));
    float h3 = starHash(starCell + vec2(53.0, 71.0));

    // True altitude above observer horizon in celestial J2000 coordinates
    vec3 celDir = normalize(Position);
    vec3 upDir = length(CelestialUp) > 1.0e-5 ? normalize(CelestialUp) : vec3(0.0, 1.0, 0.0);
    float sinAlt = dot(celDir, upDir);

    // Stronger scintillation & chromatic dispersion near the horizon (thick turbulent airmass)
    float horizonBoost = 1.0 - smoothstep(0.02, 0.45, max(sinAlt, 0.0));
    float horizonFade = smoothstep(-0.04, 0.08, sinAlt);

    float f1 = 1.1 + h1 * 1.9;
    float f2 = 2.3 + h2 * 3.1;
    float p1 = h3 * 6.2831853;
    float p2 = (h1 * 0.7 + h2 * 1.3) * 6.2831853;

    float scin = 0.62 * sin(Time * f1 + p1) + 0.38 * sin(Time * f2 + p2);
    float tw = clamp(TwinkleStrength, 0.0, 1.5);
    float amp = tw * (0.05 + 0.13 * horizonBoost);
    float twinkleMul = clamp(1.0 + amp * scin, 0.80, 1.22);

    // Subtle red/blue atmospheric chromatic twinkle shimmer near the horizon
    float chromWave = sin(Time * (f2 * 1.15 + 1.3) + p1 * 1.7 + 1.2);
    float chromAmt = tw * horizonBoost * 0.14;
    vec3 chromShift = vec3(
        1.0 + chromAmt * chromWave,
        1.0 - 0.12 * chromAmt * abs(chromWave),
        1.0 - chromAmt * chromWave
    );

    vColor = vec4(Color.rgb * chromShift * (twinkleMul * horizonFade), Color.a);
    // ProjMat[1][1] = 1 / tan(fovY / 2). At 70 deg FOV tan(35 deg) = 0.7002; at 20x zoom drops to ~0.044.
    vFovScale = clamp((1.0 / max(ProjMat[1][1], 0.12)) / 0.7002, 0.04, 1.15);
    gl_Position = ProjMat * ModelViewMat * vec4(Position, 1.0);
}
