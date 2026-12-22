package com.physmod.compat.vs2;

import com.physmod.PhysMod;
import com.physmod.config.PhysModServerConfig;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.fml.ModList;
import org.jetbrains.annotations.Nullable;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Class-loading + reflection firewall for the OPTIONAL VS2 ship-transfer integration (13.5 PART L3).
 * Imports <b>no Valkyrien Skies types</b> — every VS2 class/method/field is reached through cached,
 * fail-once handles, so this class (and the {@link VsTransferHook} shell) loads safely on a dedicated
 * server with or without VS2.
 *
 * <p><b>Fail-once:</b> each symbol is resolved at most once; a {@link ReflectiveOperationException} or
 * {@link LinkageError} permanently marks it dead (cached sentinel) and is logged a single time. Callers
 * null-check every handle and treat null as "feature unavailable; skip gracefully". This mirrors
 * {@code Vs23Handles} / {@code CreateReflect}.
 *
 * <p><b>Reuse the SPI:</b> ship CREATION / lookup / teleport go through the existing
 * {@code com.physmod.physics.compat.VsCompat} SPI (via {@code VsCompatProvider}) in {@link VsShipOps} —
 * NOT direct 2.4 imports. This firewall only covers the transfer-specific operations the SPI does not
 * expose: {@code ShipAssembler.deleteShip} (clear) and {@code ICopyableBlock.onPaste} (shipId remap),
 * plus the runtime version markers.
 *
 * <p><b>Dedicated-server safety:</b> the reflected methods ({@code deleteShip(ServerLevel,ServerShip,
 * boolean,boolean)}, {@code onPaste(ServerLevel,BlockPos,BlockState,Map,Map,CompoundTag)}) have no
 * client-only overloads, so {@code getMethod} never eagerly resolves a {@code Minecraft}/{@code ClientLevel}
 * parameter (the RuntimeDistCleaner pitfall documented in {@code Vs23Handles}).
 */
public final class VsTransferReflect {

    public static final String VS2_MOD_ID = "valkyrienskies";

    // Version markers (see docs/VS2_23_COMPAT.md §4 + VsCompatProvider).
    static final String MARKER_24_LISTENER = "org.valkyrienskies.core.api.ships.ShipPhysicsListener";
    static final String MARKER_24_FACADE = "org.valkyrienskies.mod.api.ValkyrienSkies";
    static final String MARKER_23_SHIP_OBJECT = "org.valkyrienskies.core.game.ships.ShipObjectServer";
    static final String MARKER_23_WORLD_CORE = "org.valkyrienskies.core.apigame.world.ServerShipWorldCore";

    private static final String C_SHIP_ASSEMBLER = "org.valkyrienskies.mod.common.assembly.ShipAssembler";
    private static final String C_SERVER_SHIP = "org.valkyrienskies.core.api.ships.ServerShip";
    private static final String C_ICOPYABLE = "org.valkyrienskies.mod.common.assembly.ICopyableBlock";

    private static final Object FAILED = new Object();
    private static final Map<String, Object> CACHE = new ConcurrentHashMap<>();
    private static final Set<String> LOGGED = ConcurrentHashMap.newKeySet();

    private VsTransferReflect() {
    }

    // ------------------------------------------------------------------
    // Availability gate (headless / absent / config-toggle safe)
    // ------------------------------------------------------------------

    /**
     * True when the VS2 ship-transfer lane may run: the {@code valkyrienskies} mod is actually loaded
     * (headless has no FML {@code ModList} → false) AND {@code [mapgen] vs2Ships} is enabled. VS2 is a
     * mandatory dependency in production, so this gate mainly handles the config toggle, headless tests
     * and a broken/partial install. The VS2-importing {@link VsShipOps} is only class-loaded when this
     * returns true (lazy constant-pool resolution, same firewall pattern as {@code CreateCompat}).
     */
    public static boolean available() {
        if (!PhysModServerConfig.isMapgenVs2Ships()) {
            return false;
        }
        final ModList modList = ModList.get();
        if (modList == null || !modList.isLoaded(VS2_MOD_ID)) {
            return false;
        }
        // A present-but-unlinkable VS install degrades to absent instead of throwing.
        return classPresent(MARKER_24_LISTENER) || classPresent(MARKER_23_WORLD_CORE)
                || classPresent(MARKER_23_SHIP_OBJECT);
    }

