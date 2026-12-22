package com.physmod.structure.client;

import com.physmod.PhysMod;
import com.physmod.structure.StructureConfiguratorItem;
import com.physmod.structure.network.C2SAnchorWandModePacket;
import com.physmod.structure.network.StructureNetwork;
import net.minecraft.client.Minecraft;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.InputEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

/**
 * Client-only Structure Wand mode toggle via sneak + mouse wheel (the wheel has no server-side
 * hook, so the client cancels the hotbar scroll and asks the server to toggle the held wand's
 * add/cut mode). Sneak + use in air performs the same toggle purely server-side as a fallback.
 */
@Mod.EventBusSubscriber(modid = PhysMod.MOD_ID, value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.FORGE)
public final class ClientStructureWandHandler {

    private ClientStructureWandHandler() {
    }

    @SubscribeEvent
    public static void onMouseScrolling(final InputEvent.MouseScrollingEvent event) {
        final Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || !mc.player.isShiftKeyDown()) {
            return;
        }
        final ItemStack main = mc.player.getMainHandItem();
        final ItemStack off = mc.player.getOffhandItem();
        if (!(main.getItem() instanceof StructureConfiguratorItem)
                && !(off.getItem() instanceof StructureConfiguratorItem)) {
            return;
        }
        event.setCanceled(true);
        StructureNetwork.sendToServer(new C2SAnchorWandModePacket());
    }
}
