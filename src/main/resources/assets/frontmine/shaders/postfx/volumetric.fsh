#version 150

// FrontMine Fast Half-Res Volumetric Shader:
//   Mode 0 (half-res -> VOL_TARGET):
//     1) Up to 8 nearest 3D world-space FogEmitter volumes (BOX / ELLIPSOID / CYLINDER / LIGHT_SHAFT)
//        with analytical local-space ray-box intersection (0 iterations outside volume!),
//        visible from BOTH outside looking in and inside looking out.
//     2) Zone-wide atmospheric volumetric fog & fixed world-space angled light shafts (12 steps).
//     3) Real anisotropic Henyey-Greenstein scattering from up to 16 merged Vanilla + Custom Lights.
//   Mode 1 (full-res -> dst):
//     Bilinear upsample + Beer-Lambert composite with subtle IGN dither (zero banding).
//
// Strictly OpenGL 3.2 Core / GLSL #version 150, zero inverted smoothstep(lo, hi, x).

in vec2 vUv;

uniform int       uCompositeMode; // 0 = half-res march, 1 = full-res composite
uniform sampler2D uSceneColor;
uniform sampler2D uWorldDepth;
uniform sampler2D uVolTex;
uniform sampler2D uHandDepth;
uniform int       uHasHandDepth;

uniform mat4  uInvProj;
uniform mat4  uViewToWorld;
uniform vec3  uCamPos;
uniform vec3  uSunDir;
uniform float uTime;

// Zone-wide volumetric uniforms (from VisualField / /fm env volume)
uniform vec3  uVolColor;
uniform float uVolDensity;
uniform float uVolHeightFalloff;
uniform float uVolShaftStrength;
uniform float uVolLightScatter;
uniform float uWeight;

// Up to 8 nearest 3D world-space FogEmitter volumes (camera-relative centers)
uniform int  uVolCount;
uniform vec4 uVolCenterShape[8];  // xyz = center - camPos, w = shape (0=BOX, 1=ELLIPSOID, 2=CYLINDER, 3=LIGHT_SHAFT)
uniform vec4 uVolHalfSizeDens[8]; // xyz = halfSize, w = density
uniform vec4 uVolColorScatter[8]; // rgb = color, w = lightScatter
uniform vec4 uVolParams[8];       // x = edgeSoftness, y = groundHug, z = yawRad, w = pitchRad
uniform vec4 uVolNoiseDust[8];    // x = noiseSpeed, y = dustDensity, z = distFade, w = unused

// Up to 16 merged Vanilla + FrontMine Custom Lights + Chemlights (camera-relative)
uniform int  uLightCount;
uniform vec4 uLightsPosRad[16];
uniform vec4 uLightsColInt[16];

out vec4 fragColor;

const float PI = 3.14159265;
const int   ZONE_MARCH_STEPS = 12;
const float MAX_ZONE_DIST = 44.0;
const float MAX_RAY_DIST = 128.0;

