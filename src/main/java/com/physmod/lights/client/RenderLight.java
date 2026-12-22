package com.physmod.lights.client;

import com.physmod.lights.model.LightShape;
import org.joml.Matrix4d;
import org.joml.Matrix4dc;
import org.joml.Quaterniondc;
import org.joml.Quaternionf;
import org.joml.Vector3f;

/**
 * Single resolved light instance ready for GPU submission this frame (camera-relative world space).
 * Derived from {@code cotiipriv/customlights} (CC0-1.0) with FrontMine VS2 ship-anchor & shipyard
 * shadow metadata.
 */
public final class RenderLight {

    public float x, y, z;
    /** Radians, Minecraft convention: yaw 0 = +Z, pitch 90 = down. */
    public float yaw, pitch;
    /** Radians turned around the light's own Y axis. */
    public float roll;
    public float stretchX = 1.0f, stretchY = 1.0f, stretchZ = 1.0f;
    public float pivotX, pivotY, pivotZ;
    public float phase;
    public int shaderId;
    public boolean animated;
    public float red = 1.0f, green = 1.0f, blue = 1.0f;
    /** Brightness with fade applied; negative represents pure darkness. */
    public float intensity;
    public float radius, distance;
    /** 0..10. */
    public float atmosphere;
    public float luminosity;
    /** Full opening angle of cones in degrees (0 = shape default). */
    public float angle;
    public float extentX, extentY, extentZ;
    public boolean seeThrough = true;
    public boolean vanillaGrid = false;
    public boolean unloadWithChunk = true;
    public boolean ignoreFog = false;
    public boolean retainDistant = false;
    public float distantFogFactor = 1.0f;
    public boolean preferHalfRes = false;
    public boolean skipContactShadow = false;

    /** VS2 ship-anchor state (skips world chunk-section culling; activates shipyard-space occlusion). */
    public boolean isShipAnchored;
    public long shipId = -1L;
    public double shipLocalX, shipLocalY, shipLocalZ;
    public final Matrix4d worldToShip = new Matrix4d();

    /** When true, {@link #basis} was pre-computed (e.g. rotated by VS2 ship transform). */
    boolean hasCustomBasis;
    /** Orthonormal column-major 3×3 axes in world space (columns: X, Y = direction, Z). */
    final float[] basis = new float[9];

    float boundCenterX, boundCenterY, boundCenterZ, boundRadius;
    float boxHalfX, boxHalfY, boxHalfZ, boxMiddle;
    double sortDistance;
    float importance;
    float screenCoverage;
    int hazeSteps;
    float surfaceGain = 1.0f;

    private static final Quaternionf SCRATCH_QUAT = new Quaternionf();
    private static final Vector3f SCRATCH_COL = new Vector3f();

    void reset() {
        x = y = z = 0.0f;
        yaw = pitch = roll = 0.0f;
        stretchX = stretchY = stretchZ = 1.0f;
        pivotX = pivotY = pivotZ = 0.0f;
        phase = 0.0f;
        shaderId = LightShapeGeometry.SPHERE;
        animated = false;
        red = green = blue = 1.0f;
        intensity = 0.0f;
        radius = 0.0f;
        distance = 0.0f;
        atmosphere = 0.0f;
        luminosity = 0.0f;
        angle = 0.0f;
        extentX = extentY = extentZ = 0.0f;
        seeThrough = true;
        vanillaGrid = false;
        unloadWithChunk = true;
        ignoreFog = false;
        retainDistant = false;
        distantFogFactor = 1.0f;
        preferHalfRes = false;
        skipContactShadow = false;
        isShipAnchored = false;
        shipId = -1L;
        shipLocalX = shipLocalY = shipLocalZ = 0.0d;
        worldToShip.identity();
        hasCustomBasis = false;
        surfaceGain = 1.0f;
        hazeSteps = 0;
        importance = 0.0f;
        screenCoverage = 0.0f;
        sortDistance = 0.0d;
    }

    public RenderLight setShape(final LightShape shape) {
        if (shape != null) {
            this.shaderId = shape.shaderId();
            this.animated = shape.isAnimated();
        }
        return this;
    }

    public RenderLight setColorRgb(final float r, final float g, final float b, final float intensity) {
        this.red = r;
        this.green = g;
        this.blue = b;
        this.intensity = intensity;
        return this;
    }

    public RenderLight setStretch(final float sx, final float sy, final float sz) {
        this.stretchX = nonZero(sx);
        this.stretchY = nonZero(sy);
        this.stretchZ = nonZero(sz);
        return this;
    }

