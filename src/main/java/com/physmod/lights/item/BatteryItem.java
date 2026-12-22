package com.physmod.lights.item;

import net.minecraft.ChatFormatting;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.SlotAccess;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.ClickAction;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.level.Level;
import org.jetbrains.annotations.Nullable;

import java.util.List;

/**
 * Rechargeable/replaceable battery cell ({@code frontmine:battery}) for {@link FlashlightItem}.
 *
 * <p>Fresh batteries stack up to 16; partially drained batteries store their remaining charge in NBT
 * ({@link #TAG_CHARGE} / {@link #TAG_MAX_CHARGE}) and naturally separate from full stacks. Can be
 * clicked directly onto a {@link FlashlightItem} in inventory (bundle-style), used via offhand
 * {@code Shift + Right-Click} field reload, or combined in any crafting grid. Dedicated-server safe
 * (zero client-only imports).
 */
public class BatteryItem extends Item {

    public static final String TAG_CHARGE = "Charge";
    public static final String TAG_MAX_CHARGE = "MaxCharge";
    /** Default battery capacity in ticks (12,000 ticks = 10 minutes of flashlight runtime). */
    public static final int DEFAULT_MAX_CHARGE = 12000;

    public BatteryItem() {
        super(new Item.Properties().stacksTo(16));
    }

    /** Returns the default maximum charge capacity for fresh batteries (hookable to server config). */
    public static int getDefaultMaxCharge() {
        return DEFAULT_MAX_CHARGE;
    }

    /** Returns the maximum charge capacity of {@code stack}, defaulting to {@link #getDefaultMaxCharge()}. */
    public static int getMaxCharge(final ItemStack stack) {
        if (stack.isEmpty() || !(stack.getItem() instanceof BatteryItem)) {
            return getDefaultMaxCharge();
        }
        final CompoundTag tag = stack.getTag();
        if (tag != null && tag.contains(TAG_MAX_CHARGE, Tag.TAG_INT)) {
            return Math.max(1, tag.getInt(TAG_MAX_CHARGE));
        }
        return getDefaultMaxCharge();
    }

    /** Returns the current stored charge of {@code stack} in {@code [0, maxCharge]} (defaults to full). */
    public static int getCharge(final ItemStack stack) {
        if (stack.isEmpty() || !(stack.getItem() instanceof BatteryItem)) {
            return 0;
        }
        final int max = getMaxCharge(stack);
        final CompoundTag tag = stack.getTag();
        if (tag != null && tag.contains(TAG_CHARGE, Tag.TAG_INT)) {
            return Mth.clamp(tag.getInt(TAG_CHARGE), 0, max);
        }
        return max;
    }

    /** Writes {@code charge} and {@code maxCharge} into {@code stack}'s NBT, stripping tags when back to default full. */
    public static void setCharge(final ItemStack stack, final int charge, final int maxCharge) {
        if (stack.isEmpty() || !(stack.getItem() instanceof BatteryItem)) {
            return;
        }
        final int safeMax = Math.max(1, maxCharge);
        final int safeCharge = Mth.clamp(charge, 0, safeMax);
        if (safeCharge == safeMax && safeMax == getDefaultMaxCharge()) {
            final CompoundTag existing = stack.getTag();
            if (existing != null) {
                existing.remove(TAG_CHARGE);
                existing.remove(TAG_MAX_CHARGE);
                if (existing.isEmpty()) {
                    stack.setTag(null);
                }
            }
            return;
        }
        final CompoundTag tag = stack.getOrCreateTag();
        tag.putInt(TAG_CHARGE, safeCharge);
        tag.putInt(TAG_MAX_CHARGE, safeMax);
    }

    /** Returns the battery's remaining charge as an integer percentage {@code 0..100}. */
    public static int getChargePercent(final ItemStack stack) {
        final int max = getMaxCharge(stack);
        final int charge = getCharge(stack);
        if (charge <= 0) {
            return 0;
        }
        if (charge >= max) {
            return 100;
        }
        return Mth.clamp(Math.round(100.0f * (float) charge / (float) max), 1, 99);
    }

