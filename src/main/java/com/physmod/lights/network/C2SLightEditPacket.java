package com.physmod.lights.network;

import com.physmod.lights.data.LightSavedData;
import com.physmod.lights.model.LightData;
import com.physmod.util.EditorPermissions;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.network.NetworkEvent;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.function.Supplier;

/**
 * C2S: Creative-only live mutation packet for decorative lights (used by the docked Light Editor,
 * in-world 3D Gizmo, and History Undo/Restore). Strictly requires
 * {@link EditorPermissions#canUseEditor(net.minecraft.world.entity.player.Player)} (Creative mode).
 */
public record C2SLightEditPacket(byte action, @Nullable LightData light, String targetId, String secondaryId) {

    public static final byte ACTION_UPSERT = 0;
    public static final byte ACTION_REMOVE = 1;
    public static final byte ACTION_REMOVE_GROUP = 2;
    public static final byte ACTION_RENAME = 3;
    public static final byte ACTION_SET_ENABLED = 4;
    public static final byte ACTION_SET_GROUP_ENABLED = 5;
    /** W2: single-packet bulk toggle (avoids per-light cooldown drops). secondaryId = "true"/"false". */
    public static final byte ACTION_SET_ALL_ENABLED = 6;
    /** W2/S8: single-packet paste of a whole `{(...)}` envelope. secondaryId = paste text. */
    public static final byte ACTION_PASTE = 7;

    /** Convenience 3-arg constructor for backward-compatible call sites. */
    public C2SLightEditPacket(final byte action, @Nullable final LightData light, final String targetId) {
        this(action, light, targetId, "");
    }

    public static void encode(final C2SLightEditPacket msg, final FriendlyByteBuf buf) {
        buf.writeByte(msg.action);
        buf.writeBoolean(msg.light != null);
        if (msg.light != null) {
            msg.light.toBuf(buf);
        }
        buf.writeUtf(msg.targetId == null ? "" : msg.targetId, LightData.MAX_ID_LEN);
        final int maxSec = msg.action == ACTION_PASTE ? 32000 : LightData.MAX_ID_LEN;
        buf.writeUtf(msg.secondaryId == null ? "" : msg.secondaryId, maxSec);
    }

    public static C2SLightEditPacket decode(final FriendlyByteBuf buf) {
        final byte action = buf.readByte();
        final LightData light = buf.readBoolean() ? LightData.fromBuf(buf) : null;
        final String targetId = buf.readUtf(LightData.MAX_ID_LEN);
        final int maxSec = action == ACTION_PASTE ? 32000 : LightData.MAX_ID_LEN;
        final String secondaryId = buf.readUtf(maxSec);
        return new C2SLightEditPacket(action, light, targetId, secondaryId);
    }

    public static void handle(final C2SLightEditPacket msg, final Supplier<NetworkEvent.Context> ctx) {
        final NetworkEvent.Context context = ctx.get();
        context.enqueueWork(() -> {
            final ServerPlayer sender = context.getSender();
            if (!EditorPermissions.canUseEditor(sender) || !LightNetwork.tryEdit(sender)) {
                return;
            }
            final ServerLevel level = sender.serverLevel();
            final LightSavedData data = LightSavedData.get(level);
            switch (msg.action) {
                case ACTION_UPSERT -> {
                    if (msg.light == null) {
                        return;
                    }
                    final LightData withDim = msg.light.toBuilder()
                            .dimension(level.dimension().location().toString())
                            .build();
                    if (data.upsert(withDim)) {
                        LightNetwork.sendToDimension(level, new S2CLightUpsertPacket(withDim));
                    } else {
                        // W2: cap reached — resync the optimistic client instead of silent desync.
                        LightNetwork.syncPlayer(sender);
                    }
                }
                case ACTION_REMOVE -> {
                    if (msg.targetId == null || msg.targetId.isBlank()) {
                        return;
                    }
                    final LightData removed = data.remove(msg.targetId);
                    if (removed != null) {
                        LightNetwork.sendToDimension(level, new S2CLightRemovePacket(removed.id()));
                    }
                }
                case ACTION_REMOVE_GROUP -> {
                    if (msg.targetId == null || msg.targetId.isBlank()) {
                        return;
                    }
                    final List<String> removedIds = data.removeGroup(msg.targetId);
                    for (final String id : removedIds) {
                        LightNetwork.sendToDimension(level, new S2CLightRemovePacket(id));
                    }
                }
                case ACTION_RENAME -> {
                    if (msg.targetId == null || msg.targetId.isBlank()
                            || msg.secondaryId == null || msg.secondaryId.isBlank()) {
                        return;
                    }
                    final String oldClean = LightData.sanitizeId(msg.targetId);
                    final LightData renamed = data.rename(oldClean, msg.secondaryId);
                    if (renamed != null && !renamed.id().equals(oldClean)) {
                        LightNetwork.sendToDimension(level, new S2CLightRemovePacket(oldClean));
                        LightNetwork.sendToDimension(level, new S2CLightUpsertPacket(renamed));
                    }
                }
                case ACTION_SET_ENABLED -> {
                    if (msg.targetId == null || msg.targetId.isBlank()) {
                        return;
                    }
                    final boolean enabled = "true".equalsIgnoreCase(msg.secondaryId) || "1".equals(msg.secondaryId);
                    final LightData updated = data.setEnabled(msg.targetId, enabled);
                    if (updated != null) {
                        LightNetwork.sendToDimension(level, new S2CLightUpsertPacket(updated));
                    }
                }
                case ACTION_SET_GROUP_ENABLED -> {
                    if (msg.targetId == null || msg.targetId.isBlank()) {
                        return;
                    }
                    final boolean enabled = "true".equalsIgnoreCase(msg.secondaryId) || "1".equals(msg.secondaryId);
                    final List<LightData> updated = data.setGroupEnabled(msg.targetId, enabled);
                    for (final LightData l : updated) {
                        LightNetwork.sendToDimension(level, new S2CLightUpsertPacket(l));
                    }
                }
                case ACTION_SET_ALL_ENABLED -> {
                    final boolean enabled = "true".equalsIgnoreCase(msg.secondaryId) || "1".equals(msg.secondaryId);
                    final List<LightData> snapshot = new java.util.ArrayList<>(data.all());
                    for (final LightData l : snapshot) {
                        if (l.enabled() != enabled) {
                            final LightData next = data.setEnabled(l.id(), enabled);
                            if (next != null) {
                                LightNetwork.sendToDimension(level, new S2CLightUpsertPacket(next));
                            }
                        }
                    }
                }
                case ACTION_PASTE -> {
                    if (msg.secondaryId == null || msg.secondaryId.isBlank()) {
                        return;
                    }
                    final List<LightData> parsed = com.physmod.lights.model.LightPasteParser.parse(
                            msg.secondaryId, level.dimension().location().toString());
                    for (final LightData l : parsed) {
                        if (data.upsert(l)) {
                            LightNetwork.sendToDimension(level, new S2CLightUpsertPacket(l));
                        }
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
