package com.physmod.event;

import com.physmod.command.PhysModCommands;
import com.physmod.config.ServerConfigEditor;
import com.physmod.physics.handle.HandleHoldController;
import com.physmod.physics.punch.PunchHandler;
import com.physmod.physics.push.EntityPushHandler;
import com.physmod.physics.rope.RopeManager;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.event.entity.player.PlayerInteractEvent;
import net.minecraftforge.event.level.LevelEvent;
import net.minecraftforge.event.server.ServerAboutToStartEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;

public final class ModCommonEvents {
    private ModCommonEvents() {
    }

    @SubscribeEvent
    public static void onRegisterCommands(final RegisterCommandsEvent event) {
        PhysModCommands.register(event.getDispatcher());
    }

    /**
     * PUNCH entry point. The server-side LeftClickBlock fires for every START/STOP/ABORT destroy
     * action; only START (the initial click) may punch, and only while SNEAKING (P6 round 3:
     * shift+LMB shoves; a plain left click is vanilla breaking and never moves the object — the
     * sneak gate lives in PunchHandler.tryPunch). The event is deliberately NOT cancelled:
     * a single sneak click punches while vanilla breaking progress starts, and holding the button
     * keeps vanilla block breaking so constructions can be dismantled. The per-player tick cooldown
     * in PunchHandler prevents impulse spam.
     */
    @SubscribeEvent
    public static void onLeftClickBlock(final PlayerInteractEvent.LeftClickBlock event) {
        if (event.getLevel().isClientSide()) {
            return;
        }
        if (event.getAction() != PlayerInteractEvent.LeftClickBlock.Action.START) {
            return;
        }
        if (event.getEntity() instanceof ServerPlayer player) {
            PunchHandler.tryPunch(player, event.getPos(), event.getFace());
        }
    }

    /** Decrements punch/winch/push cooldowns and ticks active handle holds / rope strands / pushing once per server tick. */
    @SubscribeEvent
    public static void onServerTick(final TickEvent.ServerTickEvent event) {
        if (event.phase == TickEvent.Phase.END) {
            PunchHandler.tickCooldowns();
            RopeManager.tickCooldowns();
            EntityPushHandler.tickCooldowns();
            HandleHoldController.tick(event.getServer());
            RopeManager.tick(event.getServer());
            EntityPushHandler.tick(event.getServer());
        }
    }

    @SubscribeEvent
    public static void onPlayerLogout(final PlayerEvent.PlayerLoggedOutEvent event) {
        PunchHandler.onPlayerLogout(event.getEntity().getUUID());
        RopeManager.onPlayerLogout(event.getEntity().getUUID());
        EntityPushHandler.onPlayerLogout(event.getEntity().getUUID());
        ServerConfigEditor.onPlayerLogout(event.getEntity().getUUID());
        if (event.getEntity() instanceof ServerPlayer player) {
            HandleHoldController.onPlayerLogout(player);
        }
    }

    /** Fresh state on every server start / world switch (singleplayer, LAN). */
    @SubscribeEvent
    public static void onServerAboutToStart(final ServerAboutToStartEvent event) {
        PunchHandler.reset();
        HandleHoldController.reset();
        RopeManager.reset();
        EntityPushHandler.reset();
        ServerConfigEditor.reset();
    }

    /** Drop the live rope registry when a level unloads (persisted records stay in SavedData). */
    @SubscribeEvent
    public static void onLevelUnload(final LevelEvent.Unload event) {
        if (event.getLevel() instanceof net.minecraft.world.level.Level level) {
            RopeManager.onLevelUnload(level);
        }
    }

    /** Sync an existing handle hold to a player who just started tracking the holder. */
    @SubscribeEvent
    public static void onPlayerStartTracking(final PlayerEvent.StartTracking event) {
        if (event.getEntity() instanceof ServerPlayer tracker && event.getTarget() instanceof ServerPlayer held) {
            HandleHoldController.sendHoldSnapshot(tracker, held);
        }
    }
}