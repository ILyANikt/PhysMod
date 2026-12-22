package com.physmod.loot.client;

import com.physmod.PhysMod;
import net.minecraftforge.fml.ModList;
import org.jetbrains.annotations.Nullable;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

/**
 * Client-only zero-compile-dependency compatibility bridge for Oculus / Iris shaders.
 *
 * <p>Uses a bound {@link MethodHandle} to query {@code IrisApi.getInstance().isRenderingShadowPass()}
 * (probing {@code net.irisshaders.iris.api.v0.IrisApi} first, then legacy
 * {@code net.coderbot.iris.api.v0.IrisApi}) so translucent fullbright pickup rings are never drawn
 * into the shadow map pass.
 */
public final class OculusCompat {

    private static final String[] IRIS_API_CLASSES = {
            "net.irisshaders.iris.api.v0.IrisApi",
            "net.coderbot.iris.api.v0.IrisApi"
    };

    private static volatile boolean initialized = false;
    @Nullable
    private static volatile MethodHandle isShadowPassHandle = null;

    private OculusCompat() {
    }

    private static void ensureInitialized() {
        if (initialized) {
            return;
        }
        synchronized (OculusCompat.class) {
            if (initialized) {
                return;
            }
            if (ModList.get().isLoaded("oculus") || ModList.get().isLoaded("iris")) {
                isShadowPassHandle = resolveHandle();
                if (isShadowPassHandle != null) {
                    PhysMod.LOGGER.info("FrontMine Loot: Oculus/Iris detected — shadow-pass guard enabled.");
                } else {
                    PhysMod.LOGGER.warn("FrontMine Loot: Oculus/Iris detected, but IrisApi.isRenderingShadowPass() could not be bound.");
                }
            }
            initialized = true;
        }
    }

    @Nullable
    private static MethodHandle resolveHandle() {
        final MethodHandles.Lookup lookup = MethodHandles.publicLookup();
        for (final String className : IRIS_API_CLASSES) {
            try {
                final Class<?> apiClass = Class.forName(className);
                final MethodHandle getInstance = lookup.findStatic(
                        apiClass, "getInstance", MethodType.methodType(apiClass));
                final Object instance = getInstance.invoke();
                if (instance == null) {
                    continue;
                }
                return lookup.findVirtual(
                        apiClass, "isRenderingShadowPass", MethodType.methodType(boolean.class)
                ).bindTo(instance);
            } catch (final Throwable ignored) {
                // Try next known IrisApi package.
            }
        }
        return null;
    }

    /**
     * Returns {@code true} while Oculus/Iris is actively rendering the shadow pass; {@code false}
     * otherwise (including when no shader mod is installed).
     */
    public static boolean isRenderingShadowPass() {
        ensureInitialized();
        final MethodHandle handle = isShadowPassHandle;
        if (handle == null) {
            return false;
        }
        try {
            return (boolean) handle.invokeExact();
        } catch (final Throwable t) {
            // Fail open safely and disable handle so we never spam errors per frame.
            isShadowPassHandle = null;
            PhysMod.LOGGER.warn("FrontMine Loot: disabling Oculus shadow-pass handle after invocation error", t);
            return false;
        }
    }
}
