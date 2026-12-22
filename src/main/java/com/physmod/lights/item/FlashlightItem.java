package com.physmod.lights.item;

import com.physmod.lights.model.LightAnchorType;
import com.physmod.lights.model.LightColors;
import com.physmod.lights.model.LightData;
import com.physmod.lights.model.LightShape;
import com.physmod.util.EditorPermissions;
import net.minecraft.ChatFormatting;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResultHolder;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.SlotAccess;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.ClickAction;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.level.Level;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.DistExecutor;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Locale;

/**
 * Physical holdable tactical flashlight item ({@code frontmine:flashlight}).
 *
 * <p>Any player (Survival or Creative) can toggle the flashlight ON/OFF with right-click.
 * The full beam configuration is stored directly in ItemStack NBT ({@link #TAG_LIGHT}) alongside
 * {@link #TAG_LIT}, {@link #TAG_CHARGE}, {@link #TAG_MAX_CHARGE}, and {@link #TAG_INFINITE_CHARGE},
 * so Minecraft syncs it natively to all nearby players with zero extra per-tick packets and zero
 * {@code LightSavedData} clutter. Survival players recharge via inventory click with a
 * {@link BatteryItem}, offhand {@code Shift + Right-Click} field reload, or shapeless crafting;
 * Creative mapmakers ({@link EditorPermissions#canUseEditor}) can press {@code Shift + Right-Click}
 * to customize the beam live in the standard {@code LightEditorScreen} GUI. Dedicated-server safe
 * (zero client imports).
 */
public class FlashlightItem extends Item {

    public static final String TAG_LIT = "Lit";
    public static final String TAG_LIGHT = "FlashlightLight";
    public static final String TAG_CHARGE = "Charge";
    public static final String TAG_MAX_CHARGE = "MaxCharge";
    public static final String TAG_INFINITE_CHARGE = "InfiniteCharge";

    public static final int TOGGLE_COOLDOWN_TICKS = 4;
    /** Default battery capacity in ticks (12,000 ticks = 10 minutes of runtime). */
    public static final int DEFAULT_MAX_CHARGE = 12000;
    /** Server-side NBT drain write interval in ticks (20 ticks = 1 second). */
    public static final int DRAIN_INTERVAL_TICKS = 20;

    private static final LightData DEFAULT_LIGHT_DATA = LightData.builder("flashlight", "minecraft:overworld")
            .anchorType(LightAnchorType.FLASHLIGHT)
            .shape(LightShape.FLASHLIGHT)
            .color("#FFF4DC")
            .color2("#FFFFFF")
            .radius(2.0f)       // 2.0 * 12.0 = 24 blocks beam reach in FLASHLIGHT shader
            .distance(0.85f)    // crisp beam core with smooth edge rim (soft = 0.08 + 0.85 * 0.2 = 0.25)
            .intensity(1.15f)
            .atmosphere(0.18f)
            .luminosity(0.08f)
            .angle(36.0f)
            .cameraDelay(0.0f)
            .visibleFirstPerson(true)
            .seeThrough(false)  // real 3D block shadows
            .vanillaGrid(false)
            .fade(0, 0)
            .enabled(true)
            .build();

    private static final LightData DEFAULT_IR_LIGHT_DATA = LightData.builder("flashlight", "minecraft:overworld")
            .anchorType(LightAnchorType.FLASHLIGHT)
            .shape(LightShape.FLASHLIGHT)
            .color("#E8FFF0")
            .color2("#FFFFFF")
            .radius(2.15f)
            .distance(0.85f)
            .intensity(0.75f)
            .atmosphere(0.08f)
            .luminosity(0.18f)
            .angle(36.0f)
            .cameraDelay(0.0f)
            .visibleFirstPerson(true)
            .seeThrough(false)  // full 1/16-block shadows
            .vanillaGrid(false)
            .fade(0, 0)
            .infrared(true)
            .enabled(true)
            .build();

    private final boolean infrared;

    public FlashlightItem() {
        this(false);
    }

    public FlashlightItem(final boolean infrared) {
        super(new Item.Properties().stacksTo(1));
        this.infrared = infrared;
    }

