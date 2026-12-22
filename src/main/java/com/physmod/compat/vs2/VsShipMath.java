package com.physmod.compat.vs2;

import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import org.jetbrains.annotations.Nullable;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Pure, server-safe, <b>double-precision</b> math + decision helpers for the VS2 subsystem-transfer
 * hook (13.5 PART L3). Imports <b>no Valkyrien Skies / JOML types</b> so it loads and is unit-testable
 * headless with or without VS2 on the classpath.
 *
 * <p>Offset transform convention matches {@code com.physmod.mapgen.MapgenTransform} exactly (vanilla
 * {@code StructureTemplate}): mirror FIRST (LEFT_RIGHT negates Z, FRONT_BACK negates X), then clockwise
 * 90° steps around +Y. Y passes through. Light yaw uses the Minecraft CW convention (mirror first,
 * then ADD 90°×steps) — identical to {@code MapgenTransform.transformYaw}.
 *
 * <p><b>Shipyard precision:</b> VS2 shipyards live in a reserved far region (±20M blocks) of the SAME
 * vanilla dimension and are addressed with DOUBLE-precision transforms. Every helper here uses
 * {@code double} (never {@code float}) so a fractional shipyard coordinate survives a world↔shipyard
 * round-trip at ±20M without loss. The runtime path uses JOML {@code Vector3d}/{@code Matrix4d}
 * (double) for the same reason; no {@code org/joml/*fc} (float) type is used in common code.
 */
public final class VsShipMath {

    /** VS2 shipyard reserved-region magnitude (blocks); used by the precision regression. */
    public static final double SHIPYARD_FAR = 20_000_000.0d;

    private VsShipMath() {
    }

    // ------------------------------------------------------------------
    // Offset transform (vanilla structure convention)
    // ------------------------------------------------------------------

    /** Clockwise 90° steps around +Y (0/1/2/3 → 0/90/180/270 CW). Pure double math. */
    public static double[] rotateXZ(final double x, final double z, final int stepsCw) {
        return switch (stepsCw & 3) {
            case 1 -> new double[]{-z, x};
            case 2 -> new double[]{-x, -z};
            case 3 -> new double[]{z, -x};
            default -> new double[]{x, z};
        };
    }

    /** Vanilla structure mirror in XZ: LEFT_RIGHT negates Z, FRONT_BACK negates X. */
    public static double[] mirrorXZ(final double x, final double z, final Mirror mirror) {
        if (mirror == Mirror.LEFT_RIGHT) {
            return new double[]{x, -z};
        }
        if (mirror == Mirror.FRONT_BACK) {
            return new double[]{-x, z};
        }
        return new double[]{x, z};
    }

    /** Combined offset transform: mirror first (vanilla axes), then CW rotation; Y passes through. */
    public static double[] transformOffset(final double x, final double y, final double z,
                                           final Rotation rotation, final Mirror mirror) {
        final double[] m = mirrorXZ(x, z, mirror == null ? Mirror.NONE : mirror);
        final double[] r = rotateXZ(m[0], m[1], rotation == null ? 0 : rotation.ordinal());
        return new double[]{r[0], y, r[1]};
    }

    /**
     * Light yaw under the vanilla structure transform (Minecraft CW convention): mirror first
     * (LEFT_RIGHT/Z-flip → {@code 180−yaw}, FRONT_BACK/X-flip → {@code −yaw}), then CW rotation ADDS
     * {@code 90°×steps}. Matches {@code MapgenTransform.transformYaw}.
     */
    public static float transformYaw(final float yaw, final Rotation rotation, final Mirror mirror) {
        float y = yaw;
        if (mirror == Mirror.LEFT_RIGHT) {
            y = 180.0f - y;
        } else if (mirror == Mirror.FRONT_BACK) {
            y = -y;
        }
        y += ((rotation == null ? 0 : rotation.ordinal()) & 3) * 90.0f;
        return wrapDegrees(y);
    }

    /** Loot display yaw (CCW renderer convention): mirror first, then SUBTRACT 90°×steps. */
    public static float transformLootYaw(final float yaw, final Rotation rotation, final Mirror mirror) {
        float y = yaw;
        if (mirror == Mirror.LEFT_RIGHT) {
            y = 180.0f - y;
        } else if (mirror == Mirror.FRONT_BACK) {
            y = -y;
        }
        y -= ((rotation == null ? 0 : rotation.ordinal()) & 3) * 90.0f;
        return wrapDegrees(y);
    }

    /** {@code Mth.wrapDegrees} without the MC dependency (headless-pure). */
    public static float wrapDegrees(final float value) {
        float f = value % 360.0f;
        if (f >= 180.0f) {
            f -= 360.0f;
        }
        if (f < -180.0f) {
            f += 360.0f;
        }
        return f;
    }

    // ------------------------------------------------------------------
    // Mirror-skip decision (L3-3)
    // ------------------------------------------------------------------

    /**
     * VS2 mechanisms are <b>mirror-unsafe</b>: a mirrored ship cannot be re-assembled deterministically
     * (block-entity facing / ICopyableBlock remap and the physics body do not survive a reflection).
     * A non-NONE mirror therefore skips VS2 ship transfer with a one-time warning (mirrors the Create
     * hook's mirror-unsafe policy).
     */
    public static boolean isMirrorUnsafe(@Nullable final Mirror mirror) {
        return mirror != null && mirror != Mirror.NONE;
    }

    // ------------------------------------------------------------------
    // shipId remap (L3-1: oldShipIdToNewId for ICopyableBlock.onCopy/onPaste)
    // ------------------------------------------------------------------

    /**
     * Builds the {@code oldShipId → newShipId} remap handed to {@code ICopyableBlock.onPaste}. A single
     * captured ship maps its old id to the freshly assembled ship id. Insertion-ordered for determinism.
     * Non-positive ids are rejected (a ship id is always {@code >= 0}); an invalid pair yields an empty map.
     */
    public static Map<Long, Long> remap(final long oldShipId, final long newShipId) {
        final Map<Long, Long> map = new LinkedHashMap<>();
        if (oldShipId >= 0L && newShipId >= 0L && oldShipId != newShipId) {
            map.put(oldShipId, newShipId);
        }
        return map;
    }

    /**
     * Applies a remap to a ship id: returns the mapped new id when present, else the input unchanged.
     * Used to rewrite ship-id references in captured BE NBT / bindings.
     */
    public static long remapId(final Map<Long, Long> remap, final long shipId) {
        final Long mapped = remap.get(shipId);
        return mapped == null ? shipId : mapped;
    }

    // ------------------------------------------------------------------
    // Double-precision shipyard ↔ world translation (identity-rotation model)
    // ------------------------------------------------------------------

    /**
     * Shipyard→world translation along one axis at identity ship rotation: {@code world = yard + offset}.
     * Double precision — a fractional shipyard coordinate at ±20M survives exactly.
     */
    public static double yardToWorld(final double yard, final double worldOffset) {
        return yard + worldOffset;
    }

    /** World→shipyard translation along one axis: {@code yard = world − offset}. Double precision. */
    public static double worldToYard(final double world, final double worldOffset) {
        return world - worldOffset;
    }

    /**
     * Round-trip a shipyard coordinate through world space and back at the given offset. Returns the
     * recovered shipyard coordinate; with {@code double} math it equals the input exactly even at ±20M
     * (a {@code float} pipeline would lose the fractional part). Headless precision regression helper.
     */
    public static double roundTripYard(final double yard, final double worldOffset) {
        return worldToYard(yardToWorld(yard, worldOffset), worldOffset);
    }

    // ------------------------------------------------------------------
    // SPI version-probe selection (L3: old-core vs Vsi class names)
    // ------------------------------------------------------------------

    /** Generation labels returned by {@link #selectGeneration}. */
    public static final String GEN_24 = "2.4";
    public static final String GEN_23 = "2.3";
    public static final String GEN_ABSENT = "absent";

    /**
     * Pure selection logic mirroring {@code VsCompatProvider}: presence of the 2.4-only
     * {@code ShipPhysicsListener} AND the {@code ValkyrienSkies} facade → {@code "2.4"}; else presence of
     * the 2.3 old-core ({@code ShipObjectServer} / {@code ServerShipWorldCore}) → {@code "2.3"}; else
     * {@code "absent"}. The reflective class probes live in {@link VsTransferReflect}; this function is
     * the headless-testable decision table.
     */
    public static String selectGeneration(final boolean has24Listener, final boolean has24Facade,
                                          final boolean has23Core) {
        if (has24Listener && has24Facade) {
            return GEN_24;
        }
        if (has23Core) {
            return GEN_23;
        }
        return GEN_ABSENT;
    }
}
