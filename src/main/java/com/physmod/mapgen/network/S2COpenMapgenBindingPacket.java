package com.physmod.mapgen.network;

import com.physmod.mapgen.model.MapTemplate;
import com.physmod.mapgen.transfer.TransferBinding;
import io.netty.handler.codec.DecoderException;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.DistExecutor;
import net.minecraftforge.network.NetworkEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * S2C: opens (or refreshes) the module-binding GUI for one library template (13.5 PART L1) with the
 * captured subsystem count + transfer enable flag per kind. Dedicated-server safe via
 * {@link DistExecutor}; the client opener additionally enforces Creative mode and updates an
 * already-open {@code MapgenBindingScreen} in place.
 */
public record S2COpenMapgenBindingPacket(String templateId, List<KindEntry> kinds) {

    /** One binding row: kind id, captured entry count, transfer enabled flag. */
    public record KindEntry(String kind, int count, boolean enabled) {
    }

    private static final int MAX_KINDS = 8;
    private static final int MAX_KIND_LEN = 16;

    /** Builds the snapshot from the template's persisted transfer tag (server thread). */
    public static S2COpenMapgenBindingPacket fromTemplate(final MapTemplate tpl) {
        final List<KindEntry> kinds = new ArrayList<>();
        for (final String kind : TransferBinding.kinds()) {
            kinds.add(new KindEntry(kind, TransferBinding.count(tpl.transferTag(), kind),
                    TransferBinding.isEnabled(tpl.transferTag(), kind)));
        }
        return new S2COpenMapgenBindingPacket(tpl.id(), kinds);
    }

    public static void encode(final S2COpenMapgenBindingPacket msg, final FriendlyByteBuf buf) {
        buf.writeUtf(msg.templateId == null ? "" : msg.templateId, MapTemplate.MAX_ID_LEN);
        buf.writeVarInt(msg.kinds.size());
        for (final KindEntry e : msg.kinds) {
            buf.writeUtf(e.kind(), MAX_KIND_LEN);
            buf.writeVarInt(e.count());
            buf.writeBoolean(e.enabled());
        }
    }

    public static S2COpenMapgenBindingPacket decode(final FriendlyByteBuf buf) {
        final String templateId = buf.readUtf(MapTemplate.MAX_ID_LEN);
        final int count = buf.readVarInt();
        if (count < 0 || count > MAX_KINDS) {
            throw new DecoderException("Mapgen binding kind count out of range: " + count);
        }
        final List<KindEntry> kinds = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            final String kind = buf.readUtf(MAX_KIND_LEN);
            final int entryCount = buf.readVarInt();
            if (entryCount < 0 || entryCount > 1_000_000) {
                throw new DecoderException("Mapgen binding entry count out of range: " + entryCount);
            }
            final boolean enabled = buf.readBoolean();
            kinds.add(new KindEntry(kind, entryCount, enabled));
        }
        return new S2COpenMapgenBindingPacket(templateId, kinds);
    }

    public static void handle(final S2COpenMapgenBindingPacket msg, final Supplier<NetworkEvent.Context> ctx) {
        final NetworkEvent.Context context = ctx.get();
        context.enqueueWork(() -> DistExecutor.unsafeRunWhenOn(Dist.CLIENT,
                () -> () -> com.physmod.structure.client.ClientMapgenBindingOpener.open(msg.templateId, msg.kinds)));
        context.setPacketHandled(true);
    }
}