    /** Returns {@code true} iff this flashlight emits an 850nm Infrared (NVG-only) beam by default. */
    public boolean isInfrared() {
        return this.infrared;
    }

    /** Returns {@code true} iff {@code stack} is an infrared {@link FlashlightItem}. */
    public static boolean isInfrared(final ItemStack stack) {
        return !stack.isEmpty() && stack.getItem() instanceof FlashlightItem fl && fl.isInfrared();
    }

    /** Returns the immutable default tactical beam preset used when an ItemStack has no custom NBT yet. */
    public static LightData defaultLightData() {
        return defaultLightData(false);
    }

    /** Returns the immutable default tactical beam preset for a visible or infrared flashlight. */
    public static LightData defaultLightData(final boolean infrared) {
        return infrared ? DEFAULT_IR_LIGHT_DATA : DEFAULT_LIGHT_DATA;
    }

    /** Convenience overload delegating to {@link #defaultLightData(boolean) defaultLightData(false)}. */
    public static LightData defaultFlashlightData() {
        return defaultFlashlightData(false);
    }

    /** Convenience overload returning the default visible or infrared tactical flashlight {@link LightData}. */
    public static LightData defaultFlashlightData(final boolean infrared) {
        return defaultLightData(infrared);
    }

    /** Returns the default maximum charge capacity in ticks (hookable to server config). */
    public static int getDefaultMaxCharge() {
        return DEFAULT_MAX_CHARGE;
    }

    /** Returns the charge drained per {@link #DRAIN_INTERVAL_TICKS}-tick interval (hookable to server config). */
    public static int getDrainPerInterval() {
        return DRAIN_INTERVAL_TICKS;
    }

    /** Returns {@code true} iff {@code stack} is a {@link FlashlightItem} currently switched ON. */
    public static boolean isLit(final ItemStack stack) {
        if (stack.isEmpty() || !(stack.getItem() instanceof FlashlightItem)) {
            return false;
        }
        final CompoundTag tag = stack.getTag();
        return tag != null && tag.getBoolean(TAG_LIT);
    }

    /** Sets the ON/OFF {@link #TAG_LIT} boolean in {@code stack}'s NBT. */
    public static void setLit(final ItemStack stack, final boolean lit) {
        if (stack.isEmpty() || !(stack.getItem() instanceof FlashlightItem)) {
            return;
        }
        stack.getOrCreateTag().putBoolean(TAG_LIT, lit);
    }

    /** Returns {@code true} iff {@code stack} has the {@link #TAG_INFINITE_CHARGE} flag set. */
    public static boolean isInfiniteCharge(final ItemStack stack) {
        if (stack.isEmpty() || !(stack.getItem() instanceof FlashlightItem)) {
            return false;
        }
        final CompoundTag tag = stack.getTag();
        return tag != null && tag.getBoolean(TAG_INFINITE_CHARGE);
    }

    /** Sets or clears the {@link #TAG_INFINITE_CHARGE} flag on {@code stack}. */
    public static void setInfiniteCharge(final ItemStack stack, final boolean infinite) {
        if (stack.isEmpty() || !(stack.getItem() instanceof FlashlightItem)) {
            return;
        }
        final CompoundTag tag = stack.getOrCreateTag();
        if (infinite) {
            tag.putBoolean(TAG_INFINITE_CHARGE, true);
        } else {
            tag.remove(TAG_INFINITE_CHARGE);
        }
    }

    /** Returns the maximum charge of {@code stack}, defaulting to {@link #getDefaultMaxCharge()}. */
    public static int getMaxCharge(final ItemStack stack) {
        if (stack.isEmpty() || !(stack.getItem() instanceof FlashlightItem)) {
            return getDefaultMaxCharge();
        }
        final CompoundTag tag = stack.getTag();
        if (tag != null && tag.contains(TAG_MAX_CHARGE, Tag.TAG_INT)) {
            return Math.max(1, tag.getInt(TAG_MAX_CHARGE));
        }
        return getDefaultMaxCharge();
    }

