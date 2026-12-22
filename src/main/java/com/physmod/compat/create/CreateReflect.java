package com.physmod.compat.create;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import org.jetbrains.annotations.Nullable;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Reflection firewall for the OPTIONAL Create 0.5.1 transfer integration (13.5 PART L2). This class
 * imports <b>no Create types</b> — every Create class/method/field is reached through cached
 * {@link MethodHandle}s resolved lazily, so it loads safely on a dedicated server with or without Create.
 *
 * <p><b>Fail-once:</b> each symbol (class / method / constructor / field) is resolved at most once. A
 * resolution failure ({@link ReflectiveOperationException} or {@link LinkageError}) permanently marks the
 * symbol dead (cached null) — it is never retried and never spams the log. Callers must null-check every
 * handle and treat a null as "this Create feature is unavailable; skip gracefully".
 *
 * <p>Protected members (e.g. {@code LinearActuatorBlockEntity.assemble()}) are reached via
 * {@code getDeclaredMethod + setAccessible + unreflect}; on a module path that denies access the symbol
 * fails once and the caller skips. All Create block lookups go through the <b>vanilla</b> block registry
 * ({@code create:<path>}), so no registrate API is reflected.
 */
public final class CreateReflect {

    private static final MethodHandles.Lookup LOOKUP = MethodHandles.lookup();

    private static final Map<String, Class<?>> CLASS_CACHE = new ConcurrentHashMap<>();
    private static final Set<String> DEAD_CLASSES = ConcurrentHashMap.newKeySet();
    private static final Map<String, MethodHandle> HANDLE_CACHE = new ConcurrentHashMap<>();
    private static final Set<String> DEAD_HANDLES = ConcurrentHashMap.newKeySet();

    private CreateReflect() {
    }

    /** True when the Create 0.5.1 guard passes (mod present + supported version + API marker). */
    public static boolean available() {
        return CreateCompat.isLoaded();
    }

    /** Resolves a Create class by name (initialize=false); null + fail-once when absent/unloadable. */
    @Nullable
    public static Class<?> classFor(final String name) {
        if (name == null || DEAD_CLASSES.contains(name)) {
            return null;
        }
        final Class<?> cached = CLASS_CACHE.get(name);
        if (cached != null) {
            return cached;
        }
        try {
            final Class<?> c = Class.forName(name, false, CreateReflect.class.getClassLoader());
            CLASS_CACHE.put(name, c);
            return c;
        } catch (final Throwable t) {
            DEAD_CLASSES.add(name);
            return null;
        }
    }

    /**
     * Instance method handle (public via {@code findVirtual}; protected/private via declared+unreflect).
     * Null + fail-once when the method is absent or inaccessible.
     */
    @Nullable
    public static MethodHandle method(final Class<?> owner, final String name, final Class<?> ret, final Class<?>... params) {
        if (owner == null) {
            return null;
        }
        final String key = owner.getName() + "#" + name + sig(params);
        if (DEAD_HANDLES.contains(key)) {
            return null;
        }
        final MethodHandle cached = HANDLE_CACHE.get(key);
        if (cached != null) {
            return cached;
        }
        try {
            MethodHandle mh;
            try {
                mh = LOOKUP.findVirtual(owner, name, MethodType.methodType(ret, params));
            } catch (final IllegalAccessException protectedAccess) {
                // Protected/private (e.g. LinearActuatorBlockEntity.assemble): walk the hierarchy for the
                // declaring class, then setAccessible + unreflect. Fail-once if absent anywhere.
                Method m = null;
                for (Class<?> c = owner; c != null; c = c.getSuperclass()) {
                    try {
                        m = c.getDeclaredMethod(name, params);
                        break;
                    } catch (final NoSuchMethodException ignored) {
                        // keep walking up
                    }
                }
                if (m == null) {
                    throw new NoSuchMethodException(owner.getName() + "#" + name);
                }
                m.setAccessible(true);
                mh = LOOKUP.unreflect(m);
            }
            HANDLE_CACHE.put(key, mh);
            return mh;
        } catch (final Throwable t) {
            DEAD_HANDLES.add(key);
            return null;
        }
    }

