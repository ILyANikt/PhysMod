package com.physmod.physics.compat;

import com.physmod.PhysMod;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import org.jetbrains.annotations.Nullable;
import org.joml.Quaterniondc;
import org.joml.Vector3dc;
import org.valkyrienskies.core.api.ships.ServerShip;
import org.valkyrienskies.core.api.world.ServerShipWorld;
import org.valkyrienskies.core.util.datastructures.DenseBlockPosSet;
import org.valkyrienskies.mod.common.ValkyrienSkiesMod;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Lazily resolved, cached reflection handles for the VS 2.3.0-beta.9 API surface.
 *
 * <p>None of the 2.3-only classes ({@code core.apigame.*}, 2.3 {@code ShipForcesInducer} with
 * {@code applyForces}, {@code ShipAssemblyKt}, 2.3 {@code ShipTeleportDataImpl}) exist on the 2.4.11
 * compile classpath, so every access goes through {@code Class.forName} / {@code getMethod} /
 * {@code getConstructor} here. Handles are resolved once and cached; a failed resolution is cached
 * as a sentinel and logged exactly once, so callers degrade gracefully instead of throwing.
 *
 * <p>Signatures verified against the published 2.3.0-beta.9 jars / core 1.1.0+cf6990a85d sources:
 * <ul>
 *   <li>{@code IShipObjectWorldServerProvider.getShipObjectWorld(): ServerShipWorldCore} — no-arg
 *       interface method ({@code MinecraftServer} implements it via VS mixin); return type differs
 *       from 2.4 ({@code VsiServerShipWorld}), hence reflection instead of a direct call. NOT
 *       {@code VSGameUtilsKt.getShipObjectWorld(ServerLevel)}: {@code Class.getMethod} would eagerly
 *       resolve that class's client-only overloads ({@code Minecraft}/{@code ClientLevel}) and fail
 *       on a dedicated server (RuntimeDistCleaner) — see docs/VS23_SMOKE_TEST.md §3.4.</li>
 *   <li>{@code ServerShipWorldCore.createNewConstraint(VSConstraint): Integer?},
 *       {@code updateConstraint(int, VSConstraint): boolean}, {@code removeConstraint(int): boolean},
 *       {@code getDimensionToGroundBodyIdImmutable(): Map<String, Long>}.</li>
 *   <li>Constraint data-class constructors (shipId0/shipId1 are non-null {@code long}; a static-world
 *       anchor uses the dimension ground body id, NOT null).</li>
 *   <li>{@code ServerShip.saveAttachment/getAttachment} — {@code @JvmSynthetic} ERROR-deprecated in
 *       2.4 (invisible to javac), therefore resolved reflectively even though the receiver type is
 *       on the compile classpath.</li>
 *   <li>{@code ShipAssemblyKt.createNewShipWithBlocks(BlockPos, DenseBlockPosSet, ServerLevel): ServerShip}.</li>
 *   <li>{@code ShipTeleportDataImpl(Vector3dc, Quaterniondc, Vector3dc, Vector3dc, String, Double)}.</li>
 * </ul>
 */
final class Vs23Handles {
    private static final Object FAILED = new Object();
    private static final ConcurrentHashMap<String, Object> CACHE = new ConcurrentHashMap<>();

    private Vs23Handles() {
    }

    @FunctionalInterface
    private interface HandleResolver<T> {
        T resolve() throws ReflectiveOperationException;
    }

    /**
     * Resolves and caches a handle. Dependencies must be resolved BEFORE calling this method
     * (never inside the resolver lambda): nested {@code computeIfAbsent} on the same map can
     * deadlock or throw on recursive bin updates.
     */
    @SuppressWarnings("unchecked")
    private static <T> @Nullable T get(final String key, final HandleResolver<T> resolver) {
        Object value = CACHE.computeIfAbsent(key, k -> {
            try {
                T resolved = resolver.resolve();
                if (resolved == null) {
                    throw new IllegalStateException("resolver returned null");
                }
                return resolved;
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                // LinkageError (e.g. NoClassDefFoundError) covers a broken/partial VS installation where a
                // class is present but fails to link; degrade to the FAILED sentinel instead of throwing.
                PhysMod.LOGGER.warn("[VS2.3 compat] API handle unavailable: {} ({})", k, e.toString());
                return FAILED;
            }
        });
        return value == FAILED ? null : (T) value;
    }