    public RenderLight setPivot(final float px, final float py, final float pz) {
        this.pivotX = px;
        this.pivotY = py;
        this.pivotZ = pz;
        return this;
    }

    public RenderLight setSeed(final int seed) {
        this.phase = (seed & 1023) * (6.2831855f / 1024.0f);
        return this;
    }

    public RenderLight setDirectionDegrees(final float yawDeg, final float pitchDeg, final float rollDeg) {
        this.yaw = (float) Math.toRadians(yawDeg);
        this.pitch = (float) Math.toRadians(pitchDeg);
        this.roll = (float) Math.toRadians(rollDeg);
        this.hasCustomBasis = false;
        return this;
    }

    public RenderLight setDirectionVector(float dx, float dy, float dz) {
        final float len = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (len < 1.0e-5f) {
            this.yaw = 0.0f;
            this.pitch = (float) (Math.PI * 0.5d);
        } else {
            dx /= len;
            dy /= len;
            dz /= len;
            this.pitch = (float) Math.asin(Math.max(-1.0f, Math.min(1.0f, -dy)));
            this.yaw = (float) Math.atan2(-dx, dz);
        }
        this.hasCustomBasis = false;
        return this;
    }

    /**
     * Configures this light as VS2 ship-anchored: builds its local orthonormal basis from
     * {@code (yawDeg, pitchDeg, rollDeg)}, rotates all 3 basis columns by the interpolated ship
     * rotation {@code shipToWorldRot}, and stores the shipyard coordinates and {@code worldToShip}
     * matrix for shipyard-space occlusion raymarching.
     */
    public RenderLight setShipAnchor(
            final long shipId,
            final double localX,
            final double localY,
            final double localZ,
            final float yawDeg,
            final float pitchDeg,
            final float rollDeg,
            final Quaterniondc shipToWorldRot,
            final Matrix4dc worldToShipMatrix
    ) {
        this.isShipAnchored = true;
        this.shipId = shipId;
        this.shipLocalX = localX;
        this.shipLocalY = localY;
        this.shipLocalZ = localZ;
        this.worldToShip.set(worldToShipMatrix);

        this.yaw = (float) Math.toRadians(yawDeg);
        this.pitch = (float) Math.toRadians(pitchDeg);
        this.roll = (float) Math.toRadians(rollDeg);
        buildBasisFromAngles();

        SCRATCH_QUAT.set((float) shipToWorldRot.x(), (float) shipToWorldRot.y(),
                (float) shipToWorldRot.z(), (float) shipToWorldRot.w());
        if (SCRATCH_QUAT.isFinite() && SCRATCH_QUAT.lengthSquared() > 1.0e-8f) {
            SCRATCH_QUAT.normalize();
            for (int col = 0; col < 3; col++) {
                final int base = col * 3;
                SCRATCH_COL.set(basis[base], basis[base + 1], basis[base + 2]);
                SCRATCH_QUAT.transform(SCRATCH_COL);
                basis[base] = SCRATCH_COL.x;
                basis[base + 1] = SCRATCH_COL.y;
                basis[base + 2] = SCRATCH_COL.z;
            }
        }
        this.hasCustomBasis = true;
        return this;
    }

    private static float nonZero(final float value) {
        if (!Float.isFinite(value)) {
            return 1.0f;
        }
        if (Math.abs(value) < 0.02f) {
            return value < 0.0f ? -0.02f : 0.02f;
        }
        return value;
    }

    boolean isVisible() {
        return Math.abs(intensity) > 0.001f && (radius > 0.001f || distance > 0.001f);
    }

    boolean hasExtent() {
        return extentX > 0.0f || extentY > 0.0f || extentZ > 0.0f;
    }

    private void buildBasisFromAngles() {
        final double tilt = pitch + Math.PI * 0.5d;
        final float ct = (float) Math.cos(tilt);
        final float st = (float) Math.sin(tilt);
        final float cy = (float) Math.cos(yaw);
        final float sy = (float) Math.sin(yaw);
        basis[0] = cy;
        basis[1] = 0.0f;
        basis[2] = sy;
        basis[3] = -st * sy;
        basis[4] = ct;
        basis[5] = st * cy;
        basis[6] = -ct * sy;
        basis[7] = -st;
        basis[8] = ct * cy;
        if (roll != 0.0f) {
            final float cr = (float) Math.cos(roll);
            final float sr = (float) Math.sin(roll);
            for (int i = 0; i < 3; i++) {
                final float axisX = basis[i];
                final float axisZ = basis[6 + i];
                basis[i] = cr * axisX + sr * axisZ;
                basis[6 + i] = -sr * axisX + cr * axisZ;
            }
        }
    }