    /** Static method handle; null + fail-once when absent/inaccessible. */
    @Nullable
    public static MethodHandle staticMethod(final Class<?> owner, final String name, final Class<?> ret, final Class<?>... params) {
        if (owner == null) {
            return null;
        }
        final String key = owner.getName() + "#static#" + name + sig(params);
        if (DEAD_HANDLES.contains(key)) {
            return null;
        }
        final MethodHandle cached = HANDLE_CACHE.get(key);
        if (cached != null) {
            return cached;
        }
        try {
            final MethodHandle mh = LOOKUP.findStatic(owner, name, MethodType.methodType(ret, params));
            HANDLE_CACHE.put(key, mh);
            return mh;
        } catch (final Throwable t) {
            DEAD_HANDLES.add(key);
            return null;
        }
    }

    /** Constructor handle; null + fail-once when absent/inaccessible. */
    @Nullable
    public static MethodHandle ctor(final Class<?> owner, final Class<?>... params) {
        if (owner == null) {
            return null;
        }
        final String key = owner.getName() + "#<init>" + sig(params);
        if (DEAD_HANDLES.contains(key)) {
            return null;
        }
        final MethodHandle cached = HANDLE_CACHE.get(key);
        if (cached != null) {
            return cached;
        }
        try {
            final MethodHandle mh = LOOKUP.findConstructor(owner, MethodType.methodType(void.class, params));
            HANDLE_CACHE.put(key, mh);
            return mh;
        } catch (final Throwable t) {
            DEAD_HANDLES.add(key);
            return null;
        }
    }

    /** Instance field getter handle; null + fail-once when absent/inaccessible. */
    @Nullable
    public static MethodHandle getter(final Class<?> owner, final String field, final Class<?> type) {
        if (owner == null) {
            return null;
        }
        final String key = owner.getName() + "#get#" + field;
        if (DEAD_HANDLES.contains(key)) {
            return null;
        }
        final MethodHandle cached = HANDLE_CACHE.get(key);
        if (cached != null) {
            return cached;
        }
        try {
            final MethodHandle mh = LOOKUP.findGetter(owner, field, type);
            HANDLE_CACHE.put(key, mh);
            return mh;
        } catch (final Throwable t) {
            DEAD_HANDLES.add(key);
            return null;
        }
    }

    /** Instance field setter handle; null + fail-once when absent/inaccessible. */
    @Nullable
    public static MethodHandle setter(final Class<?> owner, final String field, final Class<?> type) {
        if (owner == null) {
            return null;
        }
        final String key = owner.getName() + "#set#" + field;
        if (DEAD_HANDLES.contains(key)) {
            return null;
        }
        final MethodHandle cached = HANDLE_CACHE.get(key);
        if (cached != null) {
            return cached;
        }
        try {
            final MethodHandle mh = LOOKUP.findSetter(owner, field, type);
            HANDLE_CACHE.put(key, mh);
            return mh;
        } catch (final Throwable t) {
            DEAD_HANDLES.add(key);
            return null;
        }
    }

    // ------------------------------------------------------------------
    // Vanilla-registry Create block lookup (no registrate reflection)
    // ------------------------------------------------------------------

    /**
     * The Create block registered as {@code create:<path>} via the vanilla block registry, or null when
     * Create is absent (the registry then has no such id). Never imports a Create type.
     */
    @Nullable
    public static Block createBlock(final String path) {
        return BuiltInRegistries.BLOCK.getOptional(new ResourceLocation("create", path)).orElse(null);
    }

    /** Default state of {@code create:<path>}, or null when absent. */
    @Nullable
    public static BlockState createBlockState(final String path) {
        final Block b = createBlock(path);
        return b == null ? null : b.defaultBlockState();
    }

    /** True when the Create block {@code create:<path>} is registered (Create present). */
    public static boolean hasBlock(final String path) {
        return createBlock(path) != null;
    }

    /** Convenience: is this block position's state the Create block {@code create:<path>}? */
    public static boolean isBlockAt(final net.minecraft.world.level.LevelReader level, final BlockPos pos, final String path) {
        final Block b = createBlock(path);
        return b != null && level.getBlockState(pos).is(b);
    }

    private static String sig(final Class<?>... params) {
        final StringBuilder sb = new StringBuilder("(");
        for (final Class<?> p : params) {
            sb.append(p == null ? "?" : p.getName()).append(',');
        }
        return sb.append(')').toString();
    }
}
