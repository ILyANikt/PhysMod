package com.physmod.physics.compat;

import com.physmod.PhysMod;
import net.minecraft.server.MinecraftServer;
import net.minecraftforge.server.ServerLifecycleHooks;

/**
 * Runtime VS version detection and singleton access to the selected {@link VsCompat} implementation.
 *
 * <p>Detection (performed once in {@code FMLCommonSetupEvent#enqueueWork}, never in the parallel
 * {@code @Mod} constructor): presence of {@code org.valkyrienskies.core.api.ships.ShipPhysicsListener}
 * AND the {@code org.valkyrienskies.mod.api.ValkyrienSkies} facade → VS 2.4; otherwise VS 2.3.
 * Class presence is probed without initialization ({@code Class.forName(name, false, loader)}).
 *
 * <p>Both implementations ship in the same jar; only the selected one is ever instantiated, so
 * 2.4-only classes ({@code VsCompat24}, {@code PhysObjectAttachment}) are never loaded on a 2.3
 * runtime and 2.3 reflection handles are never resolved on a 2.4 runtime.
 */
public final class VsCompatProvider {
    private static final String MARKER_24_LISTENER = "org.valkyrienskies.core.api.ships.ShipPhysicsListener";
    private static final String MARKER_24_FACADE = "org.valkyrienskies.mod.api.ValkyrienSkies";

    private static volatile VsCompat instance;

    private VsCompatProvider() {
    }

    /** Idempotent initialization; call from {@code FMLCommonSetupEvent#enqueueWork}. */
    public static void init() {
        if (instance != null) {
            return;
        }
        synchronized (VsCompatProvider.class) {
            if (instance != null) {
                return;
            }
            boolean vs24 = classPresent(MARKER_24_LISTENER) && classPresent(MARKER_24_FACADE);
            VsCompat selected = vs24 ? new VsCompat24() : new VsCompat23();
            selected.registerAttachments();
            instance = selected;
            PhysMod.LOGGER.info("FrontMine VS compat layer active: VS {} implementation.", selected.version());
        }
    }

    /**
     * The selected implementation. Normally initialized during common setup; if accessed earlier
     * (e.g. by another mod's setup ordering), initializes lazily on first use. Because
     * {@code registerAttachments} must run on the main thread, the lazy path logs a fail-fast warning
     * (see {@link #warnEarlyInit}) rather than silently registering from a parallel mod-loading thread.
     */
    public static VsCompat get() {
        VsCompat current = instance;
        if (current == null) {
            warnEarlyInit();
            init();
            current = instance;
        }
        return current;
    }

    /**
     * Fail-fast diagnostic for lazy initialization outside {@code FMLCommonSetupEvent#enqueueWork}.
     * Attachment registration is main-thread-only; our own code always initializes during common setup,
     * so reaching this path means something touched the SPI too early (e.g. another mod's setup ordering).
     * When a server is running we can prove the calling thread is wrong and log an error; during mod
     * loading there is no server yet and the main thread cannot be identified from common code, so we log
     * a warning naming the thread instead of guessing.
     */
    private static void warnEarlyInit() {
        MinecraftServer server = ServerLifecycleHooks.getCurrentServer();
        if (server != null && !server.isSameThread()) {
            PhysMod.LOGGER.error("[VS compat] lazy init off the server thread ({}); attachment registration "
                    + "must run on the main thread during common setup", Thread.currentThread().getName());
        } else {
            PhysMod.LOGGER.warn("[VS compat] lazy init on thread '{}' before common setup completed; expected "
                    + "initialization from FMLCommonSetupEvent#enqueueWork (main thread)", Thread.currentThread().getName());
        }
    }

    private static boolean classPresent(final String className) {
        try {
            Class.forName(className, false, VsCompatProvider.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException | LinkageError e) {
            // LinkageError (e.g. NoClassDefFoundError) means a broken/partial VS install; treat the
            // marker as absent so detection degrades to the 2.3 reflection path instead of throwing.
            return false;
        }
    }
}