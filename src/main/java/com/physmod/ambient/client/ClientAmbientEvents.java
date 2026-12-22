package com.physmod.ambient.client;

import com.physmod.PhysMod;
import com.physmod.ambient.network.AmbientNetwork;
import com.physmod.ambient.network.C2SClientEngineStatusPacket;
import com.physmod.config.PhysModClientConfig;
import net.minecraft.sounds.SoundSource;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.client.event.sound.PlaySoundEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

/**
 * Client-only lifecycle hooks for Custom Ambient.
 *
 * <p>(audit S7) {@link ClientAmbientCache} holds per-server state which must not leak across server
 * changes — cleared on logout. (5.3b) {@link ClientSoundEngine} is driven here: a ClientTickEvent(END)
 * hook recomputes gain/pan/occlusion/fade, logout stops all playback and forgets resume positions, and
 * login reports the {@code clientSoundEnabled} preference to the server (there is no vanilla fallback;
 * a disabled engine stays silent).
 */
@Mod.EventBusSubscriber(modid = PhysMod.MOD_ID, value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.FORGE)
public final class ClientAmbientEvents {

    private ClientAmbientEvents() {
    }

    @SubscribeEvent
    public static void onLoggingIn(final ClientPlayerNetworkEvent.LoggingIn event) {
        // Tell the server whether this client runs the javax.sound engine (detection input).
        // Missing codecs (thin jar) force the report to DISABLED — there is no vanilla fallback,
        // so the player is told loudly instead of routing tracks into a decoder that cannot work.
        final boolean enabled = PhysModClientConfig.isClientSoundEnabled() && !ClientSoundEngine.codecsMissing();
        AmbientNetwork.sendToServer(new C2SClientEngineStatusPacket(enabled));
        if (ClientSoundEngine.codecsMissing()) {
            net.minecraft.client.Minecraft.getInstance().execute(() -> {
                final net.minecraft.client.player.LocalPlayer player = net.minecraft.client.Minecraft.getInstance().player;
                if (player != null) {
                    player.displayClientMessage(net.minecraft.network.chat.Component.translatableWithFallback(
                            "message.frontmine.ambient.codecs_missing",
                            "FrontMine: audio codecs are missing from the installed mod jar (thin build). "
                                    + "Reinstall the FULL jar — ambient music will not play until then."), false);
                }
            });
        }
    }

    @SubscribeEvent
    public static void onLoggingOut(final ClientPlayerNetworkEvent.LoggingOut event) {
        ClientSoundEngine.shutdown();
        ClientAudioSync.cancelPending();
        ClientFileReceiver.cancelAll();
        ClientAmbientCache.clear();
    }

    @SubscribeEvent
    public static void onClientTick(final TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        ClientSoundEngine.tick();
        ClientFileReceiver.tick();
    }

    /**
     * Round 10: suppresses vanilla background music ({@link SoundSource#MUSIC} only — records and
     * world sounds stay untouched) while an ambient zone with {@code muteVanillaMusic} is active.
     */
    @SubscribeEvent
    public static void onPlaySound(final PlaySoundEvent event) {
        if (ClientSoundEngine.shouldMuteVanillaMusic()
                && event.getSound() != null
                && event.getSound().getSource() == SoundSource.MUSIC) {
            event.setSound(null);
        }
    }
}