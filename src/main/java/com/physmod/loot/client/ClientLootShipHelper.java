package com.physmod.loot.client;

import com.physmod.loot.LootShipHelper;
import com.physmod.loot.entity.LootSpotEntity;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4dc;
import org.joml.Quaterniondc;
import org.joml.Quaternionf;
import org.joml.Vector3d;
import org.valkyrienskies.core.api.ships.ClientShip;
import org.valkyrienskies.core.api.ships.Ship;

import java.util.Optional;

/**
 * Client-only Valkyrien Skies 2 transform helpers for {@link LootSpotEntity}.
 * Uses {@link ClientShip#getRenderTransform()} so billboarded rings and client raycasts follow
 * moving/rotating ships smoothly at render framerate.
 */
public final class ClientLootShipHelper {

    private ClientLootShipHelper() {
    }

    /**
     * Returns the interpolated world-space position of {@code entity}'s visual center
     * ({@code entity.getPosition(partialTick) + (0, CENTER_Y_OFFSET, 0)} in ship/local space,
     * transformed through {@link ClientShip#getRenderTransform()} when on a VS2 ship).
     */
    public static Vec3 getRenderWorldCenterPos(
            final Level level,
            final LootSpotEntity entity,
            final float partialTick
    ) {
        final Vec3 raw = entity.getPosition(partialTick);
        final double cx = raw.x;
        final double cy = raw.y + LootSpotEntity.CENTER_Y_OFFSET;
        final double cz = raw.z;

        final Optional<Ship> shipOpt = LootShipHelper.getShipForEntity(level, entity);
        if (shipOpt.isEmpty()) {
            return new Vec3(cx, cy, cz);
        }
        final Ship ship = shipOpt.get();
        final Vector3d out = new Vector3d();
        if (ship instanceof ClientShip clientShip) {
            clientShip.getRenderTransform().getShipToWorld().transformPosition(cx, cy, cz, out);
        } else {
            ship.getTransform().getShipToWorld().transformPosition(cx, cy, cz, out);
        }
        return new Vec3(out.x, out.y, out.z);
    }

    /**
     * Writes the inverse ship-to-world rotation into {@code out} when {@code entity} resides on a
     * VS2 ship (matching {@code RopeBlockEntityRenderer}'s rotation cancellation before applying
     * camera orientation). Returns {@code true} if {@code out} was populated, {@code false} if the
     * entity is in the regular world.
     */
    public static boolean getInverseShipRotation(
            final Level level,
            final LootSpotEntity entity,
            final Quaternionf out
    ) {
        final Optional<Ship> shipOpt = LootShipHelper.getShipForEntity(level, entity);
        if (shipOpt.isEmpty()) {
            return false;
        }
        final Ship ship = shipOpt.get();
        final Quaterniondc shipRot = (ship instanceof ClientShip clientShip)
                ? clientShip.getRenderTransform().getShipToWorldRotation()
                : ship.getTransform().getShipToWorldRotation();
        out.set((float) shipRot.x(), (float) shipRot.y(), (float) shipRot.z(), (float) shipRot.w());
        if (!out.isFinite() || out.lengthSquared() < 1.0e-8f) {
            out.identity();
            return false;
        }
        out.normalize().invert();
        return true;
    }

    /**
     * Transforms an arbitrary entity/shipyard coordinate {@code (rawX, rawY, rawZ)} into the
     * interpolated render world-space visual center ({@code rawY + CENTER_Y_OFFSET}). Used by
     * {@link LootGizmoScreen} so the 3D gizmo tracks live local edits without server-roundtrip lag.
     */
    public static Vec3 entityPosToRenderWorldCenter(
            final Level level,
            final LootSpotEntity entity,
            final double rawX,
            final double rawY,
            final double rawZ
    ) {
        final double cy = rawY + LootSpotEntity.CENTER_Y_OFFSET;
        final Optional<Ship> shipOpt = LootShipHelper.getShipForEntity(level, entity);
        if (shipOpt.isEmpty()) {
            return new Vec3(rawX, cy, rawZ);
        }
        final Ship ship = shipOpt.get();
        final Vector3d out = new Vector3d();
        if (ship instanceof ClientShip clientShip) {
            clientShip.getRenderTransform().getShipToWorld().transformPosition(rawX, cy, rawZ, out);
        } else {
            ship.getTransform().getShipToWorld().transformPosition(rawX, cy, rawZ, out);
        }
        return out.isFinite() ? new Vec3(out.x, out.y, out.z) : new Vec3(rawX, cy, rawZ);
    }

    /**
     * Converts a world-space displacement vector {@code worldDelta} into the entity's coordinate
     * space (identity in the main world; transformed by {@code worldToShip} direction matrix when
     * the spot resides on a VS2 ship).
     */
    public static Vec3 worldDeltaToEntityDelta(
            final Level level,
            final LootSpotEntity entity,
            final Vec3 worldDelta
    ) {
        final Optional<Ship> shipOpt = LootShipHelper.getShipForEntity(level, entity);
        if (shipOpt.isEmpty()) {
            return worldDelta;
        }
        final Ship ship = shipOpt.get();
        final Matrix4dc worldToShip = (ship instanceof ClientShip clientShip)
                ? clientShip.getRenderTransform().getWorldToShip()
                : ship.getTransform().getWorldToShip();
        final Vector3d out = new Vector3d();
        worldToShip.transformDirection(worldDelta.x, worldDelta.y, worldDelta.z, out);
        return out.isFinite() ? new Vec3(out.x, out.y, out.z) : worldDelta;
    }
}
