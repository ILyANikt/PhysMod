package com.physmod.loot.network;

import com.physmod.PhysMod;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.event.server.ServerAboutToStartEvent;
import net.minecraftforge.event.server.ServerStoppedEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.network.NetworkRegistry;
import net.minecraftforge.network.PacketDistributor;
import net.minecraftforge.network.simple.SimpleChannel;
import org.jetbrains.annotations.Nullable;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Dedicated {@link SimpleChannel} for Loot Spots ({@code frontmine:loot}, protocol {@code "4"}).
 * Registered during {@code PhysMod.onCommonSetup}; also subscribed to the Forge event bus to keep
 * the server-side focus-state and edit-cooldown maps bounded and leak-free across logouts,
 * dimension transfers, and server restarts.
 */
public final class LootNetwork {

    public static final String PROTOCOL_VERSION = "4";
    private static final long EDIT_COOLDOWN_TICKS = 2L;

    public static final SimpleChannel CHANNEL = NetworkRegistry.newSimpleChannel(
            PhysMod.id("loot"),
            () -> PROTOCOL_VERSION,
            PROTOCOL_VERSION::equals,
            PROTOCOL_VERSION::equals
    );

    /** Server-authoritative gaze focus timestamp per player (server thread only). */
    public record FocusState(int entityId, long startGameTime) {
    }

    private static final Map<UUID, FocusState> FOCUS_MAP = new HashMap<>();
    private static final Map<UUID, Long> LAST_EDIT = new HashMap<>();
    private static int nextPacketId = 0;

    private LootNetwork() {
    }

    public static void register() {
        CHANNEL.registerMessage(
                nextId(),
                C2SFocusLootSpotPacket.class,
                C2SFocusLootSpotPacket::encode,
                C2SFocusLootSpotPacket::decode,
                C2SFocusLootSpotPacket::handle
        );
        CHANNEL.registerMessage(
                nextId(),
                C2SPickupLootSpotPacket.class,
                C2SPickupLootSpotPacket::encode,
                C2SPickupLootSpotPacket::decode,
                C2SPickupLootSpotPacket::handle
        );
        CHANNEL.registerMessage(
                nextId(),
                C2SRequestLootSpotEditPacket.class,
                C2SRequestLootSpotEditPacket::encode,
                C2SRequestLootSpotEditPacket::decode,
                C2SRequestLootSpotEditPacket::handle
        );
        CHANNEL.registerMessage(
                nextId(),
                S2COpenLootSpotEditorPacket.class,
                S2COpenLootSpotEditorPacket::encode,
                S2COpenLootSpotEditorPacket::decode,
                S2COpenLootSpotEditorPacket::handle
        );
        CHANNEL.registerMessage(
                nextId(),
                C2SEditLootSpotPacket.class,
                C2SEditLootSpotPacket::encode,
                C2SEditLootSpotPacket::decode,
                C2SEditLootSpotPacket::handle
        );
        CHANNEL.registerMessage(
                nextId(),
                C2SCreateLootSpotPacket.class,
                C2SCreateLootSpotPacket::encode,
                C2SCreateLootSpotPacket::decode,
                C2SCreateLootSpotPacket::handle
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

    /** Per-player anti-spam rate limit for OP editor mutations (server thread only). */
    public static boolean tryEdit(final ServerPlayer player) {
        final long now = player.serverLevel().getGameTime();
        final Long last = LAST_EDIT.get(player.getUUID());
        if (last != null && now - last < EDIT_COOLDOWN_TICKS) {
            return false;
        }
        LAST_EDIT.put(player.getUUID(), now);
        return true;
    }

    // ------------------------------------------------------------------
    // Server-side focus tracking (server thread only)
    // ------------------------------------------------------------------

    public static void setFocus(final ServerPlayer player, final int entityId, final long gameTime) {
        final UUID uuid = player.getUUID();
        if (entityId < 0) {
            FOCUS_MAP.remove(uuid);
            return;
        }
        final FocusState existing = FOCUS_MAP.get(uuid);
        if (existing != null && existing.entityId() == entityId) {
            return; // idempotent: do not reset charge timer on duplicate focus packet
        }
        FOCUS_MAP.put(uuid, new FocusState(entityId, gameTime));
    }

    public static void clearFocus(final UUID playerUuid) {
        FOCUS_MAP.remove(playerUuid);
    }

    @Nullable
    public static FocusState getFocus(final UUID playerUuid) {
        return FOCUS_MAP.get(playerUuid);
    }

    // ------------------------------------------------------------------
    // Lifecycle cleanup
    // ------------------------------------------------------------------

    @SubscribeEvent
    public static void onPlayerLoggedOut(final PlayerEvent.PlayerLoggedOutEvent event) {
        final UUID id = event.getEntity().getUUID();
        FOCUS_MAP.remove(id);
        LAST_EDIT.remove(id);
    }

    @SubscribeEvent
    public static void onPlayerChangedDimension(final PlayerEvent.PlayerChangedDimensionEvent event) {
        FOCUS_MAP.remove(event.getEntity().getUUID());
    }

    @SubscribeEvent
    public static void onServerAboutToStart(final ServerAboutToStartEvent event) {
        FOCUS_MAP.clear();
        LAST_EDIT.clear();
    }

    @SubscribeEvent
    public static void onServerStopped(final ServerStoppedEvent event) {
        FOCUS_MAP.clear();
        LAST_EDIT.clear();
    }
}
