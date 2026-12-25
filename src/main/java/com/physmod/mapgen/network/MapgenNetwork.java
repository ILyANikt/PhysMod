package com.physmod.mapgen.network;

import com.physmod.PhysMod;
import com.physmod.mapgen.data.TemplateLibrary;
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
 * Dedicated {@link SimpleChannel} for the mapgen template-library GUI flow ({@code frontmine:mapgen},
 * protocol {@code "6"}): S2C library opener (index snapshot + active map / map ids), C2S library
 * actions (refresh/place/remove/use-map), the C2S anchor capture request, the C2S/S2C landmark
 * registration flow from the Structure Anchor editor and the C2S coordinate-zone authoring packet
 * (A2, batch-2). All C2S mutations are Creative-gated,
 * rate-limited and validated server-side (range / loaded chunks / {@code mayInteract} / mapgen
 * enabled); the client never supplies placement coordinates — the server picks the target.
 *
 * <p>Ordering note: the editor's Capture button sends {@code C2SAnchorEditPacket} (structure channel)
 * followed by {@code C2SAnchorCapturePacket} (this channel). Both travel the same TCP connection and
 * both handlers {@code enqueueWork} in receive order, so the save is always applied before the capture.
 */
public final class MapgenNetwork {

    /** "7": socket rules & banSameTemplate (13.9); "6": generation GUI control center (13.8); "5": detailed generation GUI (13.6); "4" module-binding; "3" coordinate zones. */
    public static final String PROTOCOL_VERSION = "7";

    public static final SimpleChannel CHANNEL = NetworkRegistry.newSimpleChannel(
            PhysMod.id("mapgen"),
            () -> PROTOCOL_VERSION,
            PROTOCOL_VERSION::equals,
            PROTOCOL_VERSION::equals
    );

    /**
     * L-2: per-player, per-action cooldown buckets (game time of the last accepted action). A shared
     * bucket used to swallow unrelated follow-up actions (e.g. Place → Refresh/Remove within 10 ticks);
     * each action now rate-limits only itself. Bounded: a handful of action keys per player, removed on
     * logout and cleared on server start/stop.
     */
    private static final Map<UUID, Map<String, Long>> LAST_ACTION = new HashMap<>();
    /** Bucket key for the legacy shared-bucket overload (anchor capture). */
    private static final String GLOBAL_ACTION = "global";
    private static int nextPacketId = 0;

    private MapgenNetwork() {
    }

    public static void register() {
        CHANNEL.registerMessage(nextId(), S2COpenMapgenLibraryPacket.class,
                S2COpenMapgenLibraryPacket::encode, S2COpenMapgenLibraryPacket::decode, S2COpenMapgenLibraryPacket::handle,
                Optional.of(NetworkDirection.PLAY_TO_CLIENT));
        CHANNEL.registerMessage(nextId(), C2SMapgenLibraryPacket.class,
                C2SMapgenLibraryPacket::encode, C2SMapgenLibraryPacket::decode, C2SMapgenLibraryPacket::handle,
                Optional.of(NetworkDirection.PLAY_TO_SERVER));
        CHANNEL.registerMessage(nextId(), C2SAnchorCapturePacket.class,
                C2SAnchorCapturePacket::encode, C2SAnchorCapturePacket::decode, C2SAnchorCapturePacket::handle,
                Optional.of(NetworkDirection.PLAY_TO_SERVER));
        CHANNEL.registerMessage(nextId(), C2SAnchorLandmarkPacket.class,
                C2SAnchorLandmarkPacket::encode, C2SAnchorLandmarkPacket::decode, C2SAnchorLandmarkPacket::handle,
                Optional.of(NetworkDirection.PLAY_TO_SERVER));
        CHANNEL.registerMessage(nextId(), S2CAnchorLandmarkStatusPacket.class,
                S2CAnchorLandmarkStatusPacket::encode, S2CAnchorLandmarkStatusPacket::decode, S2CAnchorLandmarkStatusPacket::handle,
                Optional.of(NetworkDirection.PLAY_TO_CLIENT));
        CHANNEL.registerMessage(nextId(), C2SMapgenZonePacket.class,
                C2SMapgenZonePacket::encode, C2SMapgenZonePacket::decode, C2SMapgenZonePacket::handle,
                Optional.of(NetworkDirection.PLAY_TO_SERVER));
        // 13.5 PART L1: module-binding GUI flow (per-kind transfer toggles persisted in transferTag).
        CHANNEL.registerMessage(nextId(), C2SMapgenBindingPacket.class,
                C2SMapgenBindingPacket::encode, C2SMapgenBindingPacket::decode, C2SMapgenBindingPacket::handle,
                Optional.of(NetworkDirection.PLAY_TO_SERVER));
        CHANNEL.registerMessage(nextId(), S2COpenMapgenBindingPacket.class,
                S2COpenMapgenBindingPacket::encode, S2COpenMapgenBindingPacket::decode, S2COpenMapgenBindingPacket::handle,
                Optional.of(NetworkDirection.PLAY_TO_CLIENT));
        // 13.6: detailed generation GUI flow (budgets/weights/quotas/variants/pacing + plan/regen/clear).
        CHANNEL.registerMessage(nextId(), S2COpenMapgenGenerationPacket.class,
                S2COpenMapgenGenerationPacket::encode, S2COpenMapgenGenerationPacket::decode, S2COpenMapgenGenerationPacket::handle,
                Optional.of(NetworkDirection.PLAY_TO_CLIENT));
        CHANNEL.registerMessage(nextId(), C2SMapgenGenerationPacket.class,
                C2SMapgenGenerationPacket::encode, C2SMapgenGenerationPacket::decode, C2SMapgenGenerationPacket::handle,
                Optional.of(NetworkDirection.PLAY_TO_SERVER));
        // 13.9: socket rules and banSameTemplate toggle from the generation GUI's Sockets tab.
        CHANNEL.registerMessage(nextId(), C2SMapgenSocketRulePacket.class,
                C2SMapgenSocketRulePacket::encode, C2SMapgenSocketRulePacket::decode, C2SMapgenSocketRulePacket::handle,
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

    /**
     * Per-player rate limit on the legacy shared bucket (game-time based; one action per
     * {@code cooldownTicks}). Used by the anchor capture path; library GUI actions use the
     * per-action overload so they do not swallow each other (L-2).
     */
    public static boolean tryUse(final ServerPlayer player, final long cooldownTicks) {
        return tryUse(player, GLOBAL_ACTION, cooldownTicks);
    }

    /**
     * Per-player, per-action rate limit (game-time based; allows one {@code action} per
     * {@code cooldownTicks}). Each action key has its own bucket, so e.g. a Place does not silently
     * block a follow-up Refresh/Remove (L-2); GUI spam of the SAME action is still rate-limited.
     */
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

    /** Sends the current library index snapshot + map context to {@code player} (opens/refreshes the GUI client-side). */
    public static void sendLibrary(final ServerPlayer player) {
        sendToPlayer(player, S2COpenMapgenLibraryPacket.fromLibrary(
                TemplateLibrary.get(player.server),
                com.physmod.mapgen.data.MapgenSavedData.get(player.serverLevel())));
    }

    /** Sends the full generation snapshot to {@code player} (opens/refreshes the generation GUI client-side). */
    public static void sendGeneration(final ServerPlayer player) {
        sendToPlayer(player, S2COpenMapgenGenerationPacket.fromServer(player));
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