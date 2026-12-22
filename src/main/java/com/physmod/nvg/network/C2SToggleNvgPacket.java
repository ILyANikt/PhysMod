package com.physmod.nvg.network;

import com.physmod.nvg.CuriosNvgCompat;
import com.physmod.nvg.NvgItem;
import net.minecraft.ChatFormatting;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.network.NetworkEvent;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * C2S: Server-authoritative toggle ({@link #ACTION_TOGGLE}, {@code N} key) or phosphor mode cycle
 * ({@link #ACTION_CYCLE_MODE}, {@code Shift+N}) for worn {@link NvgItem} goggles in the player's
 * helmet slot. Dedicated-server safe (zero client imports).
 */
public record C2SToggleNvgPacket(int action) {

    public static final int ACTION_TOGGLE = 0;
    public static final int ACTION_CYCLE_MODE = 1;

    private static final int COOLDOWN_TICKS = 4;
    private static final Map<UUID, Integer> LAST_ACTION_TICK = new HashMap<>();

    public static void encode(final C2SToggleNvgPacket msg, final FriendlyByteBuf buf) {
        buf.writeVarInt(msg.action);
    }

    public static C2SToggleNvgPacket decode(final FriendlyByteBuf buf) {
        return new C2SToggleNvgPacket(buf.readVarInt());
    }

    public static void handle(final C2SToggleNvgPacket msg, final Supplier<NetworkEvent.Context> ctx) {
        final NetworkEvent.Context context = ctx.get();
        context.enqueueWork(() -> {
            final ServerPlayer sender = context.getSender();
            if (sender == null || !sender.isAlive() || sender.isSpectator() || sender.hasDisconnected()) {
                return;
            }
            if (msg.action != ACTION_TOGGLE && msg.action != ACTION_CYCLE_MODE) {
                return;
            }
            final int nowTick = sender.server.getTickCount();
            final UUID uuid = sender.getUUID();
            final Integer lastTick = LAST_ACTION_TICK.get(uuid);
            if (lastTick != null && nowTick - lastTick < COOLDOWN_TICKS) {
                return;
            }
            LAST_ACTION_TICK.put(uuid, nowTick);

            final ItemStack helmet = NvgItem.getWornNvg(sender);
            if (helmet.isEmpty()) {
                return;
            }

            final ServerLevel level = sender.serverLevel();
            final NvgItem.NvgTier tier = NvgItem.getTier(helmet);
            if (msg.action == ACTION_CYCLE_MODE) {
                if (!tier.supportsWhitePhosphor()) {
                    sender.displayClientMessage(
                            Component.translatable("msg.frontmine.nvg.single_phosphor", tier.shortLabel())
                                    .withStyle(ChatFormatting.YELLOW),
                            true
                    );
                    return;
                }
                final int nextMode = NvgItem.cycleMode(helmet);
                CuriosNvgCompat.syncIfCurio(sender, helmet);
                level.playSound(
                        null,
                        sender.getX(), sender.getY(), sender.getZ(),
                        SoundEvents.LEVER_CLICK,
                        SoundSource.PLAYERS,
                        0.45f,
                        nextMode == NvgItem.MODE_WHITE_P45 ? 1.35f : 1.05f
                );
                final boolean isWhite = nextMode == NvgItem.MODE_WHITE_P45;
                sender.displayClientMessage(
                        Component.translatable(isWhite
                                        ? "msg.frontmine.nvg.mode.p45"
                                        : "msg.frontmine.nvg.mode.p43")
                                .withStyle(isWhite ? ChatFormatting.AQUA : ChatFormatting.GREEN),
                        true
                );
                return;
            }

            final boolean nextActive = !NvgItem.isActive(helmet);
            if (nextActive && !sender.getAbilities().instabuild && !NvgItem.hasUsableCharge(helmet)) {
                level.playSound(
                        null,
                        sender.getX(), sender.getY(), sender.getZ(),
                        SoundEvents.DISPENSER_FAIL,
                        SoundSource.PLAYERS,
                        0.35f,
                        1.4f
                );
                sender.displayClientMessage(
                        Component.translatable("msg.frontmine.nvg.no_battery").withStyle(ChatFormatting.RED),
                        true
                );
                return;
            }

            NvgItem.setActive(helmet, nextActive);
            CuriosNvgCompat.syncIfCurio(sender, helmet);
            NvgItem.playPowerSound(level, sender, nextActive);
            if (nextActive) {
                final boolean isWhite = NvgItem.getMode(helmet) == NvgItem.MODE_WHITE_P45;
                sender.displayClientMessage(
                        Component.translatable(isWhite
                                        ? "msg.frontmine.nvg.toggled_on.p45"
                                        : "msg.frontmine.nvg.toggled_on.p43",
                                        tier.shortLabel(), tier.genLabel())
                                .withStyle(isWhite ? ChatFormatting.AQUA : ChatFormatting.GREEN),
                        true
                );
            } else {
                sender.displayClientMessage(
                        Component.translatable("msg.frontmine.nvg.toggled_off", tier.shortLabel())
                                .withStyle(ChatFormatting.GRAY),
                        true
                );
            }
        });
        context.setPacketHandled(true);
    }

    public static void clearPlayer(final UUID playerId) {
        LAST_ACTION_TICK.remove(playerId);
    }

    public static void clearAll() {
        LAST_ACTION_TICK.clear();
    }
}
