#version 150

// FrontMine Phase 9: Equirectangular Custom Skybox + 6 Procedural GLSL Skyboxes
// (City Night, City Post-Apoc, City Day Smog, Underground Complex, Deep Cave, Dynamic Sky)
// + Moving Sun & Moon synced to Minecraft time of day.
// Strictly OpenGL 3.2 Core / GLSL #version 150, zero inverted smoothstep(lo, hi, x).

in vec2 vUv;

uniform sampler2D uSkyboxTex;
uniform sampler2D uWorldDepth;
uniform int   uBakeEquirect;   // 1 = bake 360-deg equirectangular FBO texture directly from vUv
uniform int   uMaskSkyByDepth; // 0 = direct draw, 1 = post-level sky-only composite
uniform int   uHasSkybox;
uniform int   uProceduralMode; // 0=none, 1=city_night, 2=city_postapoc, 3=city_day_smog, 4=underground_complex, 5=deep_cave, 6=dynamic_sky
uniform int   uHasSkyTint;
uniform int   uShowCelestials; // 1 = draw moving sun & moon synced to Minecraft time
uniform vec3  uZenithColor;
uniform vec3  uHorizonColor;
uniform vec3  uSkyboxTint;
uniform float uOpacity;
uniform float uRotRad;
uniform float uTime;
uniform vec3  uSunDir;         // normalized world-space direction toward sun (moon = -uSunDir)
uniform mat4  uInvProj;
uniform mat4  uViewToWorld;

out vec4 fragColor;

// W1: Pole-safe azimuth avoiding GLSL atan(0.0, 0.0) undefined behavior at zenith/nadir
float safeAz(vec3 d) {
    float sx = (abs(d.x) < 1.0e-6 && abs(d.z) < 1.0e-6) ? 1.0e-6 : d.x;
    return fract(atan(d.z, sx) / 6.28318530718 + 0.5);
}

float hash12(vec2 p) {
    vec3 p3 = fract(vec3(p.xyx) * 0.1031);
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.x + p3.y) * p3.z);
}

float hash13(vec3 p3) {
    p3 = fract(p3 * 0.1031);
    p3 += dot(p3, p3.zyx + 31.32);
    return fract((p3.x + p3.y) * p3.z);
}

float vNoise2(vec2 p) {
    vec2 i = floor(p);
    vec2 f = fract(p);
    vec2 u = f * f * (3.0 - 2.0 * f);
    return mix(
        mix(hash12(i + vec2(0.0, 0.0)), hash12(i + vec2(1.0, 0.0)), u.x),
        mix(hash12(i + vec2(0.0, 1.0)), hash12(i + vec2(1.0, 1.0)), u.x),
        u.y
    );
}

float fbm2(vec2 p) {
    float v = 0.0;
    float a = 0.5;
    for (int i = 0; i < 4; i++) {
        v += a * vNoise2(p);
        p = p * 2.03 + vec2(17.1, 31.7);
        a *= 0.5;
    }
    return v;
}

float starField(vec3 dir, float density, float twinkleTime) {
    vec3 cell = floor(dir * density);
    vec3 f = fract(dir * density) - vec3(0.5);
    float r = hash13(cell);
    if (r < 0.965) {
        return 0.0;
    }
    vec3 jitter = vec3(hash13(cell + 11.3), hash13(cell + 27.1), hash13(cell + 53.7)) - vec3(0.5);
    float d = length(f - jitter * 0.55);
    float core = 1.0 - smoothstep(0.02, 0.16, d);
    float twinkle = 0.65 + 0.35 * sin(twinkleTime * (1.8 + r * 4.5) + r * 62.83);
    return core * twinkle * smoothstep(0.965, 1.0, r);
}

