package com.physmod.lights.network;

import com.physmod.lights.model.LightData;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.DistExecutor;
import net.minecraftforge.network.NetworkEvent;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * S2C: resolved entity UUID lists for scoreboard {@code tag:<tag>} follow lights (clients do not
 * know entity scoreboard tags, so the server resolves them every 20 ticks and broadcasts diffs).
 */
public record S2CLightTagTargetsPacket(Map<String, List<UUID>> targets) {

    private static final int MAX_TAGS = 128;
    private static final int MAX_UUIDS_PER_TAG = 128;

    public static void encode(final S2CLightTagTargetsPacket msg, final FriendlyByteBuf buf) {
        final int tagCount = Math.min(msg.targets.size(), MAX_TAGS);
        buf.writeVarInt(tagCount);
        int written = 0;
        for (final Map.Entry<String, List<UUID>> entry : msg.targets.entrySet()) {
            if (written++ >= tagCount) {
                break;
            }
            buf.writeUtf(entry.getKey(), LightData.MAX_STR_LEN);
            final List<UUID> list = entry.getValue();
            final int uCount = Math.min(list.size(), MAX_UUIDS_PER_TAG);
            buf.writeVarInt(uCount);
            for (int i = 0; i < uCount; i++) {
                buf.writeUUID(list.get(i));
            }
        }
    }

    public static S2CLightTagTargetsPacket decode(final FriendlyByteBuf buf) {
        final int rawTags = buf.readVarInt();
        final int tagCount = Math.max(0, Math.min(rawTags, MAX_TAGS));
        final Map<String, List<UUID>> map = new LinkedHashMap<>(tagCount);
        for (int i = 0; i < tagCount; i++) {
            final String tag = buf.readUtf(LightData.MAX_STR_LEN);
            final int rawU = buf.readVarInt();
            final int uCount = Math.max(0, Math.min(rawU, MAX_UUIDS_PER_TAG));
            final List<UUID> uuids = new ArrayList<>(uCount);
            for (int j = 0; j < uCount; j++) {
                uuids.add(buf.readUUID());
            }
            map.put(tag, uuids);
        }
        return new S2CLightTagTargetsPacket(map);
    }

    public static void handle(final S2CLightTagTargetsPacket msg, final Supplier<NetworkEvent.Context> ctx) {
        final NetworkEvent.Context context = ctx.get();
        context.enqueueWork(() -> DistExecutor.unsafeRunWhenOn(Dist.CLIENT,
                () -> () -> com.physmod.lights.client.ClientLightManager.onTagTargets(msg.targets)));
        context.setPacketHandled(true);
    }
}
