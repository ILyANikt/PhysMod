package com.physmod.postfx.network;

import com.physmod.postfx.model.FogEmitterConfig;
import com.physmod.postfx.play.FogEmitterSavedData;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.DistExecutor;
import net.minecraftforge.network.NetworkEvent;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * S2C: replaces the client's cached 3D Fog Emitter volumes for the player's current dimension.
 * Dedicated-server safe via {@link DistExecutor}.
 */
public record S2CFogEmittersSyncPacket(Map<BlockPos, FogEmitterConfig> emitters) {

    public static void encode(final S2CFogEmittersSyncPacket msg, final FriendlyByteBuf buf) {
        final int count = Math.min(msg.emitters.size(), FogEmitterSavedData.MAX_EMITTERS);
        buf.writeVarInt(count);
        int written = 0;
        for (final Map.Entry<BlockPos, FogEmitterConfig> entry : msg.emitters.entrySet()) {
            if (written >= count) {
                break;
            }
            buf.writeBlockPos(entry.getKey());
            entry.getValue().toBuf(buf);
            written++;
        }
    }

    public static S2CFogEmittersSyncPacket decode(final FriendlyByteBuf buf) {
        final int rawCount = buf.readVarInt();
        final int count = Math.max(0, Math.min(FogEmitterSavedData.MAX_EMITTERS, rawCount));
        final Map<BlockPos, FogEmitterConfig> map = new LinkedHashMap<>(count);
        for (int i = 0; i < count; i++) {
            final BlockPos pos = buf.readBlockPos().immutable();
            final FogEmitterConfig cfg = FogEmitterConfig.fromBuf(buf);
            map.put(pos, cfg);
        }
        return new S2CFogEmittersSyncPacket(map);
    }

    public static void handle(final S2CFogEmittersSyncPacket msg, final Supplier<NetworkEvent.Context> ctx) {
        final NetworkEvent.Context context = ctx.get();
        if (!context.getDirection().getReceptionSide().isClient()) {
            context.setPacketHandled(true);
            return;
        }
        context.enqueueWork(() -> DistExecutor.unsafeRunWhenOn(Dist.CLIENT,
                () -> () -> com.physmod.postfx.client.ClientFogEmitterManager.applyServerSync(msg.emitters)));
        context.setPacketHandled(true);
    }
}
