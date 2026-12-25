package com.physmod.mapgen.network;

import com.physmod.config.PhysModServerConfig;
import com.physmod.mapgen.command.MapgenCommands;
import com.physmod.mapgen.data.MapgenSavedData;
import com.physmod.mapgen.model.MapTemplate;
import com.physmod.mapgen.model.SocketRule;
import com.physmod.mapgen.model.SocketTagSelector;
import com.physmod.util.EditorPermissions;
import io.netty.handler.codec.DecoderException;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/**
 * C2S: socket rule and {@code banSameTemplate} mutation from the generation GUI's Sockets tab
 * (mapgen 13.9, protocol {@code "7"}). Server-authoritative: Creative-gated, per-action
 * rate-limited, validated via {@link MapgenCommands#runSocketRuleForGui}, followed by a full
 * {@link MapgenNetwork#sendGeneration(ServerPlayer)} refresh.
 */
public record C2SMapgenSocketRulePacket(
        int action,
        String mapId,
        String ruleId,
        String source,
        String target,
        boolean deny,
        boolean directed,
        String scope,
        String fromZone,
        String toZone,
        boolean banSameTemplate
) {
    /** Add (or upsert by id when non-empty) a socket rule; empty {@code ruleId} auto-generates an id. */
    public static final int ACTION_UPSERT = 0;
    /** Remove a socket rule by {@code ruleId}. */
    public static final int ACTION_REMOVE = 1;
    /** Clear all socket rules on the map. */
    public static final int ACTION_CLEAR = 2;
    /** Set per-map {@code banSameTemplate} flag. */
    public static final int ACTION_SET_BAN_SAME = 3;

    public static void encode(final C2SMapgenSocketRulePacket msg, final FriendlyByteBuf buf) {
        buf.writeByte(msg.action);
        buf.writeUtf(msg.mapId == null ? "" : msg.mapId, MapTemplate.MAX_ID_LEN);
        buf.writeUtf(msg.ruleId == null ? "" : msg.ruleId, SocketRule.MAX_ID_LEN);
        buf.writeUtf(msg.source == null ? "any" : msg.source, SocketTagSelector.MAX_TEXT_LEN);
        buf.writeUtf(msg.target == null ? "any" : msg.target, SocketTagSelector.MAX_TEXT_LEN);
        buf.writeBoolean(msg.deny);
        buf.writeBoolean(msg.directed);
        buf.writeUtf(msg.scope == null ? "map" : msg.scope, 8);
        buf.writeUtf(msg.fromZone == null ? "" : msg.fromZone, MapTemplate.MAX_ID_LEN);
        buf.writeUtf(msg.toZone == null ? "" : msg.toZone, MapTemplate.MAX_ID_LEN);
        buf.writeBoolean(msg.banSameTemplate);
    }

    public static C2SMapgenSocketRulePacket decode(final FriendlyByteBuf buf) {
        final int action = buf.readByte();
        if (action < ACTION_UPSERT || action > ACTION_SET_BAN_SAME) {
            throw new DecoderException("Invalid C2SMapgenSocketRulePacket action: " + action);
        }
        final String mapId = buf.readUtf(MapTemplate.MAX_ID_LEN);
        final String ruleId = buf.readUtf(SocketRule.MAX_ID_LEN);
        final String source = buf.readUtf(SocketTagSelector.MAX_TEXT_LEN);
        final String target = buf.readUtf(SocketTagSelector.MAX_TEXT_LEN);
        final boolean deny = buf.readBoolean();
        final boolean directed = buf.readBoolean();
        final String scope = buf.readUtf(8);
        if (!"map".equals(scope) && !"local".equals(scope) && !"gate".equals(scope)) {
            throw new DecoderException("Invalid C2SMapgenSocketRulePacket scope: " + scope);
        }
        final String fromZone = buf.readUtf(MapTemplate.MAX_ID_LEN);
        final String toZone = buf.readUtf(MapTemplate.MAX_ID_LEN);
        final boolean banSameTemplate = buf.readBoolean();
        return new C2SMapgenSocketRulePacket(action, mapId, ruleId, source, target,
                deny, directed, scope, fromZone, toZone, banSameTemplate);
    }

    public static void handle(final C2SMapgenSocketRulePacket msg, final Supplier<NetworkEvent.Context> ctx) {
        final NetworkEvent.Context context = ctx.get();
        context.enqueueWork(() -> {
            final ServerPlayer player = context.getSender();
            if (player == null) {
                return;
            }
            if (!EditorPermissions.canUseEditor(player)) {
                // 13.9f audit LOW: existing key (the old "command.frontmine.mapgen.no_permission" never existed in lang).
                player.displayClientMessage(
                        Component.translatable("command.frontmine.mapgen.library.creative_only"), true);
                return;
            }
            if (!MapgenNetwork.tryUse(player, "genSocketRule" + msg.action, 10)) {
                return;
            }
            if (!PhysModServerConfig.isMapgenEnabled()) {
                player.displayClientMessage(Component.translatable("command.frontmine.mapgen.disabled"), true);
                return;
            }
            final MapgenSavedData data = MapgenSavedData.get(player.serverLevel());
            final String resolvedMapId = msg.mapId == null || msg.mapId.isBlank()
                    ? data.activeMapId()
                    : MapTemplate.sanitizeId(msg.mapId);
            if (!data.mapIds().contains(resolvedMapId)) {
                player.displayClientMessage(
                        Component.translatable("command.frontmine.mapgen.rule.map_not_found", resolvedMapId), true);
                return;
            }
            MapgenCommands.runSocketRuleForGui(player, msg.action, resolvedMapId, msg.ruleId,
                    msg.source, msg.target, msg.deny, msg.directed, msg.scope,
                    msg.fromZone, msg.toZone, msg.banSameTemplate);
            MapgenNetwork.sendGeneration(player);
        });
        context.setPacketHandled(true);
    }
}
