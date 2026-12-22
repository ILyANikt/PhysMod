package com.physmod.postfx.play;

import com.physmod.PhysMod;
import com.physmod.postfx.model.FogEmitterConfig;
import com.physmod.postfx.network.PostFxNetwork;
import com.physmod.postfx.network.S2CFogEmittersSyncPacket;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Per-dimension persistent registry of active 3D Fog Emitter volumes
 * ({@code frontmine_fog_emitters.dat}).
 *
 * <p>Syncs all emitters in a dimension to clients strictly on login, dimension change, respawn,
 * and on block place/edit/break (zero per-tick packet traffic). Enforces a strict
 * {@value #MAX_EMITTERS} cap per dimension.</p>
 */
@Mod.EventBusSubscriber(modid = PhysMod.MOD_ID, bus = Mod.EventBusSubscriber.Bus.FORGE)
public final class FogEmitterSavedData extends SavedData {

    public static final String DATA_NAME = "frontmine_fog_emitters";
    public static final int MAX_EMITTERS = 128;

    private final Map<BlockPos, FogEmitterConfig> emitters = new LinkedHashMap<>();

    public static FogEmitterSavedData get(final ServerLevel level) {
        return level.getDataStorage().computeIfAbsent(
                FogEmitterSavedData::load, FogEmitterSavedData::new, DATA_NAME);
    }

    /** Inserts or updates an emitter and broadcasts to the dimension only when changed. */
    public static void upsert(final ServerLevel level, final BlockPos pos, final FogEmitterConfig config) {
        final FogEmitterSavedData data = get(level);
        final BlockPos key = pos.immutable();
        final FogEmitterConfig clean = config != null ? config.sanitized() : FogEmitterConfig.DEFAULT;
        final FogEmitterConfig prev = data.emitters.get(key);
        if (clean.equals(prev)) {
            return;
        }
        if (prev == null && data.emitters.size() >= MAX_EMITTERS) {
            PhysMod.LOGGER.warn("FrontMine FogEmitter: dimension {} reached max {} emitters; ignoring {}",
                    level.dimension().location(), MAX_EMITTERS, key);
            return;
        }
        data.emitters.put(key, clean);
        data.setDirty();
        broadcastToDimension(level, data);
    }

    /** Removes an emitter on block break and broadcasts to the dimension. */
    public static void remove(final ServerLevel level, final BlockPos pos) {
        final FogEmitterSavedData data = get(level);
        if (data.emitters.remove(pos) != null) {
            data.setDirty();
            broadcastToDimension(level, data);
        }
    }

    /** Sends the current dimension's fog emitter snapshot to one player. */
    public static void syncToPlayer(final ServerPlayer player) {
        if (player == null || !(player.level() instanceof ServerLevel sl)) {
            return;
        }
        final FogEmitterSavedData data = get(sl);
        PostFxNetwork.sendToPlayer(player, new S2CFogEmittersSyncPacket(data.snapshot()));
    }

    private static void broadcastToDimension(final ServerLevel level, final FogEmitterSavedData data) {
        if (level.players().isEmpty()) {
            return;
        }
        final S2CFogEmittersSyncPacket pkt = new S2CFogEmittersSyncPacket(data.snapshot());
        for (final ServerPlayer sp : level.players()) {
            PostFxNetwork.sendToPlayer(sp, pkt);
        }
    }

    public Map<BlockPos, FogEmitterConfig> snapshot() {
        return Collections.unmodifiableMap(new LinkedHashMap<>(this.emitters));
    }

    public int size() {
        return this.emitters.size();
    }

    // ------------------------------------------------------------------
    // Forge Player Sync Hooks (Login / Dimension Change / Respawn)
    // ------------------------------------------------------------------

    @SubscribeEvent
    public static void onPlayerLoggedIn(final PlayerEvent.PlayerLoggedInEvent event) {
        if (event.getEntity() instanceof ServerPlayer sp) {
            syncToPlayer(sp);
        }
    }

    @SubscribeEvent
    public static void onPlayerChangedDimension(final PlayerEvent.PlayerChangedDimensionEvent event) {
        if (event.getEntity() instanceof ServerPlayer sp) {
            syncToPlayer(sp);
        }
    }

    @SubscribeEvent
    public static void onPlayerRespawn(final PlayerEvent.PlayerRespawnEvent event) {
        if (event.getEntity() instanceof ServerPlayer sp) {
            syncToPlayer(sp);
        }
    }

    // ------------------------------------------------------------------
    // NBT Persistence
    // ------------------------------------------------------------------

    public static FogEmitterSavedData load(final CompoundTag tag) {
        final FogEmitterSavedData data = new FogEmitterSavedData();
        final ListTag list = tag.getList("Emitters", Tag.TAG_COMPOUND);
        final int limit = Math.min(list.size(), MAX_EMITTERS);
        for (int i = 0; i < limit; i++) {
            final CompoundTag entry = list.getCompound(i);
            if (!entry.contains("Pos", Tag.TAG_LONG)) {
                continue;
            }
            final BlockPos pos = BlockPos.of(entry.getLong("Pos")).immutable();
            final FogEmitterConfig cfg = entry.contains("Config", Tag.TAG_COMPOUND)
                    ? FogEmitterConfig.fromTag(entry.getCompound("Config"))
                    : FogEmitterConfig.DEFAULT;
            data.emitters.put(pos, cfg);
        }
        return data;
    }

    @Override
    public CompoundTag save(final CompoundTag tag) {
        final ListTag list = new ListTag();
        for (final Map.Entry<BlockPos, FogEmitterConfig> entry : this.emitters.entrySet()) {
            final CompoundTag e = new CompoundTag();
            e.putLong("Pos", entry.getKey().asLong());
            e.put("Config", entry.getValue().toTag());
            list.add(e);
        }
        tag.put("Emitters", list);
        return tag;
    }
}
