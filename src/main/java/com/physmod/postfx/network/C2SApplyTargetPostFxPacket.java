package com.physmod.postfx.network;

import com.physmod.postfx.data.PostFxPresetSavedData;
import com.physmod.postfx.model.BuiltInPresets;
import com.physmod.postfx.model.PlayerEffectLayer;
import com.physmod.postfx.model.PostFxPreset;
import com.physmod.postfx.play.PostFxServerEngine;
import com.physmod.util.EditorPermissions;
import net.minecraft.ChatFormatting;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.scores.Team;
import net.minecraftforge.common.util.FakePlayer;
import net.minecraftforge.network.NetworkEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * C2S: Creative-only standalone targeted PostFX apply/clear packet sent from the Apply tab
 * inside {@code /fmfx} ({@code PostFxEditorScreen}) without requiring a Visual Field block or
 * typing chat commands.
 */
public record C2SApplyTargetPostFxPacket(
        int action,
        String targetExpr,
        String layerId,
        String presetId,
        int durationTicks,
        int fadeInTicks,
        int fadeOutTicks,
        float strength
) {
    public static final int ACTION_APPLY_PRESET = 0;
    public static final int ACTION_CLEAR_LAYER = 1;
    public static final int ACTION_CLEAR_ALL = 2;

    public static final int MAX_TARGET_LEN = 64;

    public static C2SApplyTargetPostFxPacket applyPreset(final String targetExpr,
                                                         final String layerId,
                                                         final String presetId,
                                                         final int durationTicks,
                                                         final int fadeInTicks,
                                                         final int fadeOutTicks,
                                                         final float strength) {
        return new C2SApplyTargetPostFxPacket(
                ACTION_APPLY_PRESET, targetExpr, layerId, presetId,
                durationTicks, fadeInTicks, fadeOutTicks, strength
        );
    }

    public static C2SApplyTargetPostFxPacket clearLayer(final String targetExpr,
                                                        final String layerId,
                                                        final int fadeOutTicks) {
        return new C2SApplyTargetPostFxPacket(
                ACTION_CLEAR_LAYER, targetExpr, layerId, "",
                -1, 0, fadeOutTicks, 1.0f
        );
    }

    public static C2SApplyTargetPostFxPacket clearAll(final String targetExpr, final int fadeOutTicks) {
        return new C2SApplyTargetPostFxPacket(
                ACTION_CLEAR_ALL, targetExpr, "", "",
                -1, 0, fadeOutTicks, 1.0f
        );
    }

    public static void encode(final C2SApplyTargetPostFxPacket msg, final FriendlyByteBuf buf) {
        buf.writeVarInt(msg.action);
        buf.writeUtf(truncate(msg.targetExpr, MAX_TARGET_LEN), MAX_TARGET_LEN);
        buf.writeUtf(truncate(msg.layerId, PlayerEffectLayer.MAX_LAYER_ID_LEN), PlayerEffectLayer.MAX_LAYER_ID_LEN);
        buf.writeUtf(truncate(msg.presetId, PostFxPreset.MAX_ID_LEN), PostFxPreset.MAX_ID_LEN);
        buf.writeVarInt(msg.durationTicks);
        buf.writeVarInt(msg.fadeInTicks);
        buf.writeVarInt(msg.fadeOutTicks);
        buf.writeFloat(Float.isFinite(msg.strength) ? msg.strength : 1.0f);
    }

    public static C2SApplyTargetPostFxPacket decode(final FriendlyByteBuf buf) {
        final int action = buf.readVarInt();
        final String targetExpr = buf.readUtf(MAX_TARGET_LEN);
        final String layerId = buf.readUtf(PlayerEffectLayer.MAX_LAYER_ID_LEN);
        final String presetId = buf.readUtf(PostFxPreset.MAX_ID_LEN);
        final int rawDuration = buf.readVarInt();
        final int durationTicks = rawDuration < 0
                ? -1
                : Math.max(1, Math.min(PlayerEffectLayer.MAX_DURATION_TICKS, rawDuration));
        final int fadeInTicks = Math.max(0, Math.min(PlayerEffectLayer.MAX_FADE_TICKS, buf.readVarInt()));
        final int fadeOutTicks = Math.max(0, Math.min(PlayerEffectLayer.MAX_FADE_TICKS, buf.readVarInt()));
        final float rawStrength = buf.readFloat();
        final float strength = Float.isFinite(rawStrength)
                ? Math.max(0.0f, Math.min(1.0f, rawStrength))
                : 1.0f;
        return new C2SApplyTargetPostFxPacket(
                action, targetExpr, layerId, presetId,
                durationTicks, fadeInTicks, fadeOutTicks, strength
        );
    }

    public static void handle(final C2SApplyTargetPostFxPacket msg, final Supplier<NetworkEvent.Context> ctx) {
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

            final String expr = msg.targetExpr == null ? "" : msg.targetExpr.trim();
            final List<ServerPlayer> targets = resolveTargets(server, sender, expr);
            if (targets.isEmpty()) {
                sender.sendSystemMessage(Component.translatable(
                        "msg.frontmine.postfx.gui_apply.no_targets", expr)
                        .withStyle(ChatFormatting.RED));
                return;
            }

            switch (msg.action) {
                case ACTION_APPLY_PRESET -> {
                    final String cleanPresetId = PostFxPreset.sanitizeId(msg.presetId);
                    final PostFxPresetSavedData data = PostFxPresetSavedData.get(server);
                    PostFxPreset preset = cleanPresetId.isEmpty() ? null : data.getPreset(cleanPresetId);
                    if (preset == null && !cleanPresetId.isEmpty()) {
                        preset = BuiltInPresets.get(cleanPresetId);
                    }
                    if (preset == null) {
                        sender.sendSystemMessage(Component.translatable(
                                "msg.frontmine.postfx.gui_apply.unknown_preset",
                                cleanPresetId.isEmpty() ? msg.presetId : cleanPresetId)
                                .withStyle(ChatFormatting.RED));
                        return;
                    }
                    String cleanLayer = PostFxPreset.sanitizeId(msg.layerId);
                    if (cleanLayer.isEmpty()) {
                        cleanLayer = "gui_vfx";
                    }
                    final int cleanDur = msg.durationTicks < 0
                            ? -1
                            : Math.max(1, Math.min(PlayerEffectLayer.MAX_DURATION_TICKS, msg.durationTicks));
                    final int cleanIn = Math.max(0, Math.min(PlayerEffectLayer.MAX_FADE_TICKS, msg.fadeInTicks));
                    final int cleanOut = Math.max(0, Math.min(PlayerEffectLayer.MAX_FADE_TICKS, msg.fadeOutTicks));
                    final float cleanStr = Float.isFinite(msg.strength)
                            ? Math.max(0.0f, Math.min(1.0f, msg.strength))
                            : 1.0f;

                    int applied = 0;
                    for (final ServerPlayer target : targets) {
                        final long now = target.serverLevel().getGameTime();
                        final PlayerEffectLayer layer = new PlayerEffectLayer(
                                cleanLayer, preset, 0, cleanStr, cleanDur, cleanIn, cleanOut, now
                        ).sanitized();
                        if (PostFxServerEngine.applyLayer(target, layer)) {
                            applied++;
                        }
                    }
                    sender.sendSystemMessage(Component.translatable(
                            "msg.frontmine.postfx.gui_apply.applied",
                            preset.id(), cleanLayer, applied)
                            .withStyle(ChatFormatting.GREEN));
                }
                case ACTION_CLEAR_LAYER -> {
                    String cleanLayer = PostFxPreset.sanitizeId(msg.layerId);
                    if (cleanLayer.isEmpty()) {
                        cleanLayer = "gui_vfx";
                    }
                    final int cleanOut = Math.max(0, Math.min(PlayerEffectLayer.MAX_FADE_TICKS, msg.fadeOutTicks));
                    int totalCleared = 0;
                    for (final ServerPlayer target : targets) {
                        totalCleared += PostFxServerEngine.clearLayer(target, cleanLayer, cleanOut);
                    }
                    sender.sendSystemMessage(Component.translatable(
                            "msg.frontmine.postfx.gui_apply.cleared_layer",
                            cleanLayer, totalCleared, targets.size())
                            .withStyle(ChatFormatting.YELLOW));
                }
                case ACTION_CLEAR_ALL -> {
                    final int cleanOut = Math.max(0, Math.min(PlayerEffectLayer.MAX_FADE_TICKS, msg.fadeOutTicks));
                    int totalCleared = 0;
                    for (final ServerPlayer target : targets) {
                        totalCleared += PostFxServerEngine.clearLayer(target, null, cleanOut);
                    }
                    sender.sendSystemMessage(Component.translatable(
                            "msg.frontmine.postfx.gui_apply.cleared_all",
                            totalCleared, targets.size())
                            .withStyle(ChatFormatting.YELLOW));
                }
                default -> {
                    // ignore unknown action
                }
            }
        });
        context.setPacketHandled(true);
    }

    private static List<ServerPlayer> resolveTargets(final MinecraftServer server,
                                                     final ServerPlayer sender,
                                                     final String expr) {
        if (expr.isEmpty()) {
            return List.of();
        }
        if ("@s".equalsIgnoreCase(expr)) {
            return (sender instanceof FakePlayer) ? List.of() : List.of(sender);
        }
        final List<ServerPlayer> allPlayers = server.getPlayerList().getPlayers();
        final List<ServerPlayer> matched = new ArrayList<>();
        if ("@a".equalsIgnoreCase(expr)) {
            for (final ServerPlayer sp : allPlayers) {
                if (!(sp instanceof FakePlayer)) {
                    matched.add(sp);
                }
            }
            return matched;
        }
        if (expr.length() > 4 && expr.regionMatches(true, 0, "tag:", 0, 4)) {
            final String tag = expr.substring(4).trim();
            if (tag.isEmpty()) {
                return List.of();
            }
            for (final ServerPlayer sp : allPlayers) {
                if (!(sp instanceof FakePlayer) && sp.getTags().contains(tag)) {
                    matched.add(sp);
                }
            }
            return matched;
        }
        if (expr.length() > 5 && expr.regionMatches(true, 0, "team:", 0, 5)) {
            final String teamName = expr.substring(5).trim();
            if (teamName.isEmpty()) {
                return List.of();
            }
            for (final ServerPlayer sp : allPlayers) {
                if (sp instanceof FakePlayer) {
                    continue;
                }
                final Team team = sp.getTeam();
                if (team != null && team.getName().equalsIgnoreCase(teamName)) {
                    matched.add(sp);
                }
            }
            return matched;
        }
        if (expr.length() > 5 && expr.regionMatches(true, 0, "uuid:", 0, 5)) {
            final String uuidStr = expr.substring(5).trim();
            if (uuidStr.isEmpty()) {
                return List.of();
            }
            for (final ServerPlayer sp : allPlayers) {
                if (!(sp instanceof FakePlayer) && sp.getStringUUID().equalsIgnoreCase(uuidStr)) {
                    matched.add(sp);
                }
            }
            return matched;
        }
        for (final ServerPlayer sp : allPlayers) {
            if (sp instanceof FakePlayer) {
                continue;
            }
            final String name = sp.getGameProfile().getName();
            if ((name != null && name.equalsIgnoreCase(expr))
                    || sp.getStringUUID().equalsIgnoreCase(expr)) {
                matched.add(sp);
            }
        }
        return matched;
    }

    private static String truncate(final String s, final int maxLen) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        return s.length() <= maxLen ? s : s.substring(0, maxLen);
    }
}
