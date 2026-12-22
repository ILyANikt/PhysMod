package com.physmod.lights.client;

/**
 * Local geometric extents, cone lengths, and opening-angle spreads for all 26 light shapes,
 * keyed strictly by {@code LightShape#shaderId()} to match {@code common.glsl}.
 * Derived from {@code cotiipriv/customlights} (CC0-1.0).
 */
final class LightShapeGeometry {

    static final int SPHERE = 0;
    static final int PAD = 1;
    static final int CONE = 2;
    static final int INVERTED_CONE = 3;
    static final int SPOTLIGHT = 4;
    static final int BEAM = 5;
    static final int RING = 6;
    static final int BOX = 7;
    static final int STAR = 8;
    static final int CROSS = 10;
    static final int TRIANGLE = 11;
    static final int FLASHLIGHT = 12;
    static final int SIREN = 13;
    static final int FIRE = 14;
    static final int PORTAL = 15;
    static final int LIGHTNING = 16;
    static final int AURORA = 17;
    static final int RIPPLE = 18;
    static final int PLASMA = 20;
    static final int TORNADO = 21;
    static final int SINGULARITY = 22;
    static final int RUNE = 23;
    static final int FLARE = 24;
    static final int MIST = 25;
    static final int COMET = 26;
    static final int LASER_DOOR = 27;

    static final float MAX_ANGLE = 170.0f;

    private LightShapeGeometry() {
    }

    /** Matches {@code coneHeight(int shape, float radius)} in {@code common.glsl} (in multiples of radius). */
    static float lengthFactor(final int shaderId) {
        return switch (shaderId) {
            case CONE, INVERTED_CONE -> 2.0f;
            case SPOTLIGHT -> 6.0f;
            case BEAM, SIREN -> 16.0f;
            case FLASHLIGHT -> 12.0f;
            case FIRE, AURORA -> 4.0f;
            case LIGHTNING -> 10.0f;
            case TORNADO -> 8.0f;
            case COMET -> 7.0f;
            case LASER_DOOR -> 2.4f;
            default -> 0.0f;
        };
    }

    static float defaultAngle(final int shaderId) {
        return switch (shaderId) {
            case CONE, INVERTED_CONE -> 53.0f;
            case SPOTLIGHT -> 20.0f;
            case FLASHLIGHT -> 40.0f;
            case SIREN -> 30.0f;
            default -> 0.0f;
        };
    }

    /** Half-width per unit of length: {@code tan(radians(angle) * 0.5)}. */
    static float spread(final int shaderId, final float angleDegrees) {
        final float degrees = angleDegrees > 0.0f ? Math.min(angleDegrees, MAX_ANGLE) : defaultAngle(shaderId);
        if (degrees <= 0.0f) {
            return 0.001f;
        }
        return (float) Math.tan(Math.toRadians(degrees) * 0.5d);
    }

    /** Local shape extent {@code {halfWidth, bottomY, topY}} in unstretched shape units. */
    static float[] extent(final int shaderId, final float radius, final float angleDegrees) {
        final float r = Math.max(0.0f, radius);
        final float thin = Math.max(0.05f, r * 0.08f);
        final float reach = r * lengthFactor(shaderId);
        return switch (shaderId) {
            case SPHERE, BOX -> new float[]{r, -r, r};
            case PAD, STAR, CROSS, TRIANGLE -> new float[]{r, -thin, thin};
            case RING -> new float[]{r + thin, -thin, thin};
            case BEAM -> new float[]{r, 0.0f, reach};
            case FLASHLIGHT -> new float[]{reach * Math.min(spread(shaderId, angleDegrees) * 1.6f, 12.0f), 0.0f, reach};
            case CONE, INVERTED_CONE, SPOTLIGHT -> new float[]{reach * Math.min(spread(shaderId, angleDegrees), 12.0f), 0.0f, reach};
            case SIREN -> {
                final float side = reach * Math.min(spread(shaderId, angleDegrees) * 1.2f, 12.0f);
                yield new float[]{reach, -side, side};
            }
            case FIRE -> new float[]{r * 2.2f, -r * 0.5f, reach * 1.2f};
            case PORTAL -> new float[]{r * 1.35f, -r * 0.35f, r * 0.35f};
            case LIGHTNING -> new float[]{r * 2.2f, 0.0f, reach};
            case AURORA -> new float[]{r * 1.7f, 0.0f, reach};
            case RIPPLE -> new float[]{r * 1.1f, -r * 0.2f, r * 0.95f};
            case PLASMA -> new float[]{r * 1.45f, -r * 1.45f, r * 1.45f};
            case TORNADO -> new float[]{r * 1.6f, 0.0f, reach};
            case SINGULARITY -> new float[]{r * 1.25f, -r * 0.3f, r * 0.3f};
            case RUNE -> new float[]{r * 1.15f, -r * 0.2f, r * 0.2f};
            case FLARE -> new float[]{r * 1.8f, -r * 1.8f, r * 1.8f};
            case MIST -> new float[]{r * 1.25f, -r * 0.25f, r * 0.6f};
            case COMET -> new float[]{r * 1.8f, -r * 1.2f, reach};
            case LASER_DOOR -> new float[]{r * 1.15f, -r * 0.1f, reach};
            default -> new float[]{r, -r, r};
        };
    }
}
