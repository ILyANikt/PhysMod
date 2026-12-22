package com.physmod.postfx.network;

import com.physmod.postfx.data.PostFxPresetSavedData;
import com.physmod.postfx.model.BuiltInPresets;
import com.physmod.postfx.model.PostFxPreset;
import com.physmod.postfx.play.PostFxServerEngine;
import com.physmod.util.EditorPermissions;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.network.NetworkEvent;
import org.jetbrains.annotations.Nullable;

import java.util.function.Supplier;

/**
 * C2S: Creative-only mutation of the server's PostFX preset library (UPSERT / DELETE / CLONE).
 */
public record C2SPresetEditPacket(
        int action,
        String targetId,
        String secondaryId,
        @Nullable PostFxPreset preset
) {
    public static final int ACTION_UPSERT = 0;
    public static final int ACTION_DELETE = 1;
    public static final int ACTION_CLONE = 2;

    public static C2SPresetEditPacket upsert(final PostFxPreset preset) {
        return new C2SPresetEditPacket(ACTION_UPSERT, preset.id(), "", preset);
    }

    public static C2SPresetEditPacket delete(final String presetId) {
        return new C2SPresetEditPacket(ACTION_DELETE, presetId, "", null);
    }

    public static C2SPresetEditPacket clonePreset(final String sourceId, final String destId) {
        return new C2SPresetEditPacket(ACTION_CLONE, sourceId, destId, null);
    }

    public static void encode(final C2SPresetEditPacket msg, final FriendlyByteBuf buf) {
        buf.writeVarInt(msg.action);
        buf.writeUtf(msg.targetId == null ? "" : msg.targetId, PostFxPreset.MAX_ID_LEN);
        buf.writeUtf(msg.secondaryId == null ? "" : msg.secondaryId, PostFxPreset.MAX_ID_LEN);
        buf.writeBoolean(msg.preset != null);
        if (msg.preset != null) {
            msg.preset.toBuf(buf);
        }
    }

    public static C2SPresetEditPacket decode(final FriendlyByteBuf buf) {
        final int action = buf.readVarInt();
        final String targetId = buf.readUtf(PostFxPreset.MAX_ID_LEN);
        final String secondaryId = buf.readUtf(PostFxPreset.MAX_ID_LEN);
        final PostFxPreset preset = buf.readBoolean() ? PostFxPreset.fromBuf(buf) : null;
        return new C2SPresetEditPacket(action, targetId, secondaryId, preset);
    }

    public static void handle(final C2SPresetEditPacket msg, final Supplier<NetworkEvent.Context> ctx) {
        final NetworkEvent.Context context = ctx.get();
        context.enqueueWork(() -> {
            final ServerPlayer sender = context.getSender();
            if (!EditorPermissions.canUseEditor(sender) || !sender.isAlive() || !sender.mayBuild()) {
                return;
            }
            if (!PostFxNetwork.tryEdit(sender)) {
                return;
            }
            final MinecraftServer server = sender.getServer();
            if (server == null) {
                return;
            }
            final PostFxPresetSavedData data = PostFxPresetSavedData.get(server);
            switch (msg.action) {
                case ACTION_UPSERT -> {
                    if (msg.preset != null) {
                        if (data.putPreset(msg.preset)) {
                            final PostFxPreset saved = data.getPreset(msg.preset.id());
                            if (saved != null) {
                                PostFxNetwork.broadcastPresetUpsert(saved);
                                PostFxServerEngine.invalidateAll();
                            }
                        } else {
                            PostFxNetwork.syncPresetLibrary(sender);
                        }
                    }
                }
                case ACTION_DELETE -> {
                    final String id = PostFxPreset.sanitizeId(msg.targetId);
                    if (!id.isEmpty() && data.deletePreset(id)) {
                        final PostFxPreset fallback = BuiltInPresets.get(id);
                        if (fallback != null) {
                            PostFxNetwork.broadcastPresetUpsert(fallback);
                        } else {
                            PostFxNetwork.broadcastPresetRemove(id);
                        }
                        PostFxServerEngine.invalidateAll();
                    }
                }
                case ACTION_CLONE -> {
                    final PostFxPreset cloned = data.clonePreset(msg.targetId, msg.secondaryId);
                    if (cloned != null) {
                        PostFxNetwork.broadcastPresetUpsert(cloned);
                    }
                }
                default -> {
                    // ignore unknown action
                }
            }
        });
        context.setPacketHandled(true);
    }
}
