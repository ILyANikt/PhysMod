package com.physmod.network;

import com.physmod.PhysMod;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraftforge.network.NetworkRegistry;
import net.minecraftforge.network.PacketDistributor;
import net.minecraftforge.network.simple.SimpleChannel;

/**
 * Central Forge SimpleChannel registry for FrontMine client-server synchronization.
 */
public final class ModNetwork {
    private static final String PROTOCOL_VERSION = "1";

    public static final SimpleChannel CHANNEL = NetworkRegistry.newSimpleChannel(
            PhysMod.id("main"),
            () -> PROTOCOL_VERSION,
            PROTOCOL_VERSION::equals,
            PROTOCOL_VERSION::equals
    );

    private static int nextPacketId = 0;

    private ModNetwork() {
    }

    public static void register() {
        // HANDLE (Phase 2): C2S start/stop/scroll + S2C holder list.
        // Every handler enqueues work onto the main thread and validates sender/chunk/range state.
        CHANNEL.registerMessage(nextId(), C2SHandleStartPacket.class,
                C2SHandleStartPacket::encode, C2SHandleStartPacket::decode, C2SHandleStartPacket::handle);
        CHANNEL.registerMessage(nextId(), C2SHandleStopPacket.class,
                C2SHandleStopPacket::encode, C2SHandleStopPacket::decode, C2SHandleStopPacket::handle);
        CHANNEL.registerMessage(nextId(), C2SHandleScrollPacket.class,
                C2SHandleScrollPacket::encode, C2SHandleScrollPacket::decode, C2SHandleScrollPacket::handle);
        CHANNEL.registerMessage(nextId(), S2CHandleHoldersPacket.class,
                S2CHandleHoldersPacket::encode, S2CHandleHoldersPacket::decode, S2CHandleHoldersPacket::handle);
        // ROPE (Phase 3): C2S attach/detach/winch control + S2C strand snapshots.
        CHANNEL.registerMessage(nextId(), C2SRopeAttachPacket.class,
                C2SRopeAttachPacket::encode, C2SRopeAttachPacket::decode, C2SRopeAttachPacket::handle);
        CHANNEL.registerMessage(nextId(), C2SRopeDetachPacket.class,
                C2SRopeDetachPacket::encode, C2SRopeDetachPacket::decode, C2SRopeDetachPacket::handle);
        CHANNEL.registerMessage(nextId(), C2SRopeWinchPacket.class,
                C2SRopeWinchPacket::encode, C2SRopeWinchPacket::decode, C2SRopeWinchPacket::handle);
        CHANNEL.registerMessage(nextId(), S2CRopeSnapshotPacket.class,
                S2CRopeSnapshotPacket::encode, S2CRopeSnapshotPacket::decode, S2CRopeSnapshotPacket::handle);
        // CONFIG (W1 round-2): runtime re-sync of frontmine-server.toml (Forge syncs only at login).
        CHANNEL.registerMessage(nextId(), S2CServerConfigSyncPacket.class,
                S2CServerConfigSyncPacket::encode, S2CServerConfigSyncPacket::decode, S2CServerConfigSyncPacket::handle);
        // CONFIG GUI (round 7): C2S batch edit of frontmine-server.toml from the in-game GUI. The
        // handler validates OP/host + cooldown and atomically writes ONE TomlWriter pass; the existing
        // FileWatcher → bake → pushToClients pipeline (S2CServerConfigSyncPacket above) re-syncs clients.
        CHANNEL.registerMessage(nextId(), C2SUpdateServerConfigPacket.class,
                C2SUpdateServerConfigPacket::encode, C2SUpdateServerConfigPacket::decode, C2SUpdateServerConfigPacket::handle);
    }

    public static int nextId() {
        return nextPacketId++;
    }

    public static <MSG> void sendToServer(final MSG message) {
        CHANNEL.sendToServer(message);
    }

    public static <MSG> void sendToPlayer(final ServerPlayer player, final MSG message) {
        CHANNEL.send(PacketDistributor.PLAYER.with(() -> player), message);
    }

    public static <MSG> void sendToTrackingChunk(final LevelChunk chunk, final MSG message) {
        CHANNEL.send(PacketDistributor.TRACKING_CHUNK.with(() -> chunk), message);
    }
}
