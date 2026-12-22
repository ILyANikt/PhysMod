package com.physmod.postfx.client;

import com.physmod.PhysMod;
import com.physmod.postfx.content.VisualConfiguratorItem;
import com.physmod.postfx.network.C2SPostFxWandModePacket;
import com.physmod.postfx.network.PostFxNetwork;
import com.physmod.util.EditorPermissions;
import net.minecraft.client.Minecraft;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.InputEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

/**
 * Client-only Shift + mouse wheel handler to toggle {@link VisualConfiguratorItem} Add/Cut mode.
 * Strictly Creative-only ({@link EditorPermissions#canUseEditor}).
 */
@Mod.EventBusSubscriber(modid = PhysMod.MOD_ID, value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.FORGE)
public final class ClientPostFxWandHandler {

    private ClientPostFxWandHandler() {
    }

    @SubscribeEvent
    public static void onMouseScrolling(final InputEvent.MouseScrollingEvent event) {
        final Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || !EditorPermissions.canUseEditor(mc.player) || !mc.player.isShiftKeyDown()) {
            return;
        }
        final ItemStack main = mc.player.getMainHandItem();
        final ItemStack off = mc.player.getOffhandItem();
        if (!(main.getItem() instanceof VisualConfiguratorItem)
                && !(off.getItem() instanceof VisualConfiguratorItem)) {
            return;
        }
        event.setCanceled(true);
        PostFxNetwork.sendToServer(new C2SPostFxWandModePacket());
    }
}