// Moving sun & moon disc + atmospheric halo
vec3 applyCelestials(vec3 skyCol, vec3 dir) {
    vec3 sunD = normalize(uSunDir);
    vec3 moonD = -sunD;

    // Sun disc + Mie glow (visible above horizon)
    float sDot = dot(dir, sunD);
    float sunVis = smoothstep(-0.14, 0.08, sunD.y);
    float sunDisc = smoothstep(0.9965, 0.9985, sDot) * sunVis;
    float sunGlow = (pow(max(sDot, 0.0), 16.0) * 0.65 + pow(max(sDot, 0.0), 4.0) * 0.22) * sunVis;
    vec3 sunWarm = mix(vec3(1.0, 0.44, 0.16), vec3(1.0, 0.96, 0.86), smoothstep(-0.02, 0.32, sunD.y));
    skyCol += sunWarm * (sunGlow + sunDisc * 1.8);

    // Moon disc with subtle craters + cool silver halo (visible when moon above horizon)
    float mDot = dot(dir, moonD);
    float moonVis = smoothstep(-0.12, 0.10, moonD.y);
    float moonDisc = smoothstep(0.9970, 0.9987, mDot) * moonVis;
    float moonGlow = pow(max(mDot, 0.0), 28.0) * 0.34 * moonVis;
    float crater = fbm2(dir.xz * 48.0 + dir.y * 32.0);
    vec3 moonCol = vec3(0.86, 0.92, 1.0) * (0.82 + 0.28 * crater);
    skyCol = mix(skyCol, moonCol, clamp(moonDisc, 0.0, 1.0));
    skyCol += vec3(0.55, 0.70, 0.96) * moonGlow;
    return skyCol;
}

// 1. procedural:city_night — 360-deg layered megacity skyline + lit windows + urban glow + drifting clouds
vec3 renderCityNight(vec3 dir) {
    float az = safeAz(dir);
    float y = dir.y;

    // Deep night zenith warming into luminous urban light pollution above horizon
    float horGlow = 1.0 - smoothstep(0.0, 0.56, max(y, 0.0));
    vec3 sky = mix(vec3(0.030, 0.045, 0.110), vec3(0.32, 0.20, 0.34), horGlow * horGlow);
    sky += vec3(0.20, 0.12, 0.08) * (1.0 - smoothstep(0.0, 0.28, max(y, 0.0))) * 0.55;

    // Drifting high clouds backlit from below by city glow
    if (y > 0.02) {
        vec2 cUv = dir.xz / (y + 0.28) * 1.15 + vec2(uTime * 0.012, uTime * 0.005);
        float c = fbm2(cUv);
        float cMask = smoothstep(0.38, 0.76, c) * smoothstep(0.02, 0.22, y);
        vec3 cloudCol = mix(vec3(0.11, 0.13, 0.21), vec3(0.40, 0.27, 0.36), horGlow);
        sky = mix(sky, cloudCol, cMask * 0.68);
    }

    // Crisp twinkling stars above the city glow
    float stars = starField(dir, 140.0, uTime) * smoothstep(0.16, 0.55, y);
    sky += vec3(0.86, 0.92, 1.0) * stars * 1.05;

    // 2 parallax layers of tall 360-deg skyscrapers clearly rising above terrain & horizon fog
    vec3 col = sky;
    for (int layer = 0; layer < 2; layer++) {
        float freq = (layer == 0) ? 56.0 : 38.0;
        float xCoord = az * freq + float(layer) * 13.7;
        float bId = floor(xCoord);
        float bFx = fract(xCoord);
        float r1 = hash12(vec2(bId, float(layer) * 7.3 + 1.1));
        float r2 = hash12(vec2(bId, float(layer) * 19.7 + 4.9));
        // Towers rise boldly to y = 0.14..0.42 (back) and 0.08..0.28 (front)
        float maxH = (layer == 0) ? (0.14 + r1 * r1 * 0.28) : (0.08 + r1 * r1 * 0.20);
        float gap = step(0.07, bFx) * step(bFx, 0.93);
        if (y < maxH && y > -0.25 && gap > 0.5) {
            vec3 bldgBase = (layer == 0) ? vec3(0.055, 0.062, 0.098) : vec3(0.026, 0.030, 0.048);
            // Subtle rim highlight along top of tower from city glow
            float roofRim = smoothstep(maxH - 0.016, maxH, y) * 0.10;
            // Lit office window grid
            float wx = floor(bFx * 6.0);
            float wy = floor((y + 0.25) * (layer == 0 ? 115.0 : 145.0));
            float wCell = step(0.20, fract(bFx * 6.0)) * step(fract(bFx * 6.0), 0.80)
                        * step(0.24, fract((y + 0.25) * (layer == 0 ? 115.0 : 145.0)));
            float wLit = step(0.54, hash12(vec2(bId * 11.0 + wx, wy + float(layer) * 31.0)));
            vec3 wCol = mix(vec3(1.0, 0.80, 0.44), vec3(0.52, 0.88, 1.0), step(0.72, r2));
            float winFade = smoothstep(-0.04, 0.04, y) * (1.0 - smoothstep(maxH - 0.014, maxH, y));
            vec3 bldg = bldgBase + vec3(0.16, 0.12, 0.22) * roofRim
                      + wCol * (wCell * wLit * winFade * (layer == 0 ? 0.72 : 0.95));
            col = bldg;
        }
        // Rooftop spire + blinking aviation red beacon on tall skyscrapers
        if (maxH > 0.26) {
            float spireTop = maxH + 0.045;
            if (y >= maxH && y < spireTop && abs(bFx - 0.5) < 0.032) {
                col = vec3(0.07, 0.08, 0.12);
            }
            if (abs(bFx - 0.5) < 0.065 && abs(y - spireTop) < 0.008) {
                float blink = 0.25 + 0.75 * step(0.45, fract(uTime * 0.75 + r2));
                col += vec3(1.0, 0.14, 0.10) * blink * 1.6;
            }
        }
    }
    // Ground fade below horizon
    col = mix(vec3(0.020, 0.022, 0.032), col, smoothstep(-0.22, -0.01, y));
    return col;
}

