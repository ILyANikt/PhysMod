package com.physmod.lights.network;

import com.physmod.lights.data.LightSavedData;
import com.physmod.lights.item.FlashlightItem;
import com.physmod.lights.model.LightAnchorType;
import com.physmod.lights.model.LightData;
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

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * C2S: Non-Creative-gated request for a player to toggle their own {@code playerToggleable}
 * {@code FLASHLIGHT} / {@code FOLLOW} light(s) via the {@code K} keybind.
 *
 * <p>Permitted for any alive, connected Survival/Adventure/Creative {@link ServerPlayer} with a
 * 5-tick per-player rate limit. Strictly scoped to lights in the player's current dimension that
 * have {@link LightData#playerToggleable()} enabled and target the sender's UUID or username.
 */
public record C2SToggleOwnFlashlightPacket() {

    private static final int COOLDOWN_TICKS = 5;
    private static final Map<UUID, Integer> LAST_TOGGLE_TICK = new HashMap<>();

    public static void encode(final C2SToggleOwnFlashlightPacket msg, final FriendlyByteBuf buf) {
        // Empty payload
    }

    public static C2SToggleOwnFlashlightPacket decode(final FriendlyByteBuf buf) {
        return new C2SToggleOwnFlashlightPacket();
    }

    public static void handle(final C2SToggleOwnFlashlightPacket msg, final Supplier<NetworkEvent.Context> ctx) {
        final NetworkEvent.Context context = ctx.get();
        context.enqueueWork(() -> {
            final ServerPlayer sender = context.getSender();
            if (sender == null || !sender.isAlive() || sender.hasDisconnected()) {
                return;
            }
            final int nowTick = sender.server.getTickCount();
            final UUID uuid = sender.getUUID();
            final Integer lastTick = LAST_TOGGLE_TICK.get(uuid);
            if (lastTick != null && nowTick - lastTick < COOLDOWN_TICKS) {
                return;
            }
            LAST_TOGGLE_TICK.put(uuid, nowTick);

            final ServerLevel level = sender.serverLevel();

            // Priority 1: Held physical FlashlightItem (including IR Tactical Flashlight) in offhand or mainhand.
            // When wearing an active NVG, prefer IR_FLASHLIGHT so [K] gives seamless hands-free IR illuminator
            // control from offhand while holding a weapon, flare gun, or binoculars in mainhand.
            if (!sender.isSpectator()) {
                final ItemStack heldTarget = selectHeldFlashlight(sender);
                if (!heldTarget.isEmpty()) {
                    FlashlightItem.toggleOnServer(level, sender, heldTarget, true);
                    return;
                }
            }

            // Priority 2: Fallback to /fm light flashlight (playerToggleable) bound lights.
            final LightSavedData saved = LightSavedData.get(level);
            final List<LightData> matching = new ArrayList<>();
            boolean anyEnabled = false;
            for (final LightData d : saved.all()) {
                if (!d.playerToggleable()) {
                    continue;
                }
                if (d.anchorType() != LightAnchorType.FLASHLIGHT && d.anchorType() != LightAnchorType.FOLLOW) {
                    continue;
                }
                if (!matchesPlayerTarget(d.target(), sender)) {
                    continue;
                }
                matching.add(d);
                if (d.enabled()) {
                    anyEnabled = true;
                }
            }

            if (matching.isEmpty()) {
                sender.displayClientMessage(
                        Component.translatable("message.frontmine.light.flashlight.none")
                                .withStyle(ChatFormatting.GRAY),
                        true);
                return;
            }

            final boolean nextState = !anyEnabled;
            for (final LightData d : matching) {
                final LightData updated = saved.setEnabled(d.id(), nextState);
                if (updated != null) {
                    LightNetwork.sendToDimension(level, new S2CLightUpsertPacket(updated));
                }
            }

            level.playSound(
                    null,
                    sender.getX(), sender.getY(), sender.getZ(),
                    SoundEvents.UI_BUTTON_CLICK.value(),
                    SoundSource.PLAYERS,
                    0.45f,
                    nextState ? 1.15f : 0.85f
            );
            sender.displayClientMessage(
                    Component.translatable(nextState
                            ? "message.frontmine.light.flashlight.toggled_on"
                            : "message.frontmine.light.flashlight.toggled_off"),
                    true);
        });
        context.setPacketHandled(true);
    }

    /**
     * Picks the held {@link FlashlightItem} to toggle on {@code K}:
     * prefers an IR flashlight when wearing an active {@link NvgItem} (offhand then mainhand),
     * otherwise falls back to offhand then mainhand.
     */
    private static ItemStack selectHeldFlashlight(final ServerPlayer player) {
        final ItemStack offhand = player.getOffhandItem();
        final ItemStack mainhand = player.getMainHandItem();
        final boolean offIsFlashlight = !offhand.isEmpty() && offhand.getItem() instanceof FlashlightItem;
        final boolean mainIsFlashlight = !mainhand.isEmpty() && mainhand.getItem() instanceof FlashlightItem;
        if (!offIsFlashlight && !mainIsFlashlight) {
            return ItemStack.EMPTY;
        }

        final ItemStack wornNvg = NvgItem.getWornNvg(player);
        final boolean wearingActiveNvg = !wornNvg.isEmpty() && NvgItem.isEffectivelyActive(player, wornNvg);
        if (wearingActiveNvg) {
            if (offIsFlashlight && ((FlashlightItem) offhand.getItem()).isInfrared()) {
                return offhand;
            }
            if (mainIsFlashlight && ((FlashlightItem) mainhand.getItem()).isInfrared()) {
                return mainhand;
            }
        }
        return offIsFlashlight ? offhand : mainhand;
    }

    /**
     * Returns {@code true} if {@code rawTarget} explicitly names {@code player} by UUID or
     * case-insensitive username.
     */
    public static boolean matchesPlayerTarget(final String rawTarget, final ServerPlayer player) {
        if (rawTarget == null || player == null) {
            return false;
        }
        final String trimmed = rawTarget.trim();
        if (trimmed.isEmpty()) {
            return false;
        }
        return trimmed.equalsIgnoreCase(player.getUUID().toString())
                || trimmed.equalsIgnoreCase(player.getGameProfile().getName());
    }

    public static void clearPlayer(final UUID playerId) {
        LAST_TOGGLE_TICK.remove(playerId);
    }

    public static void clearAll() {
        LAST_TOGGLE_TICK.clear();
    }
}