    /** Runtime version probe → {@link VsShipMath#GEN_24} / {@link VsShipMath#GEN_23} / {@link VsShipMath#GEN_ABSENT}. */
    public static String probeGeneration() {
        return VsShipMath.selectGeneration(
                classPresent(MARKER_24_LISTENER), classPresent(MARKER_24_FACADE),
                classPresent(MARKER_23_SHIP_OBJECT) || classPresent(MARKER_23_WORLD_CORE));
    }

    /** {@code Class.forName(name, false, loader)} — presence without initialization; fail-once false. */
    public static boolean classPresent(final String name) {
        final Object cached = CACHE.computeIfAbsent("cls:" + name, k -> {
            try {
                return Class.forName(name, false, VsTransferReflect.class.getClassLoader());
            } catch (ClassNotFoundException | LinkageError e) {
                return FAILED;
            }
        });
        return cached != FAILED;
    }

    @Nullable
    private static Class<?> classFor(final String name) {
        final Object cached = CACHE.computeIfAbsent("cls:" + name, k -> {
            try {
                return Class.forName(name, false, VsTransferReflect.class.getClassLoader());
            } catch (ClassNotFoundException | LinkageError e) {
                logOnce("class " + name, e);
                return FAILED;
            }
        });
        return cached == FAILED ? null : (Class<?>) cached;
    }

    // ------------------------------------------------------------------
    // deleteShip (clear) — 2.4 ShipAssembler.INSTANCE.deleteShip(level, ship, deleteBlocks, dropBlocks)
    // ------------------------------------------------------------------

    /**
     * True when the 2.4 {@code ShipAssembler.deleteShip} path is resolvable (method + INSTANCE).
     * False on VS 2.3 / a broken install (fail-once) — callers must then NOT remove ship-bound content
     * (the ship would survive without its lights/loot; v0.1.55 LOW).
     */
    public static boolean deleteAvailable() {
        return deleteShipMethod() != null && assemblerInstance() != null;
    }

    /**
     * Deletes a ship and (optionally) its shipyard blocks. Verified 2.4.11 signature
     * {@code ShipAssembler.deleteShip(ServerLevel, ServerShip, boolean deleteBlocks, boolean dropBlocks): int}.
     * We pass {@code deleteBlocks=true, dropBlocks=false} (remove the hull, do not litter items).
     * Returns true on success. On VS 2.3 the {@code ShipAssembler} class is absent → the handle fails
     * once and clear degrades to lights/loot reconcile only (best-effort, logged once).
     */
    public static boolean deleteShip(final ServerLevel level, final Object ship) {
        final Method method = deleteShipMethod();
        final Object instance = assemblerInstance();
        if (method == null || instance == null || ship == null) {
            return false;
        }
        try {
            method.invoke(instance, level, ship, Boolean.TRUE, Boolean.FALSE);
            return true;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            logOnce("deleteShip invoke", e);
            return false;
        }
    }

    @Nullable
    private static Method deleteShipMethod() {
        final Object cached = CACHE.computeIfAbsent("deleteShip", k -> {
            try {
                final Class<?> assembler = Class.forName(C_SHIP_ASSEMBLER, false, VsTransferReflect.class.getClassLoader());
                final Class<?> serverShip = Class.forName(C_SERVER_SHIP, false, VsTransferReflect.class.getClassLoader());
                return assembler.getMethod("deleteShip", ServerLevel.class, serverShip, boolean.class, boolean.class);
            } catch (ReflectiveOperationException | LinkageError e) {
                logOnce("deleteShip resolve", e);
                return FAILED;
            }
        });
        return cached == FAILED ? null : (Method) cached;
    }