    /** Returns the current charge of {@code stack} in {@code [0, maxCharge]} (defaults to full). */
    public static int getCharge(final ItemStack stack) {
        if (stack.isEmpty() || !(stack.getItem() instanceof FlashlightItem)) {
            return 0;
        }
        final int max = getMaxCharge(stack);
        final CompoundTag tag = stack.getTag();
        if (tag != null && tag.contains(TAG_CHARGE, Tag.TAG_INT)) {
            return Mth.clamp(tag.getInt(TAG_CHARGE), 0, max);
        }
        return max;
    }

    /** Writes {@code charge} and {@code maxCharge} into {@code stack}'s NBT. */
    public static void setCharge(final ItemStack stack, final int charge, final int maxCharge) {
        if (stack.isEmpty() || !(stack.getItem() instanceof FlashlightItem)) {
            return;
        }
        final int safeMax = Math.max(1, maxCharge);
        final int safeCharge = Mth.clamp(charge, 0, safeMax);
        final CompoundTag tag = stack.getOrCreateTag();
        tag.putInt(TAG_CHARGE, safeCharge);
        tag.putInt(TAG_MAX_CHARGE, safeMax);
    }

    /** Writes {@code charge} into {@code stack}'s NBT while keeping its current maximum charge. */
    public static void setCharge(final ItemStack stack, final int charge) {
        setCharge(stack, charge, getMaxCharge(stack));
    }

    /** Returns the amount of missing charge needed to top off {@code stack} ({@code 0} if full or infinite). */
    public static int getMissingCharge(final ItemStack stack) {
        if (stack.isEmpty() || !(stack.getItem() instanceof FlashlightItem) || isInfiniteCharge(stack)) {
            return 0;
        }
        return Math.max(0, getMaxCharge(stack) - getCharge(stack));
    }

    /** Returns {@code true} iff {@code stack} has infinite charge or remaining charge {@code > 0}. */
    public static boolean hasUsableCharge(final ItemStack stack) {
        return isInfiniteCharge(stack) || getCharge(stack) > 0;
    }

    /** Returns the flashlight's remaining charge as an integer percentage {@code 0..100}. */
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

    /** Returns the flashlight's remaining charge fraction in {@code [0.0, 1.0]}. */
    public static float getChargeFraction(final ItemStack stack) {
        final int max = getMaxCharge(stack);
        return Mth.clamp((float) getCharge(stack) / (float) max, 0.0f, 1.0f);
    }

    /**
     * Transfers up to the flashlight's missing charge from {@code battery} into {@code flashlight},
     * updating or consuming a single battery cell (splitting off a partial cell when {@code battery.getCount() > 1}).
     *
     * @return the positive amount of charge transferred, or {@code 0} if no transfer was possible
     */
    public static int rechargeFromBattery(
            final ItemStack flashlight,
            final ItemStack battery,
            @Nullable final Player player
    ) {
        if (flashlight.isEmpty() || !(flashlight.getItem() instanceof FlashlightItem)
                || battery.isEmpty() || !(battery.getItem() instanceof BatteryItem)) {
            return 0;
        }
        if (isInfiniteCharge(flashlight)) {
            return 0;
        }
        final int missing = getMissingCharge(flashlight);
        final int battCharge = BatteryItem.getCharge(battery);
        if (missing <= 0 || battCharge <= 0) {
            return 0;
        }

        final int battMax = BatteryItem.getMaxCharge(battery);
        final int transfer = Math.min(missing, battCharge);
        setCharge(flashlight, getCharge(flashlight) + transfer, getMaxCharge(flashlight));

        final int remaining = battCharge - transfer;
        if (battery.getCount() <= 1) {
            if (remaining <= 0) {
                battery.shrink(1);
            } else {
                BatteryItem.setCharge(battery, remaining, battMax);
            }
        } else {
            final ItemStack partial = remaining > 0 ? battery.copyWithCount(1) : ItemStack.EMPTY;
            battery.shrink(1);
            if (!partial.isEmpty()) {
                BatteryItem.setCharge(partial, remaining, battMax);
                if (player != null && !player.getInventory().add(partial) && !player.level().isClientSide()) {
                    player.drop(partial, false);
                }
            }
        }
        return transfer;
    }

