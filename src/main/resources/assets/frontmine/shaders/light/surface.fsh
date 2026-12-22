#version 150
#include "common.glsl"

// FrontMine Custom Lights: surface lighting pass (derived from cotiipriv/customlights, CC0-1.0).
// One draw per light, clipped by scissor rect. Output rgb = arriving light, a = darkening.

uniform vec2 TargetSize;

out vec4 fragColor;

void main() {
    vec2 uv = gl_FragCoord.xy / TargetSize;
    bool hand;
    bool sky;
    vec3 view = scenePosition(uv, hand, sky);
    if (sky) {
        discard;
    }
    vec3 world = toWorld(view, hand);
    // Cheap sphere test first: most pixels of the light's screen box are nowhere near it
    vec3 fromBound = world - LightBound.xyz;
    if (dot(fromBound, fromBound) > LightBound.w * LightBound.w) {
        discard;
    }
    // Optional MC grid snap: quantizes surface evaluation onto a crisp 0.5-block voxel grid
    // while keeping full brightness, volumetric atmosphere, and luminosity intact.
    vec3 evalWorld = world;
    vec3 normal = vec3(0.0);
    bool hasNormal = false;
    if (VanillaGrid == 1 && !hand) {
        normal = sceneNormal(uv);
        hasNormal = true;
        vec3 nudged = world + CameraFrac - normal * 0.02;
        evalWorld = (floor(nudged * 2.0) + 0.5) * 0.5 - CameraFrac;
    }
    vec3 q = sweptShape(evalWorld - LightPos.xyz);
    int shape = shapeId();

    vec3 toLightQ;
    float lit;
    float inside = 0.0;
    if (shape == FLASHLIGHT || shape == SIREN) {
        lit = shape == FLASHLIGHT ? flashlightLight(q) : sirenLight(q);
        toLightQ = dot(q, q) > 1.0e-12 ? -normalize(q) : vec3(0.0, 1.0, 0.0);
    } else {
        float edge = shapeDistance(q, toLightQ);
        lit = coverageAt(q, edge) * interiorShade(q);
        // Fully inside the shape, then easing out over the blur (a hard switch would draw a rim)
        inside = 1.0 - smoothstep(0.0, max(blurDistance() * 0.6, 0.08), edge);
    }
    if (lit <= 0.001) {
        discard;
    }

    if (!hasNormal) {
        normal = sceneNormal(uv);
    }
    vec3 toLight = normalize(vectorToWorld(toLightQ));
    float facing = dot(normal, toLight);
    if (Occluded == 1) {
        // Back-facing solid surfaces turned completely away from a shadowed light never bleed light through walls
        vec3 toOrigin = LightPos.xyz - world;
        if (facing < -0.15 && dot(normal, toOrigin) < -0.1 * length(toOrigin)) {
            discard;
        }
        // Adaptive normal bias: tight sub-pixel bias for exact 1/16-block Dual-AABB shadows so
        // thin walls/fences/chests never get pushed across 1px gaps; larger bias for coarse grids.
        float bias = HasFineOccupancy == 1
                ? max(0.035, length(world) * 0.0022)
                : max(0.09, length(world) * 0.0045);
        vec3 biasedWorld = world + normal * bias;
        float vis = blockVisibility(biasedWorld, LightPos.xyz, uOccStepBudget > 0 ? uOccStepBudget : 128);
        // Layer 2: short-range screen-space contact shadow for entities, 3D props, and sub-voxel details
        if (uSkipContactShadow == 0 && vis > 0.01 && !hand && facing > 0.08 && -view.z < 48.0) {
            vis *= contactShadow(world, normal, LightPos.xyz, uv, gl_FragCoord.xy, TargetSize);
        }
        // Hybrid SSRS fallback: when a large light reaches beyond the 3D occupancy grid (>24 blocks),
        // screen-space depth raymarching extends shadows across the rest of the visible scene.
        if (vis > 0.01 && !hand && outsideOccupancyGrid(biasedWorld)) {
            vis *= screenSpaceShadow(biasedWorld, LightPos.xyz, gl_FragCoord.xy);
        }
        lit *= vis;
        if (lit <= 0.001) {
            discard;
        }
    }
    float diffuse;
    if (shape == FLASHLIGHT) {
        // A real beam: faces turned away get almost nothing
        diffuse = clamp(facing * 0.85 + 0.15, 0.0, 1.0);
    } else {
        // Wrapped diffuse: faces turned away still catch a little, which suits blocky shapes; inside the shape
        // everything is mostly lit
        diffuse = clamp(facing * 0.6 + 0.4, 0.0, 1.0);
        diffuse = mix(diffuse, 1.0, inside * 0.55);
    }

    // Luminosity: crisp, sharp surface-only emissive boost (no quarter-res air fog) so dark blocks burn bright & white at the core
    vec3 color = LightColor.rgb;
    float boost = 1.0;
    float emissive = 0.0;
    if (Luminosity > 0.0) {
        float reach = max(lightRadius(), 0.001) * (0.45 + 0.16 * Luminosity) + blurDistance() * 0.25;
        float core = 1.0 - smoothstep(reach * 0.55, reach, length(q));
        boost = 1.0 + Luminosity * 2.2 * core;
        emissive = Luminosity * (0.9 + 1.8 * core);
        if (Luminosity > 2.0) {
            float colorPeak = max(max(color.r, max(color.g, color.b)), 1.0);
            color = mix(color, vec3(colorPeak), clamp((Luminosity - 2.0) * 0.28, 0.0, 1.0) * core);
        }
    }
    vec3 added = color * (lit * (diffuse * boost + emissive) * max(LightColor.w, 0.0));
    fragColor = vec4(added, darkening(min(lit, 1.0)));
}