// 2. procedural:city_postapoc — ruined skyline + smokestacks + distant fire glow + drifting ash overcast
vec3 renderCityPostApoc(vec3 dir) {
    float az = safeAz(dir);
    float y = dir.y;
    float horBand = 1.0 - smoothstep(0.0, 0.55, max(y, 0.0));

    // Brooding ash overcast sky lit amber-rust along the horizon
    vec3 sky = mix(vec3(0.14, 0.15, 0.16), vec3(0.44, 0.29, 0.19), horBand);
    if (y > -0.02) {
        vec2 cUv = dir.xz / (max(y, 0.0) + 0.28) * 1.35 + vec2(uTime * 0.018, -uTime * 0.008);
        float c = fbm2(cUv);
        float cloud = smoothstep(0.32, 0.76, c);
        vec3 smokeCol = mix(vec3(0.08, 0.085, 0.085), vec3(0.28, 0.16, 0.10), horBand * 0.65);
        sky = mix(sky, smokeCol, cloud * 0.72);
    }
    // Distant flickering horizon fires illuminating smoke plumes
    float fireWave = smoothstep(0.50, 0.90, vNoise2(vec2(az * 14.0, 2.3)));
    float flicker = 0.78 + 0.22 * sin(uTime * 5.2 + az * 38.0);
    sky += vec3(0.88, 0.28, 0.07) * fireWave * flicker * (1.0 - smoothstep(0.0, 0.36, max(y, 0.0))) * 0.72;

    // 2 layers of jagged ruined skyscrapers & industrial stacks rising well above horizon fog
    vec3 col = sky;
    for (int layer = 0; layer < 2; layer++) {
        float freq = (layer == 0) ? 46.0 : 32.0;
        float xCoord = az * freq + float(layer) * 9.3;
        float bId = floor(xCoord);
        float bFx = fract(xCoord);
        float r1 = hash12(vec2(bId, float(layer) * 6.1 + 3.7));
        float jag = (vNoise2(vec2(az * 180.0 + float(layer) * 31.0, 1.5)) - 0.5) * 0.048;
        float maxH = (layer == 0)
                ? (0.12 + r1 * r1 * 0.26 + jag)
                : (0.07 + r1 * r1 * 0.19 + jag * 0.8);
        if (y < maxH && y > -0.25 && bFx > 0.09 && bFx < 0.91) {
            // Hollow blasted window cutouts letting fiery sky glow through on upper ruins
            float wx = fract(bFx * 5.0);
            float wy = fract((y + 0.25) * 95.0);
            float hole = step(0.26, wx) * step(wx, 0.74) * step(0.28, wy) * step(wy, 0.72)
                       * step(0.76, hash12(vec2(bId * 7.0 + floor(bFx * 5.0), floor((y + 0.25) * 95.0))));
            if (hole < 0.5 || y < 0.06) {
                vec3 ruinBase = (layer == 0) ? vec3(0.085, 0.078, 0.076) : vec3(0.045, 0.042, 0.044);
                col = mix(ruinBase, vec3(0.18, 0.13, 0.10), horBand * (layer == 0 ? 0.45 : 0.25));
            }
        }
    }
    return mix(vec3(0.035, 0.032, 0.030), col, smoothstep(-0.20, -0.01, y));
}

