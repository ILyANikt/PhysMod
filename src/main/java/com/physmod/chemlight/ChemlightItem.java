package com.physmod.chemlight;

import com.physmod.config.PhysModServerConfig;
import net.minecraft.ChatFormatting;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.stats.Stats;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResultHolder;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.level.Level;
import org.jetbrains.annotations.Nullable;

import java.util.List;

/**
 * Throwable chemical glowstick item ({@code frontmine:<color>_chemlight}, 16 {@link DyeColor} variants).
 *
 * <p>Lifecycle:
 * <ol>
 *   <li><b>Unlit (fresh default):</b> {@code !Activated && !Spent} — no light, no timer, no durability bar,
 *       stacks up to 16. First right-click snaps/activates one stick without throwing it.</li>
 *   <li><b>Activated:</b> {@code Activated=true, Spent=false, RemainingTicks>0} — emits light while held,
 *       counts down in inventory every 20 ticks, and throws a lit {@link ChemlightEntity} on right-click
 *       (gentle underhand toss while sneaking).</li>
 *   <li><b>Spent:</b> {@code Activated=false, Spent=true, RemainingTicks=0} — stays in inventory/containers
 *       until discarded by throwing via right-click, which spawns a dead bouncing {@link ChemlightEntity}
 *       that auto-discards after 60 ticks.</li>
 * </ol>
 * Dedicated-server safe (zero client-only imports).
 */
public class ChemlightItem extends Item {

    public static final String TAG_ACTIVATED = "Activated";
    public static final String TAG_SPENT = "Spent";
    public static final String TAG_REMAINING = "RemainingTicks";
    public static final String TAG_MAX = "MaxTicks";

    public static final int ACTIVATE_COOLDOWN_TICKS = 6;
    public static final int THROW_COOLDOWN_TICKS = 8;
    private static final float NORMAL_THROW_SPEED = 1.05f;
    private static final float SNEAK_THROW_SPEED = 0.52f;

    private final ChemlightVariant variant;
    private final boolean infrared;

    public ChemlightItem(final DyeColor dyeColor) {
        this(dyeColor, false);
    }

    public ChemlightItem(final DyeColor dyeColor, final boolean infrared) {
        super(new Item.Properties().stacksTo(16));
        this.variant = ChemlightVariant.byDye(dyeColor);
        this.infrared = infrared;
    }

    public DyeColor getDyeColor() {
        return this.variant.dyeColor();
    }

    public ChemlightVariant getVariant() {
        return this.variant;
    }

    /** Returns {@code true} for {@code frontmine:ir_chemlight} (invisible to naked eye, glows under NVG/IR optics). */
    public boolean isInfrared() {
        return this.infrared;
    }

