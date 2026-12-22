package com.physmod.lights.client;

import com.mojang.blaze3d.platform.NativeImage;
import com.physmod.PhysMod;
import com.physmod.mixin.lights.LevelRendererAccessor;
import com.physmod.mixin.lights.LightTextureAccessor;
import com.physmod.mixin.lights.RenderChunkInfoAccessor;
import com.physmod.mixin.lights.ShaderInstanceAccessor;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.chunk.ChunkRenderDispatcher;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraftforge.fml.ModList;
import org.jetbrains.annotations.Nullable;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

/**
 * Zero-compile-dependency compatibility bridge for Oculus/Iris, Embeddium/Sodium, and vanilla
 * 1.20.1 LightTexture / ShaderInstance / LevelRenderer internals.
 */
public final class LightShaderCompat {

    private static final String[] IRIS_API_CLASSES = {
            "net.irisshaders.iris.api.v0.IrisApi",
            "net.coderbot.iris.api.v0.IrisApi"
    };

    private static final String[] SODIUM_RENDERER_CLASSES = {
            "org.embeddedt.embeddium.impl.render.EmbeddiumWorldRenderer",
            "me.jellysquid.mods.sodium.client.render.SodiumWorldRenderer",
            "net.caffeinemc.mods.sodium.client.render.SodiumWorldRenderer"
    };

    private static volatile boolean initialized = false;
    @Nullable
    private static volatile MethodHandle irisPackInUse = null;
    @Nullable
    private static volatile MethodHandle irisShadowPass = null;
    @Nullable
    private static volatile MethodHandle sodiumInstanceNullable = null;
    @Nullable
    private static volatile MethodHandle sodiumIsBoxVisible = null;

    private LightShaderCompat() {
    }

    private static void ensureInitialized() {
        if (initialized) {
            return;
        }
        synchronized (LightShaderCompat.class) {
            if (initialized) {
                return;
            }
            initIris();
            initSodium();
            initialized = true;
        }
    }

    private static void initIris() {
        if (!ModList.get().isLoaded("oculus") && !ModList.get().isLoaded("iris")) {
            return;
        }
        final MethodHandles.Lookup lookup = MethodHandles.publicLookup();
        for (final String className : IRIS_API_CLASSES) {
            try {
                final Class<?> apiClass = Class.forName(className);
                final Object instance = lookup.findStatic(apiClass, "getInstance", MethodType.methodType(apiClass)).invoke();
                if (instance == null) {
                    continue;
                }
                final MethodHandle packInUse = lookup.findVirtual(apiClass, "isShaderPackInUse", MethodType.methodType(boolean.class))
                        .bindTo(instance);
                final MethodHandle shadowPass = lookup.findVirtual(apiClass, "isRenderingShadowPass", MethodType.methodType(boolean.class))
                        .bindTo(instance);
                irisPackInUse = packInUse;
                irisShadowPass = shadowPass;
                PhysMod.LOGGER.info("FrontMine Lights: bound Oculus/Iris API via {}", className);
                return;
            } catch (final Throwable ignored) {
                // Probe next known IrisApi package.
            }
        }
        PhysMod.LOGGER.warn("FrontMine Lights: Oculus/Iris detected but IrisApi could not be bound");
    }

    private static void initSodium() {
        if (!ModList.get().isLoaded("embeddium") && !ModList.get().isLoaded("rubidium") && !ModList.get().isLoaded("sodium")) {
            return;
        }
        final MethodHandles.Lookup lookup = MethodHandles.publicLookup();
        for (final String className : SODIUM_RENDERER_CLASSES) {
            try {
                final Class<?> type = Class.forName(className);
                final MethodHandle instance = lookup.findStatic(type, "instanceNullable", MethodType.methodType(type))
                        .asType(MethodType.methodType(Object.class));
                final MethodHandle boxVisible = lookup.findVirtual(type, "isBoxVisible",
                                MethodType.methodType(boolean.class, double.class, double.class, double.class,
                                        double.class, double.class, double.class))
                        .asType(MethodType.methodType(boolean.class, Object.class, double.class, double.class,
                                double.class, double.class, double.class, double.class));
                sodiumInstanceNullable = instance;
                sodiumIsBoxVisible = boxVisible;
                PhysMod.LOGGER.info("FrontMine Lights: bound Embeddium/Sodium section culling via {}", className);
                return;
            } catch (final Throwable ignored) {
                // Probe next known renderer package.
            }
        }
        PhysMod.LOGGER.warn("FrontMine Lights: Embeddium/Sodium detected, falling back to frustum-only culling");
    }