// 3. procedural:city_day_smog — daytime concrete/industrial horizon + sunlit haze + drifting clouds
vec3 renderCityDaySmog(vec3 dir) {
    float az = safeAz(dir);
    float y = dir.y;
    float hor = 1.0 - smoothstep(0.0, 0.56, max(y, 0.0));
    vec3 sky = mix(vec3(0.30, 0.45, 0.64), vec3(0.78, 0.79, 0.77), hor);
    if (y > 0.01) {
        vec2 cUv = dir.xz / (y + 0.32) * 1.25 + vec2(uTime * 0.010, uTime * 0.004);
        float c = fbm2(cUv);
        vec3 cloudCol = mix(vec3(0.88, 0.89, 0.90), vec3(0.68, 0.70, 0.72), hor * 0.45);
        sky = mix(sky, cloudCol, smoothstep(0.42, 0.80, c) * smoothstep(0.01, 0.22, y) * 0.72);
    }
    // 2 high-contrast concrete metropolis layers clearly silhouetted above smog horizon
    vec3 col = sky;
    for (int layer = 0; layer < 2; layer++) {
        float freq = (layer == 0) ? 52.0 : 34.0;
        float xCoord = az * freq + float(layer) * 11.4;
        float bId = floor(xCoord);
        float bFx = fract(xCoord);
        float r1 = hash12(vec2(bId, float(layer) * 8.3 + 9.2));
        float maxH = (layer == 0) ? (0.12 + r1 * r1 * 0.26) : (0.07 + r1 * r1 * 0.19);
        if (y < maxH && y > -0.20 && bFx > 0.07 && bFx < 0.93) {
            vec3 darkConcrete = (layer == 0) ? vec3(0.36, 0.40, 0.45) : vec3(0.22, 0.25, 0.30);
            vec3 hazyConcrete = (layer == 0) ? vec3(0.56, 0.58, 0.61) : vec3(0.38, 0.41, 0.45);
            vec3 bldg = mix(darkConcrete, hazyConcrete, hor * 0.60);
            // Horizontal concrete floor/window bands for crisp daytime architectural scale
            float floorBand = step(0.45, fract((y + 0.20) * (layer == 0 ? 105.0 : 135.0)));
            bldg *= mix(0.84, 1.04, floorBand);
            // Subtle sunlit edge on one side of each tower
            float sunEdge = smoothstep(0.75, 0.93, bFx);
            bldg += vec3(0.08, 0.08, 0.07) * sunEdge * (1.0 - hor * 0.5);
            col = bldg;
        }
    }
    return mix(vec3(0.26, 0.28, 0.31), col, smoothstep(-0.18, -0.01, y));
}

