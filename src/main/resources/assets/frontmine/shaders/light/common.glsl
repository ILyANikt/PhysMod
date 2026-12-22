// FrontMine Custom Lights shared GLSL code (derived from cotiipriv/customlights, CC0-1.0).
// Scene reconstruction, 26 procedural light shapes, and half-block DDA occlusion with VS2 shipyard support.
// A light is a shape of size `radius` that is fully lit (flat), whose light blurs out over `distance` past its
// surface. Shapes are evaluated in local axes (Y = pointing direction) divided by `LightStretch`.

// Written once per frame by gbuffer.fsh: rgb = world normal, a = view depth (negative for the hand, 0 for the sky)
uniform sampler2D GBuffer;
uniform mat4 WorldProjection;
uniform mat4 InvWorldProjection;
uniform mat4 InvHandProjection;
uniform mat3 ViewToWorld;
uniform vec2 ScreenSize;

// xyz: position relative to the camera, w: radius
uniform vec4 LightPos;
// rgb: color, w: intensity (fade included; negative = pure darkness)
uniform vec4 LightColor;
// x: blur distance, y: atmosphere 0..1, z: shape id, w: half width per unit of length of cones (tan of half angle)
uniform vec4 LightParams;
// Light axes in world space (columns X, Y = direction, Z)
uniform mat3 LightBasis;
uniform vec3 LightStretch;
// The point of the light the stretch grows from, in its own unstretched units (0 = its middle)
uniform vec3 LightPivot;
// Extra glow the light leaves on the surfaces it reaches, whatever colour they are (0 = off)
uniform float Luminosity;
// 1: quantize surface evaluation onto the MC half-block voxel grid (keeps atmosphere & luminosity intact)
uniform int VanillaGrid;
uniform vec3 CameraFrac;
// Seconds since the game started, for the shapes that move on their own
uniform float Time;
// Each light gets its own offset in that time, so two fires never burn in step
uniform float LightPhase;
// Half sizes (world axes) of the box the light is swept over (a group of objects lit as one); 0 for single
uniform vec3 LightExtent;
// xyz: bounds centre relative to the camera, w: bounds radius (world)
uniform vec4 LightBound;

const int SPHERE = 0;
const int PAD = 1;
const int CONE = 2;
const int INVERTED_CONE = 3;
const int SPOTLIGHT = 4;
const int BEAM = 5;
const int RING = 6;
const int BOX = 7;
const int STAR = 8;
const int CROSS = 10;
const int TRIANGLE = 11;
const int FLASHLIGHT = 12;
const int SIREN = 13;
const int FIRE = 14;
const int PORTAL = 15;
const int LIGHTNING = 16;
const int AURORA = 17;
const int RIPPLE = 18;
const int PLASMA = 20;
const int TORNADO = 21;
const int SINGULARITY = 22;
const int RUNE = 23;
const int FLARE = 24;
const int MIST = 25;
const int COMET = 26;
const int LASER_DOOR = 27;

int shapeId() {
    return int(LightParams.z + 0.5);
}

float lightRadius() {
    return max(LightPos.w, 0.0);
}

float blurDistance() {
    return max(LightParams.x, 0.0);
}

float coneSpread() {
    return max(LightParams.w, 0.001);
}

// ── Spaces ──────────────────────────────────────────────────────────

vec3 toShape(vec3 v) {
    return ((transpose(LightBasis) * v) - LightPivot) / LightStretch + LightPivot;
}

// The same for a direction: no pivot, it only shifts points
vec3 directionToShape(vec3 v) {
    return (transpose(LightBasis) * v) / LightStretch;
}

// A point relative to the light, in the light's own space, after the sweep: every point of the swept box counts
// as the light's centre, so a group lights like all its members together
vec3 sweptShape(vec3 fromLight) {
    return toShape(fromLight - clamp(fromLight, -LightExtent, LightExtent));
}

bool isSwept() {
    return LightExtent.x > 0.0 || LightExtent.y > 0.0 || LightExtent.z > 0.0;
}

vec3 vectorToWorld(vec3 v) {
    return LightBasis * (v * LightStretch);
}

vec3 normalToShape(vec3 n) {
    return normalize((transpose(LightBasis) * n) * LightStretch);
}

// ── Scene ───────────────────────────────────────────────────────────

// A stored depth as 0 at the near plane up to 1 for nothing drawn, also where the game keeps its depth reversed
float farness(float stored) {
#ifdef REVERSED_DEPTH
    return 1.0 - stored;
#else
    return stored;
#endif
}

// `depth` comes out as farness (1 = nothing drawn there)
vec3 viewPosition(sampler2D depthTexture, mat4 inverseProjection, vec2 uv, out float depth) {
    float stored = textureLod(depthTexture, uv, 0.0).r;
    depth = farness(stored);
#ifdef DEPTH_ZERO_TO_ONE
    float ndcDepth = stored;
#else
    float ndcDepth = stored * 2.0 - 1.0;
#endif
    vec4 view = inverseProjection * vec4(uv * 2.0 - 1.0, ndcDepth, 1.0);
    return view.xyz / view.w;
}

// Where view rays start (not quite the origin while the view bobs), per projection
uniform vec3 WorldEye;
uniform vec3 HandEye;

// Point on the far plane seen through uv (view space)
vec3 viewRay(vec2 uv, bool hand) {
    vec4 far = (hand ? InvHandProjection : InvWorldProjection) * vec4(uv * 2.0 - 1.0, 1.0, 1.0);
    return far.xyz / far.w;
}

// View-space position of the visible surface (from the G-buffer); for the sky, a point far along the view ray
vec3 scenePosition(vec2 uv, out bool hand, out bool sky) {
    float storedDepth = texture(GBuffer, uv).a;
    sky = storedDepth == 0.0;
    hand = storedDepth < 0.0;
    vec3 far = viewRay(uv, hand);
    if (sky) {
        return far;
    }
    // Along the ray from the eye to the point at that depth
    vec3 eye = hand ? HandEye : WorldEye;
    vec3 ray = far - eye;
    return eye + ray * ((-abs(storedDepth) - eye.z) / min(ray.z, -1.0e-4));
}

// From view space to where the camera really is. The view bobs, which moves the origin of view space a little away
// from the camera; lights are placed against the camera, so that offset has to come out or everything slides with the
// bobbing (a grid of thin beams shows it plainly).
vec3 toWorld(vec3 view, bool hand) {
    return ViewToWorld * (view - (hand ? HandEye : WorldEye));
}

// World-space normal of the visible surface
vec3 sceneNormal(vec2 uv) {
    return texture(GBuffer, uv).rgb;
}

// ── 2D shapes (unit size, negative inside) ──────────────────────────

float sdStar(vec2 p) {
    const vec2 k1 = vec2(0.809016994375, -0.587785252292);
    const vec2 k2 = vec2(-0.809016994375, -0.587785252292);
    p.x = abs(p.x);
    p -= 2.0 * max(dot(k1, p), 0.0) * k1;
    p -= 2.0 * max(dot(k2, p), 0.0) * k2;
    p.x = abs(p.x);
    p.y -= 1.0;
    vec2 ba = 0.45 * vec2(-k1.y, k1.x) - vec2(0.0, 1.0);
    float h = clamp(dot(p, ba) / dot(ba, ba), 0.0, 1.0);
    return length(p - ba * h) * sign(p.y * ba.x - p.x * ba.y);
}

float sdBox2(vec2 p, vec2 b) {
    vec2 d = abs(p) - b;
    return length(max(d, 0.0)) + min(max(d.x, d.y), 0.0);
}