    void computeBounds() {
        if (!hasCustomBasis) {
            buildBasisFromAngles();
        }

        final float[] ext = LightShapeGeometry.extent(shaderId, radius, angle);
        float half = ext[0];
        float bottom = ext[1];
        float top = ext[2];
        if (shaderId == LightShapeGeometry.SPOTLIGHT) {
            half *= 1.4f;
            top *= 1.4f;
        }
        final float blur = Math.max(0.0f, distance);
        if (shaderId == LightShapeGeometry.FLASHLIGHT || shaderId == LightShapeGeometry.SIREN) {
            final float reach = Math.max(0.0f, radius) * LightShapeGeometry.lengthFactor(shaderId);
            final float spread = LightShapeGeometry.spread(shaderId, angle);
            final float soft = shaderId == LightShapeGeometry.FLASHLIGHT
                    ? Math.min(0.08f + blur * 0.2f, 1.5f)
                    : Math.min(0.15f + blur * 0.2f, 1.5f);
            final float side = reach * Math.min(spread * Math.max(shaderId == LightShapeGeometry.FLASHLIGHT ? 1.9f : 1.0f, 1.0f + soft), 12.0f);
            if (shaderId == LightShapeGeometry.FLASHLIGHT) {
                half = side;
            } else {
                bottom = -side;
                top = side;
            }
        }

        final float glow = switch (shaderId) {
            case LightShapeGeometry.SPHERE -> Math.max(blur, half) + 0.5f;
            case LightShapeGeometry.FLASHLIGHT, LightShapeGeometry.SIREN -> 0.3f;
            default -> Math.max(blur * 1.25f, Math.max(0.0f, radius) * 0.35f + 0.1f) + 0.3f;
        };
        boxHalfX = half + glow;
        boxHalfY = (top - bottom) * 0.5f + glow;
        boxHalfZ = half + glow;
        boxMiddle = (bottom + top) * 0.5f;

        final float localX = -pivotX * stretchX + pivotX;
        final float localY = (boxMiddle - pivotY) * stretchY + pivotY;
        final float localZ = -pivotZ * stretchZ + pivotZ;
        boundCenterX = x + basis[0] * localX + basis[3] * localY + basis[6] * localZ;
        boundCenterY = y + basis[1] * localX + basis[4] * localY + basis[7] * localZ;
        boundCenterZ = z + basis[2] * localX + basis[5] * localY + basis[8] * localZ;

        final float sx = boxHalfX * stretchX;
        final float sy = boxHalfY * stretchY;
        final float sz = boxHalfZ * stretchZ;
        boundRadius = (float) Math.sqrt(sx * sx + sy * sy + sz * sz);
        if (hasExtent()) {
            boundRadius += (float) Math.sqrt(extentX * extentX + extentY * extentY + extentZ * extentZ);
        }
    }

    void boxCorner(final int index, final float[] out) {
        if (hasExtent()) {
            final float sx = boxHalfX * Math.abs(stretchX);
            final float sy = boxHalfY * Math.abs(stretchY);
            final float sz = boxHalfZ * Math.abs(stretchZ);
            final float hx = Math.abs(basis[0]) * sx + Math.abs(basis[3]) * sy + Math.abs(basis[6]) * sz + extentX;
            final float hy = Math.abs(basis[1]) * sx + Math.abs(basis[4]) * sy + Math.abs(basis[7]) * sz + extentY;
            final float hz = Math.abs(basis[2]) * sx + Math.abs(basis[5]) * sy + Math.abs(basis[8]) * sz + extentZ;
            out[0] = boundCenterX + ((index & 1) == 0 ? -hx : hx);
            out[1] = boundCenterY + ((index & 2) == 0 ? -hy : hy);
            out[2] = boundCenterZ + ((index & 4) == 0 ? -hz : hz);
            return;
        }
        final float lx = (((index & 1) == 0 ? -boxHalfX : boxHalfX) - pivotX) * stretchX + pivotX;
        final float ly = (boxMiddle + ((index & 2) == 0 ? -boxHalfY : boxHalfY) - pivotY) * stretchY + pivotY;
        final float lz = (((index & 4) == 0 ? -boxHalfZ : boxHalfZ) - pivotZ) * stretchZ + pivotZ;
        out[0] = x + basis[0] * lx + basis[3] * ly + basis[6] * lz;
        out[1] = y + basis[1] * lx + basis[4] * ly + basis[7] * lz;
        out[2] = z + basis[2] * lx + basis[5] * ly + basis[8] * lz;
    }
}
