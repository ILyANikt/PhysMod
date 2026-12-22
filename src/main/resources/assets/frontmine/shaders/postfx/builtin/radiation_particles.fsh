#version 150
#include "blend.glsl"

in vec2 vUv;

uniform sampler2D uSceneColor;
uniform sampler2D uWorldDepth;
uniform sampler2D uOverlayTex;
uniform vec2  uScreenSize;
uniform float uTime;
uniform float uStrength;
uniform vec4  uColor;
uniform vec4  uParams;
uniform float uNear;
uniform float uFar;
uniform mat4  uInvProj;
uniform mat4  uViewToWorld;

out vec4 fragColor;

float hash12(vec2 p) {
    vec3 p3 = fract(vec3(p.xyx) * 0.1031);
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.x + p3.y) * p3.z);
}

vec2 hash22(vec2 p) {
    vec3 p3 = fract(vec3(p.xyx) * vec3(0.1031, 0.1030, 0.0973));
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.xx + p3.yz) * p3.zy);
}

float luma709(vec3 c) {
    return dot(c, vec3(0.2126, 0.7152, 0.0722));
}

// 4-bucket exponential phosphor decay weights (1.0 -> 0.58 -> 0.30 -> 0.13 -> 0.0),
// continuously interpolated across sub-tick phase for smooth 60+ FPS retinal persistence.
float bucketDecayWeight(int k, float sub) {
    if (k == 0) {
        return mix(1.00, 0.58, sub);
    }
    if (k == 1) {
        return mix(0.58, 0.30, sub);
    }
    if (k == 2) {
        return mix(0.30, 0.13, sub);
    }
    return mix(0.13, 0.00, sub);
}

// Blinding white-hot core shifting smoothly toward electric cyan-white phosphene afterimage
vec3 phospheneCoreColor(float age, vec3 tintColor) {
    vec3 hotWhite = vec3(1.00, 0.995, 0.98);
    vec3 coolCyan = vec3(0.58, 0.95, 1.00);
    return mix(hotWhite, coolCyan, clamp(age * 0.78, 0.0, 1.0)) * mix(vec3(1.0), tintColor, 0.22);
}

// Vivid electric cyan-white / Cherenkov blue-green bloom halo with cooling retinal persistence
vec3 phospheneHaloColor(float seed, float age, vec3 tintColor) {
    vec3 freshHalo;
    vec3 coolHalo;
    if (seed < 0.58) {
        // Electric Cherenkov cyan-white -> vivid cyan afterimage
        freshHalo = vec3(0.42, 0.94, 1.00);
        coolHalo  = vec3(0.16, 0.76, 0.96);
    } else if (seed < 0.84) {
        // Cherenkov blue-green -> phosphor teal-green afterimage
        freshHalo = vec3(0.34, 1.00, 0.80);
        coolHalo  = vec3(0.16, 0.86, 0.64);
    } else {
        // High-energy ionized blue-violet -> cold electric blue afterimage
        freshHalo = vec3(0.60, 0.78, 1.00);
        coolHalo  = vec3(0.30, 0.56, 0.98);
    }
    return mix(freshHalo, coolHalo, clamp(age, 0.0, 1.0)) * mix(vec3(1.0), tintColor, 0.35);
}

