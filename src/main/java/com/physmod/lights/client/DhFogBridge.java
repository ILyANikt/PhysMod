package com.physmod.lights.client;

import com.physmod.PhysMod;
import net.minecraftforge.fml.ModList;
import org.jetbrains.annotations.Nullable;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Zero-dependency lazy bridge to Distant Horizons' far-fog and LOD radius configuration, so
 * distant custom lights ({@code unloadWithChunk=false}) can fade smoothly with DH terrain fog
 * (or extended horizon fog on non-DH clients) instead of clipping at the vanilla chunk border.
 *
 * <p>Mirrors the proven {@code DecorMod} {@code DhFogBridge} + {@code FarFogPolicy} pattern:
 * zero compile dependency on Distant Horizons, gated on {@code ModList.get().isLoaded("distanthorizons")},
 * resolves {@code com.seibel.distanthorizons.api.DhApi$Delayed} (with legacy static-field fallback)
 * via cached {@link MethodHandle}s bound to public API types via {@link MethodHandles#publicLookup()}.
 * Dedicated-server safe (lives strictly in the client package, never references JOML or RenderSystem).</p>
 */
public final class DhFogBridge {

    /**
     * Live DH far-fog window and LOD radius in blocks (camera-distance domain).
     * When DH far-fog is disabled/degenerate while the LOD radius is valid, {@code startBlocks}
     * and {@code endBlocks} are {@code 0f} while {@code lodRadiusBlocks > 0f}.
     */
    public record FogWindow(float startBlocks, float endBlocks, float lodRadiusBlocks) {
    }

    private static final String DH_MOD_ID = "distanthorizons";
    private static final String DH_API_CLASS = "com.seibel.distanthorizons.api.DhApi";

    private static final Object INIT_LOCK = new Object();
    private static volatile boolean initialized;
    private static volatile boolean dhLoaded;
    private static volatile boolean available;
    /** Public static nested class {@code DhApi$Delayed} (DH 2.x/3.x standard API shape). */
    @Nullable
    private static volatile Class<?> delayedClass;
    /** Legacy fallback: static field {@code DhApi.Delayed} holding an instance. */
    @Nullable
    private static volatile Field delayedField;
    /** Cached accessors keyed by runtime class identity. */
    private static final Map<Class<?>, Map<String, Optional<MethodHandle>>> ACCESSORS = new ConcurrentHashMap<>();
    private static final AtomicBoolean ERROR_LOGGED = new AtomicBoolean(false);

    private DhFogBridge() {
    }

    /** Returns {@code true} if Distant Horizons is loaded in the current Forge mod list. */
    public static boolean isDistantHorizonsLoaded() {
        ensureInitialized();
        return dhLoaded;
    }

    /**
     * Reads the live Distant Horizons far-fog window and LOD radius in blocks, or {@code null}
     * when DH is absent, not yet initialized, or unreadable. Safe to call once per frame; never throws.
     */
    @Nullable
    public static FogWindow fogWindow() {
        ensureInitialized();
        if (!available) {
            return null;
        }
        try {
            final Object configs = readDelayedConfigs();
            if (configs == null) {
                return null; // DH pre-init; retry next frame
            }
            final Object graphics = access(configs, "graphics");
            if (graphics == null) {
                return null;
            }
            final Float radiusChunks = number(access(graphics, "chunkRenderDistance"));
            if (radiusChunks == null || !Float.isFinite(radiusChunks) || radiusChunks <= 0.0f) {
                return null;
            }
            final float lodRadiusBlocks = radiusChunks * 16.0f;
            Object fog = access(graphics, "fog");
            if (fog == null) {
                fog = access(configs, "fog");
            }
            final Object farFog = fog != null ? access(fog, "farFog") : null;
            final Object fogSrc = farFog != null ? farFog : fog;
            Float startFraction = fogSrc != null ? number(access(fogSrc, "farFogStartDistance")) : null;
            if (startFraction == null && fogSrc != null) {
                startFraction = number(access(fogSrc, "farFogStart"));
            }
            Float endFraction = fogSrc != null ? number(access(fogSrc, "farFogEndDistance")) : null;
            if (endFraction == null && fogSrc != null) {
                endFraction = number(access(fogSrc, "farFogEnd"));
            }
            return sanitizeWindow(lodRadiusBlocks, startFraction, endFraction);
        } catch (final Throwable t) {
            disableOnRuntimeFailure(t);
            return null;
        }
    }

    /**
     * Converts a validated LOD radius in blocks and optional start/end fractions into a {@link FogWindow}.
     * Returns {@code null} only if {@code lodRadiusBlocks} is non-positive or non-finite.
     */
    @Nullable
    public static FogWindow sanitizeWindow(
            final float lodRadiusBlocks,
            @Nullable final Float startFraction,
            @Nullable final Float endFraction
    ) {
        if (!Float.isFinite(lodRadiusBlocks) || lodRadiusBlocks <= 0.0f) {
            return null;
        }
        if (startFraction != null && endFraction != null
                && Float.isFinite(startFraction) && Float.isFinite(endFraction)) {
            final float startF = clamp01(startFraction);
            final float endF = clamp01(endFraction);
            if (endF > startF) {
                final float start = lodRadiusBlocks * startF;
                final float end = lodRadiusBlocks * endF;
                if (Float.isFinite(end) && end > start) {
                    return new FogWindow(start, end, lodRadiusBlocks);
                }
            }
        }
        return new FogWindow(0.0f, 0.0f, lodRadiusBlocks);
    }

    /**
     * Computes the distant-light visibility multiplier in {@code [0, 1]} for a retained light
     * ({@code unloadWithChunk == false}) at {@code distanceBlocks} from the camera.
     *
     * <ul>
     *   <li>Hard safety cap: returns {@code 0.0f} when {@code distanceBlocks >= effectiveMaxDist + 64f}.</li>
     *   <li>{@code ignoreFog == true}: stays {@code 1.0f} up to {@code 0.90 * effectiveMaxDist}, then
     *       smoothsteps to {@code 0.0f} at {@code effectiveMaxDist} (no abrupt pop at the hard limit).</li>
     *   <li>{@code ignoreFog == false && extendFogEnabled}: follows the live DH far-fog window when
     *       available ({@code endBlocks > startBlocks}), otherwise fades across
     *       {@code [0.70 * effectiveMaxDist, effectiveMaxDist]}.</li>
     *   <li>{@code ignoreFog == false && !extendFogEnabled}: fades across
     *       {@code [0.75 * vanillaRenderDist, vanillaRenderDist]}.</li>
     * </ul>
     */
    public static float distantVisibilityFactor(
            final float distanceBlocks,
            final float effectiveMaxDist,
            final boolean ignoreFog,
            final boolean extendFogEnabled,
            @Nullable final FogWindow dhWindow,
            final float vanillaRenderDist
    ) {
        if (!Float.isFinite(distanceBlocks) || !Float.isFinite(effectiveMaxDist) || effectiveMaxDist <= 0.0f) {
            return 0.0f;
        }
        if (distanceBlocks >= effectiveMaxDist + 64.0f) {
            return 0.0f;
        }
        if (ignoreFog) {
            return 1.0f - smoothstep(effectiveMaxDist * 0.90f, effectiveMaxDist, distanceBlocks);
        }
        if (extendFogEnabled) {
            if (dhWindow != null
                    && Float.isFinite(dhWindow.startBlocks())
                    && Float.isFinite(dhWindow.endBlocks())
                    && dhWindow.endBlocks() > dhWindow.startBlocks()) {
                float start = dhWindow.startBlocks();
                float end = dhWindow.endBlocks();
                if (end > effectiveMaxDist) {
                    end = effectiveMaxDist;
                    start = Math.min(start, end * 0.90f);
                }
                return 1.0f - smoothstep(start, end, distanceBlocks);
            }
            return 1.0f - smoothstep(effectiveMaxDist * 0.70f, effectiveMaxDist, distanceBlocks);
        }
        final float vrd = (Float.isFinite(vanillaRenderDist) && vanillaRenderDist > 0.0f)
                ? vanillaRenderDist : 128.0f;
        final float end = Math.min(vrd, effectiveMaxDist);
        return 1.0f - smoothstep(end * 0.75f, end, distanceBlocks);
    }

    /** Standard cubic Hermite smoothstep: {@code 0} at/below {@code edge0}, {@code 1} at/above {@code edge1}. */
    public static float smoothstep(final float edge0, final float edge1, final float x) {
        if (!(edge1 > edge0)) {
            return !(x > edge0) ? 0.0f : 1.0f;
        }
        if (!(x > edge0)) {
            return 0.0f;
        }
        if (x >= edge1) {
            return 1.0f;
        }
        final float t = (x - edge0) / (edge1 - edge0);
        return t * t * (3.0f - 2.0f * t);
    }

    private static float clamp01(final float v) {
        return v < 0.0f ? 0.0f : (v > 1.0f ? 1.0f : v);
    }

    private static void ensureInitialized() {
        if (initialized) {
            return;
        }
        synchronized (INIT_LOCK) {
            if (initialized) {
                return;
            }
            final ModList modList = ModList.get();
            if (modList == null || !modList.isLoaded(DH_MOD_ID)) {
                dhLoaded = false;
                available = false;
                initialized = true;
                return;
            }
            dhLoaded = true;
            try {
                final Class<?> nested = resolveDelayedNestedClass(DH_API_CLASS);
                if (nested != null) {
                    delayedClass = nested;
                } else {
                    delayedField = Class.forName(DH_API_CLASS).getField("Delayed");
                }
                available = true;
                PhysMod.LOGGER.info("FrontMine Lights: Distant Horizons detected; DH far-fog bridge enabled.");
            } catch (final Throwable t) {
                available = false;
                delayedClass = null;
                delayedField = null;
                if (ERROR_LOGGED.compareAndSet(false, true)) {
                    PhysMod.LOGGER.warn("FrontMine Lights: Distant Horizons loaded but DhApi resolution failed ({}); falling back to horizon fog window.",
                            t.toString());
                }
            }
            initialized = true;
        }
    }

    @Nullable
    private static Class<?> resolveDelayedNestedClass(final String apiClassName) {
        try {
            return Class.forName(apiClassName + "$Delayed");
        } catch (final Throwable t) {
            return null;
        }
    }

    @Nullable
    private static Object readDelayedConfigs() throws Throwable {
        final Class<?> nested = delayedClass;
        if (nested != null) {
            return accessMember(null, nested, "configs");
        }
        final Field field = delayedField;
        if (field == null) {
            return null;
        }
        final Object delayed = field.get(null);
        if (delayed == null) {
            return null;
        }
        return access(delayed, "configs");
    }

    @Nullable
    private static Object access(final Object target, final String name) throws Throwable {
        return accessMember(target, target.getClass(), name);
    }

    @Nullable
    private static Object accessMember(@Nullable final Object target, final Class<?> lookupClass, final String name) throws Throwable {
        final Map<String, Optional<MethodHandle>> perClass =
                ACCESSORS.computeIfAbsent(lookupClass, k -> new ConcurrentHashMap<>());
        final MethodHandle handle = perClass.computeIfAbsent(name, n -> resolveAccessor(lookupClass, n)).orElse(null);
        if (handle == null) {
            return null;
        }
        return handle.type().parameterCount() == 0 ? handle.invoke() : handle.invoke(target);
    }

    private static Optional<MethodHandle> resolveAccessor(final Class<?> clazz, final String name) {
        final MethodHandles.Lookup lookup = MethodHandles.publicLookup();
        final Deque<Class<?>> queue = new ArrayDeque<>();
        for (Class<?> c = clazz; c != null; c = c.getSuperclass()) {
            queue.add(c);
        }
        final Set<Class<?>> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        while (!queue.isEmpty()) {
            final Class<?> c = queue.poll();
            if (!seen.add(c)) {
                continue;
            }
            if (Modifier.isPublic(c.getModifiers())) {
                try {
                    return Optional.of(lookup.unreflect(c.getDeclaredMethod(name)));
                } catch (final ReflectiveOperationException ignored) {
                    // try public field next
                }
                try {
                    return Optional.of(lookup.unreflectGetter(c.getDeclaredField(name)));
                } catch (final ReflectiveOperationException ignored) {
                    // keep walking superclasses/interfaces
                }
            }
            Collections.addAll(queue, c.getInterfaces());
        }
        return Optional.empty();
    }

    @Nullable
    private static Float number(@Nullable final Object value) throws Throwable {
        if (value instanceof Number n) {
            return n.floatValue();
        }
        if (value == null) {
            return null;
        }
        Object inner = access(value, "getValue");
        if (inner == null) {
            inner = access(value, "get");
        }
        return inner instanceof Number n ? n.floatValue() : null;
    }

    private static void disableOnRuntimeFailure(final Throwable cause) {
        available = false;
        delayedClass = null;
        delayedField = null;
        if (ERROR_LOGGED.compareAndSet(false, true)) {
            PhysMod.LOGGER.warn("FrontMine Lights: DH far-fog config read failed ({}); disabling DH probe (horizon fog fallback active).",
                    cause.toString());
        }
    }
}
