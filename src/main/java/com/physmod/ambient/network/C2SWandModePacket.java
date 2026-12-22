package com.physmod.ambient.network;

import com.physmod.ambient.content.SoundConfiguratorItem;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/**
 * C2S: toggle the held Sound Configurator's add/cut mode. Sent by the client when the player
 * sneak-scrolls the mouse wheel (the wheel has no server hook); sneak + use in air does the same
 * server-side in {@link SoundConfiguratorItem#use}. The server confirms the wand is actually held.
 */
public record C2SWandModePacket() {

    public static void encode(final C2SWandModePacket packet, final FriendlyByteBuf buf) {
        // no payload
    }

    public static C2SWandModePacket decode(final FriendlyByteBuf buf) {
        return new C2SWandModePacket();
    }

    public static void handle(final C2SWandModePacket packet, final Supplier<NetworkEvent.Context> contextSupplier) {
        final NetworkEvent.Context context = contextSupplier.get();
        context.enqueueWork(() -> {
            final ServerPlayer sender = context.getSender();
            if (sender == null) {
                return;
            }
            ItemStack held = sender.getMainHandItem();
            if (!(held.getItem() instanceof SoundConfiguratorItem)) {
                held = sender.getOffhandItem();
            }
            if (!(held.getItem() instanceof SoundConfiguratorItem)) {
                return;
            }
            // S2: shared per-player edit cooldown (anti scroll-churn).
            if (!AmbientNetwork.tryEdit(sender)) {
                return;
            }
            SoundConfiguratorItem.toggleMode(held);
            final int mode = SoundConfiguratorItem.getMode(held);
            sender.displayClientMessage(Component.translatable(
                    mode == SoundConfiguratorItem.MODE_CUT ? "message.frontmine.ambient.wand.mode.cut"
                            : mode == SoundConfiguratorItem.MODE_SOURCE ? "message.frontmine.ambient.wand.mode.source"
                            : "message.frontmine.ambient.wand.mode.add"), true);
        });
        context.setPacketHandled(true);
    }
}