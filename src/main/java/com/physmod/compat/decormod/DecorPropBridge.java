package com.physmod.compat.decormod;

import com.physmod.PhysMod;
import com.physmod.mapgen.MapgenTransform;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.fml.ModList;
import org.jetbrains.annotations.Nullable;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Zero-compile-dependency reflection bridge for the OPTIONAL DecorMod ({@code decormod}) 3D-prop
 * transfer (13.5 PART L1). Imports <b>no DecorMod types</b> — every class/method is resolved lazily
 * through cached reflection with a <b>fail-once</b> firewall: the first resolution or invocation
 * error permanently disables the bridge for the session (one WARN), so a missing/changed DecorMod
 * can never stall the mapgen transfer pipeline. Without DecorMod (or headless, where
 * {@link ModList#get()} is null) every entry point is a graceful no-op.
 *
 * <p><b>Server-side path only</b> (no client classes — never PropClipboard/GhostMath): capture reads
 * {@code LevelPropIndex.forLevel(Level).queryIntersecting(AABB)} and stores each element's FULL
 * {@code toNbt()} (including triggers — never writeToBuf/readFromBuf, which drops them). Place
 * rewrites the NBT FrontMine-side ({@link #transformPropNbt}: fresh UUID, rebased/rotated position,
 * yaw-rotated quaternion, mirror via one negated scale axis), rebuilds the prop via
 * {@code PropInstance.fromNbt} and submits {@code C2SPropActionPacket.place(prop)} through
 * {@code ServerPropActionHandler.applyAction(packet, ctx, index, events, broadcaster, voxel)} — the
 * same validated server path the mod's own network handler uses. The validation context is a
 * {@link Proxy} over DecorMod's {@code PacketValidator$ValidationContext} (canEdit=true,
 * playerPosition=anchor, loadedChunkStorage from {@code ChunkPropCapability.getStorage},
 * assetExists against {@code DecorServerLifecycle.getActiveLibrary()}, maxPropsPerChunk cap); the
 * broadcaster proxy forwards to {@code DecorNetwork.sendToTrackingChunk}. Delete uses
 * {@code C2SPropActionPacket.delete(UUID, ChunkPos)} — the only path that strips phantom cells and
 * syncs clients. Destination chunks must be loaded ({@code getChunkNow} only).
 *
 * <p>DecorMod is closed-source; class names are probed across the mod's plausible package layout
 * (verified simple names / signatures per the 13.5 L1 contract). A layout mismatch fails once and
 * disables prop transfer — the rest of mapgen is unaffected.
 */
public final class DecorPropBridge {

    private static final String MOD_ID = "decormod";
    private static final String ROOT = "com.decorstudio.decormod";

    /** FrontMine transfer cap enforced through the validation context (per destination chunk). */
    public static final int MAX_PROPS_PER_CHUNK = 256;
    /** Sign-preserving scale clamp magnitude (mirror flips one axis; zero/tiny scales stay valid). */
    private static final double MIN_SCALE_MAGNITUDE = 0.05d;

    private static volatile boolean initialized;
    private static volatile boolean available;

    // Resolved DecorMod symbols (null until init; never retried after a failure).
    private static Class<?> cIndex;
    private static Class<?> cProp;
    private static Class<?> cPacket;
    private static Class<?> cHandler;
    private static Class<?> cChunkCap;
    private static Class<?> cLifecycle;
    private static Class<?> cVoxel;
    private static Class<?> cNetwork;
    private static Method mForLevel;
    private static Method mQuery;
    private static Method mFromNbt;
    private static Method mPlace;
    private static Method mDelete;
    private static Method mApply;
    private static Method mEvents;
    private static Method mGetStorage;
    private static Method mActiveLibrary;
    private static Method mVoxelForLevel;
    private static Method mSendToTracking;
    private static Class<?> ctxInterface;
    private static Class<?> broadcasterInterface;

    private DecorPropBridge() {
    }

    /** True when DecorMod is loaded AND the server prop API resolved (fail-once). */
    public static synchronized boolean available() {
        if (!initialized) {
            init();
        }
        return available;
    }

    private static void init() {
        initialized = true;
        final ModList modList = ModList.get();
        if (modList == null || !modList.isLoaded(MOD_ID)) {
            return;
        }
        try {
            cIndex = classFor("server.prop.LevelPropIndex", "server.level.LevelPropIndex", "server.props.LevelPropIndex",
                    "prop.LevelPropIndex", "level.prop.LevelPropIndex", "server.LevelPropIndex");
            cProp = classFor("server.prop.PropInstance", "prop.PropInstance", "server.props.PropInstance",
                    "common.prop.PropInstance", "api.prop.PropInstance");
            cPacket = classFor("network.C2SPropActionPacket", "server.network.C2SPropActionPacket",
                    "network.packet.C2SPropActionPacket", "packet.C2SPropActionPacket", "server.packet.C2SPropActionPacket");
            cHandler = classFor("server.prop.ServerPropActionHandler", "server.handler.ServerPropActionHandler",
                    "server.ServerPropActionHandler", "prop.ServerPropActionHandler", "server.action.ServerPropActionHandler");
            cChunkCap = classFor("server.prop.ChunkPropCapability", "server.capability.ChunkPropCapability",
                    "capability.ChunkPropCapability", "server.chunk.ChunkPropCapability", "prop.ChunkPropCapability");
            cLifecycle = classFor("server.DecorServerLifecycle", "server.lifecycle.DecorServerLifecycle", "DecorServerLifecycle");
            cVoxel = classFor("server.voxel.VoxelPhantomService", "voxel.VoxelPhantomService",
                    "server.phantom.VoxelPhantomService", "server.VoxelPhantomService");
            cNetwork = classFor("network.DecorNetwork", "server.network.DecorNetwork", "DecorNetwork");
            if (cIndex == null || cProp == null || cPacket == null || cHandler == null || cChunkCap == null
                    || cLifecycle == null || cVoxel == null || cNetwork == null) {
                throw new ClassNotFoundException("DecorMod prop API classes not found in probed packages");
            }
            mForLevel = staticMethod(cIndex, "forLevel", 1);
            mQuery = instanceMethod(cIndex, "queryIntersecting", 1);
            mFromNbt = staticMethod(cProp, "fromNbt", 1);
            mPlace = staticMethod(cPacket, "place", 1);
            mDelete = staticMethod(cPacket, "delete", 2);
            mApply = staticMethod(cHandler, "applyAction", 6);
            mEvents = staticMethod(cHandler, "events", 0);
            mGetStorage = staticMethod(cChunkCap, "getStorage", 2);
            mActiveLibrary = staticMethod(cLifecycle, "getActiveLibrary", 0);
            mVoxelForLevel = staticMethod(cVoxel, "forLevel", 1);
            mSendToTracking = staticMethod(cNetwork, "sendToTrackingChunk", 2);
            if (mForLevel == null || mQuery == null || mFromNbt == null || mPlace == null || mDelete == null
                    || mApply == null || mEvents == null || mGetStorage == null || mActiveLibrary == null
                    || mVoxelForLevel == null || mSendToTracking == null) {
                throw new NoSuchMethodException("DecorMod prop API methods not found");
            }
            // Derive the functional-interface types from applyAction's own signature (robust against
            // package/name drift of the inner interfaces).
            final Class<?>[] p = mApply.getParameterTypes();
            if (!p[1].isInterface() || !p[4].isInterface()) {
                throw new NoSuchMethodException("applyAction ctx/broadcaster parameters are not interfaces");
            }
            ctxInterface = p[1];
            broadcasterInterface = p[4];
            available = true;
            PhysMod.LOGGER.info("[Mapgen] DecorMod prop transfer bridge bound ({})", cHandler.getName());
        } catch (final Throwable t) {
            available = false;
            PhysMod.LOGGER.warn("[Mapgen] DecorMod detected but the prop transfer API could not be bound — "
                    + "prop transfer disabled for this session (fail-once): {}", t.toString());
        }
    }

    // ------------------------------------------------------------------
    // Pure FrontMine-side NBT transform (headless-testable, no DecorMod access)
    // ------------------------------------------------------------------

    /**
     * Rewrites a captured prop NBT for placement: fresh {@code id} UUID; {@code px/py/pz} rebased by
     * the capture origin, mirror-first + CW-rotated, shifted to the placement origin; the
     * {@code rx/ry/rz/rw} quaternion pre-multiplied by the structure yaw rotation (manual Hamilton
     * product — no JOML dependency in common code); mirror negates ONE scale axis
     * (LEFT_RIGHT → {@code sz}, FRONT_BACK → {@code sx}) with a sign-preserving magnitude clamp.
     * Every other tag (asset id, triggers, tint, ...) passes through untouched.
     */
    public static CompoundTag transformPropNbt(final CompoundTag nbt, final BlockPos fromOrigin, final BlockPos toOrigin,
                                               final Rotation rotation, final Mirror mirror) {
        final CompoundTag out = nbt.copy();
        out.putUUID("id", UUID.randomUUID());
        final double[] t = MapgenTransform.transformOffset(
                out.getDouble("px") - fromOrigin.getX(),
                out.getDouble("py") - fromOrigin.getY(),
                out.getDouble("pz") - fromOrigin.getZ(), rotation, mirror);
        out.putDouble("px", toOrigin.getX() + t[0]);
        out.putDouble("py", toOrigin.getY() + t[1]);
        out.putDouble("pz", toOrigin.getZ() + t[2]);
        final double[] q = rotateQuat(out.getDouble("rx"), out.getDouble("ry"), out.getDouble("rz"),
                out.getDouble("rw"), rotation.ordinal());
        out.putDouble("rx", q[0]);
        out.putDouble("ry", q[1]);
        out.putDouble("rz", q[2]);
        out.putDouble("rw", q[3]);
        if (mirror == Mirror.LEFT_RIGHT) {
            out.putDouble("sz", clampScale(-out.getDouble("sz")));
        } else if (mirror == Mirror.FRONT_BACK) {
            out.putDouble("sx", clampScale(-out.getDouble("sx")));
        }
        return out;
    }

    /**
     * Pre-multiplies the prop quaternion by the CW structure rotation around +Y:
     * {@code q' = Ry(−90°×steps) ⊗ q} (DecorMod composes yaw=Y/pitch=X/roll=Z as Ry·Rx·Rz; a CW
     * Minecraft XZ rotation is a NEGATIVE right-handed Y angle). Manual Hamilton product —
     * deterministic, dependency-free, headless-testable.
     */
    public static double[] rotateQuat(final double x, final double y, final double z, final double w, final int stepsCw) {
        final double angle = -(stepsCw & 3) * (Math.PI / 2.0d);
        final double ay = Math.sin(angle / 2.0d);
        final double aw = Math.cos(angle / 2.0d);
        // a = (0, ay, 0, aw) ⊗ b = (x, y, z, w)
        return new double[]{
                aw * x + ay * z,
                aw * y + ay * w,
                aw * z - ay * x,
                aw * w - ay * y
        };
    }

    /** Sign-preserving scale clamp: keeps |s| ≥ {@value MIN_SCALE_MAGNITUDE} (0 → positive minimum). */
    static double clampScale(final double s) {
        if (!Double.isFinite(s)) {
            return MIN_SCALE_MAGNITUDE;
        }
        if (Math.abs(s) >= MIN_SCALE_MAGNITUDE) {
            return s;
        }
        return s < 0.0d ? -MIN_SCALE_MAGNITUDE : MIN_SCALE_MAGNITUDE;
    }

    // ------------------------------------------------------------------
    // Reflection operations (all fail-once; graceful no-op when unavailable)
    // ------------------------------------------------------------------

    /** One captured prop: FULL NBT (incl. triggers) + owning chunk + identity. */
    public static final class PropEntry {
        public final CompoundTag nbt;
        public final UUID id;
        public final ChunkPos chunk;

        PropEntry(final CompoundTag nbt, final UUID id, final ChunkPos chunk) {
            this.nbt = nbt;
            this.id = id;
            this.chunk = chunk;
        }
    }

    /**
     * Reads every prop intersecting the bounds via {@code LevelPropIndex.queryIntersecting}
     * (id-deduped, deterministic box order). Empty list when unavailable or on any failure.
     */
    public static List<PropEntry> collect(final ServerLevel level, final List<AABB> bounds) {
        final List<PropEntry> out = new ArrayList<>();
        if (!available() || level == null || bounds == null) {
            return out;
        }
        try {
            final Object index = mForLevel.invoke(null, level);
            if (index == null) {
                return out;
            }
            final Set<UUID> seen = new HashSet<>();
            for (final AABB box : bounds) {
                final Object result = mQuery.invoke(index, box);
                for (final Object elem : iterable(result)) {
                    if (elem == null) {
                        continue;
                    }
                    final UUID id = (UUID) invoke(elem, "id");
                    if (id == null || !seen.add(id)) {
                        continue;
                    }
                    final CompoundTag nbt = (CompoundTag) invoke(elem, "toNbt");
                    if (nbt == null) {
                        continue;
                    }
                    final Object cp = invoke(elem, "chunkPos");
                    final ChunkPos chunk = cp instanceof ChunkPos c ? c
                            : cp instanceof Long l ? new ChunkPos(l) : new ChunkPos(BlockPos.containing(
                            nbt.getDouble("px"), nbt.getDouble("py"), nbt.getDouble("pz")));
                    out.add(new PropEntry(nbt, id, chunk));
                }
            }
        } catch (final Throwable t) {
            failOnce("collect", t);
        }
        return out;
    }

    /**
     * Places one transformed prop through DecorMod's validated server action path. The destination
     * chunk MUST be loaded ({@code getChunkNow} only — never force-loads). Returns false when
     * unavailable, unloaded, or on any failure (fail-once).
     */
    public static boolean placeOne(final ServerLevel level, final CompoundTag transformedNbt, final BlockPos anchor) {
        if (!available() || level == null || transformedNbt == null) {
            return false;
        }
        try {
            final BlockPos dest = BlockPos.containing(transformedNbt.getDouble("px"),
                    transformedNbt.getDouble("py"), transformedNbt.getDouble("pz"));
            final ChunkPos chunk = new ChunkPos(dest);
            if (level.getChunkSource().getChunkNow(chunk.x, chunk.z) == null) {
                return false; // destination chunk not loaded — skip (never force-load from the bridge)
            }
            final Object prop = mFromNbt.invoke(null, transformedNbt);
            final Object packet = mPlace.invoke(null, prop);
            apply(level, packet, chunk, anchor);
            return true;
        } catch (final Throwable t) {
            failOnce("place", t);
            return false;
        }
    }

    /**
     * Deletes one prop by id through {@code C2SPropActionPacket.delete(UUID, ChunkPos)} — the only
     * path that strips phantom cells and syncs tracking clients. Returns false on any failure.
     */
    public static boolean deleteOne(final ServerLevel level, final UUID id, final ChunkPos chunk, final BlockPos anchor) {
        if (!available() || level == null || id == null || chunk == null) {
            return false;
        }
        try {
            final Object packet = mDelete.invoke(null, id, chunk);
            apply(level, packet, chunk, anchor);
            return true;
        } catch (final Throwable t) {
            failOnce("delete", t);
            return false;
        }
    }

    /** Shared 6-arg applyAction invocation with the proxied validation context + broadcaster. */
    private static void apply(final ServerLevel level, final Object packet, final ChunkPos chunk, final BlockPos anchor)
            throws Exception {
        final Object index = mForLevel.invoke(null, level);
        final Object events = mEvents.invoke(null);
        final Object voxel = mVoxelForLevel.invoke(null, level);
        final Object ctx = Proxy.newProxyInstance(DecorPropBridge.class.getClassLoader(),
                new Class<?>[]{ctxInterface}, new ValidationHandler(level, chunk, anchor));
        final Object broadcaster = Proxy.newProxyInstance(DecorPropBridge.class.getClassLoader(),
                new Class<?>[]{broadcasterInterface}, new BroadcasterHandler(chunk));
        mApply.invoke(null, packet, ctx, index, events, broadcaster, voxel);
    }

    /**
     * ValidationContext proxy: canEdit=true (mapgen is an OP2/Creative editor path), playerPosition
     * = placement anchor, loadedChunkStorage from the prop capability, assetExists against the
     * active server asset library, maxPropsPerChunk = FrontMine transfer cap. Unknown methods get
     * safe defaults (fail-closed for booleans).
     */
    private static final class ValidationHandler implements InvocationHandler {
        private final ServerLevel level;
        private final ChunkPos chunk;
        private final BlockPos anchor;

        ValidationHandler(final ServerLevel level, final ChunkPos chunk, final BlockPos anchor) {
            this.level = level;
            this.chunk = chunk;
            this.anchor = anchor;
        }

        @Override
        public Object invoke(final Object proxy, final Method method, final Object[] args) throws Throwable {
            switch (method.getName()) {
                case "canEdit":
                    return true;
                case "playerPosition":
                    return adaptPosition(method.getReturnType(), this.anchor);
                case "loadedChunkStorage": {
                    final ChunkPos cp = args != null && args.length > 0 && args[0] instanceof ChunkPos c ? c : this.chunk;
                    return mGetStorage.invoke(null, this.level, cp);
                }
                case "assetExists":
                    return assetExists(args);
                case "maxPropsPerChunk":
                    return MAX_PROPS_PER_CHUNK;
                case "toString":
                    return "FrontMineTransferValidationContext";
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == (args == null ? null : args[0]);
                default:
                    return defaultValue(method.getReturnType());
            }
        }

        private boolean assetExists(final Object[] args) {
            try {
                final Object library = mActiveLibrary.invoke(null);
                if (library == null || args == null || args.length == 0 || args[0] == null) {
                    return false;
                }
                for (final Method m : library.getClass().getMethods()) {
                    if (m.getName().equals("findById") && m.getParameterCount() == 1
                            && m.getParameterTypes()[0].isAssignableFrom(args[0].getClass())) {
                        return m.invoke(library, args[0]) != null;
                    }
                }
                return false;
            } catch (final Throwable t) {
                return false;
            }
        }
    }

    /** Broadcaster proxy: forwards DecorMod's delta broadcast to {@code DecorNetwork.sendToTrackingChunk}. */
    private static final class BroadcasterHandler implements InvocationHandler {
        private final ChunkPos chunk;

        BroadcasterHandler(final ChunkPos chunk) {
            this.chunk = chunk;
        }

        @Override
        public Object invoke(final Object proxy, final Method method, final Object[] args) throws Throwable {
            switch (method.getName()) {
                case "toString":
                    return "FrontMineTransferBroadcaster";
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == (args == null ? null : args[0]);
                default:
                    if (args != null && args.length == 1) {
                        mSendToTracking.invoke(null, this.chunk, args[0]);
                    } else if (args != null && args.length == 2) {
                        mSendToTracking.invoke(null, args[0], args[1]);
                    }
                    return defaultValue(method.getReturnType());
            }
        }
    }

    // ------------------------------------------------------------------
    // Reflection plumbing (fail-once)
    // ------------------------------------------------------------------

    private static synchronized void failOnce(final String phase, final Throwable t) {
        if (available) {
            available = false;
            PhysMod.LOGGER.warn("[Mapgen] DecorMod prop transfer disabled after {} failure (fail-once): {}",
                    phase, t.toString());
        }
    }

    @Nullable
    private static Class<?> classFor(final String... candidates) {
        for (final String suffix : candidates) {
            try {
                return Class.forName(ROOT + "." + suffix, false, DecorPropBridge.class.getClassLoader());
            } catch (final Throwable ignored) {
                // try next candidate package
            }
        }
        return null;
    }

    @Nullable
    private static Method staticMethod(final Class<?> owner, final String name, final int paramCount) {
        for (final Method m : owner.getMethods()) {
            if (m.getName().equals(name) && m.getParameterCount() == paramCount && Modifier.isStatic(m.getModifiers())) {
                m.setAccessible(true);
                return m;
            }
        }
        return null;
    }

    @Nullable
    private static Method instanceMethod(final Class<?> owner, final String name, final int paramCount) {
        for (final Method m : owner.getMethods()) {
            if (m.getName().equals(name) && m.getParameterCount() == paramCount && !Modifier.isStatic(m.getModifiers())) {
                m.setAccessible(true);
                return m;
            }
        }
        return null;
    }

    /** Zero-arg instance method invocation by name (id()/chunkPos()/toNbt()); null when absent. */
    @Nullable
    private static Object invoke(final Object target, final String name) throws Exception {
        final Method m = instanceMethod(target.getClass(), name, 0);
        return m == null ? null : m.invoke(target);
    }

    /** Adapts the anchor position to the context method's return type (BlockPos / Vec3i / Vec3). */
    private static Object adaptPosition(final Class<?> type, final BlockPos anchor) {
        if (type == Vec3.class) {
            return Vec3.atCenterOf(anchor);
        }
        if (type == BlockPos.class || type == net.minecraft.core.Vec3i.class) {
            return anchor;
        }
        return defaultValue(type);
    }

    private static Object defaultValue(final Class<?> type) {
        if (type == boolean.class) {
            return false;
        }
        if (type == int.class) {
            return 0;
        }
        if (type == long.class) {
            return 0L;
        }
        if (type == double.class) {
            return 0.0d;
        }
        if (type == float.class) {
            return 0.0f;
        }
        if (type == byte.class) {
            return (byte) 0;
        }
        if (type == short.class) {
            return (short) 0;
        }
        if (type == char.class) {
            return (char) 0;
        }
        return null;
    }

    /** Iterates a query result (Collection / array / Iterable); empty when null/unsupported. */
    private static Iterable<Object> iterable(final Object result) {
        if (result instanceof Iterable<?> it) {
            final List<Object> out = new ArrayList<>();
            for (final Object o : it) {
                out.add(o);
            }
            return out;
        }
        if (result instanceof Object[] arr) {
            return List.of(arr);
        }
        return List.of();
    }
}
