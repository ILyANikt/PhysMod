#version 150

uniform sampler2D Sampler0;
uniform sampler2D Sampler1;
uniform vec4 ColorModulator;
uniform vec3 PhaseLightDir;
uniform float Earthshine;
uniform vec3 SkyBackdrop;
uniform float MoonVisibility;
uniform float DaylightFactor;

in vec2 vUv;
in vec4 vColor;

out vec4 fragColor;

void main() {
    vec2 p = vUv * 2.0 - 1.0;
    float r2 = dot(p, p);
    if (r2 > 1.0) {
        discard;
    }

    float r = sqrt(r2);
    float edgeAlpha = 1.0 - smoothstep(0.972, 1.0, r);
    float z = sqrt(max(0.0, 1.0 - r2));
    vec3 N = vec3(p.x, -p.y, z);

    // Map visible nearside hemisphere onto NASA LRO/LOLA equirectangular (0 deg centered at u = 0.5)
    float lon = atan(N.x, max(N.z, 1.0e-5));
    float lat = asin(clamp(N.y, -1.0, 1.0));
    vec2 eqUv = vec2(
        fract(0.5 + lon / 6.28318530718),
        clamp(0.5 - lat / 3.14159265359, 0.001, 0.999)
    );

    vec3 albedo = textureLod(Sampler0, eqUv, 0.0).rgb;
    vec3 nMap = textureLod(Sampler1, eqUv, 0.0).rgb * 2.0 - 1.0;

    // Spherical tangent frame (T = East, B = North, N = Outward normal)
    vec2 horiz = vec2(N.z, -N.x);
    float hLen = length(horiz);
    vec3 T = hLen > 1.0e-4 ? vec3(horiz.x / hLen, 0.0, horiz.y / hLen) : vec3(1.0, 0.0, 0.0);
    vec3 B = normalize(cross(N, T));
    vec3 craterN = normalize(T * (nMap.x * 1.15) + B * (nMap.y * 1.15) + N * max(0.1, nMap.z));

    vec3 L = length(PhaseLightDir) > 1.0e-5 ? normalize(PhaseLightDir) : vec3(0.0, 0.0, 1.0);
    float ndlMacro = dot(N, L);
    float ndlCrater = max(dot(craterN, L), 0.0);
    float macroShadow = smoothstep(-0.08, 0.10, ndlMacro);

    // Dusty lunar regolith reflectance (Lommel-Seeliger + Lambertian blend)
    float lommel = (ndlCrater * 1.55) / (ndlCrater + max(N.z, 0.22));
    float sunlit = mix(ndlCrater, lommel, 0.55) * macroShadow;

    // Subtle cool blue-gray Earthshine across the unlit limb (fades out in daytime)
    float dayFac = clamp(DaylightFactor, 0.0, 1.0);
    vec3 moonTint = mix(vec3(1.04, 1.01, 0.96), vec3(0.95, 0.98, 1.03), dayFac);
    vec3 earthshineRgb = albedo * vec3(0.76, 0.86, 1.05) * Earthshine * (1.0 - dayFac) * (0.55 + 0.45 * N.z);
    vec3 lunarLit = albedo * moonTint * (sunlit * 1.32) + earthshineRgb;

    // Night (DaylightFactor == 0): opaque disc over SkyBackdrop so stars & Milky Way never shine through the dark limb.
    // Daytime (DaylightFactor > 0): dark unlit side becomes transparent so the sunlit silvery crescent/gibbous
    // floats cleanly inside the blue daytime sky.
    vec3 rgb = clamp(SkyBackdrop + lunarLit * MoonVisibility, 0.0, 1.0) * vColor.rgb * ColorModulator.rgb;
    float dayAlpha = edgeAlpha * clamp(sunlit * 1.45, 0.0, 1.0);
    float alpha = mix(edgeAlpha, dayAlpha, dayFac) * vColor.a * ColorModulator.a;
    if (alpha <= 0.001) {
        discard;
    }
    fragColor = vec4(rgb, alpha);
}
