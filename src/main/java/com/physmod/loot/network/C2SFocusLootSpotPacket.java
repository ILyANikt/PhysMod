package com.physmod.loot.network;

import com.physmod.config.PhysModServerConfig;
import com.physmod.loot.LootShipHelper;
import com.physmod.loot.entity.LootSpotEntity;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/**
 * C2S notification that the player started aiming at a {@link LootSpotEntity} (or lost focus when
 * {@code entityId == -1}). Used by the server to record the authoritative focus start timestamp
 * for charge-time verification during {@link C2SPickupLootSpotPacket}.
 */
public record C2SFocusLootSpotPacket(int entityId) {

    public static void encode(final C2SFocusLootSpotPacket msg, final FriendlyByteBuf buf) {
        buf.writeVarInt(msg.entityId);
    }

    public static C2SFocusLootSpotPacket decode(final FriendlyByteBuf buf) {
        return new C2SFocusLootSpotPacket(buf.readVarInt());
    }

    public static void handle(final C2SFocusLootSpotPacket msg, final Supplier<NetworkEvent.Context> ctx) {
        final NetworkEvent.Context context = ctx.get();
        context.enqueueWork(() -> {
            final ServerPlayer sender = context.getSender();
            if (sender == null) {
                return;
            }
            if (!sender.isAlive() || sender.isSpectator() || msg.entityId < 0) {
                LootNetwork.clearFocus(sender.getUUID());
                return;
            }
            final ServerLevel level = sender.serverLevel();
            if (!(level.getEntity(msg.entityId) instanceof LootSpotEntity spot)
                    || !spot.isAlive()
                    || !spot.isSpotActive()) {
                LootNetwork.clearFocus(sender.getUUID());
                return;
            }
            final Vec3 spotWorld = LootShipHelper.getWorldCenterPos(level, spot);
            final double maxRange = PhysModServerConfig.getLootPickupRange() + 2.0;
            if (sender.getEyePosition().distanceToSqr(spotWorld) > maxRange * maxRange) {
                LootNetwork.clearFocus(sender.getUUID());
                return;
            }
            LootNetwork.setFocus(sender, msg.entityId, level.getGameTime());
        });
        context.setPacketHandled(true);
    }
}
