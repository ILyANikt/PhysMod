#version 150

uniform vec3 SunDir;
uniform vec3 WorldUp;
uniform vec3 GlowColor;
uniform float Intensity;
uniform float HorizonSpread;
uniform float CoreSharpness;
uniform float BeltStrength;

in vec3 vDir;

out vec4 fragColor;

void main() {
    // vDir, SunDir and WorldUp are all in the SAME baked sky space (base pose matrix applied
    // on the CPU to both the cube corners and these direction uniforms).
    vec3 dir = normalize(vDir);
    float sunLen = length(SunDir);
    vec3 sun = sunLen > 1.0e-5 ? SunDir / sunLen : vec3(0.0, 1.0, 0.0);
    float upLen = length(WorldUp);
    vec3 up = upLen > 1.0e-5 ? WorldUp / upLen : vec3(0.0, 1.0, 0.0);
    float cosA = dot(dir, sun);

    // Tight forward Mie core + wide continuous atmospheric glare around the solar disc.
    // Wide term widened again (exp 2.5 -> 2.2, coeff 0.5 -> 0.45) plus a STRONG smooth inner
    // bloom so the white-hot disc reads blinding-bright against a glowing halo and decays
    // smoothly to ~0 well inside the sky cube — no finite halo sprite, no visible boundary.
    // Zenith g_max = (core 1 + wide 0.45 + bloom 0.25) * Intensity(<=0.62) = 1.054; the C1
    // soft-knee below compresses it to ~0.988 (no plateau, no hard clamp).
    float core = exp((cosA - 1.0) * CoreSharpness);
    float wide = exp((cosA - 1.0) * 2.2) * 0.45;
    // Inner bloom hugging the disc: smooth Gaussian-like falloff (~6.6° e-folding angle),
    // no finite knee. Strengthened (0.10 -> 0.25) so the brightness reads around the enlarged
    // white core; the soft-knee saturates the total smoothly (zenith 1.054 -> 0.988).
    float bloom = exp((cosA - 1.0) * 150.0) * 0.25;

    // Horizon spread: at sunrise/sunset the glow flattens into a band hugging the
    // WORLD horizon (altitude measured against WorldUp, not the camera) and stretching
    // toward the sun's azimuth (guarded horizontal norms).
    float spread = clamp(HorizonSpread, 0.0, 1.0);
    float alt = dot(dir, up);
    float h = exp(-abs(alt) * mix(9.0, 2.2, spread));
    vec3 dirH = dir - up * alt;
    float dirHLen = length(dirH);
    vec3 dirHN = dirHLen > 1.0e-5 ? dirH / dirHLen : vec3(1.0, 0.0, 0.0);
    float sunAlt = dot(sun, up);
    vec3 sunH = sun - up * sunAlt + vec3(1.0e-5, 0.0, 1.0e-5);
    float sunHLen = length(sunH);
    vec3 sunHN = sunHLen > 1.0e-5 ? sunH / sunHLen : vec3(1.0, 0.0, 0.0);
    float az = pow(max(dot(dirHN, sunHN), 0.0), mix(6.0, 1.6, spread));
    float horizonGlow = h * az * spread * 0.8;

    float g = (core + wide + bloom + horizonGlow) * Intensity;
    // Nothing below the world horizon (strictly ascending smoothstep edges)
    g *= smoothstep(-0.16, 0.02, alt + 0.10);

    // M-1 soft-knee saturation (replaces the old hard clamp(g,0,1)).
    // At sunrise/sunset the raw glow peaks at (core 1 + wide 0.45 + bloom 0.25
    // + horizon 0.8) * Intensity 0.64 = 1.60. Hard-clamping that flattened a
    // ~20-25 deg plateau around the low Sun with a visible C0 knee at the g=1
    // contour. Instead: identity up to the knee, then a C1 rational Reinhard
    // shoulder  f(g) = (g - k^2) / (g + 1 - 2k)  = k + (1-k)*u/(1+u),
    // u = (g-k)/(1-k), which asymptotes to 1 and NEVER reaches it -> smooth
    // saturation, no flat plateau, no hard boundary. k = 0.96: zenith g_max
    // 1.054 -> 0.988, low-sun peak 1.60 -> 0.9977, both strictly below 1.
    // f'(k) = 1 matches the identity branch, so there is no derivative jump
    // (no Mach-band ring).
    const float knee = 0.96;
    g = g <= knee ? g : (g - knee * knee) / (g + 1.0 - 2.0 * knee);

    // ------------------------------------------------------------------
    // Belt of Venus + Earth shadow (twilight only, OPPOSITE the Sun).
    // BeltStrength is CPU-gated: peaks just after sunset / before sunrise,
    // zero in full day and deep night. Pinkish antitwilight arch ~10-20 deg
    // above the horizon with a dark blue-gray Earth-shadow band below it.
    // ------------------------------------------------------------------
    float belt = clamp(BeltStrength, 0.0, 1.0);
    float altDeg = degrees(asin(clamp(alt, -1.0, 1.0)));
    vec3 antiSun = -sun;
    float antiAlt = dot(antiSun, up);
    vec3 antiH = antiSun - up * antiAlt;
    float antiHLen = length(antiH);
    vec3 antiHN = antiHLen > 1.0e-5 ? antiH / antiHLen : vec3(1.0, 0.0, 0.0);
    float azAnti = smoothstep(-0.1, 0.85, dot(dirHN, antiHN));
    float aboveHorizon = smoothstep(-0.02, 0.03, alt);

    // Pink arch centered ~15 deg, fading by ~26 deg (ascending smoothstep edges only).
    float beltProfile = smoothstep(6.0, 13.0, altDeg) * (1.0 - smoothstep(17.0, 26.0, altDeg));
    float beltA = belt * azAnti * beltProfile * aboveHorizon * 0.38;
    vec3 beltCol = vec3(0.98, 0.62, 0.55);

    // Dark blue-gray Earth shadow hugging the horizon below the arch.
    float shadowProfile = 1.0 - smoothstep(3.0, 11.0, altDeg);
    float shadowA = belt * azAnti * shadowProfile * aboveHorizon * 0.42;
    vec3 shadowCol = vec3(0.10, 0.14, 0.24);

    // Convex composite: glow, then Earth shadow, then Belt of Venus — each an over-operator
    // mix so the single output (color, alpha) stays a seamless no-clamp-boundary scatter.
    float a1 = g;
    vec3 c1 = GlowColor;
    float a2 = a1 + shadowA * (1.0 - a1);
    vec3 c2 = (c1 * a1 + shadowCol * shadowA * (1.0 - a1)) / max(a2, 1.0e-5);
    float a3 = a2 + beltA * (1.0 - a2);
    vec3 c3 = (c2 * a2 + beltCol * beltA * (1.0 - a2)) / max(a3, 1.0e-5);

    // Output the scatter COLOR with alpha = strength so the CPU-side alpha blend mixes the sky
    // toward it smoothly (no additive channel clamping / hard plateau boundary).
    fragColor = vec4(c3, clamp(a3, 0.0, 1.0));
}