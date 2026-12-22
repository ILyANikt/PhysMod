package com.physmod.mapgen;

import com.physmod.PhysMod;
import com.physmod.compat.create.CreateTransferHook;
import com.physmod.compat.vs2.VsShipRegistry;
import com.physmod.mapgen.place.TemplatePlacer;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.server.ServerAboutToStartEvent;
import net.minecraftforge.event.server.ServerStoppedEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

/**
 * Mapgen lifecycle hooks (mapgen 13.2/13.3). Self-contained FORGE-bus subscriber so the tick-spread
 * placement queue is driven without editing the shared {@code ModCommonEvents}.
 *
 * <ul>
 *   <li>{@code ServerTickEvent.END} → {@link TemplatePlacer#tick} (one budgeted pump per server tick).</li>
 *   <li>{@code ServerAboutToStartEvent} / {@code ServerStoppedEvent} → {@link TemplatePlacer#reset}
 *       (fresh state on world switch / shutdown; releases force-load tickets) plus the transfer-lane
 *       session resets: {@link CreateTransferHook#resetPending()} (C-3: coalescing keys + bind-fixture
 *       registry — discarded jobs never reach finish()) and {@link VsShipRegistry#reset()} (C-2:
 *       ship-id registry — no cross-world aliasing onto a player's ship). Both holder classes import
 *       no Create/VS2 types, so these calls are safe on a server without the optional mods.</li>
 * </ul>
 */
@Mod.EventBusSubscriber(modid = PhysMod.MOD_ID, bus = Mod.EventBusSubscriber.Bus.FORGE)
public final class MapgenEvents {

    private MapgenEvents() {
    }

    @SubscribeEvent
    public static void onServerTick(final TickEvent.ServerTickEvent event) {
        if (event.phase == TickEvent.Phase.END) {
            TemplatePlacer.tick(event.getServer());
        }
    }

    @SubscribeEvent
    public static void onServerAboutToStart(final ServerAboutToStartEvent event) {
        TemplatePlacer.reset();
        CreateTransferHook.resetPending();
        VsShipRegistry.reset();
    }

    @SubscribeEvent
    public static void onServerStopped(final ServerStoppedEvent event) {
        TemplatePlacer.reset();
        CreateTransferHook.resetPending();
        VsShipRegistry.reset();
    }
}