// Scale 1: Sharp Retinal Pinprick Flashes (cell ~14 px)
// Crisp white-hot core (energy 1.6..2.8) + clean Cherenkov bloom halo
vec3 evalPinprickBucket(vec2 fragPx, float tick, float age, float weight, float density, vec3 tintColor) {
    const float cellSize = 14.0;
    vec2 cell = floor(fragPx / cellSize);
    vec2 local = fract(fragPx / cellSize);

    float burst = 0.82 + 0.48 * smoothstep(0.60, 0.96, hash12(vec2(tick, 9.41)));
    float prob = clamp(0.0014 * density * burst, 0.0, 0.033);
    float rnd = hash12(cell + vec2(tick * 13.71, tick * 3.17));
    if (rnd < 1.0 - prob) {
        return vec3(0.0);
    }

    // Keep center inside [0.32, 0.68] so bloom halo (radius 0.295) never clips cell edges
    vec2 center = vec2(0.32) + hash22(cell + vec2(tick * 5.31, 19.73)) * 0.36;
    float d = length(local - center);

    float core = 1.0 - smoothstep(0.022, 0.115, d);
    float midHalo = 1.0 - smoothstep(0.050, 0.205, d);
    float wideHalo = 1.0 - smoothstep(0.085, 0.295, d);

    float energy = mix(1.6, 2.8, hash12(cell + vec2(tick * 2.93, 41.27)));
    float seed = hash12(cell + vec2(7.37, tick * 1.79));
    vec3 coreCol = phospheneCoreColor(age, tintColor);
    vec3 haloCol = phospheneHaloColor(seed, age, tintColor);

    float coreDecay = mix(1.0, 0.55, age);
    return (coreCol * (core * coreDecay) + haloCol * (midHalo * 0.44 + wideHalo * 0.20)) * energy * weight;
}

// Scale 2: Heavy Alpha/Beta Phosphene Blobs (cell ~36 px)
// Bright white-core impact (energy 2.2..3.8) + compact soft bloom aura + violet/green chromatic fringe
vec3 evalPhospheneBlobBucket(vec2 fragPx, float tick, float age, float weight, float density, vec3 tintColor) {
    const float cellSize = 36.0;
    vec2 cell = floor(fragPx / cellSize);
    vec2 local = fract(fragPx / cellSize);

    float burst = 0.80 + 0.50 * smoothstep(0.62, 0.96, hash12(vec2(tick, 23.17)));
    float prob = clamp(0.0017 * density * burst, 0.0, 0.027);
    float rnd = hash12(cell + vec2(tick * 19.13, tick * 4.71));
    if (rnd < 1.0 - prob) {
        return vec3(0.0);
    }

    // Keep center inside [0.34, 0.66] so full 0.335 aura + concentric chromatic ring never clips borders
    vec2 center = vec2(0.34) + hash22(cell + vec2(tick * 8.31, 47.23)) * 0.32;
    float d = length(local - center);
    float sizeVar = mix(0.60, 0.84, hash12(cell + vec2(31.4, tick * 6.13)));
    float ds = d / sizeVar;
    if (ds > 0.338) {
        return vec3(0.0);
    }

    float core = 1.0 - smoothstep(0.022, 0.105, ds);
    float innerAura = 1.0 - smoothstep(0.055, 0.230, ds);
    float outerAura = 1.0 - smoothstep(0.100, 0.335, ds);

    // Concentric phosphene diffraction ring surrounding the white-hot impact core
    float ringDist = abs(ds - 0.175);
    float ring = (1.0 - smoothstep(0.012, 0.060, ringDist)) * (1.0 - smoothstep(0.240, 0.335, ds));

    // Radial chromatic fringe: cyan-white inner core with violet or phosphor-green edge halo
    // All channels reach strict zero by ds = 0.332 (< 0.338 early-out & 0.34 cell margin)
    float fringeR = 1.0 - smoothstep(0.100, 0.312, ds * 0.94);
    float fringeG = 1.0 - smoothstep(0.100, 0.312, ds);
    float fringeB = 1.0 - smoothstep(0.100, 0.312, ds * 1.06);
    float seed = hash12(cell + vec2(13.91, tick * 5.83));
    vec3 edgeTint = seed < 0.52
        ? vec3(0.68, 0.40, 1.00)
        : vec3(0.30, 1.00, 0.66);
    vec3 chromaticEdge = vec3(fringeR, fringeG, fringeB) * edgeTint * mix(vec3(1.0), tintColor, 0.25);

    float energy = mix(2.2, 3.8, hash12(cell + vec2(53.7, tick * 3.41)));
    vec3 coreCol = phospheneCoreColor(age, tintColor);
    vec3 haloCol = phospheneHaloColor(seed, age, tintColor);

    float coreDecay = mix(1.0, 0.50, age);
    vec3 hit = coreCol * (core * coreDecay)
             + haloCol * (innerAura * 0.44 + outerAura * 0.14)
             + chromaticEdge * (0.20 + ring * 0.34);
    return hit * energy * weight;
}