float sdTriangle(vec2 p, vec2 p0, vec2 p1, vec2 p2) {
    vec2 e0 = p1 - p0;
    vec2 e1 = p2 - p1;
    vec2 e2 = p0 - p2;
    vec2 v0 = p - p0;
    vec2 v1 = p - p1;
    vec2 v2 = p - p2;
    vec2 pq0 = v0 - e0 * clamp(dot(v0, e0) / dot(e0, e0), 0.0, 1.0);
    vec2 pq1 = v1 - e1 * clamp(dot(v1, e1) / dot(e1, e1), 0.0, 1.0);
    vec2 pq2 = v2 - e2 * clamp(dot(v2, e2) / dot(e2, e2), 0.0, 1.0);
    float s = sign(e0.x * e2.y - e0.y * e2.x);
    vec2 d = min(min(vec2(dot(pq0, pq0), s * (v0.x * e0.y - v0.y * e0.x)),
                     vec2(dot(pq1, pq1), s * (v1.x * e1.y - v1.y * e1.x))),
                     vec2(dot(pq2, pq2), s * (v2.x * e2.y - v2.y * e2.x)));
    return -sqrt(d.x) * sign(d.y);
}

float flatDistance(int shape, vec2 p) {
    if (shape == STAR) {
        return sdStar(p);
    }
    if (shape == CROSS) {
        return min(sdBox2(p, vec2(1.0, 0.32)), sdBox2(p, vec2(0.32, 1.0)));
    }
    if (shape == TRIANGLE) {
        return sdTriangle(p, vec2(0.0, 1.0), vec2(0.866, -0.5), vec2(-0.866, -0.5));
    }
    return length(p) - 1.0;
}

float hash12(vec2 p) {
    vec3 p3 = fract(vec3(p.xyx) * 0.1031);
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.x + p3.y) * p3.z);
}

// Smooth noise, for the shapes that move on their own
float valueNoise(vec2 p) {
    vec2 cell = floor(p);
    vec2 f = fract(p);
    f = f * f * (3.0 - 2.0 * f);
    float a = hash12(cell);
    float b = hash12(cell + vec2(1.0, 0.0));
    float c = hash12(cell + vec2(0.0, 1.0));
    float d = hash12(cell + vec2(1.0, 1.0));
    return mix(mix(a, b, f.x), mix(c, d, f.x), f.y);
}

// Three octaves of it: soft, cloudy edges
float fbm(vec2 p) {
    float sum = 0.0;
    float amount = 0.5;
    for (int i = 0; i < 3; i++) {
        sum += valueNoise(p) * amount;
        p *= 2.03;
        amount *= 0.5;
    }
    return sum;
}

// ── 3D shapes ───────────────────────────────────────────────────────

// Length of cones and beams (q space); matches LightShapeGeometry.length
float coneHeight(int shape, float radius) {
    if (shape == SPOTLIGHT) {
        return radius * 6.0;
    }
    if (shape == BEAM) {
        return radius * 16.0;
    }
    if (shape == FLASHLIGHT) {
        return radius * 12.0;
    }
    if (shape == SIREN) {
        return radius * 16.0;
    }
    if (shape == FIRE) {
        return radius * 4.0;
    }
    if (shape == LIGHTNING) {
        return radius * 10.0;
    }
    if (shape == AURORA) {
        return radius * 4.0;
    }
    if (shape == TORNADO) {
        return radius * 8.0;
    }
    if (shape == COMET) {
        return radius * 7.0;
    }
    if (shape == LASER_DOOR) {
        return radius * 2.4;
    }
    return radius * 2.0;
}