// 4. procedural:underground_complex — monumental subterranean facility ribs, ceiling light strips & red beacons
vec3 renderUndergroundComplex(vec3 dir) {
    float az = safeAz(dir);
    float y = dir.y;

    // Readable reinforced-concrete subterranean vault
    float wallTex = fbm2(vec2(az * 24.0, y * 10.0));
    float panelGrid = 1.0 - 0.18 * (1.0 - smoothstep(0.01, 0.03, abs(fract(az * 32.0) - 0.5)));
    vec3 col = vec3(0.115, 0.130, 0.148) * (0.72 + 0.45 * wallTex) * panelGrid;

    // Monumental dark steel arch ribs rising from horizon all the way into the ceiling vault
    float ribPhase = fract(az * 16.0);
    float rib = 1.0 - smoothstep(0.055, 0.125, abs(ribPhase - 0.5));
    float ribEdge = (1.0 - smoothstep(0.01, 0.035, abs(abs(ribPhase - 0.5) - 0.10))) * 0.12;
    col = mix(col, vec3(0.028, 0.033, 0.040), rib * 0.88);
    col += vec3(0.18, 0.22, 0.26) * ribEdge;

    // Horizontal catwalk / gallery tiers with faint industrial strip illumination
    float tierDist = abs(fract(y * 5.0 + 0.5) - 0.5);
    float tier = 1.0 - smoothstep(0.020, 0.055, tierDist);
    float tierBand = 1.0 - smoothstep(0.45, 0.78, abs(y));
    col = mix(col, vec3(0.022, 0.026, 0.032), tier * tierBand * 0.85);
    float stripGlow = (1.0 - smoothstep(0.004, 0.014, abs(tierDist - 0.045))) * tierBand * (1.0 - rib);
    col += vec3(0.48, 0.62, 0.72) * stripGlow * 0.35;

    // Bright overhead industrial ceiling fluorescent light banks across upper vault
    if (y > 0.26) {
        vec2 ceilUv = dir.xz / max(y, 0.26);
        float stripX = 1.0 - smoothstep(0.06, 0.15, abs(fract(ceilUv.x * 0.75) - 0.5));
        float stripZ = 1.0 - smoothstep(0.20, 0.34, abs(fract(ceilUv.y * 0.42) - 0.5));
        float lamp = stripX * stripZ * smoothstep(0.28, 0.58, y);
        float halo = (1.0 - smoothstep(0.06, 0.36, abs(fract(ceilUv.x * 0.75) - 0.5)))
                   * (1.0 - smoothstep(0.20, 0.46, abs(fract(ceilUv.y * 0.42) - 0.5)))
                   * smoothstep(0.26, 0.55, y);
        col += vec3(0.68, 0.84, 0.96) * lamp * 0.85 + vec3(0.22, 0.30, 0.38) * halo * 0.35;
    }

    // Pulsing red warning beacons mounted high on structural ribs (above horizon fog)
    float beaconY1 = 1.0 - smoothstep(0.010, 0.028, abs(y - 0.24));
    float beaconY2 = 1.0 - smoothstep(0.010, 0.028, abs(y - 0.50));
    float beaconX = 1.0 - smoothstep(0.008, 0.024, abs(ribPhase - 0.5));
    float pulse = 0.35 + 0.65 * (0.5 + 0.5 * sin(uTime * 2.4 + floor(az * 16.0)));
    col += vec3(1.0, 0.14, 0.09) * beaconX * max(beaconY1, beaconY2) * pulse * 1.15;

    // Dusty subterranean haze near floor/horizon
    float dustHaze = 1.0 - smoothstep(0.0, 0.32, abs(y));
    col = mix(col, vec3(0.11, 0.125, 0.138), dustHaze * 0.38);
    return col;
}

