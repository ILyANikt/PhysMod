package com.physmod.ambient.play;

import com.physmod.ambient.content.SoundPlayerBlockEntity;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import org.jetbrains.annotations.Nullable;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Server-side index of loaded Sound Player block entities, keyed by dimension then position.
 *
 * <p>The {@link PlaybackEngine} consults this index every player tick to find which zones contain a
 * player's feet, instead of scanning every loaded block entity (handles, ropes, …). Sound Players
 * register themselves in {@code onLoad} and unregister in {@code setRemoved}; the engine also prunes
 * stale entries lazily (removed BE / unloaded chunk) and clears a dimension on {@code LevelEvent.Unload}.
 *
 * <p>A {@link ConcurrentHashMap} is used because {@code BlockEntity.onLoad} can run while a chunk is
 * being placed; all reads happen on the server thread.
 */
public final class SoundPlayerRegistry {

    private static final Map<ResourceKey<Level>, Map<BlockPos, SoundPlayerBlockEntity>> BY_DIMENSION =
            new ConcurrentHashMap<>();

    private SoundPlayerRegistry() {
    }

    public static void register(final SoundPlayerBlockEntity be) {
        final Level level = be.getLevel();
        if (level == null || level.isClientSide()) {
            return;
        }
        BY_DIMENSION.computeIfAbsent(level.dimension(), k -> new ConcurrentHashMap<>())
                .put(be.getBlockPos(), be);
    }

    public static void unregister(final SoundPlayerBlockEntity be) {
        final Level level = be.getLevel();
        if (level == null) {
            return;
        }
        final Map<BlockPos, SoundPlayerBlockEntity> map = BY_DIMENSION.get(level.dimension());
        if (map != null) {
            map.remove(be.getBlockPos(), be);
            if (map.isEmpty()) {
                BY_DIMENSION.remove(level.dimension(), map);
            }
        }
    }

    @Nullable
    public static Map<BlockPos, SoundPlayerBlockEntity> get(final ResourceKey<Level> dimension) {
        return BY_DIMENSION.get(dimension);
    }

    public static void clearDimension(final ResourceKey<Level> dimension) {
        BY_DIMENSION.remove(dimension);
    }

    public static void clearAll() {
        BY_DIMENSION.clear();
    }
}