package com.physmod.lights.network;

import com.physmod.lights.model.LightData;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.DistExecutor;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/**
 * S2C: instructs the client to open the Custom Lights GUI editor, optionally pre-selecting
 * {@code focusLightId}. Dedicated-server safe via {@link DistExecutor}.
 */
public record S2COpenLightEditorPacket(String focusLightId) {

    public static void encode(final S2COpenLightEditorPacket msg, final FriendlyByteBuf buf) {
        buf.writeUtf(msg.focusLightId == null ? "" : msg.focusLightId, LightData.MAX_ID_LEN);
    }

    public static S2COpenLightEditorPacket decode(final FriendlyByteBuf buf) {
        return new S2COpenLightEditorPacket(buf.readUtf(LightData.MAX_ID_LEN));
    }

    public static void handle(final S2COpenLightEditorPacket msg, final Supplier<NetworkEvent.Context> ctx) {
        final NetworkEvent.Context context = ctx.get();
        context.enqueueWork(() -> DistExecutor.unsafeRunWhenOn(Dist.CLIENT,
                () -> () -> com.physmod.lights.client.gui.ClientLightEditorOpener.open(msg.focusLightId)));
        context.setPacketHandled(true);
    }
}
