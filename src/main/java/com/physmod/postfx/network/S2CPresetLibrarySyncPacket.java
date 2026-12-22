package com.physmod.postfx.network;

import com.physmod.postfx.model.PostFxPreset;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.DistExecutor;
import net.minecraftforge.network.NetworkEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * S2C: chunked sync of the server's PostFX preset library (max {@value #MAX_CHUNK_SIZE} presets
 * per packet so large libraries stay well below Forge's packet payload cap).
 */
public record S2CPresetLibrarySyncPacket(boolean clearFirst, List<PostFxPreset> presets) {

    public static final int MAX_CHUNK_SIZE = 16;

    public static void encode(final S2CPresetLibrarySyncPacket msg, final FriendlyByteBuf buf) {
        buf.writeBoolean(msg.clearFirst);
        final int count = Math.min(msg.presets.size(), MAX_CHUNK_SIZE);
        buf.writeVarInt(count);
        for (int i = 0; i < count; i++) {
            msg.presets.get(i).toBuf(buf);
        }
    }

    public static S2CPresetLibrarySyncPacket decode(final FriendlyByteBuf buf) {
        final boolean clearFirst = buf.readBoolean();
        final int count = buf.readVarInt();
        if (count < 0 || count > MAX_CHUNK_SIZE) {
            throw new IllegalArgumentException("Invalid preset library chunk size: " + count);
        }
        final List<PostFxPreset> list = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            list.add(PostFxPreset.fromBuf(buf));
        }
        return new S2CPresetLibrarySyncPacket(clearFirst, list);
    }

    public static void handle(final S2CPresetLibrarySyncPacket msg, final Supplier<NetworkEvent.Context> ctx) {
        final NetworkEvent.Context context = ctx.get();
        if (!context.getDirection().getReceptionSide().isClient()) {
            context.setPacketHandled(true);
            return;
        }
        context.enqueueWork(() -> DistExecutor.unsafeRunWhenOn(Dist.CLIENT,
                () -> () -> com.physmod.postfx.client.ClientPostFxManager.onPresetLibrarySync(msg.clearFirst, msg.presets)));
        context.setPacketHandled(true);
    }
}