    /** Returns {@code true} if this chemlight has burned out and is in the spent state. */
    public static boolean isSpent(final ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return false;
        }
        final CompoundTag tag = stack.getTag();
        if (tag == null) {
            return false;
        }
        if (tag.getBoolean(TAG_SPENT)) {
            return true;
        }
        return tag.getBoolean(TAG_ACTIVATED)
                && tag.contains(TAG_REMAINING, Tag.TAG_INT)
                && tag.getInt(TAG_REMAINING) <= 0;
    }

    /** Returns {@code true} if this chemlight is currently snapped/activated with burn time remaining. */
    public static boolean isActivated(final ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return false;
        }
        final CompoundTag tag = stack.getTag();
        return tag != null && tag.getBoolean(TAG_ACTIVATED) && !isSpent(stack);
    }

    /** Returns {@code true} if this chemlight is fresh/unlit ({@code !Activated && !Spent}). */
    public static boolean isUnlit(final ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return false;
        }
        return !isActivated(stack) && !isSpent(stack);
    }

    /** Marks {@code stack} as activated with the given remaining and maximum burn duration in ticks. */
    public static void activateStack(final ItemStack stack, final int remainingTicks, final int maxTicks) {
        final int clampedMax = Mth.clamp(maxTicks, 20, 24000);
        final int clampedRem = Mth.clamp(remainingTicks, 1, clampedMax);
        final CompoundTag tag = stack.getOrCreateTag();
        tag.putBoolean(TAG_ACTIVATED, true);
        tag.putBoolean(TAG_SPENT, false);
        tag.putInt(TAG_REMAINING, clampedRem);
        tag.putInt(TAG_MAX, clampedMax);
    }

    /** Transitions {@code stack} into the dead/spent state without deleting the item. */
    public static void markSpent(final ItemStack stack) {
        final CompoundTag tag = stack.getOrCreateTag();
        tag.putBoolean(TAG_ACTIVATED, false);
        tag.putBoolean(TAG_SPENT, true);
        tag.putInt(TAG_REMAINING, 0);
        if (!tag.contains(TAG_MAX, Tag.TAG_INT)) {
            tag.putInt(TAG_MAX, Mth.clamp(PhysModServerConfig.getChemlightBurnDurationTicks(), 20, 24000));
        }
    }

    public static int getMaxBurnTicks(final ItemStack stack) {
        final int fallback = Mth.clamp(PhysModServerConfig.getChemlightBurnDurationTicks(), 20, 24000);
        final CompoundTag tag = stack.getTag();
        if (tag != null && tag.contains(TAG_MAX, Tag.TAG_INT)) {
            return Mth.clamp(tag.getInt(TAG_MAX), 20, 24000);
        }
        return fallback;
    }

    public static int getRemainingBurnTicks(final ItemStack stack) {
        if (isSpent(stack)) {
            return 0;
        }
        final int maxTicks = getMaxBurnTicks(stack);
        final CompoundTag tag = stack.getTag();
        if (tag != null && tag.contains(TAG_REMAINING, Tag.TAG_INT)) {
            return Mth.clamp(tag.getInt(TAG_REMAINING), 0, maxTicks);
        }
        return maxTicks;
    }

    public static boolean hasBurnProgress(final ItemStack stack) {
        return isActivated(stack) && getRemainingBurnTicks(stack) < getMaxBurnTicks(stack);
    }

    @Override
    public InteractionResultHolder<ItemStack> use(final Level level, final Player player, final InteractionHand hand) {
        final ItemStack stack = player.getItemInHand(hand);

        // Case 1: SPENT stick -> throw dead bouncing entity (auto-deletes after 60 ticks) and shrink stack by 1
        if (isSpent(stack)) {
            player.getCooldowns().addCooldown(this, THROW_COOLDOWN_TICKS);
            if (!level.isClientSide) {
                level.playSound(
                        null,
                        player.getX(),
                        player.getY(),
                        player.getZ(),
                        SoundEvents.SNOWBALL_THROW,
                        SoundSource.NEUTRAL,
                        0.45f,
                        0.68f + level.random.nextFloat() * 0.2f
                );
                final int maxTicks = getMaxBurnTicks(stack);
                final ChemlightEntity spentEntity = new ChemlightEntity(
                        level,
                        player.getX(),
                        player.getEyeY() - 0.12d,
                        player.getZ(),
                        this.variant,
                        0,
                        maxTicks
                );
                spentEntity.setInfrared(this.infrared);
                final boolean gentle = player.isShiftKeyDown();
                spentEntity.shootFromThrower(
                        player,
                        player.getXRot(),
                        player.getYRot(),
                        gentle ? -1.0f : -2.0f,
                        gentle ? SNEAK_THROW_SPEED : NORMAL_THROW_SPEED,
                        gentle ? 0.6f : 1.0f
                );
                level.addFreshEntity(spentEntity);
                player.awardStat(Stats.ITEM_USED.get(this));
                stack.shrink(1);
            }
            return InteractionResultHolder.sidedSuccess(stack, level.isClientSide());
        }

        // Case 2: ACTIVATED stick -> throw lit entity preserving RemainingTicks & MaxTicks
        if (isActivated(stack)) {
            player.getCooldowns().addCooldown(this, THROW_COOLDOWN_TICKS);
            if (!level.isClientSide) {
                level.playSound(
                        null,
                        player.getX(),
                        player.getY(),
                        player.getZ(),
                        SoundEvents.SNOWBALL_THROW,
                        SoundSource.NEUTRAL,
                        0.55f,
                        0.75f + level.random.nextFloat() * 0.25f
                );
                final int maxTicks = getMaxBurnTicks(stack);
                final int remainingTicks = Math.max(1, getRemainingBurnTicks(stack));
                final ChemlightEntity chemlight = new ChemlightEntity(
                        level,
                        player.getX(),
                        player.getEyeY() - 0.12d,
                        player.getZ(),
                        this.variant,
                        remainingTicks,
                        maxTicks
                );
                chemlight.setInfrared(this.infrared);
                final boolean gentle = player.isShiftKeyDown();
                chemlight.shootFromThrower(
                        player,
                        player.getXRot(),
                        player.getYRot(),
                        gentle ? -1.0f : -2.0f,
                        gentle ? SNEAK_THROW_SPEED : NORMAL_THROW_SPEED,
                        gentle ? 0.6f : 1.0f
                );
                level.addFreshEntity(chemlight);
                player.awardStat(Stats.ITEM_USED.get(this));
                if (!player.getAbilities().instabuild) {
                    stack.shrink(1);
                }
            }
            return InteractionResultHolder.sidedSuccess(stack, level.isClientSide());
        }

        // Case 3: UNLIT stick -> 1st RMB snaps/activates 1 stick without throwing
        player.getCooldowns().addCooldown(this, ACTIVATE_COOLDOWN_TICKS);
        if (!level.isClientSide) {
            level.playSound(
                    null,
                    player.getX(),
                    player.getY(),
                    player.getZ(),
                    SoundEvents.GLASS_BREAK,
                    SoundSource.PLAYERS,
                    0.22f,
                    1.85f
            );
            level.playSound(
                    null,
                    player.getX(),
                    player.getY(),
                    player.getZ(),
                    SoundEvents.AMETHYST_BLOCK_CHIME,
                    SoundSource.PLAYERS,
                    0.35f,
                    1.6f
            );

            final int dur = Mth.clamp(PhysModServerConfig.getChemlightBurnDurationTicks(), 20, 24000);
            if (stack.getCount() == 1) {
                activateStack(stack, dur, dur);
            } else {
                if (!player.getAbilities().instabuild) {
                    stack.shrink(1);
                }
                final ItemStack activated = new ItemStack(this, 1);
                activateStack(activated, dur, dur);
                if (!player.getInventory().add(activated)) {
                    player.drop(activated, false);
                }
            }
        }

        return InteractionResultHolder.sidedSuccess(stack, level.isClientSide());
    }

    @Override
    public void inventoryTick(final ItemStack stack, final Level level, final Entity entity,
                              final int slotId, final boolean isSelected) {
        if (level.isClientSide() || !isActivated(stack)) {
            return;
        }
        if (level.getGameTime() % 20L != 0L) {
            return;
        }
        final CompoundTag tag = stack.getOrCreateTag();
        final int maxTicks = getMaxBurnTicks(stack);
        final int current = tag.contains(TAG_REMAINING, Tag.TAG_INT)
                ? tag.getInt(TAG_REMAINING)
                : maxTicks;
        final int next = current - 20;
        if (next <= 0) {
            // Transition to SPENT without deleting; stays in inventory/containers until thrown via RMB
            markSpent(stack);
        } else {
            tag.putInt(TAG_REMAINING, Math.min(next, maxTicks));
            if (!tag.contains(TAG_MAX, Tag.TAG_INT)) {
                tag.putInt(TAG_MAX, maxTicks);
            }
        }
    }

    @Override
    public boolean shouldCauseReequipAnimation(final ItemStack oldStack, final ItemStack newStack, final boolean slotChanged) {
        if (slotChanged || oldStack.getItem() != newStack.getItem()) {
            return true;
        }
        return isActivated(oldStack) != isActivated(newStack) || isSpent(oldStack) != isSpent(newStack);
    }

    @Override
    public boolean isBarVisible(final ItemStack stack) {
        return isActivated(stack);
    }

    @Override
    public int getBarWidth(final ItemStack stack) {
        final int maxTicks = getMaxBurnTicks(stack);
        final int remainingTicks = getRemainingBurnTicks(stack);
        return Mth.clamp(Math.round(13.0f * (float) remainingTicks / (float) maxTicks), 0, 13);
    }

    @Override
    public int getBarColor(final ItemStack stack) {
        return this.infrared ? 0x6BFF8E : this.variant.rgb();
    }

    @Override
    public void appendHoverText(final ItemStack stack, @Nullable final Level level,
                                final List<Component> tooltip, final TooltipFlag flag) {
        if (this.infrared) {
            tooltip.add(Component.translatable("tooltip.frontmine.chemlight.ir")
                    .withStyle(ChatFormatting.DARK_GREEN));
        } else {
            final Component colorName = Component.translatable("color.minecraft." + this.variant.serializedName())
                    .withStyle(Style.EMPTY.withColor(this.variant.rgb()));
            tooltip.add(Component.translatable("tooltip.frontmine.chemlight.color", colorName, this.variant.hex())
                    .withStyle(ChatFormatting.GRAY));
        }

        if (isSpent(stack)) {
            tooltip.add(Component.translatable("tooltip.frontmine.chemlight.state.spent")
                    .withStyle(ChatFormatting.DARK_GRAY));
        } else if (isActivated(stack)) {
            final int remainingTicks = getRemainingBurnTicks(stack);
            final int maxTicks = getMaxBurnTicks(stack);
            final int remSec = Math.max(1, Math.round(remainingTicks / 20.0f));
            final int maxSec = Math.max(1, Math.round(maxTicks / 20.0f));
            final String formattedTime = formatDuration(remSec) + " / " + formatDuration(maxSec);
            final ChatFormatting color = remainingTicks <= maxTicks / 4 ? ChatFormatting.YELLOW : ChatFormatting.GREEN;
            tooltip.add(Component.translatable("tooltip.frontmine.chemlight.duration", formattedTime)
                    .withStyle(color));
        } else {
            tooltip.add(Component.translatable("tooltip.frontmine.chemlight.state.unlit")
                    .withStyle(ChatFormatting.GRAY));
        }

        tooltip.add(Component.translatable("tooltip.frontmine.chemlight.hint")
                .withStyle(ChatFormatting.DARK_GRAY));
    }

    private static String formatDuration(final int totalSeconds) {
        if (totalSeconds >= 60) {
            final int mins = totalSeconds / 60;
            final int secs = totalSeconds % 60;
            return secs == 0 ? (mins + "m") : (mins + "m " + secs + "s");
        }
        return totalSeconds + "s";
    }
}
