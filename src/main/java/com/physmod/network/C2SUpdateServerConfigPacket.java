package com.physmod.network;

import com.physmod.config.ServerConfigEditor;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.network.NetworkEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * Round 7 C2S: a batch of SERVER-config edits from the in-game GUI
 * ({@code com.physmod.client.gui.ServerConfigScreen}). The server re-validates the sender (OP level 2
 * or integrated host), applies a per-player cooldown, and atomically writes the whole batch with ONE
 * {@code TomlWriter} pass ({@link ServerConfigEditor#applyBatch}). The existing FileWatcher →
 * {@code bake()} → {@code pushToClients()} pipeline then re-syncs every player — this packet never
 * calls {@code ConfigValue.set} or autosaves per key.
 *
 * <p>Wire limits: ≤{@value #MAX_EDITS} edits, path ≤{@value #MAX_PATH} chars. {@code type} is the
 * {@link com.physmod.config.ServerConfigRegistry.ValueType} byte id; boolean values travel as 1.0/0.0.
 */
public record C2SUpdateServerConfigPacket(List<ConfigEdit> edits) {

    public static final int MAX_EDITS = 64;
    public static final int MAX_PATH = 128;

    /** One key edit: dotted path, value-type byte id, raw double value (boolean = 1.0/0.0). */
    public record ConfigEdit(String path, byte type, double value) {
    }

    public static void encode(final C2SUpdateServerConfigPacket packet, final FriendlyByteBuf buf) {
        final int count = Math.min(packet.edits.size(), MAX_EDITS);
        buf.writeVarInt(count);
        for (int i = 0; i < count; i++) {
            final ConfigEdit edit = packet.edits.get(i);
            buf.writeUtf(edit.path(), MAX_PATH);
            buf.writeByte(edit.type());
            buf.writeDouble(edit.value());
        }
    }

    public static C2SUpdateServerConfigPacket decode(final FriendlyByteBuf buf) {
        final int count = buf.readVarInt();
        final List<ConfigEdit> edits = new ArrayList<>();
        // Bound the netty-thread allocation BEFORE reading (hostile-payload guard).
        if (count >= 0 && count <= MAX_EDITS) {
            for (int i = 0; i < count; i++) {
                final String path = buf.readUtf(MAX_PATH);
                final byte type = buf.readByte();
                final double value = buf.readDouble();
                edits.add(new ConfigEdit(path, type, value));
            }
        }
        return new C2SUpdateServerConfigPacket(edits);
    }

    public static void handle(final C2SUpdateServerConfigPacket packet, final Supplier<NetworkEvent.Context> contextSupplier) {
        final NetworkEvent.Context context = contextSupplier.get();
        context.enqueueWork(() -> {
            final ServerPlayer sender = context.getSender();
            if (sender == null) {
                return;
            }
            if (!ServerConfigEditor.canEdit(sender)) {
                sender.displayClientMessage(Component.translatable("message.frontmine.config.gui.no_permission"), false);
                return;
            }
            if (!ServerConfigEditor.tryEdit(sender)) {
                sender.displayClientMessage(Component.translatable("message.frontmine.config.gui.cooldown"), false);
                return;
            }
            final int result = ServerConfigEditor.applyBatch(packet.edits());
            if (result > 0) {
                sender.displayClientMessage(Component.translatable("message.frontmine.config.gui.applied", result), false);
            } else if (result == 0) {
                sender.displayClientMessage(Component.translatable("message.frontmine.config.gui.nothing"), false);
            } else {
                sender.displayClientMessage(Component.translatable("message.frontmine.config.gui.failed"), false);
            }
        });
        context.setPacketHandled(true);
    }
}