// Signed distance (q space) from q to the lit shape.
float shapeDistance(vec3 q, out vec3 toLight) {
    int shape = shapeId();
    float r = max(lightRadius(), 0.001);
    float thin = max(0.05, r * 0.08);
    float len = length(q);
    toLight = len > 1.0e-4 ? -q / len : vec3(0.0, 1.0, 0.0);

    if (shape == SPHERE) {
        return len - r;
    }
    if (shape == BOX) {
        vec3 d = abs(q) - vec3(r);
        return length(max(d, 0.0)) + min(max(d.x, max(d.y, d.z)), 0.0);
    }
    if (shape == PAD || shape == STAR || shape == CROSS || shape == TRIANGLE) {
        float d2 = flatDistance(shape, q.xz / r) * r;
        vec2 w = vec2(d2, abs(q.y) - thin);
        toLight = vec3(0.0, q.y > 0.0 ? -1.0 : 1.0, 0.0);
        return min(max(w.x, w.y), 0.0) + length(max(w, 0.0));
    }
    if (shape == RING) {
        float rho = length(q.xz);
        vec2 t = vec2(rho - r, q.y);
        vec3 nearest = rho > 1.0e-4 ? vec3(q.x / rho * r, 0.0, q.z / rho * r) : vec3(r, 0.0, 0.0);
        vec3 v = nearest - q;
        toLight = length(v) > 1.0e-4 ? normalize(v) : vec3(0.0, 1.0, 0.0);
        return length(t) - thin;
    }
    if (shape == FIRE) {
        float h = coneHeight(FIRE, r);
        float up = clamp(q.y / h, 0.0, 1.0);
        float time = Time * 1.3 + LightPhase;
        float rising = fbm(vec2(up * 3.1 - time * 1.7, LightPhase * 2.7)) - 0.5;
        float rising2 = fbm(vec2(up * 3.1 - time * 1.7, LightPhase * 2.7 + 8.4)) - 0.5;
        vec2 lean = vec2(rising, rising2) * r * 2.2 * up * up;
        float reach = 0.72 + 0.24 * fbm(vec2(time * 1.2, LightPhase + 21.0));
        float taper = pow(clamp(1.0 - up / reach, 0.0, 1.0), 1.15);
        float base = smoothstep(0.0, 0.14, up + 0.03);
        float around = atan(q.z - lean.y, q.x - lean.x);
        float swirl = fbm(vec2(around * 1.7 + up * 2.2, time * 1.5 + LightPhase)) - 0.5;
        float lick = 0.7 + 0.55 * fbm(vec2(up * 4.2 - time * 2.4, LightPhase + 3.1)) + 0.5 * swirl;
        float width = max(r * taper * base * lick, 1.0e-4);
        vec3 axis = vec3(lean.x, clamp(q.y, 0.0, h), lean.y) - q;
        toLight = length(axis) > 1.0e-4 ? normalize(axis) : vec3(0.0, 1.0, 0.0);
        float d = max(length(q.xz - lean) - width, max(q.y - h, -q.y - r * 0.3));
        return d * 0.5;
    }
    if (shape == PORTAL) {
        float rho = length(q.xz);
        float around = atan(q.z, q.x);
        float time = Time * 1.1 + LightPhase;
        float ringRadius = r * (1.0 + 0.14 * sin(around * 5.0 + time * 2.4) + 0.07 * sin(around * 3.0 - time * 1.7));
        float tube = thin * 2.4 * (0.75 + 0.45 * sin(around * 5.0 - time * 3.1));
        vec2 nearest = rho > 1.0e-4 ? q.xz / rho * ringRadius : vec2(ringRadius, 0.0);
        vec3 toRing = vec3(nearest.x, 0.0, nearest.y) - q;
        toLight = length(toRing) > 1.0e-4 ? normalize(toRing) : vec3(0.0, 1.0, 0.0);
        float ring = length(vec2(rho - ringRadius, q.y)) - tube;
        vec2 disc = vec2(rho - ringRadius * 0.82, abs(q.y) - thin * 0.7);
        return min(ring, min(max(disc.x, disc.y), 0.0) + length(max(disc, 0.0)));
    }
    if (shape == LIGHTNING) {
        float h = coneHeight(LIGHTNING, r);
        float up = clamp(q.y / h, 0.0, 1.0);
        float strike = floor(Time * 5.0 + LightPhase);
        vec2 kink = vec2(valueNoise(vec2(up * 7.0, strike)) - 0.5, valueNoise(vec2(up * 7.0, strike + 19.7)) - 0.5) * r * 4.0 * up;
        float core = thin * 2.0 + r * 0.55;
        vec3 axis = vec3(kink.x, clamp(q.y, 0.0, h), kink.y) - q;
        toLight = length(axis) > 1.0e-4 ? normalize(axis) : vec3(0.0, 1.0, 0.0);
        float bolt = max(length(q.xz - kink) - core, max(q.y - h, -q.y));
        float split = clamp((up - 0.35) / 0.45, 0.0, 1.0);
        vec2 away = vec2(valueNoise(vec2(strike, 5.2)) - 0.5, valueNoise(vec2(strike, 9.9)) - 0.5) * r * 6.0 * split;
        float branch = max(length(q.xz - kink - away) - core * 0.6, max(q.y - h * 0.8, -q.y + h * 0.3));
        return min(bolt, branch) * 0.7;
    }
    if (shape == AURORA) {
        float h = coneHeight(AURORA, r);
        float up = clamp(q.y / h, 0.0, 1.0);
        float time = Time * 0.5 + LightPhase;
        float across = q.x / max(r, 0.001);
        float wave = (sin(across * 2.2 + time * 1.7) * 0.4 + sin(across * 4.7 - time * 1.1) * 0.16
                + (fbm(vec2(across * 1.3, time * 0.8)) - 0.5) * 0.5) * r;
        float thickness = (thin * 2.0 + r * 0.16) * (1.0 - 0.85 * smoothstep(0.25, 1.0, up));
        float sheet = abs(q.z - wave) - max(thickness, 1.0e-4);
        float sides = abs(q.x) - r * (1.0 - 0.25 * up * up);
        toLight = vec3(0.0, 0.0, q.z > wave ? -1.0 : 1.0);
        return max(sheet, max(sides, max(q.y - h, -q.y))) * 0.8;
    }
    if (shape == LASER_DOOR) {
        float h = coneHeight(LASER_DOOR, r);
        float time = Time * 0.25 + LightPhase;
        float gapX = max(r * 0.3, 0.12);
        float gapY = max(r * 0.3, 0.12);
        float beam = max(r * 0.026, 0.014);
        float bars = abs(mod(q.x + gapX * 0.5, gapX) - gapX * 0.5) - beam;
        float rungs = abs(mod(q.y - time * gapY + gapY * 0.5, gapY) - gapY * 0.5) - beam;
        float edgeX = abs(abs(q.x) - r) - beam * 1.8;
        float edgeY = abs(abs(q.y - h * 0.5) - h * 0.5) - beam * 1.8;
        float frame = min(edgeX, edgeY);
        float lines = min(min(bars, rungs), frame);
        float sheet = abs(q.z) - max(r * 0.015, 0.012);
        float inside = max(abs(q.x) - r, max(q.y - h, -q.y));
        toLight = vec3(0.0, 0.0, q.z > 0.0 ? -1.0 : 1.0);
        return max(max(lines, sheet), inside);
    }
    if (shape == SINGULARITY) {
        float rho = length(q.xz);
        float around = atan(q.z, q.x);
        float time = Time * 1.2 + LightPhase;
        float outward = rho / max(r, 0.001);
        float spin = around * 2.0 + outward * 5.0 - time * 3.0;
        float arms = 0.45 + 0.55 * (0.5 + 0.5 * sin(spin));
        float band = abs(rho - r * 0.7) - r * 0.4 * arms;
        float plate = abs(q.y) - (thin * 2.0 + r * 0.08) * (1.0 - 0.7 * smoothstep(0.2, 1.1, outward));
        vec2 nearest = rho > 1.0e-4 ? q.xz / rho * r * 0.7 : vec2(r * 0.7, 0.0);
        vec3 toDisc = vec3(nearest.x, 0.0, nearest.y) - q;
        toLight = length(toDisc) > 1.0e-4 ? normalize(toDisc) : vec3(0.0, 1.0, 0.0);
        return max(max(band, plate), r * 0.26 - rho);
    }
    if (shape == RUNE) {
        float rho = length(q.xz);
        float around = atan(q.z, q.x);
        float time = Time * 0.7 + LightPhase;
        float beat = 1.0 + 0.03 * sin(time * 3.0);
        float slab = abs(q.y) - (thin * 1.6 + r * 0.04);
        float outer = abs(rho - r * beat) - r * 0.055;
        float middle = abs(rho - r * 0.62 * beat) - r * 0.04;
        float inner = abs(rho - r * 0.3) - r * 0.03;
        float sector = 0.7853982;
        float mark = abs(mod(around + time + sector * 0.5, sector) - sector * 0.5);
        float spokes = max(sin(mark) * rho - r * 0.035, max(rho - r * 0.98, r * 0.64 - rho));
        toLight = vec3(0.0, q.y > 0.0 ? -1.0 : 1.0, 0.0);
        return max(min(min(outer, middle), min(inner, spokes)), slab);
    }
    if (shape == FLARE) {
        float len2 = length(q);
        vec3 dir = len2 > 1.0e-4 ? q / len2 : vec3(0.0, 1.0, 0.0);
        float time = Time * 0.8 + LightPhase;
        float spike = fbm(vec2(dir.x * 3.2 + dir.z * 1.9, dir.y * 3.0 - time));
        float reach = r * (0.4 + 1.3 * smoothstep(0.3, 0.85, spike));
        toLight = -dir;
        return (len2 - reach) * 0.7;
    }
    if (shape == MIST) {
        float time = Time * 0.12 + LightPhase;
        float top = r * 0.4 * (0.5 + 0.9 * fbm(vec2(q.x * 0.5 + time, q.z * 0.5 - time * 0.8)));
        float body = max(q.y - top, -q.y - r * 0.12);
        float sides = length(q.xz) - r * (0.85 + 0.3 * fbm(vec2(atan(q.z, q.x) * 1.3, time * 0.6)));
        toLight = vec3(0.0, 1.0, 0.0);
        return max(body, sides) * 0.7;
    }
    if (shape == COMET) {
        float h = coneHeight(COMET, r);
        float up = clamp(q.y / h, 0.0, 1.0);
        float time = Time * 1.5 + LightPhase;
        vec2 drift = vec2(fbm(vec2(up * 2.4 - time, LightPhase)) - 0.5, fbm(vec2(up * 2.4 - time, LightPhase + 5.1)) - 0.5) * r * 2.0 * up;
        float width = r * pow(clamp(1.0 - up, 0.0, 1.0), 1.3) * (0.75 + 0.5 * fbm(vec2(up * 3.6 - time * 1.6, LightPhase + 2.0)));
        float tail = max(length(q.xz - drift) - max(width, 1.0e-4), max(q.y - h, -q.y));
        float head = length(q) - r * (0.9 + 0.08 * sin(time * 4.0));
        float len2 = length(q);
        toLight = len2 > 1.0e-4 ? -q / len2 : vec3(0.0, 1.0, 0.0);
        return min(head, tail * 0.8);
    }
    if (shape == RIPPLE) {
        float rho = length(q.xz);
        float outward = rho / max(r, 0.001);
        float time = Time * 1.4 + LightPhase;
        float wave = sin(outward * 3.4 - time * 2.2) * 0.5 + 0.5;
        float lift = r * 0.7 * smoothstep(0.2, 1.0, outward) * (0.25 + 0.75 * wave);
        float sheet = abs(q.y - lift) - (thin * 1.8 + r * 0.05);
        toLight = vec3(0.0, q.y > lift ? -1.0 : 1.0, 0.0);
        return max(sheet, rho - r);
    }
    if (shape == PLASMA) {
        float len2 = length(q);
        vec3 dir = len2 > 1.0e-4 ? q / len2 : vec3(0.0, 1.0, 0.0);
        float time = Time * 0.7 + LightPhase;
        float boil = fbm(vec2(dir.x * 2.6 + time, dir.y * 2.2 - dir.z * 1.9 + time * 0.6)) - 0.5;
        toLight = -dir;
        return len2 - r * (1.0 + 0.4 * boil);
    }
    if (shape == TORNADO) {
        float h = coneHeight(TORNADO, r);
        float up = clamp(q.y / h, 0.0, 1.0);
        float time = Time * 1.0 + LightPhase;
        float twist = up * 5.5 - time * 2.6;
        vec2 middle = vec2(cos(twist), sin(twist)) * r * 0.4 * up;
        float width = r * (0.2 + 1.2 * up * up);
        float wall = abs(length(q.xz - middle) - width) - (thin * 2.0 + r * 0.14);
        vec3 axis = vec3(middle.x, clamp(q.y, 0.0, h), middle.y) - q;
        toLight = length(axis) > 1.0e-4 ? normalize(axis) : vec3(0.0, 1.0, 0.0);
        return max(wall, max(q.y - h, -q.y)) * 0.8;
    }
    float height = coneHeight(shape, r);
    vec2 p = vec2(length(q.xz), q.y);
    if (shape == BEAM) {
        vec3 axis = vec3(0.0, clamp(q.y, 0.0, height), 0.0) - q;
        toLight = length(axis) > 1.0e-4 ? normalize(axis) : vec3(0.0, 1.0, 0.0);
        float straight = height * 0.72;
        vec2 w = vec2(p.x - r, abs(q.y - straight * 0.5) - straight * 0.5);
        float body = min(max(w.x, w.y), 0.0) + length(max(w, 0.0));
        float point = sdTriangle(p, vec2(-r, straight), vec2(r, straight), vec2(0.0, height));
        return min(body, point);
    }
    float width = height * coneSpread();
    if (shape == INVERTED_CONE) {
        toLight = vec3(0.0, q.y < 0.0 ? 1.0 : -1.0, 0.0);
        return sdTriangle(p, vec2(-width, 0.0), vec2(width, 0.0), vec2(0.0, height));
    }
    // CONE, SPOTLIGHT and FLASHLIGHT: tip at the light, opening along Y
    return sdTriangle(p, vec2(0.0, 0.0), vec2(width, height), vec2(-width, height));
}

