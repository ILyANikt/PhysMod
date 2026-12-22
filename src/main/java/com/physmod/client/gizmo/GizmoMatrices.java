package com.physmod.client.gizmo;

import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4f;

/**
 * Concrete-only JOML 4x4 matrix math utilities (ZERO {@code invokeinterface org/joml/*} bytecode),
 * required for production coexistence with Sinytra Connector + {@code mixin-transmog} per
 * {@code GIZMO_SYSTEM_REFERENCE.md} §4.
 */
public final class GizmoMatrices {

    private GizmoMatrices() {
    }

    /** Copies {@code src} into {@code dst} via concrete {@code float[16]} column-major transfer. */
    public static void copy(final Matrix4f src, final Matrix4f dst, final float[] scratch16) {
        src.get(scratch16);
        dst.set(scratch16);
    }

    /** Computes {@code out = a * b} using only concrete JOML element getters/setters. */
    public static void mul(final Matrix4f a, final Matrix4f b, final Matrix4f out) {
        final float a00 = a.m00(), a01 = a.m01(), a02 = a.m02(), a03 = a.m03();
        final float a10 = a.m10(), a11 = a.m11(), a12 = a.m12(), a13 = a.m13();
        final float a20 = a.m20(), a21 = a.m21(), a22 = a.m22(), a23 = a.m23();
        final float a30 = a.m30(), a31 = a.m31(), a32 = a.m32(), a33 = a.m33();

        final float b00 = b.m00(), b01 = b.m01(), b02 = b.m02(), b03 = b.m03();
        final float b10 = b.m10(), b11 = b.m11(), b12 = b.m12(), b13 = b.m13();
        final float b20 = b.m20(), b21 = b.m21(), b22 = b.m22(), b23 = b.m23();
        final float b30 = b.m30(), b31 = b.m31(), b32 = b.m32(), b33 = b.m33();

        out.m00(a00 * b00 + a10 * b01 + a20 * b02 + a30 * b03);
        out.m01(a01 * b00 + a11 * b01 + a21 * b02 + a31 * b03);
        out.m02(a02 * b00 + a12 * b01 + a22 * b02 + a32 * b03);
        out.m03(a03 * b00 + a13 * b01 + a23 * b02 + a33 * b03);

        out.m10(a00 * b10 + a10 * b11 + a20 * b12 + a30 * b13);
        out.m11(a01 * b10 + a11 * b11 + a21 * b12 + a31 * b13);
        out.m12(a02 * b10 + a12 * b11 + a22 * b12 + a32 * b13);
        out.m13(a03 * b10 + a13 * b11 + a23 * b12 + a33 * b13);

        out.m20(a00 * b20 + a10 * b21 + a20 * b22 + a30 * b23);
        out.m21(a01 * b20 + a11 * b21 + a21 * b22 + a31 * b23);
        out.m22(a02 * b20 + a12 * b21 + a22 * b22 + a32 * b23);
        out.m23(a03 * b20 + a13 * b21 + a23 * b22 + a33 * b23);

        out.m30(a00 * b30 + a10 * b31 + a20 * b32 + a30 * b33);
        out.m31(a01 * b30 + a11 * b31 + a21 * b32 + a31 * b33);
        out.m32(a02 * b30 + a12 * b31 + a22 * b32 + a32 * b33);
        out.m33(a03 * b30 + a13 * b31 + a23 * b32 + a33 * b33);
    }

    /** Multiplies column-major {@code m * (x, y, z, w)} into {@code out4[0..3]} without interface dispatch. */
    public static void transform4(
            final Matrix4f m,
            final float x, final float y, final float z, final float w,
            final float[] out4
    ) {
        out4[0] = m.m00() * x + m.m10() * y + m.m20() * z + m.m30() * w;
        out4[1] = m.m01() * x + m.m11() * y + m.m21() * z + m.m31() * w;
        out4[2] = m.m02() * x + m.m12() * y + m.m22() * z + m.m32() * w;
        out4[3] = m.m03() * x + m.m13() * y + m.m23() * z + m.m33() * w;
    }

    /**
     * Unprojects a GUI screen coordinate {@code (mouseX, mouseY)} through the inverse camera
     * {@code invViewProj} matrix (rotation-only view) to a normalized world-space ray direction.
     */
    @Nullable
    public static Vec3 unprojectRay(
            final double mouseX, final double mouseY,
            final int screenW, final int screenH,
            final Matrix4f invViewProj,
            final float[] scratch4
    ) {
        if (screenW <= 0 || screenH <= 0) {
            return null;
        }
        final float ndcX = (float) ((mouseX / screenW) * 2.0 - 1.0);
        final float ndcY = (float) (1.0 - (mouseY / screenH) * 2.0);
        transform4(invViewProj, ndcX, ndcY, -1.0f, 1.0f, scratch4);
        if (!Float.isFinite(scratch4[3]) || Math.abs(scratch4[3]) < 1.0e-6f) {
            return null;
        }
        final double nx = scratch4[0] / scratch4[3];
        final double ny = scratch4[1] / scratch4[3];
        final double nz = scratch4[2] / scratch4[3];

        transform4(invViewProj, ndcX, ndcY, 1.0f, 1.0f, scratch4);
        if (!Float.isFinite(scratch4[3]) || Math.abs(scratch4[3]) < 1.0e-6f) {
            return null;
        }
        final double fx = scratch4[0] / scratch4[3];
        final double fy = scratch4[1] / scratch4[3];
        final double fz = scratch4[2] / scratch4[3];

        final double dx = fx - nx;
        final double dy = fy - ny;
        final double dz = fz - nz;
        final double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (!Double.isFinite(len) || len < 1.0e-7) {
            return null;
        }
        return new Vec3(dx / len, dy / len, dz / len);
    }
}
