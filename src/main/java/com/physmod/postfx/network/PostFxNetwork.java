package com.physmod.postfx.network;

import com.physmod.PhysMod;
import com.physmod.postfx.data.PostFxPresetSavedData;
import com.physmod.postfx.model.PostFxPreset;
import com.physmod.postfx.pack.PostFxDeliveryManager;
import com.physmod.postfx.pack.PostFxFileTransferManager;
import com.physmod.postfx.play.PostFxServerEngine;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.event.server.ServerAboutToStartEvent;
import net.minecraftforge.event.server.ServerStoppedEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.network.NetworkDirection;
import net.minecraftforge.network.NetworkRegistry;
import net.minecraftforge.network.PacketDistributor;
import net.minecraftforge.network.simple.SimpleChannel;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Dedicated {@link SimpleChannel} for PostFX ({@code frontmine:postfx}, protocol {@code "6"}).
 *
 * <p>Registered from {@code PhysMod.onCommonSetup} and subscribed on {@code MinecraftForge.EVENT_BUS}
 * for login preset + asset manifest sync, dimension-change resync, logout cleanup, and server
 * lifecycle map resets.
 */
public final class PostFxNetwork {

    public static final String PROTOCOL_VERSION = "8";
    private static final long EDIT_COOLDOWN_TICKS = 2L;

    public static final SimpleChannel CHANNEL = NetworkRegistry.newSimpleChannel(
            PhysMod.id("postfx"),
            () -> PROTOCOL_VERSION,
            PROTOCOL_VERSION::equals,
            PROTOCOL_VERSION::equals
    );

    private static final Map<UUID, Long> LAST_EDIT = new HashMap<>();
    private static int nextPacketId = 0;

    private PostFxNetwork() {
    }

    public static void register() {
        CHANNEL.registerMessage(nextId(), S2CPresetLibrarySyncPacket.class,
                S2CPresetLibrarySyncPacket::encode, S2CPresetLibrarySyncPacket::decode,
                S2CPresetLibrarySyncPacket::handle, Optional.of(NetworkDirection.PLAY_TO_CLIENT));
        CHANNEL.registerMessage(nextId(), S2CPresetUpsertPacket.class,
                S2CPresetUpsertPacket::encode, S2CPresetUpsertPacket::decode,
                S2CPresetUpsertPacket::handle, Optional.of(NetworkDirection.PLAY_TO_CLIENT));
        CHANNEL.registerMessage(nextId(), S2CPresetRemovePacket.class,
                S2CPresetRemovePacket::encode, S2CPresetRemovePacket::decode,
                S2CPresetRemovePacket::handle, Optional.of(NetworkDirection.PLAY_TO_CLIENT));
        CHANNEL.registerMessage(nextId(), S2CPlayerPostFxStatePacket.class,
                S2CPlayerPostFxStatePacket::encode, S2CPlayerPostFxStatePacket::decode,
                S2CPlayerPostFxStatePacket::handle, Optional.of(NetworkDirection.PLAY_TO_CLIENT));
        CHANNEL.registerMessage(nextId(), S2COpenVisualFieldPacket.class,
                S2COpenVisualFieldPacket::encode, S2COpenVisualFieldPacket::decode,
                S2COpenVisualFieldPacket::handle, Optional.of(NetworkDirection.PLAY_TO_CLIENT));
        CHANNEL.registerMessage(nextId(), C2SPostFxWandModePacket.class,
                C2SPostFxWandModePacket::encode, C2SPostFxWandModePacket::decode,
                C2SPostFxWandModePacket::handle, Optional.of(NetworkDirection.PLAY_TO_SERVER));
        CHANNEL.registerMessage(nextId(), C2SVisualFieldEditPacket.class,
                C2SVisualFieldEditPacket::encode, C2SVisualFieldEditPacket::decode,
                C2SVisualFieldEditPacket::handle, Optional.of(NetworkDirection.PLAY_TO_SERVER));
        CHANNEL.registerMessage(nextId(), C2SPresetEditPacket.class,
                C2SPresetEditPacket::encode, C2SPresetEditPacket::decode,
                C2SPresetEditPacket::handle, Optional.of(NetworkDirection.PLAY_TO_SERVER));
        CHANNEL.registerMessage(nextId(), S2CPostFxManifestPacket.class,
                S2CPostFxManifestPacket::encode, S2CPostFxManifestPacket::decode,
                S2CPostFxManifestPacket::handle, Optional.of(NetworkDirection.PLAY_TO_CLIENT));
        CHANNEL.registerMessage(nextId(), C2SPostFxFileRequestPacket.class,
                C2SPostFxFileRequestPacket::encode, C2SPostFxFileRequestPacket::decode,
                C2SPostFxFileRequestPacket::handle, Optional.of(NetworkDirection.PLAY_TO_SERVER));
        CHANNEL.registerMessage(nextId(), S2CPostFxFileChunkPacket.class,
                S2CPostFxFileChunkPacket::encode, S2CPostFxFileChunkPacket::decode,
                S2CPostFxFileChunkPacket::handle, Optional.of(NetworkDirection.PLAY_TO_CLIENT));
        CHANNEL.registerMessage(nextId(), C2SApplyTargetPostFxPacket.class,
                C2SApplyTargetPostFxPacket::encode, C2SApplyTargetPostFxPacket::decode,
                C2SApplyTargetPostFxPacket::handle, Optional.of(NetworkDirection.PLAY_TO_SERVER));
        CHANNEL.registerMessage(nextId(), C2SManageAuraPacket.class,
                C2SManageAuraPacket::encode, C2SManageAuraPacket::decode,
                C2SManageAuraPacket::handle, Optional.of(NetworkDirection.PLAY_TO_SERVER));
        CHANNEL.registerMessage(nextId(), C2SFogEmitterEditPacket.class,
                C2SFogEmitterEditPacket::encode, C2SFogEmitterEditPacket::decode,
                C2SFogEmitterEditPacket::handle, Optional.of(NetworkDirection.PLAY_TO_SERVER));
        CHANNEL.registerMessage(nextId(), S2CFogEmittersSyncPacket.class,
                S2CFogEmittersSyncPacket::encode, S2CFogEmittersSyncPacket::decode,
                S2CFogEmittersSyncPacket::handle, Optional.of(NetworkDirection.PLAY_TO_CLIENT));
    }