// A torch: bright centre, faint dark reflector ring, soft rim and wide spill around it, dimming with distance.
float flashlightLight(vec3 q) {
    float r = max(lightRadius(), 0.001);
    float reach = coneHeight(FLASHLIGHT, r);
    float t = q.y / reach;
    if (t <= 0.0 || t >= 1.0) {
        return 0.0;
    }
    float x = length(q.xz) / (q.y * coneSpread());
    float soft = min(0.08 + blurDistance() * 0.2, 1.5);
    float core = 1.0 - smoothstep(1.0 - soft, 1.0 + soft, x);
    float hot = 1.0 + 1.6 * exp(-x * x * 9.0);
    float ringX = (x - 0.75) / 0.08;
    float ring = 1.0 - 0.28 * exp(-ringX * ringX);
    float spill = 0.34 * (1.0 - smoothstep(0.8, 2.8, x)) * (1.0 - 0.4 * t);
    float fade = 1.0 / (1.0 + t * t * 10.0);
    float ends = smoothstep(0.0, 0.015, t) * (1.0 - smoothstep(0.7, 1.0, t));
    return (core * hot * ring + spill) * fade * ends;
}

// A warning light: glowing core and two opposite beams along X that sweep as the light turns around Y.
float sirenLight(vec3 q) {
    float r = max(lightRadius(), 0.001);
    float reach = coneHeight(SIREN, r);
    float d = length(q);
    float coreSize = r * 0.35;
    float core = 1.0 - smoothstep(coreSize, coreSize + blurDistance() * 0.5 + r * 0.6, d);
    float along = abs(q.x);
    float t = along / reach;
    if (t >= 1.0) {
        return core * 1.3;
    }
    float across = length(q.yz) / max(along, 1.0e-3) / coneSpread();
    float soft = min(0.15 + blurDistance() * 0.2, 1.5);
    float beam = 1.0 - smoothstep(1.0 - soft, 1.0 + soft, across);
    beam *= 1.0 + 0.7 * exp(-across * across * 4.0);
    beam *= smoothstep(0.0, 0.03, t) * (1.0 - smoothstep(0.6, 1.0, t)) / (1.0 + t * t * 3.0);
    return max(core * 1.3, beam * 2.0);
}

// Extra shading inside the shape: the spotlight has a hot centre and weakens with distance
float interiorShade(vec3 q) {
    int shape = shapeId();
    if (shape == FIRE) {
        float up = clamp(q.y / coneHeight(FIRE, max(lightRadius(), 0.001)), 0.0, 1.0);
        return mix(1.8, 0.0, pow(up, 0.7));
    }
    if (shape == PLASMA) {
        return 1.3;
    }
    if (shape == FLARE) {
        return mix(1.7, 0.6, clamp(length(q) / (max(lightRadius(), 0.001) * 1.3), 0.0, 1.0));
    }
    if (shape == COMET) {
        return mix(1.8, 0.15, clamp(q.y / coneHeight(COMET, max(lightRadius(), 0.001)), 0.0, 1.0));
    }
    if (shape == MIST) {
        return 0.8;
    }
    if (shape == LASER_DOOR) {
        return 1.25;
    }
    if (shape != SPOTLIGHT) {
        return 1.0;
    }
    float r = max(lightRadius(), 0.001);
    float height = coneHeight(shape, r);
    float t = clamp(q.y / height, 0.0, 1.0);
    float width = max(height * coneSpread() * t, 1.0e-3);
    float across = length(q.xz) / width;
    return mix(1.35, 0.75, clamp(across * across, 0.0, 1.0)) * mix(1.0, 0.5, t);
}

float falloff(float x) {
    x = clamp(x, 0.0, 1.0);
    float s = 1.0 - x * x;
    return s * s;
}

// Cones and spotlights blur more the further the light has travelled
float blurAt(vec3 q) {
    int shape = shapeId();
    if (shape == FIRE) {
        float up = clamp(q.y / coneHeight(FIRE, max(lightRadius(), 0.001)), 0.0, 1.0);
        return blurDistance() * (0.45 + 2.4 * up * up);
    }
    if (shape == COMET) {
        float up = clamp(q.y / coneHeight(COMET, max(lightRadius(), 0.001)), 0.0, 1.0);
        return blurDistance() * (0.4 + 2.6 * up * up);
    }
    if (shape != CONE && shape != SPOTLIGHT) {
        return blurDistance();
    }
    float t = q.y / coneHeight(shape, max(lightRadius(), 0.001));
    return blurDistance() * clamp(0.25 + t, 0.25, 1.25);
}

