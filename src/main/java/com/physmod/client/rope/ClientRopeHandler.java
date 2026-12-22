package com.physmod.client.rope;

import com.physmod.content.rope.RopeHolder;
import com.physmod.content.rope.RopeItem;
import com.physmod.network.C2SRopeAttachPacket;
import com.physmod.network.C2SRopeDetachPacket;
import com.physmod.network.C2SRopeWinchPacket;
import com.physmod.network.ModNetwork;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.entity.player.PlayerInteractEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.jetbrains.annotations.Nullable;

/**
 * Client-side ROPE interaction (Phase 3). Physical-client only; never referenced from common code
 * except through {@code DistExecutor} in the S2C packet handler. All gameplay effects are
 * server-validated (C2S attach/detach/winch packets); the client only manages the two-step
 * attachment selection UX:
 *
 * <ul>
 *   <li><b>Attach</b>: use rope_coupling on holder A (selected, actionbar hint), then on holder B →
 *       {@link C2SRopeAttachPacket}. Using the coupling on the same holder again cancels selection.</li>
 *   <li><b>Detach</b>: shift-use with rope_coupling on a roped holder, or shift-use empty hand on any
 *       roped holder → {@link C2SRopeDetachPacket}.</li>
 *   <li><b>Winch</b>: empty-hand use on a winch extends one segment, shift-use retracts one segment
 *       → {@link C2SRopeWinchPacket}. Redstone drive is server-side only.</li>
 * </ul>
 */
@Mod.EventBusSubscriber(modid = com.physmod.PhysMod.MOD_ID, value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.FORGE)
public final class ClientRopeHandler {
    /** Ticks before an unconfirmed first-holder selection expires. */
    private static final int SELECTION_TTL_TICKS = 100;
    /** R2: period (ticks) of the client strand prune against missing holder blocks. */
    private static final int PRUNE_PERIOD_TICKS = 10;

    @Nullable
    private static BlockPos pendingStart;
    private static int selectionTtl;
    private static int pruneTicker;

    private ClientRopeHandler() {
    }

    @SubscribeEvent
    public static void onRightClickBlock(final PlayerInteractEvent.RightClickBlock event) {
        if (!event.getLevel().isClientSide() || event.getHand() != InteractionHand.MAIN_HAND) {
            return;
        }
        if (!(event.getEntity() instanceof LocalPlayer player)) {
            return;
        }
        final BlockPos pos = event.getPos();
        final BlockState state = event.getLevel().getBlockState(pos);
        if (!(state.getBlock() instanceof RopeHolder holder)) {
            return;
        }
        if (player.isSpectator()) {
            return;
        }

        if (player.getMainHandItem().getItem() instanceof RopeItem) {
            event.setCanceled(true); // never let vanilla offhand use / placement interfere
            if (player.isShiftKeyDown()) {
                pendingStart = null;
                ModNetwork.sendToServer(new C2SRopeDetachPacket(pos));
                return;
            }
            if (pendingStart == null) {
                pendingStart = pos.immutable();
                selectionTtl = SELECTION_TTL_TICKS;
                hint(player, "message.frontmine.rope.select.first");
            } else if (pendingStart.equals(pos)) {
                pendingStart = null;
                hint(player, "message.frontmine.rope.select.cancelled");
            } else {
                ModNetwork.sendToServer(new C2SRopeAttachPacket(pendingStart, pos));
                pendingStart = null;
            }
            return;
        }

        if (player.getMainHandItem().isEmpty()) {
            if (holder.isWinch()) {
                event.setCanceled(true);
                ModNetwork.sendToServer(new C2SRopeWinchPacket(pos, !player.isShiftKeyDown()));
            } else if (player.isShiftKeyDown() && ClientRopeManager.hasRope(pos)) {
                event.setCanceled(true);
                ModNetwork.sendToServer(new C2SRopeDetachPacket(pos));
            }
        }
    }

    @SubscribeEvent
    public static void onClientTick(final TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        final Minecraft minecraft = Minecraft.getInstance();
        ClientRopeManager.checkLevel(minecraft.level);
        // R2: periodically drop strands whose holder block no longer exists client-side (a removal
        // packet missed because the ship moved out of NEAR range). Complements the onRemove prune.
        if (minecraft.level != null && ++pruneTicker >= PRUNE_PERIOD_TICKS) {
            pruneTicker = 0;
            ClientRopeManager.pruneMissingHolders(minecraft.level);
        }
        if (minecraft.player == null || minecraft.level == null) {
            pendingStart = null;
            return;
        }
        if (pendingStart != null) {
            if (!(minecraft.player.getMainHandItem().getItem() instanceof RopeItem) || --selectionTtl <= 0) {
                pendingStart = null;
            }
        }
    }

    private static void hint(final LocalPlayer player, final String key) {
        player.displayClientMessage(Component.translatable(key), true);
    }
}