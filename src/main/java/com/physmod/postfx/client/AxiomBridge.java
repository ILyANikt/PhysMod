package com.physmod.postfx.client;

import com.physmod.PhysMod;
import net.minecraft.client.Minecraft;
import net.minecraftforge.fml.ModList;
import org.jetbrains.annotations.Nullable;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

/**
 * Zero-compile-dependency runtime bridge detecting active Axiom editor UI or context menu so
 * FrontMine PostFX automatically pauses for accurate color fidelity while building.
 *
 * <p>Uses {@link MethodHandles#publicLookup()} with one-shot initialization strictly while in-world
 * (never during {@code LoadingOverlay}) and permanent fail-once disable on any reflection error.
 */
public final class AxiomBridge {

    private static final String AXIOM_MOD_ID = "axiom";
    private static final String EDITOR_UI_CLASS = "com.moulberry.axiom.editor.EditorUI";
    private static final String CONTEXT_MENU_CLASS = "com.moulberry.axiom.ContextMenuManager";

    private static volatile boolean initialized = false;
    private static volatile boolean axiomLoaded = false;
    @Nullable
    private static volatile MethodHandle editorUiIsActive = null;
    @Nullable
    private static volatile MethodHandle contextMenuGetInstance = null;
    @Nullable
    private static volatile MethodHandle contextMenuIsActive = null;

    private AxiomBridge() {
    }

    private static void ensureInitialized() {
        if (initialized) {
            return;
        }
        synchronized (AxiomBridge.class) {
            if (initialized) {
                return;
            }
            axiomLoaded = ModList.get().isLoaded(AXIOM_MOD_ID);
            if (!axiomLoaded) {
                initialized = true;
                return;
            }
            final MethodHandles.Lookup lookup = MethodHandles.publicLookup();
            try {
                final Class<?> editorUiClass = Class.forName(EDITOR_UI_CLASS);
                editorUiIsActive = lookup.findStatic(editorUiClass, "isActive", MethodType.methodType(boolean.class));
            } catch (final Throwable t) {
                PhysMod.LOGGER.warn("FrontMine PostFX: Axiom detected but EditorUI#isActive() could not be bound: {}", t.toString());
                editorUiIsActive = null;
            }
            try {
                final Class<?> ctxClass = Class.forName(CONTEXT_MENU_CLASS);
                final MethodHandle getInst = lookup.findStatic(ctxClass, "getInstance", MethodType.methodType(ctxClass))
                        .asType(MethodType.methodType(Object.class));
                final MethodHandle active = lookup.findVirtual(ctxClass, "isActive", MethodType.methodType(boolean.class))
                        .asType(MethodType.methodType(boolean.class, Object.class));
                contextMenuGetInstance = getInst;
                contextMenuIsActive = active;
            } catch (final Throwable t) {
                PhysMod.LOGGER.warn("FrontMine PostFX: Axiom detected but ContextMenuManager#isActive() could not be bound: {}", t.toString());
                contextMenuGetInstance = null;
                contextMenuIsActive = null;
            }
            if (editorUiIsActive != null || contextMenuIsActive != null) {
                PhysMod.LOGGER.info("FrontMine PostFX: bound Axiom editor bypass bridge");
            }
            initialized = true;
        }
    }

    /**
     * Returns {@code true} when Axiom's EditorUI or radial/context menu is currently active.
     * Always returns {@code false} if Axiom is absent or the client is not in a world.
     */
    public static boolean isAxiomUiOpen() {
        final Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.level == null || mc.player == null || mc.getOverlay() != null) {
            return false;
        }
        ensureInitialized();
        if (!axiomLoaded) {
            return false;
        }
        final MethodHandle uiHandle = editorUiIsActive;
        if (uiHandle != null) {
            try {
                if ((boolean) uiHandle.invokeExact()) {
                    return true;
                }
            } catch (final Throwable t) {
                editorUiIsActive = null;
                PhysMod.LOGGER.warn("FrontMine PostFX: disabling Axiom EditorUI bridge after runtime error", t);
            }
        }
        final MethodHandle getInst = contextMenuGetInstance;
        final MethodHandle ctxActive = contextMenuIsActive;
        if (getInst != null && ctxActive != null) {
            try {
                final Object instance = getInst.invokeExact();
                if (instance != null && (boolean) ctxActive.invokeExact(instance)) {
                    return true;
                }
            } catch (final Throwable t) {
                contextMenuGetInstance = null;
                contextMenuIsActive = null;
                PhysMod.LOGGER.warn("FrontMine PostFX: disabling Axiom ContextMenuManager bridge after runtime error", t);
            }
        }
        return false;
    }
}