    private static int nextId() {
        return nextPacketId++;
    }

    public static <MSG> void sendToServer(final MSG message) {
        CHANNEL.sendToServer(message);
    }

    public static <MSG> void sendToPlayer(final ServerPlayer player, final MSG message) {
        CHANNEL.send(PacketDistributor.PLAYER.with(() -> player), message);
    }

    public static <MSG> void sendToAll(final MSG message) {
        CHANNEL.send(PacketDistributor.ALL.noArg(), message);
    }

    public static void broadcastPresetUpsert(final PostFxPreset preset) {
        sendToAll(new S2CPresetUpsertPacket(preset));
    }

    public static void broadcastPresetRemove(final String presetId) {
        sendToAll(new S2CPresetRemovePacket(presetId));
    }

    /** Chunked full sync of the merged preset library to one player (max 16 presets per packet). */
    public static void syncPresetLibrary(final ServerPlayer player) {
        final MinecraftServer server = player.getServer();
        if (server == null) {
            return;
        }
        final List<PostFxPreset> all = PostFxPresetSavedData.get(server).allPresets();
        if (all.isEmpty()) {
            sendToPlayer(player, new S2CPresetLibrarySyncPacket(true, List.of()));
            return;
        }
        final int step = S2CPresetLibrarySyncPacket.MAX_CHUNK_SIZE;
        for (int i = 0; i < all.size(); i += step) {
            final int end = Math.min(i + step, all.size());
            final List<PostFxPreset> chunk = new ArrayList<>(all.subList(i, end));
            sendToPlayer(player, new S2CPresetLibrarySyncPacket(i == 0, chunk));
        }
    }

    /** Syncs the merged preset library to every currently connected player. */
    public static void syncPresetLibraryToAll(final MinecraftServer server) {
        for (final ServerPlayer sp : server.getPlayerList().getPlayers()) {
            syncPresetLibrary(sp);
        }
    }

    /** Per-player C2S edit rate limiter (server thread only). */
    public static boolean tryEdit(final ServerPlayer player) {
        final long now = player.serverLevel().getGameTime();
        final UUID id = player.getUUID();
        final Long last = LAST_EDIT.get(id);
        if (last != null && now >= last && now - last < EDIT_COOLDOWN_TICKS) {
            return false;
        }
        LAST_EDIT.put(id, now);
        return true;
    }

    // ------------------------------------------------------------------
    // Forge Lifecycle Events
    // ------------------------------------------------------------------

    @SubscribeEvent
    public static void onPlayerLoggedIn(final PlayerEvent.PlayerLoggedInEvent event) {
        if (event.getEntity() instanceof ServerPlayer sp) {
            syncPresetLibrary(sp);
            PostFxDeliveryManager.sendManifestTo(sp);
            PostFxServerEngine.invalidatePlayer(sp.getUUID());
            PostFxServerEngine.syncPlayerNow(sp);
        }
    }

    @SubscribeEvent
    public static void onPlayerChangedDimension(final PlayerEvent.PlayerChangedDimensionEvent event) {
        if (event.getEntity() instanceof ServerPlayer sp) {
            PostFxServerEngine.invalidatePlayer(sp.getUUID());
            PostFxServerEngine.syncPlayerNow(sp);
        }
    }

    @SubscribeEvent
    public static void onPlayerRespawn(final PlayerEvent.PlayerRespawnEvent event) {
        if (event.getEntity() instanceof ServerPlayer sp) {
            PostFxServerEngine.invalidatePlayer(sp.getUUID());
            PostFxServerEngine.syncPlayerNow(sp);
        }
    }

    @SubscribeEvent
    public static void onPlayerLoggedOut(final PlayerEvent.PlayerLoggedOutEvent event) {
        final UUID id = event.getEntity().getUUID();
        LAST_EDIT.remove(id);
        PostFxFileTransferManager.onPlayerLogout(id);
        PostFxServerEngine.onPlayerLogout(id);
    }

    @SubscribeEvent
    public static void onServerAboutToStart(final ServerAboutToStartEvent event) {
        LAST_EDIT.clear();
        PostFxServerEngine.clearAll();
    }

    @SubscribeEvent
    public static void onServerStopped(final ServerStoppedEvent event) {
        LAST_EDIT.clear();
        PostFxServerEngine.clearAll();
    }
}
