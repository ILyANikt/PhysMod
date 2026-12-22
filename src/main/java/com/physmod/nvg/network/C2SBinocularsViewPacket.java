package com.physmod.nvg.network;

import com.physmod.nvg.BinocularsItem;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraftforge.network.NetworkEvent;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * C2S: Updates the sender's binoculars <em>glassing view</em> flag on the server, then broadcasts
 * {@link S2CBinocularsViewPacket} to all OTHER players in the same dimension so their clients show
 * (or drop) the two-handed glassing pose.
 *
 * <p>M-1 (v0.1.43 audit): the remote pose is intentionally decoupled from {@code isUsingItem()}.
 * The sustained using-item stays synced with vanilla (released through the normal gameMode path on
 * physical RMB release), while this edge-triggered view flag clears the remote pose immediately on
 * any non-RMB exit (ESC / screen / optics) even while RMB is still held. Dedicated-server safe
 * (zero client imports).
 */
public record C2SBinocularsViewPacket(boolean active) {

    /** Players whose glassing view is currently active (dedupes repeated same-state packets). */
    private static final Set<UUID> ACTIVE_VIEWS = new HashSet<>();

    public static void encode(final C2SBinocularsViewPacket msg, final FriendlyByteBuf buf) {
        buf.writeBoolean(msg.active);
    }

    public static C2SBinocularsViewPacket decode(final FriendlyByteBuf buf) {
        return new C2SBinocularsViewPacket(buf.readBoolean());
    }

    public static void handle(final C2SBinocularsViewPacket msg, final Supplier<NetworkEvent.Context> ctx) {
        final NetworkEvent.Context context = ctx.get();
        context.enqueueWork(() -> {
            final ServerPlayer sender = context.getSender();
            if (sender == null || sender.hasDisconnected()) {
                return;
            }
            final UUID uuid = sender.getUUID();

            // Always allow view OFF immediately (bypasses item/state checks on exit/slot switch).
            if (!msg.active) {
                if (ACTIVE_VIEWS.remove(uuid)) {
                    broadcast(sender, false);
                }
                return;
            }

            if (!sender.isAlive() || sender.isSpectator() || !BinocularsItem.isHoldingBinoculars(sender)) {
                if (ACTIVE_VIEWS.remove(uuid)) {
                    broadcast(sender, false);
                }
                return;
            }

            if (ACTIVE_VIEWS.add(uuid)) {
                broadcast(sender, true);
            }
        });
        context.setPacketHandled(true);
    }

    /** Sends the view flag to every OTHER player in the sender's dimension (pose only renders when tracked). */
    private static void broadcast(final ServerPlayer sender, final boolean active) {
        final ServerLevel level = sender.serverLevel();
        final S2CBinocularsViewPacket packet = new S2CBinocularsViewPacket(sender.getId(), active);
        for (final ServerPlayer other : level.players()) {
            if (other == sender || other.hasDisconnected()) {
                continue;
            }
            NvgNetwork.sendToPlayer(other, packet);
        }
    }

    /** Notifies observers in {@code oldLevel} when a player portals/teleports out while glassing. */
    public static void onPlayerLeftLevel(final ServerPlayer player, final ServerLevel oldLevel) {
        if (player == null || oldLevel == null) {
            return;
        }
        if (ACTIVE_VIEWS.remove(player.getUUID())) {
            final S2CBinocularsViewPacket offPacket = new S2CBinocularsViewPacket(player.getId(), false);
            for (final ServerPlayer other : oldLevel.players()) {
                if (other == player || other.hasDisconnected()) {
                    continue;
                }
                NvgNetwork.sendToPlayer(other, offPacket);
            }
        }
    }

    /** Clears per-player view state and notifies observers if the leaving player was glassing. */
    public static void onPlayerLoggedOut(final Player player) {
        if (player == null) {
            return;
        }
        final boolean wasActive = ACTIVE_VIEWS.remove(player.getUUID());
        if (wasActive && player instanceof ServerPlayer serverPlayer) {
            broadcast(serverPlayer, false);
        }
    }

    /**
     * Syncs the current glassing-view flag to a player who just started tracking the target
     * (login / respawn / dimension change / tracking), so mid-glassing players are posed correctly
     * for newly-arrived observers.
     */
    public static void onPlayerStartTracking(final Player watcher, final Entity target) {
        if (watcher instanceof ServerPlayer watcherPlayer
                && target instanceof ServerPlayer targetPlayer
                && watcherPlayer != targetPlayer
                && !watcherPlayer.hasDisconnected()
                && ACTIVE_VIEWS.contains(targetPlayer.getUUID())) {
            NvgNetwork.sendToPlayer(watcherPlayer, new S2CBinocularsViewPacket(targetPlayer.getId(), true));
        }
    }

    public static void clearAll() {
        ACTIVE_VIEWS.clear();
    }
}
