package com.physmod.lights.network;

import com.physmod.lights.data.LightSavedData;
import com.physmod.lights.model.LightData;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.DistExecutor;
import net.minecraftforge.network.NetworkEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/** S2C: chunked full light registry snapshot for a dimension (sent on login and dimension change). */
public record S2CLightFullSyncPacket(ResourceLocation dimension, boolean clearFirst, List<LightData> lights) {

    /** Max lights per chunk packet (keeps v4 keyframed payloads well under MC's 1 MiB S2C limit). */
    public static final int MAX_CHUNK_SIZE = 64;

    public static void encode(final S2CLightFullSyncPacket msg, final FriendlyByteBuf buf) {
        buf.writeResourceLocation(msg.dimension);
        buf.writeBoolean(msg.clearFirst);
        final int count = Math.min(msg.lights.size(), MAX_CHUNK_SIZE);
        buf.writeVarInt(count);
        for (int i = 0; i < count; i++) {
            msg.lights.get(i).toBuf(buf);
        }
    }

    public static S2CLightFullSyncPacket decode(final FriendlyByteBuf buf) {
        final ResourceLocation dim = buf.readResourceLocation();
        final boolean clearFirst = buf.readBoolean();
        final int raw = buf.readVarInt();
        final int count = Math.max(0, Math.min(raw, MAX_CHUNK_SIZE));
        final List<LightData> list = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            list.add(LightData.fromBuf(buf));
        }
        return new S2CLightFullSyncPacket(dim, clearFirst, list);
    }

    public static void handle(final S2CLightFullSyncPacket msg, final Supplier<NetworkEvent.Context> ctx) {
        final NetworkEvent.Context context = ctx.get();
        context.enqueueWork(() -> DistExecutor.unsafeRunWhenOn(Dist.CLIENT,
                () -> () -> com.physmod.lights.client.ClientLightManager.onFullSync(msg.dimension, msg.clearFirst, msg.lights)));
        context.setPacketHandled(true);
    }
}
