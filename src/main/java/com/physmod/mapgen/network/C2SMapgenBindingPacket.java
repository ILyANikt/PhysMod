package com.physmod.mapgen.network;

import com.physmod.mapgen.data.TemplateLibrary;
import com.physmod.mapgen.model.MapTemplate;
import com.physmod.mapgen.transfer.TransferBinding;
import com.physmod.util.EditorPermissions;
import io.netty.handler.codec.DecoderException;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/**
 * C2S: module-binding GUI action (13.5 PART L1). {@link #ACTION_OPEN} requests the per-kind binding
 * snapshot of a library template (opens/refreshes {@code MapgenBindingScreen}); {@link #ACTION_TOGGLE}
 * flips one kind's transfer enable flag, persisted into {@code MapTemplate.transferTag()} via
 * {@link TransferBinding#setEnabled} + {@link TemplateLibrary#saveTemplate}, then answers with a
 * fresh snapshot so the GUI reconciles to server truth.
 *
 * <p>Validated server-side: strictly Creative ({@link EditorPermissions#canUseEditor}), per-action
 * cooldown buckets, template existence, and a known-kind whitelist — the client never supplies
 * counts or coordinates, only the template id + kind + desired flag.
 */
public record C2SMapgenBindingPacket(int action, String templateId, String kind, boolean enabled) {

    public static final int ACTION_OPEN = 0;
    public static final int ACTION_TOGGLE = 1;

    private static final long OPEN_COOLDOWN_TICKS = 5L;
    private static final long TOGGLE_COOLDOWN_TICKS = 5L;
    private static final int MAX_KIND_LEN = 16;

    public static void encode(final C2SMapgenBindingPacket msg, final FriendlyByteBuf buf) {
        buf.writeByte(msg.action);
        buf.writeUtf(msg.templateId == null ? "" : msg.templateId, MapTemplate.MAX_ID_LEN);
        buf.writeUtf(msg.kind == null ? "" : msg.kind, MAX_KIND_LEN);
        buf.writeBoolean(msg.enabled);
    }

    public static C2SMapgenBindingPacket decode(final FriendlyByteBuf buf) {
        final int action = buf.readByte();
        if (action < ACTION_OPEN || action > ACTION_TOGGLE) {
            throw new DecoderException("Mapgen binding action out of range: " + action);
        }
        final String templateId = buf.readUtf(MapTemplate.MAX_ID_LEN);
        final String kind = buf.readUtf(MAX_KIND_LEN);
        final boolean enabled = buf.readBoolean();
        return new C2SMapgenBindingPacket(action, templateId, kind, enabled);
    }

    public static void handle(final C2SMapgenBindingPacket msg, final Supplier<NetworkEvent.Context> ctx) {
        final NetworkEvent.Context context = ctx.get();
        context.enqueueWork(() -> {
            final ServerPlayer sender = context.getSender();
            if (!EditorPermissions.canUseEditor(sender)) {
                return;
            }
            final ServerLevel level = sender.serverLevel();
            final TemplateLibrary lib = TemplateLibrary.get(level.getServer());
            final String id = MapTemplate.sanitizeId(msg.templateId);
            final MapTemplate tpl = lib.loadTemplate(id);
            if (tpl == null) {
                sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.template.not_found", id), false);
                return;
            }
            switch (msg.action) {
                case ACTION_OPEN -> {
                    if (MapgenNetwork.tryUse(sender, "bind_open", OPEN_COOLDOWN_TICKS)) {
                        MapgenNetwork.sendToPlayer(sender, S2COpenMapgenBindingPacket.fromTemplate(tpl));
                    }
                }
                case ACTION_TOGGLE -> {
                    if (!MapgenNetwork.tryUse(sender, "bind_toggle", TOGGLE_COOLDOWN_TICKS)) {
                        sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.library.cooldown"), true);
                        return;
                    }
                    if (!TransferBinding.isKind(msg.kind)) {
                        return; // unknown kind: whitelist reject (never trust the client)
                    }
                    TransferBinding.setEnabled(tpl.transferTag(), msg.kind, msg.enabled);
                    if (!lib.saveTemplate(tpl)) {
                        sender.displayClientMessage(Component.translatable("command.frontmine.mapgen.capture_failed", id), false);
                        return;
                    }
                    MapgenNetwork.sendToPlayer(sender, S2COpenMapgenBindingPacket.fromTemplate(tpl));
                }
                default -> {
                }
            }
        });
        context.setPacketHandled(true);
    }
}