    /** True when an Oculus/Iris shader pack is currently active. */
    public static boolean isShaderPackInUse() {
        ensureInitialized();
        final MethodHandle handle = irisPackInUse;
        if (handle == null) {
            return false;
        }
        try {
            return (boolean) handle.invokeExact();
        } catch (final Throwable t) {
            irisPackInUse = null;
            PhysMod.LOGGER.warn("FrontMine Lights: disabling Oculus isShaderPackInUse handle after error", t);
            return false;
        }
    }

    /** True while Oculus/Iris is actively rendering its shadow map pass. */
    public static boolean isRenderingShadowPass() {
        ensureInitialized();
        final MethodHandle handle = irisShadowPass;
        if (handle == null) {
            return false;
        }
        try {
            return (boolean) handle.invokeExact();
        } catch (final Throwable t) {
            irisShadowPass = null;
            PhysMod.LOGGER.warn("FrontMine Lights: disabling Oculus isRenderingShadowPass handle after error", t);
            return false;
        }
    }

    /** True if Embeddium/Sodium renderer visibility bridge is bound. */
    public static boolean hasSodiumRenderer() {
        ensureInitialized();
        return sodiumInstanceNullable != null && sodiumIsBoxVisible != null;
    }

    /** Captures the active Embeddium/Sodium world renderer instance for this frame, or null. */
    @Nullable
    public static Object captureSodiumRenderer() {
        ensureInitialized();
        final MethodHandle handle = sodiumInstanceNullable;
        if (handle == null) {
            return null;
        }
        try {
            return handle.invokeExact();
        } catch (final Throwable t) {
            sodiumInstanceNullable = null;
            sodiumIsBoxVisible = null;
            PhysMod.LOGGER.warn("FrontMine Lights: disabling Embeddium/Sodium culling handle after error", t);
            return null;
        }
    }

    /** Queries Embeddium/Sodium box visibility; fails open (returns true) on error. */
    public static boolean isBoxVisible(
            final Object renderer,
            final double minX,
            final double minY,
            final double minZ,
            final double maxX,
            final double maxY,
            final double maxZ
    ) {
        final MethodHandle handle = sodiumIsBoxVisible;
        if (renderer == null || handle == null) {
            return true;
        }
        try {
            return (boolean) handle.invokeExact(renderer, minX, minY, minZ, maxX, maxY, maxZ);
        } catch (final Throwable t) {
            sodiumIsBoxVisible = null;
            PhysMod.LOGGER.warn("FrontMine Lights: disabling Embeddium/Sodium isBoxVisible handle after error", t);
            return true;
        }
    }

    /** Populates {@code out} with the section keys currently rendered by vanilla {@link LevelRenderer}. */
    public static boolean fillVanillaVisibleSections(final LongSet out) {
        final LevelRenderer levelRenderer = Minecraft.getInstance().levelRenderer;
        if (levelRenderer == null) {
            return false;
        }
        final var list = ((LevelRendererAccessor) levelRenderer).frontmine$getRenderChunksInFrustum();
        if (list == null) {
            return false;
        }
        for (final Object info : list) {
            if (info == null) {
                continue;
            }
            final ChunkRenderDispatcher.RenderChunk chunk = ((RenderChunkInfoAccessor) info).frontmine$getChunk();
            if (chunk == null) {
                continue;
            }
            final BlockPos origin = chunk.getOrigin();
            out.add(SectionPos.asLong(origin.getX() >> 4, origin.getY() >> 4, origin.getZ() >> 4));
        }
        return !out.isEmpty();
    }

    /** True when the vanilla in-memory lightmap texture is readable. */
    public static boolean isLightmapReady() {
        return getLightPixels() != null;
    }

    /** Peak brightness (0..1) of the vanilla lightmap at (blockLight 0..15, skyLight 0..15). */
    public static float lightmapBrightness(final int blockLight, final int skyLight) {
        final NativeImage pixels = getLightPixels();
        if (pixels == null) {
            return 1.0f;
        }
        final int bx = Math.max(0, Math.min(15, blockLight));
        final int sy = Math.max(0, Math.min(15, skyLight));
        final int color = pixels.getPixelRGBA(bx, sy);
        final int peak = Math.max(color & 0xFF, Math.max((color >> 8) & 0xFF, (color >> 16) & 0xFF));
        return peak / 255.0f;
    }

    @Nullable
    private static NativeImage getLightPixels() {
        final Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.gameRenderer == null || mc.gameRenderer.lightTexture() == null) {
            return null;
        }
        return ((LightTextureAccessor) mc.gameRenderer.lightTexture()).frontmine$getLightPixels();
    }

    /** Informs Minecraft that its cached bound {@code ShaderInstance} is no longer active. */
    public static void forgetBoundShader() {
        ShaderInstanceAccessor.frontmine$setLastProgramId(-1);
        ShaderInstanceAccessor.frontmine$setLastAppliedShader(null);
    }
}
