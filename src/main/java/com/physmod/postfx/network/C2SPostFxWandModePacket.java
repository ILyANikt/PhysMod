package com.physmod.postfx.network;

import com.physmod.postfx.content.VisualConfiguratorItem;
import com.physmod.util.EditorPermissions;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/**
 * C2S: toggles the held {@link VisualConfiguratorItem}'s Add/Cut mode on Shift+mouse wheel.
 * Strictly Creative-only and rate-limited on the server.
 */
public record C2SPostFxWandModePacket() {

    public static void encode(final C2SPostFxWandModePacket msg, final FriendlyByteBuf buf) {
        // no payload
    }

    public static C2SPostFxWandModePacket decode(final FriendlyByteBuf buf) {
        return new C2SPostFxWandModePacket();
    }

    public static void handle(final C2SPostFxWandModePacket msg, final Supplier<NetworkEvent.Context> ctx) {
        final NetworkEvent.Context context = ctx.get();
        context.enqueueWork(() -> {
            final ServerPlayer sender = context.getSender();
            if (!EditorPermissions.canUseEditor(sender) || !sender.isAlive()) {
                return;
            }
            ItemStack held = sender.getMainHandItem();
            if (!(held.getItem() instanceof VisualConfiguratorItem)) {
                held = sender.getOffhandItem();
            }
            if (!(held.getItem() instanceof VisualConfiguratorItem)) {
                return;
            }
            if (!PostFxNetwork.tryEdit(sender)) {
                return;
            }
            VisualConfiguratorItem.toggleMode(held);
            sender.displayClientMessage(Component.translatable(
                    VisualConfiguratorItem.getMode(held) == VisualConfiguratorItem.MODE_CUT
                            ? "message.frontmine.postfx.wand.mode.cut"
                            : "message.frontmine.postfx.wand.mode.add"), true);
        });
        context.setPacketHandled(true);
    }
}