    /** Reads the {@link LightData} stored in {@link #TAG_LIGHT}, or returns {@link #defaultLightData(boolean)}. */
    public static LightData readLightData(final ItemStack stack) {
        if (stack.isEmpty() || !(stack.getItem() instanceof FlashlightItem fl)) {
            return DEFAULT_LIGHT_DATA;
        }
        final LightData fallback = defaultFlashlightData(fl.isInfrared());
        final CompoundTag tag = stack.getTag();
        if (tag != null && tag.contains(TAG_LIGHT, Tag.TAG_COMPOUND)) {
            final CompoundTag lightTag = tag.getCompound(TAG_LIGHT);
            if (lightTag.isEmpty()) {
                return fallback;
            }
            final LightData parsed = LightData.fromTag(lightTag);
            return parsed != null ? parsed : fallback;
        }
        return fallback;
    }

    /** Alias for {@link #readLightData(ItemStack)}. */
    public static LightData getLightData(final ItemStack stack) {
        return readLightData(stack);
    }

    /** Serializes a sanitized {@link LightData} beam config into {@code stack}'s {@link #TAG_LIGHT} NBT. */
    public static void writeLightData(final ItemStack stack, @Nullable final LightData data) {
        if (stack.isEmpty() || !(stack.getItem() instanceof FlashlightItem fl)) {
            return;
        }
        final LightData src = data == null ? defaultFlashlightData(fl.isInfrared()) : data;
        final LightData clean = src.toBuilder()
                .id("flashlight")
                .anchorType(LightAnchorType.FLASHLIGHT)
                .build();
        stack.getOrCreateTag().put(TAG_LIGHT, clean.toTag());
    }

    /**
     * Authoritatively toggles a held {@link FlashlightItem} stack ON/OFF on the server, checking
     * battery charge, seeding default visible/IR {@link #TAG_LIGHT} NBT when absent, playing the
     * tactile switch sound, applying toggle cooldown, and optionally displaying actionbar status.
     *
     * @return {@code true} if the stack was a valid {@link FlashlightItem} and handled
     */
    public static boolean toggleOnServer(
            final Level level,
            final Player player,
            final ItemStack stack,
            final boolean showToggleStatus
    ) {
        if (level.isClientSide() || stack.isEmpty() || !(stack.getItem() instanceof FlashlightItem fl)) {
            return false;
        }
        final boolean nextLit = !isLit(stack);
        if (nextLit && !player.getAbilities().instabuild && !hasUsableCharge(stack)) {
            playDeadClick(level, player);
            player.displayClientMessage(
                    Component.translatable("msg.frontmine.flashlight.no_battery").withStyle(ChatFormatting.RED),
                    true
            );
            player.getCooldowns().addCooldown(fl, TOGGLE_COOLDOWN_TICKS);
            return true;
        }

        setLit(stack, nextLit);
        final CompoundTag tag = stack.getOrCreateTag();
        if (!tag.contains(TAG_LIGHT, Tag.TAG_COMPOUND)) {
            tag.put(TAG_LIGHT, defaultFlashlightData(fl.isInfrared()).toTag());
        }
        level.playSound(
                null,
                player.getX(),
                player.getY(),
                player.getZ(),
                SoundEvents.LEVER_CLICK,
                SoundSource.PLAYERS,
                0.45f,
                nextLit ? 1.35f : 0.95f
        );
        if (showToggleStatus) {
            final Component baseMsg = Component.translatable(nextLit
                    ? "message.frontmine.light.flashlight.toggled_on"
                    : "message.frontmine.light.flashlight.toggled_off");
            final Component status = fl.isInfrared()
                    ? Component.literal("[IR] ").withStyle(ChatFormatting.DARK_GREEN)
                            .append(baseMsg.copy().withStyle(nextLit ? ChatFormatting.GREEN : ChatFormatting.GRAY))
                    : baseMsg;
            player.displayClientMessage(status, true);
        }
        player.getCooldowns().addCooldown(fl, TOGGLE_COOLDOWN_TICKS);
        return true;
    }

