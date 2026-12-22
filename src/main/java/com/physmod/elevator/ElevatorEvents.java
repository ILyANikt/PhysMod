package com.physmod.elevator;

import com.physmod.PhysMod;
import com.physmod.registry.ModCreativeTabs;
import net.minecraftforge.event.BuildCreativeModeTabContentsEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

/**
 * Native elevator lifecycle hooks (B2, batch-2). Self-contained MOD-bus subscriber —
 * {@link BuildCreativeModeTabContentsEvent} is an {@code IModBusEvent} (fired on the mod bus). The
 * shared {@code ModCommonEvents} stays untouched. Elevator jobs are driven by the existing
 * TemplatePlacer server-tick pump; cabin motion runs in the controller BE ticker, so no extra tick
 * handler is needed here.
 */
@Mod.EventBusSubscriber(modid = PhysMod.MOD_ID, bus = Mod.EventBusSubscriber.Bus.MOD)
public final class ElevatorEvents {

    private ElevatorEvents() {
    }

    /** Adds the elevator block items to the FrontMine creative tab (its displayItems only lists ModItems). */
    @SubscribeEvent
    public static void onBuildCreativeTab(final BuildCreativeModeTabContentsEvent event) {
        if (event.getTabKey() == ModCreativeTabs.MAIN_TAB.getKey()) {
            event.accept(ElevatorRegistry.CONTROLLER_ITEM.get());
            event.accept(ElevatorRegistry.CALL_ITEM.get());
        }
    }
}