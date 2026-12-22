package com.physmod.loot.network;

import com.physmod.loot.entity.LootSpotEntity;
import com.physmod.util.EditorPermissions;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/**
 * C2S: Creative-mode player requests the full server-side snapshot of a {@link LootSpotEntity} to
 * open either the full editor panel or the in-world 3D gizmo. Server validates Creative mode
 * ({@link EditorPermissions#canUseEditor}) before sending the loot pool (which is never synced in
 * {@code SynchedEntityData}).
 */
public record C2SRequestLootSpotEditPacket(int entityId, boolean openGizmo) {

    public static void encode(final C2SRequestLootSpotEditPacket msg, final FriendlyByteBuf buf) {
        buf.writeVarInt(msg.entityId);
        buf.writeBoolean(msg.openGizmo);
    }

    public static C2SRequestLootSpotEditPacket decode(final FriendlyByteBuf buf) {
        return new C2SRequestLootSpotEditPacket(buf.readVarInt(), buf.readBoolean());
    }

    public static void handle(final C2SRequestLootSpotEditPacket msg, final Supplier<NetworkEvent.Context> ctx) {
        final NetworkEvent.Context context = ctx.get();
        context.enqueueWork(() -> {
            final ServerPlayer sender = context.getSender();
            if (!EditorPermissions.canUseEditor(sender) || msg.entityId < 0) {
                return;
            }
            if (!(sender.serverLevel().getEntity(msg.entityId) instanceof LootSpotEntity spot) || !spot.isAlive()) {
                return;
            }
            LootNetwork.sendToPlayer(sender, S2COpenLootSpotEditorPacket.fromEntity(spot, msg.openGizmo));
        });
        context.setPacketHandled(true);
    }
}