    @Override
    public void inventoryTick(
            final ItemStack stack,
            final Level level,
            final Entity entity,
            final int slotId,
            final boolean isSelected
    ) {
        if (level.isClientSide() || !isLit(stack) || isInfiniteCharge(stack)) {
            return;
        }
        if (entity instanceof Player player && player.getAbilities().instabuild) {
            return;
        }

        final int charge = getCharge(stack);
        if (charge <= 0) {
            setLit(stack, false);
            playDeadClick(level, entity);
            return;
        }

        if (level.getGameTime() % DRAIN_INTERVAL_TICKS != 0L) {
            return;
        }

        final int nextCharge = Math.max(0, charge - getDrainPerInterval());
        setCharge(stack, nextCharge);
        if (nextCharge <= 0) {
            setLit(stack, false);
            playDeadClick(level, entity);
        }
    }

    @Override
    public InteractionResultHolder<ItemStack> use(final Level level, final Player player, final InteractionHand hand) {
        final ItemStack stack = player.getItemInHand(hand);
        final InteractionHand otherHand = hand == InteractionHand.MAIN_HAND
                ? InteractionHand.OFF_HAND
                : InteractionHand.MAIN_HAND;
        final ItemStack otherStack = player.getItemInHand(otherHand);

        // Case A: Shift+RMB — Field reload from BatteryItem in the other hand (priority when flashlight needs charge),
        // otherwise Creative Shift+RMB opens the standard LightEditorScreen in held-flashlight mode.
        if (player.isShiftKeyDown()) {
            if (otherStack.getItem() instanceof BatteryItem
                    && BatteryItem.getCharge(otherStack) > 0
                    && !isInfiniteCharge(stack)
                    && getMissingCharge(stack) > 0) {
                if (!level.isClientSide()) {
                    final int transferred = rechargeFromBattery(stack, otherStack, player);
                    if (transferred > 0) {
                        level.playSound(
                                null,
                                player.getX(),
                                player.getY(),
                                player.getZ(),
                                SoundEvents.PISTON_CONTRACT,
                                SoundSource.PLAYERS,
                                0.45f,
                                1.45f
                        );
                        player.displayClientMessage(
                                Component.translatable("msg.frontmine.flashlight.recharged", getChargePercent(stack))
                                        .withStyle(ChatFormatting.GREEN),
                                true
                        );
                        player.getCooldowns().addCooldown(this, TOGGLE_COOLDOWN_TICKS);
                    }
                }
                return InteractionResultHolder.sidedSuccess(stack, level.isClientSide());
            }

            if (EditorPermissions.canUseEditor(player)) {
                if (level.isClientSide()) {
                    DistExecutor.unsafeRunWhenOn(Dist.CLIENT,
                            () -> () -> com.physmod.lights.client.gui.LightEditorScreen.openForHeldFlashlight(hand, stack));
                }
                return InteractionResultHolder.sidedSuccess(stack, level.isClientSide());
            }
        }

        // Case B: Normal RMB (Survival or Creative) toggles ON/OFF on the authoritative server
        if (!level.isClientSide()) {
            toggleOnServer(level, player, stack, false);
        }

        return InteractionResultHolder.sidedSuccess(stack, level.isClientSide());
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
        if (other.isEmpty() || !(other.getItem() instanceof BatteryItem)) {
            return false;
        }
        if (isInfiniteCharge(stack) || getMissingCharge(stack) <= 0 || BatteryItem.getCharge(other) <= 0) {
            return false;
        }
        final int transferred = rechargeFromBattery(stack, other, player);
        if (transferred <= 0) {
            return false;
        }
        slot.setChanged();
        player.playSound(SoundEvents.PISTON_CONTRACT, 0.45f, 1.45f);
        return true;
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
        if (target.isEmpty() || !(target.getItem() instanceof BatteryItem)) {
            return false;
        }
        if (isInfiniteCharge(stack) || getMissingCharge(stack) <= 0 || BatteryItem.getCharge(target) <= 0) {
            return false;
        }
        final int transferred = rechargeFromBattery(stack, target, player);
        if (transferred <= 0) {
            return false;
        }
        slot.setChanged();
        player.playSound(SoundEvents.PISTON_CONTRACT, 0.45f, 1.45f);
        return true;
    }

    @Override
    public boolean isBarVisible(final ItemStack stack) {
        if (isInfiniteCharge(stack)) {
            return false;
        }
        final int charge = getCharge(stack);
        return charge < getMaxCharge(stack) || charge == 0;
    }

    @Override
    public int getBarWidth(final ItemStack stack) {
        return Mth.clamp(Math.round(13.0f * getChargeFraction(stack)), 0, 13);
    }