// Scale 3: Razor-Sharp Ionizing Particle Tracks / Streaks (cell ~68 px, 3x3 seamless neighborhood)
// Oblique cosmic-ray / gamma grazing streaks (18..54 px) with tapered ionization tails & bright entry core
vec3 evalIonStreaksBucket(vec2 fragPx, float tick, float age, float weight, float density, float streakAmt, vec3 tintColor) {
    const float cellSize = 68.0;
    vec2 baseCell = floor(fragPx / cellSize);

    float burst = 0.80 + 0.52 * smoothstep(0.60, 0.95, hash12(vec2(tick, 37.83)));
    float prob = clamp(0.0034 * density * streakAmt * burst, 0.0, 0.040);
    vec3 accum = vec3(0.0);

    for (int oy = -1; oy <= 1; ++oy) {
        for (int ox = -1; ox <= 1; ++ox) {
            vec2 nCell = baseCell + vec2(float(ox), float(oy));
            float rnd = hash12(nCell + vec2(tick * 17.31, tick * 7.93));
            if (rnd < 1.0 - prob) {
                continue;
            }

            vec2 midPx = (nCell + vec2(0.18) + hash22(nCell + vec2(tick * 4.13, 31.47)) * 0.64) * cellSize;
            float ang = hash12(nCell + vec2(tick * 11.73, 53.19)) * 6.2831853;
            float trackLen = mix(18.0, 54.0, hash12(nCell + vec2(tick * 6.71, 79.33)));
            vec2 dir = vec2(cos(ang), sin(ang));
            vec2 p0 = midPx - dir * (0.5 * trackLen); // bright entry impact core
            vec2 p1 = midPx + dir * (0.5 * trackLen); // tapered glowing ionization tail

            vec2 pa = fragPx - p0;
            vec2 ba = p1 - p0;
            float baDot = max(dot(ba, ba), 1.0e-4);
            float t = clamp(dot(pa, ba) / baDot, 0.0, 1.0);
            float dPx = length(pa - ba * t);
            if (dPx > 10.5) {
                continue;
            }

            float seed = hash12(nCell + vec2(61.93, tick * 2.31));
            float taper = pow(max(1.0 - t, 0.0), 1.35);
            float ionBeads = 0.84 + 0.16 * sin(t * 22.0 + seed * 39.0);

            // Razor-sharp core width tapers from entry core down to fine ionizing tail
            float coreW = mix(1.40, 0.55, t);
            float lineCore = (1.0 - smoothstep(0.25, coreW, dPx)) * (0.20 + 0.80 * taper) * ionBeads;

            // Glowing Cherenkov ionization sheath along the particle track
            float glowW = mix(6.4, 2.2, t);
            float lineGlow = (1.0 - smoothstep(0.75, glowW, dPx)) * taper;

            // Entry impact spark at p0
            float dEntry = length(fragPx - p0);
            float entryCore = 1.0 - smoothstep(0.60, 2.80, dEntry);
            float entryHalo = 1.0 - smoothstep(1.20, 8.80, dEntry);

            float energy = mix(2.0, 3.6, hash12(nCell + vec2(23.17, tick * 3.73)));
            vec3 coreCol = phospheneCoreColor(age, tintColor);
            vec3 haloCol = phospheneHaloColor(seed, age, tintColor);

            float coreDecay = mix(1.0, 0.48, age);
            vec3 trackHit = coreCol * ((lineCore + entryCore * 0.95) * coreDecay)
                          + haloCol * (lineGlow * 0.38 + entryHalo * 0.30);
            accum += trackHit * energy * weight;
        }
    }
    return accum;
}