    private static Class<?> cls(final String name) throws ClassNotFoundException {
        return Class.forName(name, false, Vs23Handles.class.getClassLoader());
    }

    // ---------------------------------------------------------------------------------------------
    // World access
    // ---------------------------------------------------------------------------------------------

    /**
     * No-arg {@code IShipObjectWorldServerProvider.getShipObjectWorld()} — 2.3 return type
     * {@code ServerShipWorldCore}. The interface exists in both epochs and has no client-only
     * overloads; {@code MinecraftServer} implements it via VS mixin ({@code MixinMinecraftServer}).
     *
     * <p>Do NOT reflect {@code VSGameUtilsKt.getShipObjectWorld(ServerLevel)} here:
     * {@code Class.getMethod} eagerly resolves the parameter types of ALL same-named overloads,
     * including the client-only {@code Minecraft}/{@code ClientLevel} ones. On a dedicated server
     * Forge's {@code RuntimeDistCleaner} rejects loading {@code ClientLevel} → RuntimeException →
     * FAILED sentinel → world-access silently degrades (verified by the 2.3 runtime smoke,
     * docs/VS23_SMOKE_TEST.md §3.4). The {@code ServerLevel} overload merely delegates to this
     * no-arg interface method on {@code level.getServer()}.
     */
    static @Nullable Method getShipObjectWorld() {
        return get("IShipObjectWorldServerProvider.getShipObjectWorld", () ->
                cls("org.valkyrienskies.mod.common.IShipObjectWorldServerProvider")
                        .getMethod("getShipObjectWorld"));
    }

    static @Nullable Class<?> serverShipWorldCore() {
        return get("ServerShipWorldCore", () -> cls("org.valkyrienskies.core.apigame.world.ServerShipWorldCore"));
    }

    static @Nullable Method worldGetLoadedShips() {
        Class<?> world = serverShipWorldCore();
        if (world == null) {
            return null;
        }
        return get("ServerShipWorldCore.getLoadedShips", () -> world.getMethod("getLoadedShips"));
    }

    static @Nullable Method worldGetAllShips() {
        Class<?> world = serverShipWorldCore();
        if (world == null) {
            return null;
        }
        return get("ServerShipWorldCore.getAllShips", () -> world.getMethod("getAllShips"));
    }

    static @Nullable Method worldCreateConstraint() {
        Class<?> world = serverShipWorldCore();
        Class<?> constraint = vsConstraint();
        if (world == null || constraint == null) {
            return null;
        }
        return get("ServerShipWorldCore.createNewConstraint", () -> world.getMethod("createNewConstraint", constraint));
    }

    static @Nullable Method worldUpdateConstraint() {
        Class<?> world = serverShipWorldCore();
        Class<?> constraint = vsConstraint();
        if (world == null || constraint == null) {
            return null;
        }
        return get("ServerShipWorldCore.updateConstraint", () -> world.getMethod("updateConstraint", int.class, constraint));
    }

    static @Nullable Method worldRemoveConstraint() {
        Class<?> world = serverShipWorldCore();
        if (world == null) {
            return null;
        }
        return get("ServerShipWorldCore.removeConstraint", () -> world.getMethod("removeConstraint", int.class));
    }

    static @Nullable Method worldGroundBodyIds() {
        Class<?> world = serverShipWorldCore();
        if (world == null) {
            return null;
        }
        return get("ServerShipWorldCore.getDimensionToGroundBodyIdImmutable", () ->
                world.getMethod("getDimensionToGroundBodyIdImmutable"));
    }

    static @Nullable Method worldTeleportShip() {
        Class<?> world = serverShipWorldCore();
        Class<?> teleportData = shipTeleportData();
        if (world == null || teleportData == null) {
            return null;
        }
        return get("ServerShipWorldCore.teleportShip", () ->
                world.getMethod("teleportShip", ServerShip.class, teleportData));
    }

    /**
     * W1: {@code ShipObjectServerWorld.constraints} — the private final
     * {@code Map<Integer, VSConstraint>} game-stage constraint store. There is NO public enumeration
     * API on {@code ServerShipWorldCore} (javap-verified 2.3.0-beta.9: only createNewConstraint /
     * updateConstraint / removeConstraint), so orphan dedup reads the field reflectively. The field
     * lives on the IMPL class, not the interface; callers must guard
     * {@code field.getDeclaringClass().isInstance(world)} before reading.
     */
    static @Nullable Field worldConstraintsField() {
        return get("ShipObjectServerWorld.constraints", () -> {
            Field field = cls("org.valkyrienskies.core.impl.game.ships.ShipObjectServerWorld")
                    .getDeclaredField("constraints");
            field.setAccessible(true);
            return field;
        });
    }

