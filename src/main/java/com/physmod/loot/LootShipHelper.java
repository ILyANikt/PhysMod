package com.physmod.loot;

import com.physmod.loot.entity.LootSpotEntity;
import com.physmod.physics.VsBridge;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4dc;
import org.joml.Vector3d;
import org.valkyrienskies.core.api.ships.Ship;
import org.valkyrienskies.mod.common.VSGameUtilsKt;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Common (server-safe, zero client imports) Valkyrien Skies 2 coordinate helpers for
 * {@link LootSpotEntity}. Because {@code data/frontmine/vs_entities/loot_spot.json} configures the
 * {@code valkyrienskies:shipyard} handler, loot spots placed on VS2 ships live in shipyard
 * coordinates and move/rotate with the ship.
 *
 * <p>Client rendering uses {@code com.physmod.loot.client.ClientLootShipHelper} instead so it reads
 * the frame-interpolated {@code ClientShip.getRenderTransform()}.
 */
public final class LootShipHelper {

    private LootShipHelper() {
    }

    /**
     * Returns the VS2 ship managing the entity's current position, or empty if the spot is in the
     * regular world.
     */
    public static Optional<Ship> getShipForEntity(final Level level, final LootSpotEntity entity) {
        return VsBridge.getShipAt(level, entity.blockPosition());
    }

    /**
     * Transforms an entity's raw position ({@link LootSpotEntity#position()}) into world-space
     * coordinates, applying {@code ship.getTransform().getShipToWorld()} when the entity resides in
     * a VS2 shipyard.
     */
    public static Vec3 getWorldPos(final Level level, final LootSpotEntity entity) {
        final Vec3 raw = entity.position();
        final Optional<Ship> shipOpt = getShipForEntity(level, entity);
        if (shipOpt.isEmpty()) {
            return raw;
        }
        final Vector3d out = shipOpt.get().getTransform().getShipToWorld()
                .transformPosition(raw.x, raw.y, raw.z, new Vector3d());
        return new Vec3(out.x, out.y, out.z);
    }

    /**
     * Transforms an entity's visual/interaction center ({@code position + (0, CENTER_Y_OFFSET, 0)}
     * in entity/ship-local coordinates) into world-space coordinates. Adding the vertical offset
     * before {@code shipToWorld} matches the renderer's {@code poseStack.translate(0, 0.2, 0)} even
     * when the ship is pitched or rolled.
     */
    public static Vec3 getWorldCenterPos(final Level level, final LootSpotEntity entity) {
        final Vec3 raw = entity.position();
        final double cx = raw.x;
        final double cy = raw.y + LootSpotEntity.CENTER_Y_OFFSET;
        final double cz = raw.z;
        final Optional<Ship> shipOpt = getShipForEntity(level, entity);
        if (shipOpt.isEmpty()) {
            return new Vec3(cx, cy, cz);
        }
        final Vector3d out = shipOpt.get().getTransform().getShipToWorld()
                .transformPosition(cx, cy, cz, new Vector3d());
        return new Vec3(out.x, out.y, out.z);
    }

    /**
     * Finds all alive {@link LootSpotEntity} instances within {@code radius} blocks of
     * {@code worldOrigin} in world-space, searching both the main world and any VS2 ship whose
     * bounding box intersects the search volume. Results are sorted nearest-first.
     */
    public static List<LootSpotEntity> findNearbySpots(
            final ServerLevel level,
            final Vec3 worldOrigin,
            final double radius
    ) {
        final double rSqr = radius * radius;
        final AABB worldBox = new AABB(
                worldOrigin.x - radius, worldOrigin.y - radius, worldOrigin.z - radius,
                worldOrigin.x + radius, worldOrigin.y + radius, worldOrigin.z + radius
        );
        final Set<Integer> seenIds = new HashSet<>();
        final List<LootSpotEntity> result = new ArrayList<>();

        // 1) Main world spots
        for (final LootSpotEntity spot : level.getEntitiesOfClass(LootSpotEntity.class, worldBox)) {
            if (spot.isAlive() && seenIds.add(spot.getId())) {
                if (getWorldCenterPos(level, spot).distanceToSqr(worldOrigin) <= rSqr) {
                    result.add(spot);
                }
            }
        }

        // 2) Shipyard spots on any VS2 ship intersecting the world search AABB
        for (final Ship ship : VSGameUtilsKt.getShipsIntersecting(level, worldBox)) {
            final AABB shipBox = transformAABB(worldBox, ship.getTransform().getWorldToShip());
            if (shipBox == null) {
                continue;
            }
            for (final LootSpotEntity spot : level.getEntitiesOfClass(LootSpotEntity.class, shipBox)) {
                if (spot.isAlive() && seenIds.add(spot.getId())) {
                    if (getWorldCenterPos(level, spot).distanceToSqr(worldOrigin) <= rSqr) {
                        result.add(spot);
                    }
                }
            }
        }

        result.sort(Comparator.comparingDouble(spot -> getWorldCenterPos(level, spot).distanceToSqr(worldOrigin)));
        return result;
    }

