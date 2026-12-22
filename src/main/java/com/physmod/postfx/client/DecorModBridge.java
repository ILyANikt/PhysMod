package com.physmod.postfx.client;

import com.physmod.PhysMod;
import net.minecraft.client.Minecraft;
import net.minecraftforge.fml.ModList;
import org.jetbrains.annotations.Nullable;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

/**
 * Zero-compile-dependency runtime bridge detecting an active DecorMod ({@code decormod}) editor
 * session so FrontMine PostFX pauses cleanly for un-tinted 3D prop editing.
 *
 * <p>Uses {@link MethodHandles#publicLookup()} with one-shot in-world initialization and fail-once
 * permanent disable on any error.
 */
public final class DecorModBridge {

    private static final String DECORMOD_MOD_ID = "decormod";
    private static final String EDITOR_SESSION_CLASS = "com.decorstudio.decormod.client.editor.EditorSession";

    private static volatile boolean initialized = false;
    private static volatile boolean decorModLoaded = false;
    @Nullable
    private static volatile MethodHandle sessionGetInstance = null;
    @Nullable
    private static volatile MethodHandle sessionIsActive = null;

    private DecorModBridge() {
    }

    private static void ensureInitialized() {
        if (initialized) {
            return;
        }
        synchronized (DecorModBridge.class) {
            if (initialized) {
                return;
            }
            decorModLoaded = ModList.get().isLoaded(DECORMOD_MOD_ID);
            if (!decorModLoaded) {
                initialized = true;
                return;
            }
            final MethodHandles.Lookup lookup = MethodHandles.publicLookup();
            try {
                final Class<?> sessionClass = Class.forName(EDITOR_SESSION_CLASS);
                final MethodHandle getInst = lookup.findStatic(sessionClass, "getInstance", MethodType.methodType(sessionClass))
                        .asType(MethodType.methodType(Object.class));
                final MethodHandle active = lookup.findVirtual(sessionClass, "isActive", MethodType.methodType(boolean.class))
                        .asType(MethodType.methodType(boolean.class, Object.class));
                sessionGetInstance = getInst;
                sessionIsActive = active;
                PhysMod.LOGGER.info("FrontMine PostFX: bound DecorMod EditorSession bypass bridge");
            } catch (final Throwable t) {
                PhysMod.LOGGER.warn("FrontMine PostFX: DecorMod detected but EditorSession#isActive() could not be bound: {}", t.toString());
                sessionGetInstance = null;
                sessionIsActive = null;
            }
            initialized = true;
        }
    }

    /**
     * Returns {@code true} when DecorMod's editor session is currently active.
     * Always returns {@code false} when DecorMod is not loaded or the client is not in a world.
     */
    public static boolean isDecorEditorOpen() {
        final Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.level == null || mc.player == null || mc.getOverlay() != null) {
            return false;
        }
        ensureInitialized();
        if (!decorModLoaded) {
            return false;
        }
        final MethodHandle getInst = sessionGetInstance;
        final MethodHandle active = sessionIsActive;
        if (getInst == null || active == null) {
            return false;
        }
        try {
            final Object instance = getInst.invokeExact();
            return instance != null && (boolean) active.invokeExact(instance);
        } catch (final Throwable t) {
            sessionGetInstance = null;
            sessionIsActive = null;
            PhysMod.LOGGER.warn("FrontMine PostFX: disabling DecorMod EditorSession bridge after runtime error", t);
            return false;
        }
    }
}