    // ---------------------------------------------------------------------------------------------
    // Constraints (core api-game, absent in 2.4)
    // ---------------------------------------------------------------------------------------------

    static @Nullable Class<?> vsConstraint() {
        return get("VSConstraint", () -> cls("org.valkyrienskies.core.apigame.constraints.VSConstraint"));
    }

    /** {@code VSAttachmentConstraint(long, long, double, Vector3dc, Vector3dc, double, double fixedDistance)}. */
    static @Nullable Constructor<?> attachmentConstraint() {
        return get("VSAttachmentConstraint.<init>", () ->
                cls("org.valkyrienskies.core.apigame.constraints.VSAttachmentConstraint")
                        .getConstructor(long.class, long.class, double.class,
                                Vector3dc.class, Vector3dc.class, double.class, double.class));
    }

    /** {@code VSRopeConstraint(long, long, double, Vector3dc, Vector3dc, double, double ropeLength)}. */
    static @Nullable Constructor<?> ropeConstraint() {
        return get("VSRopeConstraint.<init>", () ->
                cls("org.valkyrienskies.core.apigame.constraints.VSRopeConstraint")
                        .getConstructor(long.class, long.class, double.class,
                                Vector3dc.class, Vector3dc.class, double.class, double.class));
    }

    /** {@code VSPosDampingConstraint(long, long, double, Vector3dc, Vector3dc, double, double posDamping)}. */
    static @Nullable Constructor<?> posDampingConstraint() {
        return get("VSPosDampingConstraint.<init>", () ->
                cls("org.valkyrienskies.core.apigame.constraints.VSPosDampingConstraint")
                        .getConstructor(long.class, long.class, double.class,
                                Vector3dc.class, Vector3dc.class, double.class, double.class));
    }

    /** {@code VSHingeOrientationConstraint(long, long, double, Quaterniondc, Quaterniondc, double maxTorque)}. */
    static @Nullable Constructor<?> hingeOrientationConstraint() {
        return get("VSHingeOrientationConstraint.<init>", () ->
                cls("org.valkyrienskies.core.apigame.constraints.VSHingeOrientationConstraint")
                        .getConstructor(long.class, long.class, double.class,
                                Quaterniondc.class, Quaterniondc.class, double.class));
    }

    /** {@code VSFixedOrientationConstraint(long, long, double, Quaterniondc, Quaterniondc, double maxTorque)}. */
    static @Nullable Constructor<?> fixedOrientationConstraint() {
        return get("VSFixedOrientationConstraint.<init>", () ->
                cls("org.valkyrienskies.core.apigame.constraints.VSFixedOrientationConstraint")
                        .getConstructor(long.class, long.class, double.class,
                                Quaterniondc.class, Quaterniondc.class, double.class));
    }

    // --- W1: constraint introspection (orphan dedup) ---

    /** {@code VSConstraint.getShipId0(): long}. */
    static @Nullable Method constraintShipId0() {
        Class<?> constraint = vsConstraint();
        if (constraint == null) {
            return null;
        }
        return get("VSConstraint.getShipId0", () -> constraint.getMethod("getShipId0"));
    }

    /** {@code VSConstraint.getShipId1(): long}. */
    static @Nullable Method constraintShipId1() {
        Class<?> constraint = vsConstraint();
        if (constraint == null) {
            return null;
        }
        return get("VSConstraint.getShipId1", () -> constraint.getMethod("getShipId1"));
    }

    /** {@code VSConstraint.getConstraintType(): VSConstraintType} (enum; compared by name). */
    static @Nullable Method constraintType() {
        Class<?> constraint = vsConstraint();
        if (constraint == null) {
            return null;
        }
        return get("VSConstraint.getConstraintType", () -> constraint.getMethod("getConstraintType"));
    }

    /** {@code VSForceConstraint} — the subinterface carrying local anchors (rope/attachment/damping). */
    static @Nullable Class<?> vsForceConstraint() {
        return get("VSForceConstraint", () -> cls("org.valkyrienskies.core.apigame.constraints.VSForceConstraint"));
    }

