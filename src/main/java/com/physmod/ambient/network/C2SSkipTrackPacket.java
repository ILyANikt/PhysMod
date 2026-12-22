package com.physmod.ambient.network;

import com.physmod.ambient.content.SoundPlayerBlockEntity;
import com.physmod.ambient.play.PlaybackEngine;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/**
 * C2S: skip the current track of the Sound Player the sender is hearing. Validated (alive, chunk,
 * real BE, interaction distance, shared per-player edit cooldown against skip-spam); playback
 * control does not require build permission.
 */
public record C2SSkipTrackPacket(BlockPos pos) {

    public static void encode(final C2SSkipTrackPacket packet, final FriendlyByteBuf buf) {
        buf.writeBlockPos(packet.pos);
    }

    public static C2SSkipTrackPacket decode(final FriendlyByteBuf buf) {
        return new C2SSkipTrackPacket(buf.readBlockPos());
    }

    public static void handle(final C2SSkipTrackPacket packet, final Supplier<NetworkEvent.Context> contextSupplier) {
        final NetworkEvent.Context context = contextSupplier.get();
        context.enqueueWork(() -> {
            final ServerPlayer sender = context.getSender();
            if (sender == null || !sender.isAlive() || sender.isSpectator()) {
                return;
            }
            if (!sender.serverLevel().hasChunkAt(packet.pos)
                    || !(sender.serverLevel().getBlockEntity(packet.pos) instanceof SoundPlayerBlockEntity)) {
                return;
            }
            if (sender.distanceToSqr(Vec3.atCenterOf(packet.pos)) > AmbientNetwork.GUI_MAX_DIST * AmbientNetwork.GUI_MAX_DIST) {
                return;
            }
            // S2: shared per-player edit cooldown (anti skip-spam).
            if (!AmbientNetwork.tryEdit(sender)) {
                return;
            }
            PlaybackEngine.skipTrack(sender, packet.pos);
        });
        context.setPacketHandled(true);
    }
}