    @Nullable
    private static Object assemblerInstance() {
        final Object cached = CACHE.computeIfAbsent("assemblerInstance", k -> {
            try {
                final Class<?> assembler = Class.forName(C_SHIP_ASSEMBLER, false, VsTransferReflect.class.getClassLoader());
                final Field instance = assembler.getField("INSTANCE");
                final Object value = instance.get(null);
                return value == null ? FAILED : value;
            } catch (ReflectiveOperationException | LinkageError e) {
                logOnce("ShipAssembler.INSTANCE resolve", e);
                return FAILED;
            }
        });
        return cached == FAILED ? null : cached;
    }

    // ------------------------------------------------------------------
    // ICopyableBlock.onPaste (shipId remap) — best-effort post-assembly pass
    // ------------------------------------------------------------------

    /** True when the block entity implements VS2 {@code ICopyableBlock} (handle resolved fail-once). */
    public static boolean isCopyable(final Object blockEntity) {
        final Class<?> iface = classFor(C_ICOPYABLE);
        return iface != null && blockEntity != null && iface.isInstance(blockEntity);
    }

    /**
     * Invokes {@code ICopyableBlock.onPaste(level, pos, state, oldShipIdToNewId, shipPosPairs, nbt)} on a
     * copyable BE and loads the returned tag back, remapping ship-id references to the freshly assembled
     * ship. The {@code shipPosPairs} map is empty (no per-ship position compensation needed for a fresh
     * axis-aligned re-assembly). Best-effort: a missing handle / failed invoke is logged once and skipped.
     * Returns true when a remap tag was applied.
     */
    public static boolean remapCopyable(final ServerLevel level, final BlockPos pos, final BlockState state,
                                       final Object blockEntity, final Map<Long, Long> oldToNew,
                                       final CompoundTag currentNbt) {
        final Method method = onPasteMethod();
        if (method == null || blockEntity == null || !isCopyable(blockEntity)) {
            return false;
        }
        try {
            final Object result = method.invoke(blockEntity, level, pos, state, oldToNew,
                    java.util.Collections.emptyMap(), currentNbt);
            if (result instanceof CompoundTag tag && !tag.isEmpty()) {
                // Load the remapped NBT back into the live BE (server thread).
                if (blockEntity instanceof net.minecraft.world.level.block.entity.BlockEntity be) {
                    be.load(tag);
                }
                return true;
            }
            return false;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            logOnce("ICopyableBlock.onPaste invoke", e);
            return false;
        }
    }

    @Nullable
    private static Method onPasteMethod() {
        final Object cached = CACHE.computeIfAbsent("onPaste", k -> {
            try {
                final Class<?> iface = Class.forName(C_ICOPYABLE, false, VsTransferReflect.class.getClassLoader());
                return iface.getMethod("onPaste", ServerLevel.class, BlockPos.class, BlockState.class,
                        Map.class, Map.class, CompoundTag.class);
            } catch (ReflectiveOperationException | LinkageError e) {
                logOnce("ICopyableBlock.onPaste resolve", e);
                return FAILED;
            }
        });
        return cached == FAILED ? null : (Method) cached;
    }

    // ------------------------------------------------------------------
    // Internals
    // ------------------------------------------------------------------

    private static void logOnce(final String what, final Throwable t) {
        if (LOGGED.add(what)) {
            PhysMod.LOGGER.warn("[VS2 transfer] {} unavailable (fail-once): {}", what, t.toString());
        }
    }

    /** Drops all cached handles + fail-once state (headless tests / full reset). */
    public static void reset() {
        CACHE.clear();
        LOGGED.clear();
    }
}
