#version 150

// Procedural soft-edged solar photosphere (no texture sprite, NO visible boundary/ring).
// vColor.rgb carries the transmittance tint: PURE MAX WHITE (1,1,1) at zenith, warm red-orange
// ONLY near the horizon; vColor.a carries the atmosphere/weather visibility alpha.
// SkyBackdrop is the POST-glow sky behind the Sun: the CPU mixes the vanilla sky toward the
// astro_sunglow glare color by an upper bound of the glare alpha over the disc footprint (M-1,
// v0.1.50 audit), because the disc composites OVER the already-brightened glare framebuffer.
// The disc is a convex mix backdrop -> white-hot core that is NEVER darker than the VISIBLE sky,
// and BOTH color and alpha converge continuously to the backdrop at the limb, so the disc merges
// seamlessly into the analytic Mie glare (astro_sunglow) with no dark ring, no dip annulus and
// no crisp rim. Center pixel = full white (alpha 1) at zenith regardless of sky.
uniform vec4 ColorModulator;
uniform float LimbU;      // subtle limb WARMTH strength (0..0.15) — a hue shift, NOT a luminance drop
uniform vec3 SkyBackdrop;

in vec2 vUv;
in vec4 vColor;

out vec4 fragColor;

void main() {
    vec2 p = vUv * 2.0 - 1.0;
    float r2 = dot(p, p);
    float r = sqrt(r2);

    // Wide continuous radial merge: full strength inside 62% of the radius, then a smooth C1
    // fade to ZERO across the outer ~38% band. fwidth only adapts the fade width to pixel density
    // (anti-aliasing) — it never creates a crisp 1px rim. Ascending smoothstep edges guaranteed.
    float fw = max(fwidth(r), 1.0e-4);
    float body = 1.0 - smoothstep(0.62 - fw, 1.0 + fw, r);

    // White-hot core: per-channel floored at the sky so no pixel can ever darken the backdrop
    // (kills the old dark limb ring). At zenith tint = (1,1,1) >= sky, so the core stays PURE
    // MAX WHITE; near the horizon the warm tint is preserved (only lifted where it would dip
    // below the sky). Center (body = 1) is exactly `hot`, independent of the sky color.
    vec3 tint = vColor.rgb * ColorModulator.rgb;
    vec3 hot = max(tint, SkyBackdrop);

    // Subtle limb warmth (hue only, <= ~3% channel shift), re-floored so it can never drop below
    // the sky. Replaces the old I(mu) = 1 - u*(1-mu) luminance limb darkening (u = 0.6) that made
    // the whole disc read light-grey and painted a dark rim against the bright daytime sky.
    float warm = clamp(LimbU, 0.0, 0.15) * smoothstep(0.30, 1.0, r);
    hot = max(hot * mix(vec3(1.0), vec3(1.0, 0.90, 0.78), warm), SkyBackdrop);

    // Color AND alpha converge to the sky at the limb:
    //   out = sky*(1-a) + mix(sky,hot,body)*a = sky + (hot-sky)*body*a >= sky  (hot >= sky).
    // Center: body = 1, a = vColor.a -> fully opaque white-hot core (blinding, no grey).
    // Limb:   body -> 0 smoothly -> a -> 0 and rgb -> sky -> continuous merge into the glare.
    vec3 rgb = mix(SkyBackdrop, hot, body);
    float a = vColor.a * ColorModulator.a * body;
    fragColor = vec4(rgb, a);
}