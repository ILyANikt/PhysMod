package com.physmod.client.gui;

import com.mojang.brigadier.CommandDispatcher;
import com.physmod.PhysMod;
import net.minecraft.client.Minecraft;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.RegisterClientCommandsEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

/**
 * Round 7: opens {@link ServerConfigScreen} from the client commands {@code /fmconfig} and
 * {@code /frontmine-config}.
 *
 * <p><b>ChatScreen trap (verified):</b> a client command runs synchronously inside
 * {@code ChatScreen.keyPressed}, and ChatScreen then IMMEDIATELY calls {@code minecraft.setScreen(null)}.
 * Opening the screen directly (or via {@code Minecraft.tell}, which runs synchronously when already on
 * the main thread) would be closed instantly. So the command only arms a {@code pendingOpen} flag and
 * the screen is opened on the NEXT {@code ClientTickEvent.END} (the Create {@code ScreenOpener}
 * pattern), after ChatScreen has dismissed itself. The Mods → FrontMine → Config factory does not need
 * this (no ChatScreen involved).
 */
@Mod.EventBusSubscriber(modid = PhysMod.MOD_ID, value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.FORGE)
public final class ClientConfigScreenOpener {

    private static boolean pendingOpen;

    private ClientConfigScreenOpener() {
    }

    @SubscribeEvent
    public static void onRegisterClientCommands(final RegisterClientCommandsEvent event) {
        final CommandDispatcher<CommandSourceStack> dispatcher = event.getDispatcher();
        dispatcher.register(Commands.literal("fmconfig").executes(ctx -> {
            pendingOpen = true;
            return 1;
        }));
        dispatcher.register(Commands.literal("frontmine-config").executes(ctx -> {
            pendingOpen = true;
            return 1;
        }));
    }

    @SubscribeEvent
    public static void onClientTick(final TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END || !pendingOpen) {
            return;
        }
        pendingOpen = false;
        Minecraft.getInstance().setScreen(new ServerConfigScreen(null));
    }
}