    @Override
    public int getBarColor(final ItemStack stack) {
        return BatteryItem.computeChargeBarColor(getChargeFraction(stack));
    }

    @Override
    public boolean shouldCauseReequipAnimation(final ItemStack oldStack, final ItemStack newStack, final boolean slotChanged) {
        return slotChanged || oldStack.getItem() != newStack.getItem();
    }

    @Override
    public void appendHoverText(
            final ItemStack stack,
            @Nullable final Level level,
            final List<Component> tooltip,
            final TooltipFlag flag
    ) {
        final boolean lit = isLit(stack);
        tooltip.add(Component.translatable(lit
                        ? "tooltip.frontmine.flashlight.state.on"
                        : "tooltip.frontmine.flashlight.state.off")
                .withStyle(lit ? ChatFormatting.GREEN : ChatFormatting.DARK_GRAY));

        if (this.infrared) {
            tooltip.add(Component.translatable("tooltip.frontmine.ir_flashlight.info")
                    .withStyle(ChatFormatting.DARK_GREEN));
            tooltip.add(Component.translatable("tooltip.frontmine.ir_flashlight.synergy")
                    .withStyle(ChatFormatting.GRAY));
        }

        if (isInfiniteCharge(stack)) {
            tooltip.add(Component.translatable("tooltip.frontmine.flashlight.charge_infinite")
                    .withStyle(ChatFormatting.AQUA));
        } else {
            final int pct = getChargePercent(stack);
            final ChatFormatting chargeColor = pct > 50
                    ? ChatFormatting.GREEN
                    : (pct > 15 ? ChatFormatting.YELLOW : ChatFormatting.RED);
            tooltip.add(Component.translatable("tooltip.frontmine.flashlight.charge", pct)
                    .withStyle(chargeColor));
        }

        final LightData data = readLightData(stack);
        final Component colorComp = Component.literal(data.color())
                .withStyle(Style.EMPTY.withColor(resolveTooltipRgb(data.color())));
        final float reach = estimateReachMeters(data);
        tooltip.add(Component.translatable(
                        "tooltip.frontmine.flashlight.info",
                        colorComp,
                        data.shape().serializedName(),
                        String.format(Locale.ROOT, "%.1f", reach))
                .withStyle(ChatFormatting.GRAY));

        tooltip.add(Component.translatable("tooltip.frontmine.flashlight.hint_toggle")
                .withStyle(ChatFormatting.GRAY));
        tooltip.add(Component.translatable("tooltip.frontmine.flashlight.hint_recharge")
                .withStyle(ChatFormatting.DARK_GRAY));
        tooltip.add(Component.translatable("tooltip.frontmine.flashlight.hint_edit")
                .withStyle(ChatFormatting.DARK_GRAY));
    }

    private static void playDeadClick(final Level level, final Entity entity) {
        level.playSound(
                null,
                entity.getX(),
                entity.getY(),
                entity.getZ(),
                SoundEvents.DISPENSER_FAIL,
                SoundSource.PLAYERS,
                0.35f,
                1.4f
        );
    }

    private static int resolveTooltipRgb(final String color) {
        if (LightColors.isDark(color)) {
            return 0xAAAAAA;
        }
        final float[] rgb = LightColors.parseRgb(color, 0.0d);
        if (rgb == null || rgb.length < 3) {
            return 0xFFF4DC;
        }
        final int r = Mth.clamp(Math.round(rgb[0] * 255.0f), 0, 255);
        final int g = Mth.clamp(Math.round(rgb[1] * 255.0f), 0, 255);
        final int b = Mth.clamp(Math.round(rgb[2] * 255.0f), 0, 255);
        return (r << 16) | (g << 8) | b;
    }

    private static float estimateReachMeters(final LightData data) {
        final float r = Math.max(0.05f, data.radius());
        return switch (data.shape()) {
            case FLASHLIGHT -> r * 12.0f;
            case BEAM, SIREN -> r * 16.0f;
            case SPOTLIGHT -> r * 6.0f;
            case CONE, INVERTED_CONE -> r * 2.0f;
            default -> Math.max(r, data.distance());
        };
    }
}