// How lit q is: 1 inside the shape, blurring to 0 over `distance` past it (hard edge when distance is 0)
float coverageAt(vec3 q, float d) {
    if (d <= 0.0) {
        return 1.0;
    }
    float blur = blurAt(q);
    if (blur <= 0.0) {
        return 1.0 - smoothstep(0.0, 0.03, d);
    }
    return falloff(d / blur);
}

float coverage(float d) {
    if (d <= 0.0) {
        return 1.0;
    }
    float blur = blurDistance();
    if (blur <= 0.0) {
        return 1.0 - smoothstep(0.0, 0.03, d);
    }
    return falloff(d / blur);
}

float interleavedNoise(vec2 position) {
    return fract(52.9829189 * fract(dot(position, vec2(0.06711056, 0.00583715))));
}

// How much a light darkens: dark colors darken what they light (black is pure darkness)
float darkening(float amount) {
    float intensity = LightColor.w;
    if (intensity < 0.0) {
        return clamp(amount * -intensity, 0.0, 1.0);
    }
    float brightness = max(LightColor.r, max(LightColor.g, LightColor.b));
    return clamp(amount * (1.0 - brightness) * min(intensity, 1.0), 0.0, 1.0);
}

// ── Solid blocks between a point and the light (lights that do not pass through blocks) ──

uniform sampler3D Occupancy;
// Fine 64-bit Dual-AABB occupancy (GL_RG32UI):
//   r (bits 0..23)  = primary 1/16-block AABB #0 (6 x 4-bit nibbles: minX,minY,minZ,maxX-1,maxY-1,maxZ-1)
//   r (bit 24)      = hasBox0 (0x01000000u), r (bit 25) = hasBox1 (0x02000000u)
//   g (bits 0..23)  = secondary 1/16-block AABB #1
uniform usampler3D OccupancyFine;
// 1: this light is stopped by solid blocks (Occupancy holds the blocks around it)
uniform int Occluded;
// 1: blockStep == 1 and OccupancyFine is bound on unit 8 for exact 1/16-block Dual-AABB partial-block shadows
uniform int HasFineOccupancy;
// 1: skip screen-space contactShadow() for this light (e.g. chemlights)
uniform int uSkipContactShadow;
// Dynamic DDA cell step budget scaled to this light's occlusion grid size (48..192)
uniform int uOccStepBudget;
// Corner of the block grid (relative to the camera in world space, or 0 in VS2 ship mode) and its size in texels
uniform vec3 OccupancyOrigin;
uniform vec3 OccupancySize;
// World blocks per 3D occupancy texel: 1.0 (exact 1/16-block Dual-AABB, +-26 bl), 2.0 (1.0-block, +-52 bl), 4.0 (2.0-block, +-104 bl)
uniform float uOccVoxelScale;
// FrontMine VS2 shipyard occlusion extension:
// When uOccIsShip != 0, Occupancy holds blocks in VS2 shipyard space (grid-local 0..OccupancySize * uOccVoxelScale),
// and uOccWorldToShip transforms camera-relative world coordinates into grid-local shipyard coordinates
// (composed in double precision on CPU as T(-gridMin) * worldToShip * T(cameraPos) to avoid float32 loss).
uniform int uOccIsShip;
uniform mat4 uOccWorldToShip;

// Cells are half-texels (octants): the texel they belong to
ivec3 blockOf(ivec3 cell) {
    return ivec3(floor(vec3(cell) * 0.5));
}

// Unpacks a 24-bit 1/16-block AABB from a uint word:
// bits 0..3=minX, 4..7=minY, 8..11=minZ, 12..15=maxX-1, 16..19=maxY-1, 20..23=maxZ-1.
void unpackFineBox(uint packed, out vec3 bMin, out vec3 bMax) {
    bMin = vec3(
        float(packed & 15u),
        float((packed >> 4u) & 15u),
        float((packed >> 8u) & 15u)
    ) * 0.0625;
    bMax = vec3(
        float(((packed >> 12u) & 15u) + 1u),
        float(((packed >> 16u) & 15u) + 1u),
        float(((packed >> 20u) & 15u) + 1u)
    ) * 0.0625;
}

// Branchless analytical ray-vs-AABB slab intersection in block-local space [0, 1]^3.
bool rayBoxHit(vec3 originInBlock, vec3 invDir, float tMin, float tMax, vec3 boxMin, vec3 boxMax) {
    vec3 t0 = (boxMin - originInBlock) * invDir;
    vec3 t1 = (boxMax - originInBlock) * invDir;
    vec3 tSmall = min(t0, t1);
    vec3 tBig = max(t0, t1);
    float enter = max(tMin, max(tSmall.x, max(tSmall.y, tSmall.z)));
    float exit = min(tMax, min(tBig.x, min(tBig.y, tBig.z)));
    return exit > enter;
}