// Localized Retinal Flash / Scintillation Spike
// Rare sharp glare burst that momentarily flashes a localized region of the eye/lens
vec3 evalRetinalGlareBucket(vec2 uv, vec2 aspect, float tick, float age, float weight, float density, float streakAmt, vec3 tintColor) {
    float prob = clamp(0.064 * streakAmt * (0.45 + 0.55 * density), 0.0, 0.21);
    float rnd = hash12(vec2(tick * 29.17, tick * 5.73 + 11.3));
    if (rnd < 1.0 - prob) {
        return vec3(0.0);
    }

    vec2 centerUv = vec2(0.10) + hash22(vec2(tick * 7.19, 83.41)) * 0.80;
    vec2 dv = (uv - centerUv) * aspect;
    float r = length(dv);
    float sizeScale = mix(0.65, 1.05, hash12(vec2(tick * 3.89, 17.61)));
    if (r > 0.26 * sizeScale) {
        return vec3(0.0);
    }

    // Crisp retinal impact center + soft localized glare wash
    float flashCore = 1.0 - smoothstep(0.004, 0.028 * sizeScale, r);
    float washLinear = 1.0 - smoothstep(0.012, 0.220 * sizeScale, r);
    float flashWash = washLinear * washLinear;

    // Subtle rotated optical diffraction starburst rays
    float rot = hash12(vec2(41.2, tick * 13.3)) * 3.1415926;
    float cR = cos(rot);
    float sR = sin(rot);
    vec2 rv = vec2(dv.x * cR - dv.y * sR, dv.x * sR + dv.y * cR);
    float rayA = (1.0 - smoothstep(0.002, 0.015 * sizeScale, abs(rv.y)))
               * (1.0 - smoothstep(0.008, 0.125 * sizeScale, abs(rv.x)));
    float rayB = (1.0 - smoothstep(0.002, 0.015 * sizeScale, abs(rv.x)))
               * (1.0 - smoothstep(0.008, 0.100 * sizeScale, abs(rv.y)));
    float starburst = (rayA + rayB) * 0.42;

    // Continuous snappy onset spike on impact transitioning smoothly into cyan retinal afterimage
    float onsetSpike = 0.30 + 0.78 * exp(-age * 9.0);
    float seed = hash12(vec2(tick * 19.7, 67.3));
    vec3 coreCol = phospheneCoreColor(age, tintColor);
    vec3 haloCol = phospheneHaloColor(seed, age, tintColor);

    float energy = mix(1.3, 2.3, hash12(vec2(91.7, tick * 2.13)));
    return (coreCol * (flashCore * 0.95 + starburst * 0.55) * onsetSpike
          + haloCol * (flashWash * 0.32 + starburst * 0.22)) * energy * weight;
}

