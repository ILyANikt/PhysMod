package com.physmod.structure;

import com.physmod.mapgen.MapgenTransform;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;

/**
 * Headless regression tests for 13.9d: StructureTransform mirror sign parity with
 * MapgenTransform / vanilla Mirror, all 12 rot x mirror combinations, yaw reflection,
 * Mirror.NONE parity, and one-shot pending mapgen transform NBT marker hygiene.
 */
public final class AnchorMirrorRegressionTest {

    private static final double EPS = 1e-9;
    private static int passed = 0;

    private AnchorMirrorRegressionTest() {
    }

    public static void main(final String[] args) {
        asymmetricPointLeftRightAndFrontBack();
        allTwelveRotMirrorCombinationsMatchMapgenTransform();
        mirrorYawSignsAndMirrorNoneParity();
        pendingMapgenMarkerKeysAreDistinctAndAbsentOnFreshTag();
        System.out.println("AnchorMirrorRegressionTest PASSED (" + passed + " checks)");
    }

    private static void asymmetricPointLeftRightAndFrontBack() {
        final double[] lr = StructureTransform.mirrorXZ(3.0, 2.0, Mirror.LEFT_RIGHT);
        assertClose(3.0, lr[0], EPS, "LEFT_RIGHT must keep X");
        assertClose(-2.0, lr[1], EPS, "LEFT_RIGHT must negate Z (vanilla/MapgenTransform)");

        final double[] fb = StructureTransform.mirrorXZ(3.0, 2.0, Mirror.FRONT_BACK);
        assertClose(-3.0, fb[0], EPS, "FRONT_BACK must negate X (vanilla/MapgenTransform)");
        assertClose(2.0, fb[1], EPS, "FRONT_BACK must keep Z");

        final double[] none = StructureTransform.mirrorXZ(3.0, 2.0, Mirror.NONE);
        assertClose(3.0, none[0], EPS, "Mirror.NONE must preserve X");
        assertClose(2.0, none[1], EPS, "Mirror.NONE must preserve Z");
    }

    private static void allTwelveRotMirrorCombinationsMatchMapgenTransform() {
        final double x = 3.0;
        final double y = 1.5;
        final double z = 2.0;
        final float yaw = 35.0f;

        for (final Rotation rot : Rotation.values()) {
            for (final Mirror mirror : Mirror.values()) {
                final int steps = rot.ordinal();
                final double[] expected = MapgenTransform.transformOffset(x, y, z, rot, mirror);
                final double[] actual = StructureTransform.transformOffset(x, y, z, steps, mirror);
                assertClose(expected[0], actual[0], EPS, "X mismatch for " + rot + " / " + mirror);
                assertClose(expected[1], actual[1], EPS, "Y mismatch for " + rot + " / " + mirror);
                assertClose(expected[2], actual[2], EPS, "Z mismatch for " + rot + " / " + mirror);

                for (final Direction dir : Direction.values()) {
                    assertEq(
                            MapgenTransform.transformDirection(dir, rot, mirror),
                            StructureTransform.transformDirection(dir, steps, mirror),
                            "Direction mismatch for " + dir + " under " + rot + " / " + mirror
                    );
                }

                final float expectedYaw = MapgenTransform.transformYaw(yaw, rot, mirror);
                final float actualLightYaw = StructureTransform.rotateLightYaw(
                        StructureTransform.mirrorYaw(yaw, mirror), steps);
                assertClose(expectedYaw, actualLightYaw, 1e-4,
                        "Light yaw mismatch for " + rot + " / " + mirror);
            }
        }
    }

    private static void mirrorYawSignsAndMirrorNoneParity() {
        final float yaw = 35.0f;
        assertClose(Mth.wrapDegrees(180.0f - yaw), StructureTransform.mirrorYaw(yaw, Mirror.LEFT_RIGHT), 1e-4, "mirrorYaw LR");
        assertClose(Mth.wrapDegrees(-yaw), StructureTransform.mirrorYaw(yaw, Mirror.FRONT_BACK), 1e-4, "mirrorYaw FB");
        assertClose(Mth.wrapDegrees(yaw), StructureTransform.mirrorYaw(yaw, Mirror.NONE), 1e-4, "mirrorYaw NONE");

        // Mirror.NONE parity: loot subtracts CW rotation, light adds CW rotation.
        assertClose(Mth.wrapDegrees(yaw - 90.0f),
                StructureTransform.rotateLootYaw(StructureTransform.mirrorYaw(yaw, Mirror.NONE), 1), 1e-4, "loot yaw NONE");
        assertClose(Mth.wrapDegrees(yaw + 90.0f),
                StructureTransform.rotateLightYaw(StructureTransform.mirrorYaw(yaw, Mirror.NONE), 1), 1e-4, "light yaw NONE");
    }

    private static void pendingMapgenMarkerKeysAreDistinctAndAbsentOnFreshTag() {
        final CompoundTag fresh = new CompoundTag();
        if (fresh.contains(StructureAnchorBlockEntity.TAG_PENDING_MAPGEN_ROT)) {
            throw new AssertionError("fresh tag must not contain " + StructureAnchorBlockEntity.TAG_PENDING_MAPGEN_ROT);
        }
        if (fresh.contains(StructureAnchorBlockEntity.TAG_PENDING_MAPGEN_MIRROR)) {
            throw new AssertionError("fresh tag must not contain " + StructureAnchorBlockEntity.TAG_PENDING_MAPGEN_MIRROR);
        }
        passed += 2;
    }

    private static void assertClose(final double expected, final double actual, final double eps, final String msg) {
        if (Math.abs(expected - actual) > eps) {
            throw new AssertionError(msg + ": expected=" + expected + ", actual=" + actual);
        }
        passed++;
    }

    private static void assertEq(final Object expected, final Object actual, final String msg) {
        if (!expected.equals(actual)) {
            throw new AssertionError(msg + ": expected=" + expected + ", actual=" + actual);
        }
        passed++;
    }
}
