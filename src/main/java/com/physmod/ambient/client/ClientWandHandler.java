package com.physmod.ambient.client;

import com.physmod.PhysMod;
import com.physmod.ambient.content.SoundConfiguratorItem;
import com.physmod.ambient.network.AmbientNetwork;
import com.physmod.ambient.network.C2SWandModePacket;
import net.minecraft.client.Minecraft;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.InputEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

/**
 * Client-only wand mode toggle via sneak + mouse wheel (the wheel has no server-side hook, so the
 * client cancels the hotbar scroll and asks the server to toggle the held wand's add/cut mode).
 * Sneak + use in air performs the same toggle purely server-side as a fallback.
 */
@Mod.EventBusSubscriber(modid = PhysMod.MOD_ID, value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.FORGE)
public final class ClientWandHandler {

    private ClientWandHandler() {
    }

    @SubscribeEvent
    public static void onMouseScrolling(final InputEvent.MouseScrollingEvent event) {
        final Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || !mc.player.isShiftKeyDown()) {
            return;
        }
        final ItemStack main = mc.player.getMainHandItem();
        final ItemStack off = mc.player.getOffhandItem();
        if (!(main.getItem() instanceof SoundConfiguratorItem)
                && !(off.getItem() instanceof SoundConfiguratorItem)) {
            return;
        }
        event.setCanceled(true);
        AmbientNetwork.sendToServer(new C2SWandModePacket());
    }
}