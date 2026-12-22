package com.physmod.network;

import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.DistExecutor;
import net.minecraftforge.network.NetworkEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * S2C: holder list delta for rendering other players' grabs. Each entry adds ({@code active}) or
 * removes a holder. Sent to the holder (reconciliation / rejection ack) and to every player tracking
 * the holder; also on {@code PlayerEvent.StartTracking}.
 *
 * <p>The handler only references client code through {@link DistExecutor}, so this class stays safe
 * on a dedicated server.
 */
public record S2CHandleHoldersPacket(List<Entry> entries) {
    /** One holder delta: entity id, handle position, mode, server-clamped range, add/remove flag. */
    public record Entry(int entityId, BlockPos pos, boolean mode2, double desiredRange, boolean active) {
    }

    public static S2CHandleHoldersPacket single(
            final int entityId, final BlockPos pos, final boolean mode2, final double desiredRange, final boolean active
    ) {
        return new S2CHandleHoldersPacket(List.of(new Entry(entityId, pos, mode2, desiredRange, active)));
    }

    public static void encode(final S2CHandleHoldersPacket packet, final FriendlyByteBuf buf) {
        buf.writeVarInt(packet.entries.size());
        for (final Entry entry : packet.entries) {
            buf.writeVarInt(entry.entityId);
            buf.writeBlockPos(entry.pos);
            buf.writeBoolean(entry.mode2);
            buf.writeBoolean(entry.active);
            buf.writeDouble(entry.desiredRange);
        }
    }

    public static S2CHandleHoldersPacket decode(final FriendlyByteBuf buf) {
        final int size = buf.readVarInt();
        if (size < 0 || size > 4096) {
            return new S2CHandleHoldersPacket(List.of()); // malformed / hostile payload
        }
        final List<Entry> entries = new ArrayList<>(size);
        for (int i = 0; i < size; i++) {
            final int entityId = buf.readVarInt();
            final BlockPos pos = buf.readBlockPos();
            final boolean mode2 = buf.readBoolean();
            final boolean active = buf.readBoolean();
            final double desiredRange = buf.readDouble();
            entries.add(new Entry(entityId, pos, mode2, desiredRange, active));
        }
        return new S2CHandleHoldersPacket(entries);
    }

    public static void handle(final S2CHandleHoldersPacket packet, final Supplier<NetworkEvent.Context> contextSupplier) {
        final NetworkEvent.Context context = contextSupplier.get();
        context.enqueueWork(() -> DistExecutor.unsafeRunWhenOn(Dist.CLIENT,
                () -> () -> com.physmod.client.handle.ClientHandleHandler.onHoldersPacket(packet)));
        context.setPacketHandled(true);
    }
}