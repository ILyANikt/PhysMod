package com.physmod.nvg.network;

import com.physmod.PhysMod;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.event.server.ServerAboutToStartEvent;
import net.minecraftforge.event.server.ServerStartingEvent;
import net.minecraftforge.event.server.ServerStoppedEvent;
import net.minecraftforge.event.server.ServerStoppingEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.network.NetworkDirection;
import net.minecraftforge.network.NetworkRegistry;
import net.minecraftforge.network.PacketDistributor;
import net.minecraftforge.network.simple.SimpleChannel;

import java.util.Optional;

/**
 * Dedicated {@link SimpleChannel} for Night Vision Goggles, IR optics &amp; Tactical Binoculars
 * ({@code frontmine:nvg}, protocol {@code "3"}). Handles server-authoritative GPNVG-18 power
 * toggle ({@code N}), phosphor tube mode switching ({@code Shift+N}), network-synced 512-block
 * IR Laser Rangefinder replication, and the binoculars glassing-view flag that drives the remote
 * two-handed pose independently of the vanilla using-item state. Dedicated-server safe (zero
 * client imports).
 */
public final class NvgNetwork {

    public static final String PROTOCOL_VERSION = "3";

    public static final SimpleChannel CHANNEL = NetworkRegistry.newSimpleChannel(
            PhysMod.id("nvg"),
            () -> PROTOCOL_VERSION,
            PROTOCOL_VERSION::equals,
            PROTOCOL_VERSION::equals
    );

    private static int nextPacketId = 0;

    private NvgNetwork() {
    }

    public static void register() {
        CHANNEL.registerMessage(
                nextId(),
                C2SToggleNvgPacket.class,
                C2SToggleNvgPacket::encode,
                C2SToggleNvgPacket::decode,
                C2SToggleNvgPacket::handle,
                Optional.of(NetworkDirection.PLAY_TO_SERVER)
        );
        CHANNEL.registerMessage(
                nextId(),
                C2SBinocularsLaserPacket.class,
                C2SBinocularsLaserPacket::encode,
                C2SBinocularsLaserPacket::decode,
                C2SBinocularsLaserPacket::handle,
                Optional.of(NetworkDirection.PLAY_TO_SERVER)
        );
        CHANNEL.registerMessage(
                nextId(),
                S2CBinocularsLaserPacket.class,
                S2CBinocularsLaserPacket::encode,
                S2CBinocularsLaserPacket::decode,
                S2CBinocularsLaserPacket::handle,
                Optional.of(NetworkDirection.PLAY_TO_CLIENT)
        );
        CHANNEL.registerMessage(
                nextId(),
                C2SBinocularsViewPacket.class,
                C2SBinocularsViewPacket::encode,
                C2SBinocularsViewPacket::decode,
                C2SBinocularsViewPacket::handle,
                Optional.of(NetworkDirection.PLAY_TO_SERVER)
        );
        CHANNEL.registerMessage(
                nextId(),
                S2CBinocularsViewPacket.class,
                S2CBinocularsViewPacket::encode,
                S2CBinocularsViewPacket::decode,
                S2CBinocularsViewPacket::handle,
                Optional.of(NetworkDirection.PLAY_TO_CLIENT)
        );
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

    @SubscribeEvent
    public static void onPlayerLoggedOut(final PlayerEvent.PlayerLoggedOutEvent event) {
        C2SToggleNvgPacket.clearPlayer(event.getEntity().getUUID());
        C2SBinocularsLaserPacket.onPlayerLoggedOut(event.getEntity());
        C2SBinocularsViewPacket.onPlayerLoggedOut(event.getEntity());
    }

    @SubscribeEvent
    public static void onPlayerChangedDimension(final PlayerEvent.PlayerChangedDimensionEvent event) {
        if (event.getEntity() instanceof ServerPlayer player && player.server != null) {
            final net.minecraft.server.level.ServerLevel fromLevel = player.server.getLevel(event.getFrom());
            if (fromLevel != null) {
                C2SBinocularsLaserPacket.onPlayerLeftLevel(player, fromLevel);
                C2SBinocularsViewPacket.onPlayerLeftLevel(player, fromLevel);
            }
        }
    }

    @SubscribeEvent
    public static void onPlayerStartTracking(final PlayerEvent.StartTracking event) {
        C2SBinocularsViewPacket.onPlayerStartTracking(event.getEntity(), event.getTarget());
    }

    @SubscribeEvent
    public static void onServerAboutToStart(final ServerAboutToStartEvent event) {
        C2SToggleNvgPacket.clearAll();
        C2SBinocularsLaserPacket.clearAll();
        C2SBinocularsViewPacket.clearAll();
    }

    @SubscribeEvent
    public static void onServerStarting(final ServerStartingEvent event) {
        C2SToggleNvgPacket.clearAll();
        C2SBinocularsLaserPacket.clearAll();
        C2SBinocularsViewPacket.clearAll();
    }

    @SubscribeEvent
    public static void onServerStopping(final ServerStoppingEvent event) {
        C2SToggleNvgPacket.clearAll();
        C2SBinocularsLaserPacket.clearAll();
        C2SBinocularsViewPacket.clearAll();
    }

    @SubscribeEvent
    public static void onServerStopped(final ServerStoppedEvent event) {
        C2SToggleNvgPacket.clearAll();
        C2SBinocularsLaserPacket.clearAll();
        C2SBinocularsViewPacket.clearAll();
    }
}
