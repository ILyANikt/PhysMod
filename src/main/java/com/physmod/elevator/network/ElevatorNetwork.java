package com.physmod.elevator.network;

import com.physmod.PhysMod;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.event.server.ServerAboutToStartEvent;
import net.minecraftforge.event.server.ServerStoppedEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.network.NetworkDirection;
import net.minecraftforge.network.NetworkRegistry;
import net.minecraftforge.network.PacketDistributor;
import net.minecraftforge.network.simple.SimpleChannel;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Dedicated {@link SimpleChannel} for the native elevator ({@code frontmine:elevator}, protocol
 * {@code "1"} — independent of the mapgen channel, whose protocol stays "3"). Carries only the
 * validated C2S floor-call request from the controller GUI; call-button interaction is plain block
 * {@code use()} and needs no packet. Per-player, per-action rate limiting mirrors MapgenNetwork.
 */
public final class ElevatorNetwork {

    public static final String PROTOCOL_VERSION = "1";

    public static final SimpleChannel CHANNEL = NetworkRegistry.newSimpleChannel(
            PhysMod.id("elevator"),
            () -> PROTOCOL_VERSION,
            PROTOCOL_VERSION::equals,
            PROTOCOL_VERSION::equals
    );

    private static final Map<UUID, Map<String, Long>> LAST_ACTION = new HashMap<>();
    private static int nextPacketId = 0;

    private ElevatorNetwork() {
    }

    public static void register() {
        CHANNEL.registerMessage(nextId(), C2SElevatorCallPacket.class,
                C2SElevatorCallPacket::encode, C2SElevatorCallPacket::decode, C2SElevatorCallPacket::handle,
                Optional.of(NetworkDirection.PLAY_TO_SERVER));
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

    /** Per-player, per-action rate limit (game-time based). Bounded; cleaned on logout/start/stop. */
    public static boolean tryUse(final ServerPlayer player, final String action, final long cooldownTicks) {
        final long now = player.serverLevel().getGameTime();
        final Map<String, Long> buckets = LAST_ACTION.computeIfAbsent(player.getUUID(), k -> new HashMap<>());
        final Long last = buckets.get(action);
        if (last != null && now >= last && now - last < cooldownTicks) {
            return false;
        }
        buckets.put(action, now);
        return true;
    }

    @SubscribeEvent
    public static void onPlayerLoggedOut(final PlayerEvent.PlayerLoggedOutEvent event) {
        LAST_ACTION.remove(event.getEntity().getUUID());
    }

    @SubscribeEvent
    public static void onServerAboutToStart(final ServerAboutToStartEvent event) {
        LAST_ACTION.clear();
    }

    @SubscribeEvent
    public static void onServerStopped(final ServerStoppedEvent event) {
        LAST_ACTION.clear();
    }
}