    /**
     * Finds the nearest alive {@link LootSpotEntity} within {@code radius} blocks of
     * {@code worldOrigin} (world-space, VS2-aware), or {@code null} if none found.
     */
    @Nullable
    public static LootSpotEntity findNearestSpot(
            final ServerLevel level,
            final Vec3 worldOrigin,
            final double radius
    ) {
        final List<LootSpotEntity> list = findNearbySpots(level, worldOrigin, radius);
        return list.isEmpty() ? null : list.get(0);
    }

    /**
     * Finds a loaded {@link LootSpotEntity} by its {@code spotId} (exact or case-insensitive) across
     * all loaded entities in the dimension (works for both world and VS2 shipyard spots).
     */
    @Nullable
    public static LootSpotEntity findSpotById(final ServerLevel level, final String spotId) {
        if (spotId == null || spotId.isBlank()) {
            return null;
        }
        LootSpotEntity caseInsensitiveMatch = null;
        for (final var entity : level.getAllEntities()) {
            if (entity instanceof LootSpotEntity spot && spot.isAlive()) {
                final String id = spot.getSpotId();
                if (spotId.equals(id)) {
                    return spot;
                }
                if (caseInsensitiveMatch == null && spotId.equalsIgnoreCase(id)) {
                    caseInsensitiveMatch = spot;
                }
            }
        }
        return caseInsensitiveMatch;
    }

    /**
     * Resolves a spawn coordinate for a block hit: if {@code hitBlockPos} is on a VS2 ship, converts
     * {@code worldHitLoc} to ship-local coordinates and offsets by {@code normalOffset} along the
     * ship-local face normal; otherwise offsets in world coordinates.
     */
    public static Vec3 resolveSpawnPos(
            final Level level,
            final BlockPos hitBlockPos,
            final Vec3 worldHitLoc,
            final int normalStepX,
            final int normalStepY,
            final int normalStepZ,
            final double normalOffset
    ) {
        final Optional<Ship> shipOpt = VsBridge.getShipAt(level, hitBlockPos);
        if (shipOpt.isPresent()) {
            final Vector3d local = VsBridge.toShipPosition(shipOpt.get(),
                    new Vector3d(worldHitLoc.x, worldHitLoc.y, worldHitLoc.z));
            return new Vec3(
                    local.x + normalStepX * normalOffset,
                    local.y + normalStepY * normalOffset,
                    local.z + normalStepZ * normalOffset
            );
        }
        return new Vec3(
                worldHitLoc.x + normalStepX * normalOffset,
                worldHitLoc.y + normalStepY * normalOffset,
                worldHitLoc.z + normalStepZ * normalOffset
        );
    }

    @Nullable
    private static AABB transformAABB(final AABB box, final Matrix4dc matrix) {
        double minX = Double.POSITIVE_INFINITY;
        double minY = Double.POSITIVE_INFINITY;
        double minZ = Double.POSITIVE_INFINITY;
        double maxX = Double.NEGATIVE_INFINITY;
        double maxY = Double.NEGATIVE_INFINITY;
        double maxZ = Double.NEGATIVE_INFINITY;
        final Vector3d v = new Vector3d();
        for (int ix = 0; ix < 2; ix++) {
            final double x = ix == 0 ? box.minX : box.maxX;
            for (int iy = 0; iy < 2; iy++) {
                final double y = iy == 0 ? box.minY : box.maxY;
                for (int iz = 0; iz < 2; iz++) {
                    final double z = iz == 0 ? box.minZ : box.maxZ;
                    matrix.transformPosition(x, y, z, v);
                    if (!v.isFinite()) {
                        return null;
                    }
                    if (v.x < minX) minX = v.x;
                    if (v.y < minY) minY = v.y;
                    if (v.z < minZ) minZ = v.z;
                    if (v.x > maxX) maxX = v.x;
                    if (v.y > maxY) maxY = v.y;
                    if (v.z > maxZ) maxZ = v.z;
                }
            }
        }
        return new AABB(minX, minY, minZ, maxX, maxY, maxZ).inflate(1.0);
    }
}
