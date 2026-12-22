package com.physmod.nvg.network;

import com.physmod.nvg.BinocularsItem;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.network.NetworkEvent;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * C2S: Updates the sender's Digital Tactical Binoculars IR Laser Rangefinder state and target
 * coordinates on the server, then broadcasts validated coordinates via
 * {@link S2CBinocularsLaserPacket} to nearby players in the same dimension so NVG/IR optics users
 * up to {@value #BROADCAST_RADIUS} blocks away see the live IR laser beam and target dot.
 * Dedicated-server safe (zero client imports).
 */
public record C2SBinocularsLaserPacket(
        boolean active,
        double hitX,
        double hitY,
        double hitZ,
        boolean hasHit
) {

    /** Maximum accepted distance from sender eye position (512m range + small tolerance). */
    private static final double MAX_RANGE = 520.0d;
    private static final double MAX_RANGE_SQ = MAX_RANGE * MAX_RANGE;

    /** Same-dimension broadcast radius so distant recon teammates see IR beams beyond entity tracking range. */
    private static final double BROADCAST_RADIUS = 384.0d;
    private static final double BROADCAST_RADIUS_SQ = BROADCAST_RADIUS * BROADCAST_RADIUS;

    /** Minimum server ticks between active laser updates per player. */
    private static final int MIN_UPDATE_INTERVAL_TICKS = 2;

    private static final Map<UUID, Integer> LAST_UPDATE_TICK = new HashMap<>();
    private static final Set<UUID> ACTIVE_LASERS = new HashSet<>();

    public static void encode(final C2SBinocularsLaserPacket msg, final FriendlyByteBuf buf) {
        buf.writeBoolean(msg.active);
        buf.writeDouble(msg.hitX);
        buf.writeDouble(msg.hitY);
        buf.writeDouble(msg.hitZ);
        buf.writeBoolean(msg.hasHit);
    }

    public static C2SBinocularsLaserPacket decode(final FriendlyByteBuf buf) {
        final boolean active = buf.readBoolean();
        final double hitX = buf.readDouble();
        final double hitY = buf.readDouble();
        final double hitZ = buf.readDouble();
        final boolean hasHit = buf.readBoolean();
        return new C2SBinocularsLaserPacket(active, hitX, hitY, hitZ, hasHit);
    }

    public static void handle(final C2SBinocularsLaserPacket msg, final Supplier<NetworkEvent.Context> ctx) {
        final NetworkEvent.Context context = ctx.get();
        context.enqueueWork(() -> {
            final ServerPlayer sender = context.getSender();
            if (sender == null || sender.hasDisconnected()) {
                return;
            }
            final UUID uuid = sender.getUUID();

            // Always allow laser OFF immediately (bypasses rate limit & item check on exit/slot switch)
            if (!msg.active) {
                if (ACTIVE_LASERS.remove(uuid)) {
                    broadcastOff(sender);
                }
                return;
            }

            if (!sender.isAlive() || sender.isSpectator() || !BinocularsItem.isHoldingBinoculars(sender)) {
                if (ACTIVE_LASERS.remove(uuid)) {
                    broadcastOff(sender);
                }
                return;
            }

            if (!Double.isFinite(msg.hitX) || !Double.isFinite(msg.hitY) || !Double.isFinite(msg.hitZ)) {
                return;
            }

            final int nowTick = sender.server.getTickCount();
            final Integer lastTick = LAST_UPDATE_TICK.get(uuid);
            if (lastTick != null && nowTick - lastTick < MIN_UPDATE_INTERVAL_TICKS) {
                return;
            }
            LAST_UPDATE_TICK.put(uuid, nowTick);

            final Vec3 eye = sender.getEyePosition();
            final double dx = msg.hitX - eye.x;
            final double dy = msg.hitY - eye.y;
            final double dz = msg.hitZ - eye.z;
            final double distSq = dx * dx + dy * dy + dz * dz;
            if (!Double.isFinite(distSq)) {
                return;
            }
            final double clampedX;
            final double clampedY;
            final double clampedZ;
            if (distSq > MAX_RANGE_SQ) {
                final double scale = MAX_RANGE / Math.sqrt(distSq);
                clampedX = eye.x + dx * scale;
                clampedY = eye.y + dy * scale;
                clampedZ = eye.z + dz * scale;
            } else {
                clampedX = msg.hitX;
                clampedY = msg.hitY;
                clampedZ = msg.hitZ;
            }

            ACTIVE_LASERS.add(uuid);
            final S2CBinocularsLaserPacket broadcast = new S2CBinocularsLaserPacket(
                    sender.getId(),
                    true,
                    clampedX,
                    clampedY,
                    clampedZ,
                    msg.hasHit
            );
            broadcastWithinRadius(sender, broadcast);
        });
        context.setPacketHandled(true);
    }

    private static void broadcastWithinRadius(
            final ServerPlayer sender,
            final S2CBinocularsLaserPacket packet
    ) {
        final ServerLevel level = sender.serverLevel();
        for (final ServerPlayer other : level.players()) {
            if (other == sender || other.hasDisconnected()) {
                continue;
            }
            if (other.distanceToSqr(sender) <= BROADCAST_RADIUS_SQ) {
                NvgNetwork.sendToPlayer(other, packet);
            }
        }
    }

    private static void broadcastOff(final ServerPlayer sender) {
        final ServerLevel level = sender.serverLevel();
        final S2CBinocularsLaserPacket offPacket = new S2CBinocularsLaserPacket(
                sender.getId(),
                false,
                0.0d,
                0.0d,
                0.0d,
                false
        );
        for (final ServerPlayer other : level.players()) {
            if (other == sender || other.hasDisconnected()) {
                continue;
            }
            NvgNetwork.sendToPlayer(other, offPacket);
        }
    }

    /** Notifies observers in {@code oldLevel} when a player portals/teleports out while firing a laser. */
    public static void onPlayerLeftLevel(final ServerPlayer player, final ServerLevel oldLevel) {
        if (player == null || oldLevel == null) {
            return;
        }
        final UUID uuid = player.getUUID();
        LAST_UPDATE_TICK.remove(uuid);
        if (ACTIVE_LASERS.remove(uuid)) {
            final S2CBinocularsLaserPacket offPacket = new S2CBinocularsLaserPacket(
                    player.getId(), false, 0.0d, 0.0d, 0.0d, false);
            for (final ServerPlayer other : oldLevel.players()) {
                if (other == player || other.hasDisconnected()) {
                    continue;
                }
                NvgNetwork.sendToPlayer(other, offPacket);
            }
        }
    }

    /** Clears per-player rate-limit state and notifies observers if their laser was active. */
    public static void onPlayerLoggedOut(final Player player) {
        if (player == null) {
            return;
        }
        final UUID uuid = player.getUUID();
        LAST_UPDATE_TICK.remove(uuid);
        final boolean wasActive = ACTIVE_LASERS.remove(uuid);
        if (wasActive && player instanceof ServerPlayer serverPlayer) {
            broadcastOff(serverPlayer);
        }
    }

    public static void clearAll() {
        LAST_UPDATE_TICK.clear();
        ACTIVE_LASERS.clear();
    }
}