// 5. procedural:deep_cave — vast natural underground cavern dome + jagged stalactites + bioluminescent veins
vec3 renderDeepCave(vec3 dir) {
    float az = safeAz(dir);
    float y = dir.y;
    float rock = fbm2(vec2(az * 18.0, y * 11.0 + 3.1));
    float ridges = fbm2(vec2(az * 34.0 + 5.7, y * 18.0));
    float stalactite = fbm2(vec2(az * 38.0, y * 3.8));

    // Readable subterranean slate/basalt cavern depth (not crushed to pure black)
    vec3 col = vec3(0.052, 0.062, 0.084) * (0.55 + 0.95 * rock);
    col += vec3(0.035, 0.048, 0.068) * smoothstep(0.48, 0.82, ridges);

    // Dramatic dark jagged stalactite overhangs hanging down from the upper cavern ceiling
    float hang = smoothstep(0.42, 0.72, stalactite) * smoothstep(0.08, 0.48, y);
    col = mix(col, vec3(0.014, 0.017, 0.024), hang * 0.88);
    float rim = smoothstep(0.38, 0.46, stalactite) * (1.0 - smoothstep(0.46, 0.54, stalactite))
              * smoothstep(0.10, 0.52, y);
    col += vec3(0.09, 0.15, 0.22) * rim * 0.65;

    // Luminous bioluminescent mineral/fungus clusters across cavern walls & ceiling arches
    float speck = starField(dir, 82.0, uTime * 0.45) * smoothstep(-0.08, 0.25, y);
    float cluster = smoothstep(0.58, 0.85, fbm2(vec2(az * 14.0 + 2.1, y * 9.0 - 1.4)))
                  * smoothstep(0.05, 0.45, y);
    vec3 bioCol = mix(vec3(0.14, 0.84, 0.96), vec3(0.32, 0.98, 0.68), hash13(floor(dir * 82.0)));
    col += bioCol * speck * 0.95 + vec3(0.08, 0.34, 0.40) * cluster * 0.42;
    return col;
}

// 6. procedural:dynamic_sky — Rayleigh/Mie day-sunset-night cycle + animated clouds + stars + celestials
vec3 renderDynamicSky(vec3 dir) {
    float y = dir.y;
    float sunY = uSunDir.y;
    float dayT = smoothstep(-0.18, 0.25, sunY);
    float sunsetT = (1.0 - smoothstep(0.0, 0.34, abs(sunY - 0.02))) * smoothstep(-0.22, -0.02, sunY);

    vec3 dayZenith = vec3(0.12, 0.38, 0.86);
    vec3 dayHor    = vec3(0.64, 0.82, 0.98);
    vec3 nightZen  = vec3(0.015, 0.024, 0.068);
    vec3 nightHor  = vec3(0.048, 0.072, 0.155);
    vec3 setZen    = vec3(0.18, 0.16, 0.40);
    vec3 setHor    = vec3(0.98, 0.46, 0.18);

    vec3 zen = mix(mix(nightZen, dayZenith, dayT), setZen, sunsetT * 0.78);
    vec3 hor = mix(mix(nightHor, dayHor, dayT), setHor, sunsetT * 0.94);
    vec3 sky = mix(hor, zen, smoothstep(0.0, 0.72, max(y, 0.0)));

    // Twinkling stars + soft Milky Way band at night
    float nightMask = 1.0 - dayT;
    if (nightMask > 0.02 && y > 0.0) {
        float st = starField(dir, 155.0, uTime) * smoothstep(0.0, 0.28, y) * nightMask;
        float mw = exp(-pow(abs(dir.x * 0.65 - dir.z * 0.76 + dir.y * 0.25) * 3.8, 2.0))
                 * fbm2(dir.xz * 3.5 + dir.y * 2.0) * smoothstep(0.05, 0.40, y) * nightMask;
        sky += vec3(0.88, 0.93, 1.0) * st * 1.15 + vec3(0.18, 0.24, 0.42) * mw * 0.48;
    }

    // Animated drifting cloud deck with sunlit highlights & shaded bases
    if (y > 0.01) {
        vec2 cUv = dir.xz / (y + 0.24) * 1.15 + vec2(uTime * 0.014, uTime * 0.006);
        float c = fbm2(cUv);
        float cDetail = fbm2(cUv * 2.1 + vec2(4.2, -3.1));
        float cMask = smoothstep(0.42, 0.78, c) * smoothstep(0.01, 0.22, y);
        vec3 cDay = mix(vec3(0.76, 0.82, 0.90), vec3(0.98, 0.99, 1.0), smoothstep(0.35, 0.75, cDetail));
        vec3 cSet = mix(vec3(0.55, 0.26, 0.30), vec3(1.0, 0.68, 0.38), smoothstep(0.35, 0.75, cDetail));
        vec3 cNight = vec3(0.08, 0.11, 0.20);
        vec3 cCol = mix(mix(cNight, cDay, dayT), cSet, sunsetT * 0.88);
        sky = mix(sky, cCol, cMask * 0.78);
    }

    // Darken smoothly below horizon
    sky = mix(hor * 0.24, sky, smoothstep(-0.30, 0.0, y));
    return sky;
}

