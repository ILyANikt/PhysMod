#version 150

uniform sampler2D Sampler0;
uniform vec4 ColorModulator;
uniform float FlipV;
uniform float SkyTintEnable;
uniform vec3 SkyZenith;
uniform vec3 SkyHorizon;

in vec3 vDir;
in vec4 vColor;

out vec4 fragColor;

void main() {
    vec3 d = normalize(vDir);
    // Pole-safe azimuth avoiding GLSL atan(0.0, 0.0) undefined behavior at exact zenith/nadir
    float sx = (abs(d.x) < 1.0e-6 && abs(d.z) < 1.0e-6) ? 1.0e-6 : d.x;
    float u = fract(atan(d.z, sx) / 6.28318530718 + 0.5);
    // Built-in ResourceLocation PNGs have v=0 at zenith (+Y); FBOs & custom PNGs have v=1 at zenith (+Y)
    float vTopDown = clamp(0.5 - asin(clamp(d.y, -1.0, 1.0)) / 3.14159265359, 0.001, 0.999);
    float v = mix(vTopDown, 1.0 - vTopDown, FlipV);

    // Explicit LOD 0 prevents any 1px mip-derivative seam across the atan2 wrap meridian (-X)
    vec4 texSample = textureLod(Sampler0, vec2(u, v), 0.0);
    vec3 rgb = texSample.rgb;

    if (SkyTintEnable > 0.5) {
        float up = smoothstep(0.0, 0.72, max(d.y, 0.0));
        vec3 grad = mix(SkyHorizon, SkyZenith, up);
        grad = mix(SkyHorizon * 0.25, grad, smoothstep(-0.25, 0.0, d.y));
        rgb = mix(rgb, rgb * grad * 1.45, 0.45);
    }

    vec4 outColor = vec4(rgb, texSample.a) * vColor * ColorModulator;
    if (outColor.a <= 0.001) {
        discard;
    }
    fragColor = outColor;
}
