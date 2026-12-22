package com.physmod.lights.network;

import com.physmod.lights.item.FlashlightItem;
import com.physmod.lights.model.LightData;
import com.physmod.util.EditorPermissions;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/**
 * C2S: Creative-only packet that writes a customized {@link LightData} beam configuration into
 * the sender's held {@link FlashlightItem}'s NBT ({@link FlashlightItem#TAG_LIGHT}).
 *
 * <p>Dedicated-server safe (zero client imports). Strictly validates Creative editor permission,
 * player liveness, {@link ServerPlayer#mayBuild()}, rate-limit via {@link LightNetwork#tryEdit},
 * and that the requested hand genuinely holds a {@link FlashlightItem}.
 */
public record C2SUpdateFlashlightNbtPacket(boolean offhand, LightData lightData) {

    public static void encode(final C2SUpdateFlashlightNbtPacket msg, final FriendlyByteBuf buf) {
        buf.writeBoolean(msg.offhand);
        final LightData payload = msg.lightData == null ? FlashlightItem.defaultLightData() : msg.lightData;
        payload.toBuf(buf);
    }

    public static C2SUpdateFlashlightNbtPacket decode(final FriendlyByteBuf buf) {
        final boolean offhand = buf.readBoolean();
        final LightData lightData = LightData.fromBuf(buf);
        return new C2SUpdateFlashlightNbtPacket(offhand, lightData);
    }

    public static void handle(final C2SUpdateFlashlightNbtPacket msg, final Supplier<NetworkEvent.Context> ctx) {
        final NetworkEvent.Context context = ctx.get();
        context.enqueueWork(() -> {
            final ServerPlayer sender = context.getSender();
            if (sender == null || !sender.isAlive() || sender.hasDisconnected()) {
                return;
            }
            if (!EditorPermissions.canUseEditor(sender) || !sender.mayBuild()) {
                return;
            }
            if (!LightNetwork.tryEdit(sender)) {
                return;
            }
            final InteractionHand hand = msg.offhand ? InteractionHand.OFF_HAND : InteractionHand.MAIN_HAND;
            final ItemStack stack = sender.getItemInHand(hand);
            if (stack.isEmpty() || !(stack.getItem() instanceof FlashlightItem)) {
                return;
            }
            final LightData sanitized = (msg.lightData == null
                    ? FlashlightItem.defaultLightData()
                    : msg.lightData).sanitized();
            FlashlightItem.writeLightData(stack, sanitized);
            FlashlightItem.setLit(stack, sanitized.enabled());
            sender.inventoryMenu.broadcastChanges();
            sender.serverLevel().playSound(
                    null,
                    sender.getX(),
                    sender.getY(),
                    sender.getZ(),
                    SoundEvents.UI_BUTTON_CLICK.value(),
                    SoundSource.PLAYERS,
                    0.35f,
                    1.25f
            );
        });
        context.setPacketHandled(true);
    }
}
