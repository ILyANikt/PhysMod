package com.physmod.structure.network;

import com.physmod.structure.StructureConfiguratorItem;
import com.physmod.util.EditorPermissions;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/**
 * C2S: toggle the held Structure Wand's add/cut mode. Sent by the client when the player
 * sneak-scrolls the mouse wheel (the wheel has no server hook); sneak + use in air does the same
 * server-side in {@link StructureConfiguratorItem#use}. The server confirms the wand is held.
 */
public record C2SAnchorWandModePacket() {

    public static void encode(final C2SAnchorWandModePacket msg, final FriendlyByteBuf buf) {
        // no payload
    }

    public static C2SAnchorWandModePacket decode(final FriendlyByteBuf buf) {
        return new C2SAnchorWandModePacket();
    }

    public static void handle(final C2SAnchorWandModePacket msg, final Supplier<NetworkEvent.Context> ctx) {
        final NetworkEvent.Context context = ctx.get();
        context.enqueueWork(() -> {
            final ServerPlayer sender = context.getSender();
            // H1/L6 (v0.1.44 audit): strictly Creative — same gate as the wand's server-side
            // use()/useOn() (canUseEditor is null-safe, replacing the plain sender null check).
            if (!EditorPermissions.canUseEditor(sender)) {
                return;
            }
            ItemStack held = sender.getMainHandItem();
            if (!(held.getItem() instanceof StructureConfiguratorItem)) {
                held = sender.getOffhandItem();
            }
            if (!(held.getItem() instanceof StructureConfiguratorItem)) {
                return;
            }
            if (!StructureNetwork.tryEdit(sender)) {
                return;
            }
            StructureConfiguratorItem.toggleMode(held);
            sender.displayClientMessage(Component.translatable(
                    StructureConfiguratorItem.getMode(held) == StructureConfiguratorItem.MODE_CUT_BOX
                            ? "message.frontmine.structure.wand.mode.cut"
                            : "message.frontmine.structure.wand.mode.add"), true);
        });
        context.setPacketHandled(true);
    }
}