// 1x1x1 block hierarchical DDA + exact analytical 1/16-block Dual-AABB slab raycast (blockStep == 1):
//   - Level 2 (Occupancy mip 1): skips empty 2x2x2-block macro-voxels in 1 jump
//   - Level 1 (Occupancy mip 0): skips empty 1x1x1 blocks immediately; hits exact full cubes (255) in 1 read
//   - Level 0 (OccupancyFine GL_RG32UI): analytical slab test against up to 2 exact 1/16-block AABBs for partial blocks
float blockVisibilityFine(vec3 pFrom, vec3 pTo, int maxCells) {
    vec3 a = pFrom - OccupancyOrigin;
    vec3 b = pTo - OccupancyOrigin;
    vec3 gridLimit = OccupancySize;
    if ((a.x < 0.0 && b.x < 0.0) || (a.y < 0.0 && b.y < 0.0) || (a.z < 0.0 && b.z < 0.0)
            || (a.x >= gridLimit.x && b.x >= gridLimit.x)
            || (a.y >= gridLimit.y && b.y >= gridLimit.y)
            || (a.z >= gridLimit.z && b.z >= gridLimit.z)) {
        return 1.0;
    }
    vec3 delta = b - a;
    float total = length(delta);
    if (total < 1.0e-4) {
        return 1.0;
    }
    vec3 dir = delta / total;
    ivec3 stepDir = ivec3(
        abs(dir.x) < 1.0e-6 ? 0 : (dir.x > 0.0 ? 1 : -1),
        abs(dir.y) < 1.0e-6 ? 0 : (dir.y > 0.0 ? 1 : -1),
        abs(dir.z) < 1.0e-6 ? 0 : (dir.z > 0.0 ? 1 : -1)
    );
    vec3 safeDir = vec3(
        stepDir.x == 0 ? 1.0e-6 : dir.x,
        stepDir.y == 0 ? 1.0e-6 : dir.y,
        stepDir.z == 0 ? 1.0e-6 : dir.z
    );
    vec3 invDir = 1.0 / safeDir;
    vec3 t0s = (vec3(0.0) - a) * invDir;
    vec3 t1s = (gridLimit - a) * invDir;
    vec3 tNear = min(t0s, t1s);
    vec3 tFar = max(t0s, t1s);
    float tEnter = max(max(tNear.x, tNear.y), tNear.z);
    float tLeave = min(min(tFar.x, tFar.y), tFar.z);
    if (tLeave < 0.0 || tEnter > min(total, tLeave)) {
        return 1.0;
    }
    bool startedOutside = tEnter > 0.0;
    float tEnd = min(total, tLeave);
    if (startedOutside) {
        float tShift = tEnter + 1.0e-3;
        a += dir * tShift;
        tEnd -= tShift;
    }
    if (tEnd <= 1.0e-4) {
        return 1.0;
    }
    ivec3 occSizeI = ivec3(OccupancySize);
    ivec3 block = ivec3(floor(a));
    ivec3 startBlock = block;
    ivec3 lastBlock = ivec3(floor(b));
    if (!startedOutside && startBlock == lastBlock) {
        return 1.0;
    }
    vec3 tDelta = abs(invDir);
    vec3 boundary = vec3(block) + max(vec3(stepDir), vec3(0.0));
    vec3 tMax = (boundary - a) * invDir;
    tMax = mix(tMax, vec3(1.0e9), equal(stepDir, ivec3(0)));
    int limit = min(maxCells, int(ceil(tEnd * 1.8)) + 4);
    ivec3 mipSizeI = max(occSizeI / 2, ivec3(1));
    bool hasMip = all(greaterThanEqual(occSizeI, ivec3(2)));
    ivec3 lastMacro = lastBlock >> 1;
    ivec3 cachedMacro = ivec3(-999999);
    bool cachedMacroEmpty = false;
    float tCurr = 0.0;
    for (int i = 0; i < limit; i++) {
        if (tCurr >= tEnd) {
            return 1.0;
        }
        if (block == lastBlock) {
            return 1.0;
        }
        float tNext = min(tMax.x, min(tMax.y, tMax.z));
        if (all(greaterThanEqual(block, ivec3(0))) && all(lessThan(block, occSizeI))) {
            bool isStart = !startedOutside && (block == startBlock);
            bool skipBlockTest = false;
            if (hasMip && !isStart) {
                ivec3 macro = block >> 1;
                if (macro != cachedMacro) {
                    cachedMacro = macro;
                    if (all(greaterThanEqual(macro, ivec3(0))) && all(lessThan(macro, mipSizeI))) {
                        cachedMacroEmpty = texelFetch(Occupancy, macro, 1).r <= 0.0;
                    } else {
                        cachedMacroEmpty = false;
                    }
                }
                if (cachedMacroEmpty) {
                    if (macro != lastMacro) {
                        vec3 macroEdge = vec3(macro + max(stepDir, ivec3(0))) * 2.0;
                        vec3 tMacro = (macroEdge - a) * invDir;
                        tMacro = mix(tMacro, vec3(1.0e9), equal(stepDir, ivec3(0)));
                        float tExit = min(tMacro.x, min(tMacro.y, tMacro.z));
                        if (tExit >= tEnd) {
                            return 1.0;
                        }
                        if (tExit > tNext + 1.0e-4) {
                            tCurr = tExit + 1.0e-4;
                            vec3 nextP = a + dir * tCurr;
                            block = ivec3(floor(nextP));
                            vec3 nextBnd = vec3(block) + max(vec3(stepDir), vec3(0.0));
                            tMax = (nextBnd - a) * invDir;
                            tMax = mix(tMax, vec3(1.0e9), equal(stepDir, ivec3(0)));
                            continue;
                        }
                    }
                    skipBlockTest = true;
                }
            }
            if (!skipBlockTest) {
                float stored = texelFetch(Occupancy, block, 0).r;
                int mask = stored <= 0.0 ? 0 : int(stored * 255.0 + 0.5);
                if (mask == 255) {
                    if (!isStart) {
                        return 0.0;
                    }
                } else if (mask != 0) {
                    uvec2 packed = texelFetch(OccupancyFine, block, 0).rg;
                    // Self-shadow guard on startBlock: rays leaving a partial face never self-hit,
                    // while rays crossing through a stair step/slab/fence solid half shadow cleanly.
                    float tMinBlock = isStart ? max(tCurr, 0.035) : tCurr;
                    float tMaxBlock = min(tNext, tEnd);
                    if (tMaxBlock > tMinBlock) {
                        vec3 originInBlock = a - vec3(block);
                        if ((packed.x & 0x01000000u) != 0u) {
                            vec3 bMin0, bMax0;
                            unpackFineBox(packed.x, bMin0, bMax0);
                            if (rayBoxHit(originInBlock, invDir, tMinBlock, tMaxBlock, bMin0, bMax0)) {
                                return 0.0;
                            }
                        }
                        if ((packed.x & 0x02000000u) != 0u) {
                            vec3 bMin1, bMax1;
                            unpackFineBox(packed.y, bMin1, bMax1);
                            if (rayBoxHit(originInBlock, invDir, tMinBlock, tMaxBlock, bMin1, bMax1)) {
                                return 0.0;
                            }
                        }
                    }
                }
            }
        }
        if (tMax.x < tMax.y && tMax.x < tMax.z) {
            tCurr = tMax.x;
            tMax.x += tDelta.x;
            block.x += stepDir.x;
        } else if (tMax.y < tMax.z) {
            tCurr = tMax.y;
            tMax.y += tDelta.y;
            block.y += stepDir.y;
        } else {
            tCurr = tMax.z;
            tMax.z += tDelta.z;
            block.z += stepDir.z;
        }
    }
    return 1.0;
}

// Tests whether a single octant cell in [0, occSizeI * 2) is occupied.
bool isCellSolid(ivec3 c, ivec3 occSizeI) {
    ivec3 blk = blockOf(c);
    if (any(lessThan(blk, ivec3(0))) || any(greaterThanEqual(blk, occSizeI))) {
        return false;
    }
    float stored = texelFetch(Occupancy, blk, 0).r;
    int mask = stored <= 0.0 ? 0 : int(stored * 255.0 + 0.5);
    if (mask == 0) {
        return false;
    }
    if (mask == 255) {
        return true;
    }
    ivec3 inner = c - blk * 2;
    return (mask & (1 << (inner.x + inner.y * 2 + inner.z * 4))) != 0;
}