void main() {
    float strength = clamp(uStrength, 0.0, 1.0);
    vec3 orig = texture(uSceneColor, vUv).rgb;
    if (strength <= 0.0005) {
        fragColor = vec4(orig, 1.0);
        return;
    }

    float particleDensity = clamp(abs(uParams.x) > 1.0e-4 ? uParams.x : 1.15, 0.0, 3.0);
    float flashRate       = clamp(abs(uParams.y) > 1.0e-4 ? uParams.y : 1.15, 0.1, 4.0);
    float streakAmt       = clamp(abs(uParams.z) > 1.0e-4 ? uParams.z : 1.10, 0.0, 3.0);
    float staticGrain     = clamp(abs(uParams.w) > 1.0e-4 ? uParams.w : 0.14, 0.0, 2.0);

    vec2 res = max(uScreenSize, vec2(1.0));
    vec2 aspect = vec2(res.x / res.y, 1.0);
    // Scale pixel coordinates relative to 1080p so ionizing strikes stay crisp on 720p..4K displays
    float pxScale = clamp(res.y / 1080.0, 0.6, 2.4);
    vec2 fragPx = gl_FragCoord.xy / pxScale;

    // 1. Clean atmospheric visibility: light clinical desaturation so bright particle strikes pop violently
    float luma = luma709(orig);
    vec3 col = mix(orig, vec3(luma), 0.08 * strength);
    vec3 subtleTint = vec3(0.97, 1.01, 0.99) * mix(vec3(1.0), uColor.rgb, 0.18);
    col *= mix(vec3(1.0), subtleTint, 0.25 * strength);

    // Subtle peripheral framing applied to scene before retinal particle hits
    vec2 cc = vUv - vec2(0.5);
    float vig = 1.0 - smoothstep(0.50, 1.10, length(cc * vec2(1.30, 1.12)));
    col *= mix(0.90, 1.0, vig);

    // 2. Very subtle background film grain (uParams.w, default 0.14) so scene remains crisp, not muddy noise
    float grainTick = floor(uTime * 24.0 * flashRate);
    float grainBurst = 0.80 + 0.35 * smoothstep(0.65, 0.98, hash12(vec2(grainTick, 9.41)));
    float ign = postfxIgn(gl_FragCoord.xy + vec2(fract(uTime * 43.1) * 419.0, fract(uTime * 27.7) * 307.0)) - 0.5;
    col += vec3(ign * 0.05 * staticGrain * grainBurst);

    // 3. Accumulate high-energy ionizing particle strikes across 4 exponential retinal persistence buckets
    vec3 hits = vec3(0.0);

    // Scale 1: Sharp Retinal Pinprick Flashes (~14 Hz)
    float pinPhase = uTime * 14.0 * flashRate;
    float pinTick = floor(pinPhase);
    float pinSub = fract(pinPhase);
    for (int k = 0; k < 4; ++k) {
        float w = bucketDecayWeight(k, pinSub);
        float age = clamp((float(k) + pinSub) * 0.25, 0.0, 1.0);
        hits += evalPinprickBucket(fragPx, pinTick - float(k), age, w, particleDensity, uColor.rgb);
    }

    // Scale 2: Heavy Alpha/Beta Phosphene Blobs (~9.5 Hz)
    float blobPhase = uTime * 9.5 * flashRate;
    float blobTick = floor(blobPhase);
    float blobSub = fract(blobPhase);
    for (int k = 0; k < 4; ++k) {
        float w = bucketDecayWeight(k, blobSub);
        float age = clamp((float(k) + blobSub) * 0.25, 0.0, 1.0);
        hits += evalPhospheneBlobBucket(fragPx, blobTick - float(k), age, w, particleDensity, uColor.rgb);
    }

    // Scale 3: Razor-Sharp Ionizing Particle Tracks / Streaks & Localized Retinal Glare Bursts
    if (streakAmt > 0.001) {
        float streakPhase = uTime * 12.0 * flashRate;
        float streakTick = floor(streakPhase);
        float streakSub = fract(streakPhase);
        for (int k = 0; k < 4; ++k) {
            float w = bucketDecayWeight(k, streakSub);
            float age = clamp((float(k) + streakSub) * 0.25, 0.0, 1.0);
            hits += evalIonStreaksBucket(fragPx, streakTick - float(k), age, w, particleDensity, streakAmt, uColor.rgb);
        }

        float glarePhase = uTime * 4.2 * flashRate;
        float glareTick = floor(glarePhase);
        float glareSub = fract(glarePhase);
        for (int k = 0; k < 4; ++k) {
            float w = bucketDecayWeight(k, glareSub);
            float age = clamp((float(k) + glareSub) * 0.25, 0.0, 1.0);
            hits += evalRetinalGlareBucket(vUv, aspect, glareTick - float(k), age, w, particleDensity, streakAmt, uColor.rgb);
        }
    }

    // 4. HDR ionizing hit compositing + crisp shoulder rolloff
    // Preserves crisp clean scene outside hits while letting sharp particle strikes stand out
    // cleanly without flooding or strobing the entire viewport.
    vec3 hdr = max(col, vec3(0.0)) + hits * (0.82 + 0.25 * (1.0 - luma));
    vec3 shoulder = vec3(1.0) - exp(-hdr * 1.45);
    vec3 clampedHdr = clamp(hdr, 0.0, 1.0);
    float hitPeak = max(hits.r, max(hits.g, hits.b));
    float hitBlend = smoothstep(0.02, 0.45, hitPeak);
    col = mix(clampedHdr, mix(shoulder, clampedHdr, 0.35), hitBlend);

    vec3 finalCol = mix(orig, clamp(col, 0.0, 1.0), strength);
    fragColor = vec4(finalCol, 1.0);
}