    /** Returns the battery's remaining charge fraction in {@code [0.0, 1.0]}. */
    public static float getChargeFraction(final ItemStack stack) {
        final int max = getMaxCharge(stack);
        return Mth.clamp((float) getCharge(stack) / (float) max, 0.0f, 1.0f);
    }

    /** Smooth green -> yellow/amber -> red durability bar RGB color for a charge fraction {@code [0, 1]}. */
    public static int computeChargeBarColor(final float fraction) {
        final float f = Mth.clamp(fraction, 0.0f, 1.0f);
        final int r;
        final int g;
        final int b;
        if (f >= 0.5f) {
            final float t = (f - 0.5f) * 2.0f;
            r = Math.round(Mth.lerp(t, 255.0f, 60.0f));
            g = Math.round(Mth.lerp(t, 200.0f, 230.0f));
            b = Math.round(Mth.lerp(t, 32.0f, 80.0f));
        } else {
            final float t = f * 2.0f;
            r = Math.round(Mth.lerp(t, 235.0f, 255.0f));
            g = Math.round(Mth.lerp(t, 50.0f, 200.0f));
            b = Math.round(Mth.lerp(t, 40.0f, 32.0f));
        }
        return (Mth.clamp(r, 0, 255) << 16)
                | (Mth.clamp(g, 0, 255) << 8)
                | Mth.clamp(b, 0, 255);
    }

    @Override
    public boolean isBarVisible(final ItemStack stack) {
        return getCharge(stack) < getMaxCharge(stack);
    }

    @Override
    public int getBarWidth(final ItemStack stack) {
        return Mth.clamp(Math.round(13.0f * getChargeFraction(stack)), 0, 13);
    }

    @Override
    public int getBarColor(final ItemStack stack) {
        return computeChargeBarColor(getChargeFraction(stack));
    }

    @Override
    public boolean overrideStackedOnOther(
            final ItemStack stack,
            final Slot slot,
            final ClickAction action,
            final Player player
    ) {
        if ((action != ClickAction.PRIMARY && action != ClickAction.SECONDARY) || !slot.allowModification(player)) {
            return false;
        }
        final ItemStack target = slot.getItem();
        if (target.isEmpty() || !(target.getItem() instanceof FlashlightItem)) {
            return false;
        }
        if (FlashlightItem.isInfiniteCharge(target)
                || FlashlightItem.getMissingCharge(target) <= 0
                || getCharge(stack) <= 0) {
            return false;
        }
        final int transferred = FlashlightItem.rechargeFromBattery(target, stack, player);
        if (transferred <= 0) {
            return false;
        }
        slot.setChanged();
        player.playSound(SoundEvents.PISTON_CONTRACT, 0.45f, 1.45f);
        return true;
    }

    @Override
    public boolean overrideOtherStackedOnMe(
            final ItemStack stack,
            final ItemStack other,
            final Slot slot,
            final ClickAction action,
            final Player player,
            final SlotAccess access
    ) {
        if ((action != ClickAction.PRIMARY && action != ClickAction.SECONDARY) || !slot.allowModification(player)) {
            return false;
        }
        if (other.isEmpty() || !(other.getItem() instanceof FlashlightItem)) {
            return false;
        }
        if (FlashlightItem.isInfiniteCharge(other)
                || FlashlightItem.getMissingCharge(other) <= 0
                || getCharge(stack) <= 0) {
            return false;
        }
        final int transferred = FlashlightItem.rechargeFromBattery(other, stack, player);
        if (transferred <= 0) {
            return false;
        }
        slot.setChanged();
        player.playSound(SoundEvents.PISTON_CONTRACT, 0.45f, 1.45f);
        return true;
    }

    @Override
    public void appendHoverText(
            final ItemStack stack,
            @Nullable final Level level,
            final List<Component> tooltip,
            final TooltipFlag flag
    ) {
        final int pct = getChargePercent(stack);
        final ChatFormatting color = pct > 50
                ? ChatFormatting.GREEN
                : (pct > 15 ? ChatFormatting.YELLOW : ChatFormatting.RED);
        tooltip.add(Component.translatable("tooltip.frontmine.battery.charge", pct).withStyle(color));
        tooltip.add(Component.translatable("tooltip.frontmine.battery.hint").withStyle(ChatFormatting.DARK_GRAY));
    }
}