// 1 when nothing solid lies between `from` and `to` (camera-relative), else 0. Uses exact 1/16-block
// Dual-AABB analytical raycast when HasFineOccupancy == 1 (blockStep == 1, +-26 bl), or adaptive
// 1.0/2.0-block cells for larger lights (blockStep == 2 / 4, up to +-104 bl) without turn-away disappearance.
// For VS2 ship lights (uOccIsShip != 0), both ray endpoints are transformed into grid-local shipyard space so ship
// bulkheads/doors cast accurate shadows onto both the ship and the static world with zero grid rebuilds on motion.
float blockVisibility(vec3 from, vec3 to, int maxCells) {
    if (Occluded == 0) {
        return 1.0;
    }
    vec3 pFrom = uOccIsShip != 0 ? (uOccWorldToShip * vec4(from, 1.0)).xyz : from;
    vec3 pTo = uOccIsShip != 0 ? (uOccWorldToShip * vec4(to, 1.0)).xyz : to;
    if (HasFineOccupancy == 1) {
        return blockVisibilityFine(pFrom, pTo, maxCells);
    }
    float voxelScale = max(uOccVoxelScale, 1.0);
    float invScale = 1.0 / voxelScale;
    // Map grid-relative world coords into octant-cell space [0, OccupancySize * 2.0]
    vec3 a = (pFrom - OccupancyOrigin) * (2.0 * invScale);
    vec3 b = (pTo - OccupancyOrigin) * (2.0 * invScale);
    vec3 gridLimit = OccupancySize * 2.0;
    // Fast AABB reject: if both endpoints lie outside the same side of the grid, no voxel can be hit
    if ((a.x < 0.0 && b.x < 0.0) || (a.y < 0.0 && b.y < 0.0) || (a.z < 0.0 && b.z < 0.0)
            || (a.x >= gridLimit.x && b.x >= gridLimit.x)
            || (a.y >= gridLimit.y && b.y >= gridLimit.y)
            || (a.z >= gridLimit.z && b.z >= gridLimit.z)) {
        return 1.0;
    }
    ivec3 occSizeI = ivec3(OccupancySize);
    ivec3 origStartCell = ivec3(floor(a));
    ivec3 lastCell = ivec3(floor(b));
    ivec3 lastBlock = blockOf(lastCell);
    // For 2-block coarse grids (uOccVoxelScale == 4), a 1-block floor/wall occupies half of its 2-block cell;
    // if the surface start point sits inside that solid cell, nudge it across the nearest open cell face so
    // shallow rays along floors/walls never self-shadow while keeping 1-block occluders crisp.
    if (voxelScale > 2.5 && isCellSolid(origStartCell, occSizeI)) {
        vec3 frac = a - vec3(origStartCell);
        int sx = frac.x >= 0.5 ? 1 : -1;
        int sy = frac.y >= 0.5 ? 1 : -1;
        int sz = frac.z >= 0.5 ? 1 : -1;
        float dx = sx > 0 ? (1.0 - frac.x) : frac.x;
        float dy = sy > 0 ? (1.0 - frac.y) : frac.y;
        float dz = sz > 0 ? (1.0 - frac.z) : frac.z;
        float bestD = 2.0;
        int bestAxis = -1;
        if (!isCellSolid(origStartCell + ivec3(sx, 0, 0), occSizeI) && dx < bestD) {
            bestD = dx;
            bestAxis = 0;
        }
        if (!isCellSolid(origStartCell + ivec3(0, sy, 0), occSizeI) && dy < bestD) {
            bestD = dy;
            bestAxis = 1;
        }
        if (!isCellSolid(origStartCell + ivec3(0, 0, sz), occSizeI) && dz < bestD) {
            bestD = dz;
            bestAxis = 2;
        }
        if (bestAxis == 0) {
            a.x = float(origStartCell.x) + (sx > 0 ? 1.02 : -0.02);
        } else if (bestAxis == 1) {
            a.y = float(origStartCell.y) + (sy > 0 ? 1.02 : -0.02);
        } else if (bestAxis == 2) {
            a.z = float(origStartCell.z) + (sz > 0 ? 1.02 : -0.02);
        }
        if (bestAxis >= 0) {
            origStartCell = ivec3(floor(a));
        }
    }
    vec3 delta = b - a;
    float total = length(delta);
    if (total < 1.0e-4 || origStartCell == lastCell) {
        return 1.0;
    }
    vec3 dir = delta / total;
    // True only when the normal-biased start still sits inside a solid octant (e.g. lit front face of a thin
    // door/trapdoor/fence); false on slabs, stairs, full blocks, and back faces so intra-block shadows stay exact.
    bool startSolid = isCellSolid(origStartCell, occSizeI);
    // W1: clip ray entry onto [0, gridLimit] AABB so distant surfaces beyond the grid jump
    // straight into the 3D occupancy grid instead of burning iterations in out-of-bounds air.
    vec3 invDir = 1.0 / mix(dir, vec3(1.0e-6), lessThan(abs(dir), vec3(1.0e-6)));
    vec3 t0s = (vec3(0.0) - a) * invDir;
    vec3 t1s = (gridLimit - a) * invDir;
    vec3 tNear = min(t0s, t1s);
    vec3 tFar = max(t0s, t1s);
    float tEnter = max(max(tNear.x, tNear.y), tNear.z);
    float tLeave = min(min(tFar.x, tFar.y), tFar.z);
    if (tLeave < 0.0 || tEnter > min(total, tLeave)) {
        return 1.0;
    }
    if (tEnter > 0.0) {
        // Step just onto the grid entry boundary (keeping origStartCell outside so the entry voxel IS tested)
        a = a + dir * (tEnter - 1.0e-3);
        total = max(0.0, total - (tEnter - 1.0e-3));
    }
    ivec3 cell = ivec3(floor(a));
    ivec3 stepDir = ivec3(sign(dir));
    vec3 tDelta = 1.0 / max(abs(dir), vec3(1.0e-6));
    vec3 boundary = vec3(cell) + max(vec3(stepDir), vec3(0.0));
    vec3 tMax = abs(boundary - a) * tDelta;
    tMax = mix(tMax, vec3(1.0e9), equal(stepDir, ivec3(0)));
    // Hierarchical 2-level DDA: level 1 (2x2x2 texels = 4x4x4 octant cells) skips empty air in one jump,
    // descending to level 0 octant precision only inside non-empty macro-voxels.
    int limit = min(maxCells, int(ceil(total * 1.8)) + 4);
    ivec3 mipSizeI = max(occSizeI / 2, ivec3(1));
    bool hasMip = all(greaterThanEqual(occSizeI, ivec3(2)));
    ivec3 startMacro = blockOf(origStartCell) >> 1;
    ivec3 lastMacro = lastBlock >> 1;
    ivec3 cachedMacro = ivec3(-999999);
    bool cachedMacroEmpty = false;
    ivec3 cachedBlock = ivec3(-999999);
    int cachedMask = 0;
    for (int i = 0; i < limit; i++) {
        float t;
        if (tMax.x < tMax.y && tMax.x < tMax.z) {
            t = tMax.x;
            tMax.x += tDelta.x;
            cell.x += stepDir.x;
        } else if (tMax.y < tMax.z) {
            t = tMax.y;
            tMax.y += tDelta.y;
            cell.y += stepDir.y;
        } else {
            t = tMax.z;
            tMax.z += tDelta.z;
            cell.z += stepDir.z;
        }
        if (t >= total) {
            return 1.0;
        }
        ivec3 block = blockOf(cell);
        if (voxelScale <= 1.5) {
            if (block == lastBlock) {
                return 1.0;
            }
        } else if (cell == lastCell) {
            return 1.0;
        }
        if (cell == origStartCell) {
            continue;
        }
        if (startSolid && t < 1.05) {
            continue;
        }
        if (any(lessThan(block, ivec3(0))) || any(greaterThanEqual(block, occSizeI))) {
            continue;
        }
        if (hasMip) {
            ivec3 macro = block >> 1;
            if (macro != cachedMacro) {
                cachedMacro = macro;
                if (all(greaterThanEqual(macro, ivec3(0))) && all(lessThan(macro, mipSizeI))) {
                    cachedMacroEmpty = texelFetch(Occupancy, macro, 1).r <= 0.0;
                } else {
                    cachedMacroEmpty = false;
                }
            }
            if (cachedMacroEmpty) {
                // Coarse empty-space skip (B1 fix): jump to tExit - 1e-3 (last octant cell inside the
                // empty macro cell) so the next DDA step crosses into and TESTS the first voxel of the next cell.
                if (macro != startMacro && macro != lastMacro) {
                    vec3 macroEdge = vec3(macro + max(stepDir, ivec3(0))) * 4.0;
                    vec3 tMacro = abs(macroEdge - a) * tDelta;
                    tMacro = mix(tMacro, vec3(1.0e9), equal(stepDir, ivec3(0)));
                    float tExit = min(tMacro.x, min(tMacro.y, tMacro.z));
                    if (tExit >= total) {
                        return 1.0;
                    }
                    if (tExit > t + 0.5) {
                        vec3 nextP = a + dir * (tExit - 1.0e-3);
                        cell = ivec3(floor(nextP));
                        vec3 nextBnd = vec3(cell) + max(vec3(stepDir), vec3(0.0));
                        tMax = abs(nextBnd - a) * tDelta;
                        tMax = mix(tMax, vec3(1.0e9), equal(stepDir, ivec3(0)));
                    }
                }
                continue;
            }
        }
        if (block != cachedBlock) {
            cachedBlock = block;
            float stored = texelFetch(Occupancy, block, 0).r;
            cachedMask = stored <= 0.0 ? 0 : int(stored * 255.0 + 0.5);
        }
        if (cachedMask != 0) {
            if (cachedMask == 255) {
                return 0.0;
            }
            ivec3 inner = cell - block * 2;
            if ((cachedMask & (1 << (inner.x + inner.y * 2 + inner.z * 4))) != 0) {
                return 0.0;
            }
        }
    }
    return 1.0;
}