void main() {
    if (uBakeEquirect == 0 && uMaskSkyByDepth == 1) {
        float rawD = texture(uWorldDepth, vUv).r;
        if (rawD < 0.99985) {
            discard;
        }
    }

    float opacity = (uBakeEquirect == 1) ? 1.0 : clamp(uOpacity, 0.0, 1.0);
    if (opacity <= 0.001) {
        discard;
    }

    vec3 rawDir;
    if (uBakeEquirect == 1) {
        float lon = (vUv.x - 0.5) * 6.28318530718;
        float lat = (vUv.y - 0.5) * 3.14159265359;
        float cosLat = cos(lat);
        rawDir = normalize(vec3(cosLat * cos(lon), sin(lat), cosLat * sin(lon)));
    } else {
        // Reconstruct world-space view ray
        vec4 clipPos = vec4(vUv * 2.0 - 1.0, 1.0, 1.0);
        vec4 viewPos = uInvProj * clipPos;
        vec3 viewDir = normalize(viewPos.xyz / max(abs(viewPos.w), 1.0e-5));
        rawDir = normalize((uViewToWorld * vec4(viewDir, 0.0)).xyz);
    }

    // Apply Y-axis skybox rotation
    float cr = cos(uRotRad);
    float sr = sin(uRotRad);
    vec3 dir = vec3(rawDir.x * cr - rawDir.z * sr, rawDir.y, rawDir.x * sr + rawDir.z * cr);

    vec3 skyCol = vec3(0.0);
    bool hasBase = false;

    if (uProceduralMode == 1) {
        skyCol = renderCityNight(dir) * uSkyboxTint;
        hasBase = true;
    } else if (uProceduralMode == 2) {
        skyCol = renderCityPostApoc(dir) * uSkyboxTint;
        hasBase = true;
    } else if (uProceduralMode == 3) {
        skyCol = renderCityDaySmog(dir) * uSkyboxTint;
        hasBase = true;
    } else if (uProceduralMode == 4) {
        skyCol = renderUndergroundComplex(dir) * uSkyboxTint;
        hasBase = true;
    } else if (uProceduralMode == 5) {
        skyCol = renderDeepCave(dir) * uSkyboxTint;
        hasBase = true;
    } else if (uProceduralMode == 6) {
        skyCol = renderDynamicSky(dir) * uSkyboxTint;
        hasBase = true;
    } else if (uHasSkybox == 1) {
        float u = safeAz(dir);
        float v = clamp(asin(clamp(dir.y, -1.0, 1.0)) / 3.14159265359 + 0.5, 0.001, 0.999);
        skyCol = texture(uSkyboxTex, vec2(u, v)).rgb * uSkyboxTint;
        hasBase = true;
    }

    if (uHasSkyTint == 1) {
        float up = smoothstep(0.0, 0.72, max(rawDir.y, 0.0));
        vec3 grad = mix(uHorizonColor, uZenithColor, up);
        grad = mix(uHorizonColor * 0.25, grad, smoothstep(-0.35, 0.0, rawDir.y));
        skyCol = hasBase ? mix(skyCol, skyCol * grad * 1.45, 0.45) : grad;
        hasBase = true;
    }

    if (!hasBase) {
        discard;
    }

    // Moving sun & moon synced to Minecraft time (skip inside enclosed underground modes 4 & 5)
    if (uShowCelestials == 1 && uProceduralMode != 4 && uProceduralMode != 5) {
        skyCol = applyCelestials(skyCol, rawDir);
    }

    if (uBakeEquirect == 1) {
        fragColor = vec4(clamp(skyCol, 0.0, 1.0), 1.0);
    } else {
        fragColor = vec4(clamp(skyCol, 0.0, 1.0), opacity);
    }
}