// Interleaved Gradient Noise (banding-free raymarch jitter & composite dither)
float ign(vec2 p) {
    return fract(52.9829189 * fract(dot(p, vec2(0.06711056, 0.00583715))));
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

float valueNoise2(vec2 p) {
    vec2 i = floor(p);
    vec2 f = fract(p);
    vec2 u = f * f * (3.0 - 2.0 * f);
    float a = hash12(i);
    float b = hash12(i + vec2(1.0, 0.0));
    float c = hash12(i + vec2(0.0, 1.0));
    float d = hash12(i + vec2(1.0, 1.0));
    return mix(mix(a, b, u.x), mix(c, d, u.x), u.y);
}

float valueNoise3(vec3 p) {
    vec3 i = floor(p);
    vec3 f = fract(p);
    vec3 u = f * f * (3.0 - 2.0 * f);

    float n000 = hash13(i + vec3(0.0, 0.0, 0.0));
    float n100 = hash13(i + vec3(1.0, 0.0, 0.0));
    float n010 = hash13(i + vec3(0.0, 1.0, 0.0));
    float n110 = hash13(i + vec3(1.0, 1.0, 0.0));
    float n001 = hash13(i + vec3(0.0, 0.0, 1.0));
    float n101 = hash13(i + vec3(1.0, 0.0, 1.0));
    float n011 = hash13(i + vec3(0.0, 1.0, 1.0));
    float n111 = hash13(i + vec3(1.0, 1.0, 1.0));

    float nx00 = mix(n000, n100, u.x);
    float nx10 = mix(n010, n110, u.x);
    float nx01 = mix(n001, n101, u.x);
    float nx11 = mix(n011, n111, u.x);

    float nxy0 = mix(nx00, nx10, u.y);
    float nxy1 = mix(nx01, nx11, u.y);
    return mix(nxy0, nxy1, u.z);
}

// Fast 1.5-octave swirling 3D mist noise (half the ALU of 2-octave fbm3)
float fastMistNoise(vec3 p) {
    float n1 = valueNoise3(p);
    float n2 = 0.5 + 0.5 * sin(p.x * 2.2 + p.z * 1.8) * cos(p.y * 2.0 - p.x * 1.6);
    return n1 * 0.76 + n2 * 0.24;
}

// Henyey-Greenstein anisotropic forward-scattering phase function
float hgPhase(float cosTheta, float g) {
    float g2 = g * g;
    float denom = max(1.0 + g2 - 2.0 * g * cosTheta, 0.05);
    return (1.0 - g2) / (4.0 * PI * pow(denom, 1.5));
}

// Inverse of Java localToWorld = Ry(yaw) * Rx(pitch): worldToLocal = Rx(-pitch) * Ry(-yaw)
vec3 worldToLocal(vec3 w, float cy, float sy, float cp, float sp) {
    float x1 = w.x * cy - w.z * sy;
    float y1 = w.y;
    float z1 = w.x * sy + w.z * cy;
    return vec3(
        x1,
        y1 * cp + z1 * sp,
        -y1 * sp + z1 * cp
    );
}

// Analytical ray-AABB intersection in volume local space [-halfSize, +halfSize]
vec2 rayBoxIntersect(vec3 ro, vec3 rd, vec3 halfSize) {
    vec3 safeRd = vec3(
        abs(rd.x) < 1.0e-5 ? 1.0e-5 : rd.x,
        abs(rd.y) < 1.0e-5 ? 1.0e-5 : rd.y,
        abs(rd.z) < 1.0e-5 ? 1.0e-5 : rd.z
    );
    vec3 invRd = 1.0 / safeRd;
    vec3 t0 = (-halfSize - ro) * invRd;
    vec3 t1 = ( halfSize - ro) * invRd;
    vec3 tMinV = min(t0, t1);
    vec3 tMaxV = max(t0, t1);
    float tNear = max(max(tMinV.x, tMinV.y), tMinV.z);
    float tFar  = min(min(tMaxV.x, tMaxV.y), tMaxV.z);
    return vec2(tNear, tFar);
}

// Shared light scattering evaluation at camera-relative sample point relPos
vec3 evalLightsScatter(vec3 relPos, vec3 worldDir, int lightCount) {
    vec3 col = vec3(0.0);
    for (int li = 0; li < 16; li++) {
        if (li >= lightCount) {
            break;
        }
        vec4 pr = uLightsPosRad[li];
        vec4 ci = uLightsColInt[li];
        vec3 toLight = pr.xyz - relPos;
        float distSq = dot(toLight, toLight);
        float rad = max(pr.w, 0.5);
        if (distSq < rad * rad) {
            float dist = sqrt(distSq + 1.0e-5);
            float normD = dist / rad;
            float window = max(0.0, 1.0 - normD * normD);
            float atten = (window * window) / (0.55 + distSq * 0.14);
            vec3 lightDir = toLight / dist;
            float phase = 0.55 + clamp(hgPhase(dot(worldDir, lightDir), 0.44) * 1.7, 0.0, 2.2);
            col += ci.rgb * (ci.a * atten * phase);
        }
    }
    return col;
}

void main() {
    // ------------------------------------------------------------------
    // Mode 1: Fast Full-Res Bilinear Composite (VOL_TARGET -> dst)
    // ------------------------------------------------------------------
    if (uCompositeMode == 1) {
        vec4 sceneSample = texture(uSceneColor, vUv);
        vec4 vol = texture(uVolTex, vUv);
        bool isHand = (uHasHandDepth == 1 && texture(uHandDepth, vUv).r < 0.9999);
        if (isHand) {
            // Suppress distant volumetric fog / emitter clouds over 1st-person hand & held items
            vol *= 0.08;
        }
        if (vol.a <= 0.0005 && dot(vol.rgb, vol.rgb) <= 1.0e-7) {
            fragColor = sceneSample;
            return;
        }
        float dither = (ign(gl_FragCoord.xy) - 0.5) / 255.0;
        vec3 outCol = sceneSample.rgb * (1.0 - clamp(vol.a, 0.0, 1.0)) + vol.rgb + vec3(dither);
        fragColor = vec4(max(outCol, vec3(0.0)), sceneSample.a);
        return;
    }

    // ------------------------------------------------------------------
    // Mode 0: Half-Res Volumetric Raymarch (-> VOL_TARGET: rgb=inScatter, a=1-T)
    // ------------------------------------------------------------------
    int volCount = clamp(uVolCount, 0, 8);
    float zoneWeight = clamp(uWeight, 0.0, 1.0);
    float zoneDens = clamp(uVolDensity, 0.0, 1.0);
    float zoneShafts = clamp(uVolShaftStrength, 0.0, 1.0);
    float zoneScatter = clamp(uVolLightScatter, 0.0, 1.0);
    float zoneMaxFeature = max(zoneDens, max(zoneShafts, zoneScatter));
    bool doZone = (zoneWeight > 0.002 && zoneMaxFeature > 0.002);

    if (volCount <= 0 && !doZone) {
        fragColor = vec4(0.0);
        return;
    }

    // Reconstruct world-space view ray & true surface distance from captured depth
    vec4 clipFar = vec4(vUv * 2.0 - 1.0, 1.0, 1.0);
    vec4 viewFar = uInvProj * clipFar;
    vec3 viewDir = normalize(viewFar.xyz / max(abs(viewFar.w), 1.0e-5));
    vec3 worldDir = normalize((uViewToWorld * vec4(viewDir, 0.0)).xyz);

    float rawD = texture(uWorldDepth, vUv).r;
    float sceneDist = MAX_RAY_DIST;
    if (rawD < 0.99985) {
        vec4 vp = uInvProj * vec4(vUv * 2.0 - 1.0, rawD * 2.0 - 1.0, 1.0);
        vec3 viewPos = vp.xyz / max(abs(vp.w), 1.0e-5);
        sceneDist = min(length(viewPos), MAX_RAY_DIST);
    }

    if (sceneDist <= 0.08) {
        fragColor = vec4(0.0);
        return;
    }

    int lightCount = clamp(uLightCount, 0, 16);
    float jitter = ign(gl_FragCoord.xy);
    float sunLift = 0.54 + 0.32 * clamp(uSunDir.y * 0.5 + 0.5, 0.0, 1.0);

    float totalTrans = 1.0;
    vec3  totalScatter = vec3(0.0);

    // ------------------------------------------------------------------
    // Part A: Up to 8 Nearest 3D World-Space FogEmitter Volumes
    // ------------------------------------------------------------------
    for (int v = 0; v < 8; v++) {
        if (v >= volCount) {
            break;
        }
        vec4 cs = uVolCenterShape[v];
        vec4 hd = uVolHalfSizeDens[v];
        vec4 colScat = uVolColorScatter[v];
        vec4 params = uVolParams[v];
        vec4 nd = uVolNoiseDust[v];

        float vDens = clamp(hd.w, 0.0, 1.0);
        float distFade = clamp(nd.z, 0.0, 1.0);
        if (vDens * distFade <= 0.002) {
            continue;
        }

        vec3 halfSize = max(hd.xyz, vec3(0.25));
        float yawRad = params.z;
        float pitchRad = params.w;
        float cy = cos(yawRad);
        float sy = sin(yawRad);
        float cp = cos(pitchRad);
        float sp = sin(pitchRad);

        // Transform ray into volume local space (camera is at relPos = 0)
        vec3 ro = worldToLocal(-cs.xyz, cy, sy, cp, sp);
        vec3 rd = worldToLocal(worldDir, cy, sy, cp, sp);

        vec2 hit = rayBoxIntersect(ro, rd, halfSize);
        float tStart = max(0.05, hit.x);
        float tEnd   = min(sceneDist, hit.y);
        if (tEnd <= tStart + 0.01) {
            continue; // 0 iterations for rays that miss or are occluded behind walls!
        }

        int shape = int(cs.w + 0.5);
        float soft = clamp(params.x, 0.05, 1.0);
        float groundHug = clamp(params.y, 0.0, 1.0);
        float vScatter = clamp(colScat.w, 0.0, 1.0);
        float noiseSpeed = max(nd.x, 0.0);
        vec3  vColor = colScat.rgb;

        float segLen = tEnd - tStart;
        int steps = int(clamp(ceil(segLen * 0.85), 8.0, 14.0));
        float stepLen = segLen / float(steps);
        vec3 drift = vec3(uTime * noiseSpeed * 0.35, uTime * noiseSpeed * 0.08, uTime * noiseSpeed * 0.22);

        // Looking perpendicular to a light shaft shows maximum volumetric cross-section
        float beamViewBoost = 0.72 + 0.38 * (1.0 - clamp(abs(rd.y), 0.0, 1.0));
        vec3 ambientVolCol = vColor * sunLift;

        float volTrans = 1.0;
        vec3  volScatter = vec3(0.0);

        for (int s = 0; s < 14; s++) {
            if (s >= steps) {
                break;
            }
            float t = tStart + (float(s) + jitter) * stepLen;
            vec3 lp = ro + rd * t;
            vec3 q = lp / halfSize; // normalized local coords in [-1, 1]^3
            float hNorm = clamp(q.y * 0.5 + 0.5, 0.0, 1.0); // 0 = bottom, 1 = top

            float shapeMask = 0.0;
            if (shape == 1) {
                // ELLIPSOID
                float r = length(q);
                float edgeLo = clamp(1.0 - soft, 0.0, 0.96);
                shapeMask = 1.0 - smoothstep(edgeLo, 1.0, r);
            } else if (shape == 2) {
                // CYLINDER
                float rXZ = length(q.xz);
                float edgeLo = clamp(1.0 - soft, 0.0, 0.96);
                float radMask = 1.0 - smoothstep(edgeLo, 1.0, rXZ);
                float topFade = smoothstep(0.0, soft, 1.0 - hNorm);
                float botSoft = max(0.04, mix(soft, 0.08, groundHug));
                float botFade = smoothstep(0.0, botSoft, hNorm);
                shapeMask = radMask * topFade * botFade;
            } else if (shape == 3) {
                // LIGHT_SHAFT: crisp angled volumetric beam with glowing core, bright top entry & natural falloff
                float beamScale = mix(1.0, 0.72, hNorm);
                float rXZ = length(q.xz) / beamScale;
                float outerLo = clamp(1.0 - soft * 0.85, 0.0, 0.95);
                float outerBeam = 1.0 - smoothstep(outerLo, 1.0, rXZ);
                float coreBeam  = 1.0 - smoothstep(0.0, 0.55, rXZ);
                float radialProfile = outerBeam * (0.52 + 0.68 * coreBeam);

                float botFeather = smoothstep(0.0, 0.14, hNorm);
                float topFeather = 1.0 - smoothstep(0.88, 1.0, hNorm);
                float vertFalloff = mix(0.35, 1.18, hNorm);

                float safeQx = (abs(q.x) < 1.0e-5 && abs(q.z) < 1.0e-5) ? 1.0e-5 : q.x;
                float ang = atan(q.z, safeQx);
                float streak = 0.84 + 0.16 * sin(ang * 5.0 + uTime * noiseSpeed * 0.7)
                        * cos(rXZ * 4.2 - uTime * noiseSpeed * 0.45);
                shapeMask = radialProfile * botFeather * topFeather * vertFalloff * streak;
            } else {
                // BOX (default)
                vec3 edgeD = 1.0 - abs(q);
                float edgeX = smoothstep(0.0, soft, edgeD.x);
                float edgeZ = smoothstep(0.0, soft, edgeD.z);
                float topFade = smoothstep(0.0, soft, 1.0 - hNorm);
                float botSoft = max(0.04, mix(soft, 0.08, groundHug));
                float botFade = smoothstep(0.0, botSoft, hNorm);
                shapeMask = edgeX * edgeZ * topFade * botFade;
            }

            if (shapeMask <= 0.002) {
                continue;
            }

            vec3 relPos = worldDir * t;
            float noiseMod = 1.0;
            if (noiseSpeed > 0.005) {
                vec3 worldPos = uCamPos + relPos;
                float n = fastMistNoise(worldPos * 0.22 + drift);
                noiseMod = (shape == 3) ? mix(0.76, 1.24, n) : mix(0.46, 1.46, n);
            }

            vec3 lightCol = vec3(0.0);
            if (vScatter > 0.005 && lightCount > 0) {
                lightCol = evalLightsScatter(relPos, worldDir, lightCount);
            }

            if (shape == 3) {
                // Luminous volumetric light shaft (low dark absorption, crisp glowing in-scatter)
                float beamDens = vDens * distFade * shapeMask * noiseMod;
                float sigmaT = beamDens * 0.018;
                vec3 stepCol =
                    vColor * (beamDens * beamViewBoost * 0.145)
                    + lightCol * (vScatter * beamDens * 0.14);
                volScatter += volTrans * stepCol * stepLen;
                volTrans *= exp(-sigmaT * stepLen);
            } else {
                // Fog / mist / cloud volume with ground-hugging vertical density curve
                float hugCurve = mix(1.0, mix(1.65, 0.14, pow(hNorm, 0.72)), groundHug);
                float localDens = vDens * distFade * shapeMask * hugCurve * noiseMod;
                float sigmaT = localDens * 0.22;
                vec3 stepCol =
                    ambientVolCol * (localDens * 0.22)
                    + lightCol * (vScatter * localDens * 0.34);
                volScatter += volTrans * stepCol * stepLen;
                volTrans *= exp(-sigmaT * stepLen);
            }

            if (volTrans < 0.02) {
                break;
            }
        }

        totalScatter += totalTrans * volScatter;
        totalTrans *= volTrans;
        if (totalTrans < 0.02) {
            break;
        }
    }

    // ------------------------------------------------------------------
    // Part B: Zone-Wide Atmospheric Volumetric (Fast 12-Step Half-Res + Fixed Shafts)
    // ------------------------------------------------------------------
    if (doZone && totalTrans > 0.02) {
        float zoneDist = min(sceneDist, MAX_ZONE_DIST);
        if (zoneDist > 0.15) {
            float volHeight = clamp(uVolHeightFalloff, 0.0, 1.0);

            // Fixed stable world-space angled light-shaft basis (tilted ~24 deg, zero pitch distortion!)
            vec3 shaftDir = normalize(vec3(uSunDir.x * 0.42, 0.90, uSunDir.z * 0.42));
            vec3 shaftUpRef = abs(shaftDir.y) > 0.96 ? vec3(1.0, 0.0, 0.0) : vec3(0.0, 1.0, 0.0);
            vec3 shaftRight = normalize(cross(shaftDir, shaftUpRef));
            vec3 shaftFwd = normalize(cross(shaftRight, shaftDir));
            float shaftPhase = 0.70 + 0.45 * clamp(hgPhase(dot(worldDir, shaftDir), 0.45), 0.0, 1.5);

            vec3 ambientFogCol = uVolColor * sunLift;
            vec3 shaftCol = mix(uVolColor, vec3(1.0, 0.95, 0.84), 0.38);

            float stepLen = zoneDist / float(ZONE_MARCH_STEPS);
            vec3 fogDrift = vec3(uTime * 0.12, uTime * 0.03, uTime * 0.08);

            float zoneTrans = 1.0;
            vec3  zoneInScatter = vec3(0.0);

            for (int i = 0; i < ZONE_MARCH_STEPS; i++) {
                float t = (float(i) + jitter) * stepLen;
                vec3 relPos = worldDir * t;
                vec3 worldPos = uCamPos + relPos;

                float n = fastMistNoise(worldPos * 0.135 + fogDrift);
                float noiseMod = mix(0.45, 1.45, n);
                float heightMask = 1.0;
                if (volHeight > 0.01) {
                    float heightAboveFloor = max(0.0, worldPos.y - (uCamPos.y - 1.5));
                    heightMask = exp(-heightAboveFloor * volHeight * 0.35);
                }
                float nearFade = smoothstep(0.25, 2.2, t);
                float farFade = 1.0 - smoothstep(28.0, MAX_ZONE_DIST, t);
                float localDensity = zoneDens * noiseMod * heightMask * nearFade;
                float scatterMedium = max(localDensity, 0.24 * noiseMod * heightMask * nearFade * zoneMaxFeature);

                // Fixed crisp world-space angled beam columns (camera-pitch invariant)
                float shaftLit = 0.0;
                if (zoneShafts > 0.002) {
                    vec2 beamUv = vec2(dot(worldPos, shaftRight), dot(worldPos, shaftFwd));
                    float b1 = valueNoise2(beamUv * 0.14 + vec2(uTime * 0.018, -uTime * 0.014));
                    float b2 = valueNoise2(beamUv * 0.34 - vec2(uTime * 0.012, uTime * 0.016));
                    float rawBeam = smoothstep(0.42, 0.82, b1 * 0.65 + b2 * 0.35);
                    float shaftDistMask = smoothstep(1.2, 4.5, t) * farFade;
                    shaftLit = zoneShafts * (rawBeam * rawBeam) * shaftPhase * shaftDistMask * (0.50 + 0.50 * heightMask);
                }

                vec3 lightCol = vec3(0.0);
                if (zoneScatter > 0.002 && lightCount > 0) {
                    lightCol = evalLightsScatter(relPos, worldDir, lightCount);
                }

                float sigmaT = localDensity * 0.052;
                vec3 stepScatter =
                    ambientFogCol * (localDensity * 0.052)
                    + shaftCol * (shaftLit * scatterMedium * 0.072)
                    + lightCol * (zoneScatter * scatterMedium * 0.155);

                zoneInScatter += zoneTrans * stepScatter * stepLen;
                zoneTrans *= exp(-sigmaT * stepLen);

                if (zoneTrans < 0.02) {
                    break;
                }
            }

            totalScatter += totalTrans * (zoneInScatter * zoneWeight);
            totalTrans *= mix(1.0, zoneTrans, zoneWeight);
        }
    }

    // Soft highlight rolloff prevents harsh clipping when multiple bright lights overlap in mist
    vec3 softScatter = totalScatter / (vec3(1.0) + totalScatter * 0.24);
    fragColor = vec4(softScatter, clamp(1.0 - totalTrans, 0.0, 1.0));
}
