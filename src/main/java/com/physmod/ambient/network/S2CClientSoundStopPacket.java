package com.physmod.ambient.network;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.DistExecutor;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/**
 * S2C (5.3c): stop a track currently playing through the client javax.sound engine.
 *
 * <p>{@code fade=true} asks the client to fade out smoothly (it owns the fade curve) and remember the
 * playback position for a later resume; {@code fade=false} stops immediately. {@code saveResume} controls
 * whether the stopped position is retained for resume (true on zone-exit fade, false on skip / zone change
 * / respawn where the context is gone). Handler touches client code only through {@link DistExecutor}.
 */
public record S2CClientSoundStopPacket(String trackId, boolean fade, boolean saveResume) {

    public static void encode(final S2CClientSoundStopPacket p, final FriendlyByteBuf buf) {
        buf.writeUtf(p.trackId, 64);
        buf.writeBoolean(p.fade);
        buf.writeBoolean(p.saveResume);
    }

    public static S2CClientSoundStopPacket decode(final FriendlyByteBuf buf) {
        final String trackId = buf.readUtf(64);
        final boolean fade = buf.readBoolean();
        final boolean saveResume = buf.readBoolean();
        return new S2CClientSoundStopPacket(trackId, fade, saveResume);
    }

    public static void handle(final S2CClientSoundStopPacket packet, final Supplier<NetworkEvent.Context> ctx) {
        final NetworkEvent.Context context = ctx.get();
        context.enqueueWork(() -> DistExecutor.unsafeRunWhenOn(Dist.CLIENT,
                () -> () -> com.physmod.ambient.client.ClientSoundEngine.stop(packet.trackId(), packet.fade(),
                        packet.saveResume())));
        context.setPacketHandled(true);
    }
}