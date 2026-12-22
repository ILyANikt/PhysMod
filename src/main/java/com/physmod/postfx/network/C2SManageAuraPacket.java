package com.physmod.postfx.network;

import com.physmod.postfx.data.PostFxPresetSavedData;
import com.physmod.postfx.model.BuiltInPresets;
import com.physmod.postfx.model.PostFxPreset;
import com.physmod.postfx.play.PostFxAuraSavedData;
import com.physmod.postfx.play.PostFxServerEngine;
import com.physmod.util.EditorPermissions;
import net.minecraft.ChatFormatting;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/**
 * C2S: Creative-only packet for creating, updating, or removing an entity/player/tag/team
 * Proximity PostFX Aura directly from {@code /fmfx} ({@code PostFxEditorScreen} Apply tab)
 * without typing commands.
 *
 * <p>Dedicated-server safe (zero client imports).</p>
 */
public record C2SManageAuraPacket(
        int action,
        String auraId,
        String targetExpr,
        String presetId,
        float radius,
        float edgeFeather,
        int fadeInTicks,
        int fadeOutTicks,
        float strength,
        boolean affectSelf
) {
    public static final int ACTION_UPSERT = 0;
    public static final int ACTION_REMOVE = 1;

    public static final int MAX_AURA_ID_LEN = PostFxAuraSavedData.MAX_ID_LEN;
    public static final int MAX_TARGET_LEN = PostFxAuraSavedData.MAX_TARGET_LEN;
    public static final int MAX_PRESET_ID_LEN = PostFxAuraSavedData.MAX_PRESET_ID_LEN;

    public static C2SManageAuraPacket upsert(final String auraId,
                                             final String targetExpr,
                                             final String presetId,
                                             final float radius,
                                             final float edgeFeather,
                                             final int fadeInTicks,
                                             final int fadeOutTicks,
                                             final float strength,
                                             final boolean affectSelf) {
        return new C2SManageAuraPacket(
                ACTION_UPSERT,
                auraId,
                targetExpr,
                presetId,
                radius,
                edgeFeather,
                fadeInTicks,
                fadeOutTicks,
                strength,
                affectSelf
        );
    }

    public static C2SManageAuraPacket remove(final String auraId) {
        return new C2SManageAuraPacket(
                ACTION_REMOVE,
                auraId,
                "",
                "",
                PostFxAuraSavedData.DEFAULT_RADIUS,
                0.0f,
                PostFxAuraSavedData.DEFAULT_FADE_IN_TICKS,
                PostFxAuraSavedData.DEFAULT_FADE_OUT_TICKS,
                1.0f,
                false
        );
    }

    public static void encode(final C2SManageAuraPacket msg, final FriendlyByteBuf buf) {
        buf.writeVarInt(msg.action);
        buf.writeUtf(truncate(msg.auraId, MAX_AURA_ID_LEN), MAX_AURA_ID_LEN);
        buf.writeUtf(truncate(msg.targetExpr, MAX_TARGET_LEN), MAX_TARGET_LEN);
        buf.writeUtf(truncate(msg.presetId, MAX_PRESET_ID_LEN), MAX_PRESET_ID_LEN);
        buf.writeFloat(Float.isFinite(msg.radius) ? msg.radius : PostFxAuraSavedData.DEFAULT_RADIUS);
        buf.writeFloat(Float.isFinite(msg.edgeFeather) ? msg.edgeFeather : 0.0f);
        buf.writeVarInt(msg.fadeInTicks);
        buf.writeVarInt(msg.fadeOutTicks);
        buf.writeFloat(Float.isFinite(msg.strength) ? msg.strength : 1.0f);
        buf.writeBoolean(msg.affectSelf);
    }

    public static C2SManageAuraPacket decode(final FriendlyByteBuf buf) {
        final int action = buf.readVarInt();
        final String auraId = buf.readUtf(MAX_AURA_ID_LEN);
        final String targetExpr = buf.readUtf(MAX_TARGET_LEN);
        final String presetId = buf.readUtf(MAX_PRESET_ID_LEN);
        final float rawRadius = buf.readFloat();
        final float radius = Float.isFinite(rawRadius)
                ? clampFloat(rawRadius, PostFxAuraSavedData.MIN_RADIUS, PostFxAuraSavedData.MAX_RADIUS)
                : PostFxAuraSavedData.DEFAULT_RADIUS;
        final float rawFeather = buf.readFloat();
        final float edgeFeather = Float.isFinite(rawFeather)
                ? clampFloat(rawFeather, PostFxAuraSavedData.MIN_FEATHER, PostFxAuraSavedData.MAX_FEATHER)
                : 0.0f;
        final int fadeInTicks = clampInt(buf.readVarInt(),
                PostFxAuraSavedData.MIN_FADE_TICKS, PostFxAuraSavedData.MAX_FADE_TICKS);
        final int fadeOutTicks = clampInt(buf.readVarInt(),
                PostFxAuraSavedData.MIN_FADE_TICKS, PostFxAuraSavedData.MAX_FADE_TICKS);
        final float rawStrength = buf.readFloat();
        final float strength = Float.isFinite(rawStrength)
                ? clampFloat(rawStrength, 0.0f, 1.0f)
                : 1.0f;
        final boolean affectSelf = buf.readBoolean();
        return new C2SManageAuraPacket(
                action, auraId, targetExpr, presetId,
                radius, edgeFeather, fadeInTicks, fadeOutTicks, strength, affectSelf
        );
    }

    public static void handle(final C2SManageAuraPacket msg, final Supplier<NetworkEvent.Context> ctx) {
        final NetworkEvent.Context context = ctx.get();
        if (!context.getDirection().getReceptionSide().isServer()) {
            context.setPacketHandled(true);
            return;
        }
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
            final ServerLevel level = sender.serverLevel();

            final String cleanAuraId = PostFxAuraSavedData.sanitizeId(msg.auraId);
            if (cleanAuraId.isEmpty()) {
                sender.sendSystemMessage(Component.translatable(
                        "msg.frontmine.postfx.gui_aura.invalid_id",
                        msg.auraId == null ? "" : msg.auraId)
                        .withStyle(ChatFormatting.RED));
                return;
            }

            switch (msg.action) {
                case ACTION_UPSERT -> {
                    if (!Float.isFinite(msg.radius)
                            || !Float.isFinite(msg.edgeFeather)
                            || !Float.isFinite(msg.strength)) {
                        return;
                    }
                    String rawTarget = msg.targetExpr == null ? "" : msg.targetExpr.trim();
                    if ("@s".equalsIgnoreCase(rawTarget)) {
                        final String selfName = sender.getGameProfile().getName();
                        rawTarget = selfName == null ? "" : selfName;
                    }
                    final String cleanTarget = PostFxAuraSavedData.sanitizeTargetExpr(rawTarget);
                    if (cleanTarget.isEmpty()) {
                        sender.sendSystemMessage(Component.translatable(
                                "msg.frontmine.postfx.gui_aura.invalid_target",
                                msg.targetExpr == null ? "" : msg.targetExpr)
                                .withStyle(ChatFormatting.RED));
                        return;
                    }

                    final String cleanPresetId = PostFxPreset.sanitizeId(msg.presetId);
                    final PostFxPresetSavedData presetData = PostFxPresetSavedData.get(server);
                    PostFxPreset preset = cleanPresetId.isEmpty() ? null : presetData.getPreset(cleanPresetId);
                    if (preset == null && !cleanPresetId.isEmpty()) {
                        preset = BuiltInPresets.get(cleanPresetId);
                    }
                    if (preset == null) {
                        sender.sendSystemMessage(Component.translatable(
                                "msg.frontmine.postfx.gui_aura.unknown_preset",
                                cleanPresetId.isEmpty() ? (msg.presetId == null ? "" : msg.presetId) : cleanPresetId)
                                .withStyle(ChatFormatting.RED));
                        return;
                    }

                    final float cleanRadius = clampFloat(msg.radius,
                            PostFxAuraSavedData.MIN_RADIUS, PostFxAuraSavedData.MAX_RADIUS);
                    final float cleanFeather = clampFloat(msg.edgeFeather,
                            PostFxAuraSavedData.MIN_FEATHER, PostFxAuraSavedData.MAX_FEATHER);
                    final int cleanFadeIn = clampInt(msg.fadeInTicks,
                            PostFxAuraSavedData.MIN_FADE_TICKS, PostFxAuraSavedData.MAX_FADE_TICKS);
                    final int cleanFadeOut = clampInt(msg.fadeOutTicks,
                            PostFxAuraSavedData.MIN_FADE_TICKS, PostFxAuraSavedData.MAX_FADE_TICKS);
                    final float cleanStrength = clampFloat(msg.strength, 0.0f, 1.0f);

                    // Preserve any existing atmosphere binding or custom priority when editing an existing aura.
                    final PostFxAuraSavedData.AuraEntry existing = PostFxAuraSavedData.get(level, cleanAuraId);
                    final String preservedAtmo = existing != null ? existing.atmospherePresetId() : "";
                    final int priority = existing != null
                            ? existing.priority()
                            : PostFxAuraSavedData.DEFAULT_PRIORITY;

                    final PostFxAuraSavedData.AuraEntry entry = new PostFxAuraSavedData.AuraEntry(
                            cleanAuraId,
                            cleanTarget,
                            preset.id(),
                            preservedAtmo,
                            cleanRadius,
                            cleanFeather,
                            cleanFadeIn,
                            cleanFadeOut,
                            cleanStrength,
                            priority,
                            msg.affectSelf,
                            true
                    );
                    if (!PostFxAuraSavedData.upsert(level, entry)) {
                        sender.sendSystemMessage(Component.translatable(
                                "msg.frontmine.postfx.gui_aura.cap_reached",
                                PostFxAuraSavedData.MAX_AURAS)
                                .withStyle(ChatFormatting.RED));
                        return;
                    }
                    PostFxServerEngine.invalidateAll();
                    sender.sendSystemMessage(Component.translatable(
                            "msg.frontmine.postfx.gui_aura.saved",
                            entry.id(), entry.presetId(), entry.targetExpr(), (int) Math.round(entry.radius()))
                            .withStyle(ChatFormatting.GREEN));
                }
                case ACTION_REMOVE -> {
                    if (PostFxAuraSavedData.remove(level, cleanAuraId)) {
                        PostFxServerEngine.invalidateAll();
                        sender.sendSystemMessage(Component.translatable(
                                "msg.frontmine.postfx.gui_aura.removed",
                                cleanAuraId)
                                .withStyle(ChatFormatting.YELLOW));
                    } else {
                        sender.sendSystemMessage(Component.translatable(
                                "msg.frontmine.postfx.gui_aura.not_found",
                                cleanAuraId)
                                .withStyle(ChatFormatting.RED));
                    }
                }
                default -> {
                    // ignore unknown action
                }
            }
        });
        context.setPacketHandled(true);
    }

    private static float clampFloat(final float v, final float lo, final float hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static int clampInt(final int v, final int lo, final int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static String truncate(final String s, final int maxLen) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        return s.length() <= maxLen ? s : s.substring(0, maxLen);
    }
}