// True when camera-relative point `p` lies outside the 3D voxel occupancy grid (triggers distant SSRS fallback).
bool outsideOccupancyGrid(vec3 p) {
    vec3 q = uOccIsShip != 0 ? (uOccWorldToShip * vec4(p, 1.0)).xyz : p;
    vec3 rel = (q - OccupancyOrigin) / max(uOccVoxelScale, 1.0);
    return any(lessThan(rel, vec3(0.0))) || any(greaterThanEqual(rel, OccupancySize));
}

// Hybrid Screen-Space Raymarched Shadows (SSRS) for distant surfaces beyond the 3D occupancy grid (>24 blocks).
// Marches 10 jittered steps along the surface->light segment in view/clip space against the G-Buffer depth.
float screenSpaceShadow(vec3 worldPos, vec3 lightPos, vec2 fragCoord) {
    vec3 delta = lightPos - worldPos;
    float dist = length(delta);
    if (dist < 0.25) {
        return 1.0;
    }
    // Cap march span to 48 blocks so step spacing stays fine enough to catch 1-block pillars/walls
    float marchDist = min(dist, 48.0);
    vec3 dir = delta / dist;
    mat3 worldToView = transpose(ViewToWorld);
    float jitter = interleavedNoise(fragCoord);
    const int SSRS_STEPS = 10;
    float stepLen = marchDist / float(SSRS_STEPS);
    float shadow = 1.0;
    for (int i = 0; i < SSRS_STEPS; i++) {
        float t = (float(i) + 0.35 + jitter * 0.65) * stepLen;
        if (t >= dist - 0.35) {
            break;
        }
        vec3 sampleWorld = worldPos + dir * t;
        vec3 pView = worldToView * sampleWorld + WorldEye;
        if (pView.z >= -0.08) {
            continue;
        }
        vec4 clip = WorldProjection * vec4(pView, 1.0);
        if (clip.w <= 1.0e-4) {
            continue;
        }
        vec2 suv = (clip.xy / clip.w) * 0.5 + 0.5;
        if (suv.x < 0.01 || suv.x > 0.99 || suv.y < 0.01 || suv.y > 0.99) {
            break;
        }
        float stored = texture(GBuffer, suv).a;
        if (stored <= 0.0) {
            continue; // sky or first-person hand
        }
        float rayDepth = -pView.z;
        float diff = rayDepth - stored;
        float bias = max(0.18, rayDepth * 0.012);
        float thickness = max(1.6, stepLen * 1.45);
        if (diff > bias && diff < thickness) {
            // Smooth edge fade near screen border so shadows never pop harshly when panning
            float edge = min(min(suv.x, 1.0 - suv.x), min(suv.y, 1.0 - suv.y));
            float edgeFade = smoothstep(0.01, 0.08, edge);
            shadow = min(shadow, 1.0 - edgeFade);
            if (shadow <= 0.02) {
                return 0.0;
            }
        }
    }
    return shadow;
}

// Fast 10-step short-range screen-space contact shadow (0.09..4.0 blocks) against G-Buffer depth.
// Captures pixel-accurate shadows for sub-0.25-block on-screen geometry (iron bars, fence rails,
// chains, glass mullions, stair edges, 3D props, and mobs) with zero flat-surface self-shadowing
// and adjacent-texel validation to eliminate 1px floating particle shadows.
float contactShadow(vec3 worldPos, vec3 normal, vec3 lightPos, vec2 uv, vec2 fragCoord, vec2 targetSize) {
    vec3 delta = lightPos - worldPos;
    float dist = length(delta);
    if (dist < 0.22) {
        return 1.0;
    }
    vec3 dir = delta / dist;
    if (dot(normal, dir) <= 0.08) {
        return 1.0;
    }
    mat3 worldToView = transpose(ViewToWorld);
    vec3 surfView = worldToView * worldPos + WorldEye;
    float surfDepth = -surfView.z;
    if (surfDepth <= 0.1 || surfDepth >= 48.0) {
        return 1.0;
    }
    float maxRange = min(4.0, dist - 0.14);
    if (maxRange <= 0.09) {
        return 1.0;
    }
    float distFade = 1.0 - smoothstep(32.0, 48.0, surfDepth);
    float nBias = 0.035 + surfDepth * 0.0012;
    vec3 origin = worldPos + normal * nBias;
    float jitter = interleavedNoise(fragCoord);
    const int CS_STEPS = 10;
    float span = maxRange - 0.09;
    vec2 neighborDx = vec2(1.5 / max(ScreenSize.x, 1.0), 0.0);
    vec2 neighborDy = vec2(0.0, 1.5 / max(ScreenSize.y, 1.0));
    float shadow = 1.0;
    for (int i = 0; i < CS_STEPS; i++) {
        float f = (float(i) + 0.3 + jitter * 0.7) / float(CS_STEPS);
        float t = 0.09 + span * mix(f, f * f, 0.55);
        vec3 sampleWorld = origin + dir * t;
        vec3 pView = worldToView * sampleWorld + WorldEye;
        if (pView.z >= -0.08) {
            continue;
        }
        vec4 clip = WorldProjection * vec4(pView, 1.0);
        if (clip.w <= 1.0e-4) {
            continue;
        }
        vec2 suv = (clip.xy / clip.w) * 0.5 + 0.5;
        if (suv.x < 0.005 || suv.x > 0.995 || suv.y < 0.005 || suv.y > 0.995) {
            break;
        }
        // Never self-occlude against the origin pixel's own G-Buffer texel
        if (all(lessThan(abs((suv - uv) * targetSize), vec2(1.0)))) {
            continue;
        }
        float stored = texture(GBuffer, suv).a;
        if (stored <= 0.0) {
            continue; // sky or first-person hand
        }
        float rayDepth = -pView.z;
        float dz = rayDepth - stored;
        float minBias = max(0.075, rayDepth * 0.0035);
        const float maxThick = 0.48;
        if (dz > minBias && dz < maxThick) {
            // Reject isolated 1px floating particle specks: require at least one adjacent G-Buffer
            // texel (+X or +Y) to also lie closer than the ray within valid thickness bounds.
            float storedX = texture(GBuffer, clamp(suv + neighborDx, vec2(0.001), vec2(0.999))).a;
            float storedY = texture(GBuffer, clamp(suv + neighborDy, vec2(0.001), vec2(0.999))).a;
            float dzX = storedX > 0.0 ? (rayDepth - storedX) : -1.0;
            float dzY = storedY > 0.0 ? (rayDepth - storedY) : -1.0;
            if (!((dzX > 0.05 && dzX < 0.55) || (dzY > 0.05 && dzY < 0.55))) {
                continue;
            }
            float edge = min(min(suv.x, 1.0 - suv.x), min(suv.y, 1.0 - suv.y));
            float edgeFade = smoothstep(0.005, 0.05, edge);
            float tFade = 1.0 - smoothstep(maxRange * 0.72, maxRange, t);
            float thickFade = 1.0 - smoothstep(maxThick * 0.72, maxThick, dz);
            float occ = edgeFade * tFade * thickFade * distFade;
            shadow = min(shadow, 1.0 - occ);
            if (shadow <= 0.02) {
                return 0.0;
            }
        }
    }
    return shadow;
}
