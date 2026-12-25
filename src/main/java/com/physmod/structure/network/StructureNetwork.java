package com.physmod.structure.network;

import com.physmod.PhysMod;
import com.physmod.structure.StructureAnchorBlockEntity;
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
 * Dedicated {@link SimpleChannel} for Structure Anchor mapgen metadata ({@code frontmine:structure},
 * protocol {@code "2"}). Handles the detailed anchor editor flow (S2C open snapshot + C2S validated
 * save) and the structure wand mode toggle. All C2S mutations are Creative-gated, range-checked,
 * cap-validated and rate-limited server-side.
 */
public final class StructureNetwork {

    /** "3": socket tag in Connector wire format; "2": anchor zone group + landmark registration status + active map id. */
    public static final String PROTOCOL_VERSION = "3";
    private static final long EDIT_COOLDOWN_TICKS = 1L;

    public static final SimpleChannel CHANNEL = NetworkRegistry.newSimpleChannel(
            PhysMod.id("structure"),
            () -> PROTOCOL_VERSION,
            PROTOCOL_VERSION::equals,
            PROTOCOL_VERSION::equals
    );

    private static final Map<UUID, Long> LAST_EDIT = new HashMap<>();
    private static int nextPacketId = 0;

    private StructureNetwork() {
    }

    public static void register() {
        CHANNEL.registerMessage(nextId(), C2SAnchorEditPacket.class,
                C2SAnchorEditPacket::encode, C2SAnchorEditPacket::decode, C2SAnchorEditPacket::handle,
                Optional.of(NetworkDirection.PLAY_TO_SERVER));
        CHANNEL.registerMessage(nextId(), S2COpenAnchorEditorPacket.class,
                S2COpenAnchorEditorPacket::encode, S2COpenAnchorEditorPacket::decode, S2COpenAnchorEditorPacket::handle,
                Optional.of(NetworkDirection.PLAY_TO_CLIENT));
        CHANNEL.registerMessage(nextId(), C2SAnchorWandModePacket.class,
                C2SAnchorWandModePacket::encode, C2SAnchorWandModePacket::decode, C2SAnchorWandModePacket::handle,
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
     * Per-player Creative edit rate limit (same 2-edits-per-tick policy as the light editor:
     * allows a burst of two in one tick, caps sustained spam).
     */
    public static boolean tryEdit(final ServerPlayer player) {
        final long now = player.serverLevel().getGameTime();
        final UUID id = player.getUUID();
        final Long last = LAST_EDIT.get(id);
        if (last != null) {
            final long lastTick = last < 0L ? (-last - 1L) : last;
            if (now - lastTick < EDIT_COOLDOWN_TICKS) {
                if (last < 0L) {
                    return false;
                }
                LAST_EDIT.put(id, -lastTick - 1L);
                return true;
            }
        }
        LAST_EDIT.put(id, now);
        return true;
    }

    /** Sends the anchor's current metadata snapshot to {@code player} and opens the editor GUI client-side. */
    public static void openEditor(final ServerPlayer player, final StructureAnchorBlockEntity be) {
        final com.physmod.mapgen.data.MapgenSavedData data =
                com.physmod.mapgen.data.MapgenSavedData.get(player.serverLevel());
        final com.physmod.mapgen.model.LandmarkRecord registered = com.physmod.mapgen.AnchorLandmarks.findRegistration(
                data, be.getBlockPos(), be.getCapturedTemplateId());
        sendToPlayer(player, new S2COpenAnchorEditorPacket(
                be.getBlockPos(),
                be.getRole().id(),
                be.getBoundsBoxes(),
                be.getConnectors(),
                be.getLandmarkName(),
                be.getZoneGroup(),
                be.getTemplateRole().serialName(),
                registered != null,
                registered != null ? registered.name() : "",
                data.activeMapId(),
                be.getSavedFacing()));
    }

    @SubscribeEvent
    public static void onPlayerLoggedOut(final PlayerEvent.PlayerLoggedOutEvent event) {
        LAST_EDIT.remove(event.getEntity().getUUID());
    }

    @SubscribeEvent
    public static void onServerAboutToStart(final ServerAboutToStartEvent event) {
        LAST_EDIT.clear();
    }

    @SubscribeEvent
    public static void onServerStopped(final ServerStoppedEvent event) {
        LAST_EDIT.clear();
    }
}