    /** {@code VSForceConstraint.getLocalPos0(): Vector3dc}. */
    static @Nullable Method forceConstraintLocalPos0() {
        Class<?> force = vsForceConstraint();
        if (force == null) {
            return null;
        }
        return get("VSForceConstraint.getLocalPos0", () -> force.getMethod("getLocalPos0"));
    }

    /** {@code VSForceConstraint.getLocalPos1(): Vector3dc}. */
    static @Nullable Method forceConstraintLocalPos1() {
        Class<?> force = vsForceConstraint();
        if (force == null) {
            return null;
        }
        return get("VSForceConstraint.getLocalPos1", () -> force.getMethod("getLocalPos1"));
    }

    // ---------------------------------------------------------------------------------------------
    // Attachment / force inducer
    // ---------------------------------------------------------------------------------------------

    /** 2.3 {@code ShipForcesInducer} (applyForces(PhysShip)); in 2.4 it is an ERROR-deprecated empty shell. */
    static @Nullable Class<?> shipForcesInducer() {
        return get("ShipForcesInducer", () -> cls("org.valkyrienskies.core.api.ships.ShipForcesInducer"));
    }

    /** {@code ServerShip.saveAttachment(Class, Object)} — persistent; @JvmSynthetic in 2.4. */
    static @Nullable Method saveAttachment() {
        return get("ServerShip.saveAttachment", () ->
                ServerShip.class.getMethod("saveAttachment", Class.class, Object.class));
    }

    /** {@code ServerShip.getAttachment(Class)} — non-persistent first, then persistent; @JvmSynthetic in 2.4. */
    static @Nullable Method getAttachment() {
        return get("ServerShip.getAttachment", () ->
                ServerShip.class.getMethod("getAttachment", Class.class));
    }

    /** {@code LoadedServerShip.setAttachment(Class, Object)} — non-persistent; registers ShipForcesInducer. */
    static @Nullable Method setAttachment() {
        Class<?> loadedServerShip = get("LoadedServerShip.class", () ->
                cls("org.valkyrienskies.core.api.ships.LoadedServerShip"));
        if (loadedServerShip == null) {
            return null;
        }
        return get("LoadedServerShip.setAttachment", () ->
                loadedServerShip.getMethod("setAttachment", Class.class, Object.class));
    }

    // ---------------------------------------------------------------------------------------------
    // Assembly / teleport / scaling
    // ---------------------------------------------------------------------------------------------

    /** {@code ShipAssemblyKt.createNewShipWithBlocks(BlockPos, DenseBlockPosSet, ServerLevel): ServerShip}. */
    static @Nullable Method createNewShipWithBlocks() {
        return get("ShipAssemblyKt.createNewShipWithBlocks", () ->
                cls("org.valkyrienskies.mod.common.assembly.ShipAssemblyKt")
                        .getMethod("createNewShipWithBlocks", BlockPos.class, DenseBlockPosSet.class, ServerLevel.class));
    }

    /** 2.3 {@code ShipTeleportDataImpl} (core.impl.game). */
    static @Nullable Constructor<?> shipTeleportDataImpl() {
        return get("ShipTeleportDataImpl.<init>", () ->
                cls("org.valkyrienskies.core.impl.game.ShipTeleportDataImpl")
                        .getConstructor(Vector3dc.class, Quaterniondc.class, Vector3dc.class, Vector3dc.class,
                                String.class, Double.class));
    }

    static @Nullable Class<?> shipTeleportData() {
        return get("ShipTeleportData", () -> cls("org.valkyrienskies.core.apigame.ShipTeleportData"));
    }

    /** {@code ValkyrienSkiesMod.vsCore} public static field (2.3 type apigame.VSCore). */
    static @Nullable Field vsCoreField() {
        return get("ValkyrienSkiesMod.vsCore", () -> ValkyrienSkiesMod.class.getField("vsCore"));
    }

    /** {@code VSCoreCommands.scaleShip(ServerShipWorld, ServerShip, double)}. */
    static @Nullable Method scaleShip() {
        return get("VSCoreCommands.scaleShip", () ->
                cls("org.valkyrienskies.core.apigame.VSCoreCommands")
                        .getMethod("scaleShip", ServerShipWorld.class, ServerShip.class, double.class));
    }
}