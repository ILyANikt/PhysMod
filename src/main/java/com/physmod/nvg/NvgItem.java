package com.physmod.nvg;

import com.physmod.PhysMod;
import com.physmod.lights.item.BatteryItem;
import com.physmod.registry.ModSounds;
import net.minecraft.ChatFormatting;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResultHolder;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.SlotAccess;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.ClickAction;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ArmorItem;
import net.minecraft.world.item.ArmorMaterial;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.level.Level;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.extensions.common.IClientItemExtensions;
import net.minecraftforge.fml.DistExecutor;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.function.Consumer;

/**
 * Wearable GPNVG-18 panoramic quad-tube Night Vision Goggles ({@code frontmine:gpnvg}).
 *
 * <p>Equipped in the helmet slot ({@link EquipmentSlot#HEAD}). Stores {@link #TAG_ACTIVE},
 * {@link #TAG_MODE} ({@code 0 = Green Phosphor P43}, {@code 1 = White Phosphor P45}),
 * {@link #TAG_CHARGE}, {@link #TAG_MAX_CHARGE}, and {@link #TAG_INFINITE_CHARGE} directly in
 * ItemStack NBT so vanilla equipment sync automatically shares stowed/deployed pose with all
 * nearby players. Powered by {@link BatteryItem} via inventory click, offhand {@code Shift + RMB}
 * field reload, or crafting. Never uses {@code /item replace} or vanilla
 * {@code MobEffects.NIGHT_VISION} — integrates directly with FrontMine's GPU Night Vision AGC and
 * Infrared (IR) light channel. Dedicated-server safe (zero client imports).</p>
 */
public class NvgItem extends ArmorItem {

    public static final String TAG_ACTIVE = "Active";
    public static final String TAG_MODE = "Mode";
    public static final String TAG_CHARGE = "Charge";
    public static final String TAG_MAX_CHARGE = "MaxCharge";
    public static final String TAG_INFINITE_CHARGE = "InfiniteCharge";

    /** Classic military green phosphor tube (P43). */
    public static final int MODE_GREEN_P43 = 0;
    /** Modern unfilmed white phosphor tube (P45). */
    public static final int MODE_WHITE_P45 = 1;

    public static final int RELOAD_COOLDOWN_TICKS = 4;
    /** Default battery runtime in ticks (12,000 ticks = 10 minutes of active NVG operation). */
    public static final int DEFAULT_MAX_CHARGE = 12000;
    /** Server-side NBT charge drain interval in ticks (20 ticks = 1 second). */
    public static final int DRAIN_INTERVAL_TICKS = 20;

    private static final ArmorMaterial GPNVG_MATERIAL = new ArmorMaterial() {
        @Override
        public int getDurabilityForType(final ArmorItem.Type type) {
            // Non-damageable by combat hits; battery bar uses Charge/MaxCharge NBT.
            return 0;
        }

        @Override
        public int getDefenseForType(final ArmorItem.Type type) {
            return 2;
        }

        @Override
        public int getEnchantmentValue() {
            return 0;
        }

        @Override
        public SoundEvent getEquipSound() {
            return SoundEvents.ARMOR_EQUIP_IRON;
        }

        @Override
        public Ingredient getRepairIngredient() {
            return Ingredient.EMPTY;
        }

        @Override
        public String getName() {
            return PhysMod.MOD_ID + ":gpnvg";
        }

        @Override
        public float getToughness() {
            return 0.0f;
        }

        @Override
        public float getKnockbackResistance() {
            return 0.0f;
        }
    };

    /**
     * Optical generation tiers with distinct HUD eyepiece PNG silhouettes, 3D tube geometry,
     * battery runtimes, and GPU Night Vision AGC image quality.
     */
    public enum NvgTier {
        GEN1_PNV10T("pnv10t", "PNV-10T", "Gen 1", false, 8400, "textures/nvg/pnv10t_mask.png", "textures/nvg/gpnvg_model.png"),
        GEN2_PVS14("pvs14", "AN/PVS-14", "Gen 2+", false, 10800, "textures/nvg/pvs14_mask.png", "textures/nvg/pvs14_model.png"),
        GEN2_PVS23("pvs23", "AN/PVS-23", "Gen 2+/3", false, 11400, "textures/nvg/pvs23_mask.png", "textures/nvg/pvs23_model.png"),
        GEN3_GPNVG18("gpnvg", "GPNVG-18", "Gen 3+", true, 12000, "textures/nvg/gpnvg_mask.png", "textures/nvg/gpnvg_black_model.png"),
        GEN3_GPNVG18_TAN("gpnvg_tan", "GPNVG-18 Tan", "Gen 3+", true, 12000, "textures/nvg/gpnvg_mask.png", "textures/nvg/gpnvg_tan_model.png");

        private final String id;
        private final String shortLabel;
        private final String genLabel;
        private final boolean supportsWhitePhosphor;
        private final int defaultMaxCharge;
        private final String maskTexturePath;
        private final String modelTexturePath;

        NvgTier(final String id,
                final String shortLabel,
                final String genLabel,
                final boolean supportsWhitePhosphor,
                final int defaultMaxCharge,
                final String maskTexturePath,
                final String modelTexturePath) {
            this.id = id;
            this.shortLabel = shortLabel;
            this.genLabel = genLabel;
            this.supportsWhitePhosphor = supportsWhitePhosphor;
            this.defaultMaxCharge = defaultMaxCharge;
            this.maskTexturePath = maskTexturePath;
            this.modelTexturePath = modelTexturePath;
        }

        public String id() { return id; }
        public String shortLabel() { return shortLabel; }
        public String genLabel() { return genLabel; }
        public boolean supportsWhitePhosphor() { return supportsWhitePhosphor; }
        public int defaultMaxCharge() { return defaultMaxCharge; }
        public String maskTexturePath() { return maskTexturePath; }
        public String modelTexturePath() { return modelTexturePath; }
    }

    private final NvgTier tier;

    public NvgItem() {
        this(NvgTier.GEN3_GPNVG18);
    }

    public NvgItem(final NvgTier tier) {
        super(GPNVG_MATERIAL, ArmorItem.Type.HELMET, new Item.Properties().stacksTo(1));
        this.tier = tier != null ? tier : NvgTier.GEN3_GPNVG18;
    }

    public NvgTier getTier() {
        return this.tier;
    }

    public static NvgTier getTier(final ItemStack stack) {
        if (!stack.isEmpty() && stack.getItem() instanceof NvgItem nvg) {
            return nvg.getTier();
        }
        return NvgTier.GEN3_GPNVG18;
    }

    // ------------------------------------------------------------------
    // NBT Accessors
    // ------------------------------------------------------------------

    /** Returns the default battery capacity in ticks. */
    public static int getDefaultMaxCharge() {
        return DEFAULT_MAX_CHARGE;
    }

    /**
     * Returns the worn {@link NvgItem} stack from {@code entity}'s Curios {@code head} slot (if
     * Curios is loaded) or vanilla helmet slot ({@link EquipmentSlot#HEAD}), or
     * {@link ItemStack#EMPTY} if none is worn.
     */
    public static ItemStack getWornNvg(@Nullable final LivingEntity entity) {
        if (entity == null) {
            return ItemStack.EMPTY;
        }
        final ItemStack curio = CuriosNvgCompat.findWornNvg(entity);
        final ItemStack headRaw = entity.getItemBySlot(EquipmentSlot.HEAD);
        final ItemStack head = (!headRaw.isEmpty() && headRaw.getItem() instanceof NvgItem) ? headRaw : ItemStack.EMPTY;
        if (!curio.isEmpty() && !head.isEmpty()) {
            // If both slots carry an NVG, prefer whichever one is currently active
            if (!isActive(curio) && isActive(head)) {
                return head;
            }
            return curio;
        }
        return !curio.isEmpty() ? curio : head;
    }

    /** Returns {@code true} iff {@code stack} is an {@link NvgItem} currently switched ON. */
    public static boolean isActive(final ItemStack stack) {
        if (stack.isEmpty() || !(stack.getItem() instanceof NvgItem)) {
            return false;
        }
        final CompoundTag tag = stack.getTag();
        return tag != null && tag.getBoolean(TAG_ACTIVE);
    }

    /** Sets the ON/OFF {@link #TAG_ACTIVE} state in {@code stack}'s NBT. */
    public static void setActive(final ItemStack stack, final boolean active) {
        if (stack.isEmpty() || !(stack.getItem() instanceof NvgItem)) {
            return;
        }
        stack.getOrCreateTag().putBoolean(TAG_ACTIVE, active);
    }

    /** Returns {@code true} iff {@code stack} is switched ON and has usable charge (or Creative wearer). */
    public static boolean isEffectivelyActive(@Nullable final LivingEntity entity, final ItemStack stack) {
        if (!isActive(stack)) {
            return false;
        }
        if (hasUsableCharge(stack)) {
            return true;
        }
        return entity instanceof Player player && player.getAbilities().instabuild;
    }

    /** Returns the phosphor mode ({@link #MODE_GREEN_P43} or {@link #MODE_WHITE_P45}). */
    public static int getMode(final ItemStack stack) {
        if (stack.isEmpty() || !(stack.getItem() instanceof NvgItem nvg)) {
            return MODE_GREEN_P43;
        }
        if (!nvg.getTier().supportsWhitePhosphor()) {
            return MODE_GREEN_P43;
        }
        final CompoundTag tag = stack.getTag();
        if (tag != null && tag.contains(TAG_MODE, Tag.TAG_INT)) {
            return tag.getInt(TAG_MODE) == MODE_WHITE_P45 ? MODE_WHITE_P45 : MODE_GREEN_P43;
        }
        return MODE_GREEN_P43;
    }

    /** Sets the phosphor mode ({@link #MODE_GREEN_P43} or {@link #MODE_WHITE_P45}). */
    public static void setMode(final ItemStack stack, final int mode) {
        if (stack.isEmpty() || !(stack.getItem() instanceof NvgItem nvg)) {
            return;
        }
        final int clean = (nvg.getTier().supportsWhitePhosphor() && mode == MODE_WHITE_P45)
                ? MODE_WHITE_P45 : MODE_GREEN_P43;
        stack.getOrCreateTag().putInt(TAG_MODE, clean);
    }

    /** Toggles between {@link #MODE_GREEN_P43} and {@link #MODE_WHITE_P45} and returns the new mode. */
    public static int cycleMode(final ItemStack stack) {
        if (!getTier(stack).supportsWhitePhosphor()) {
            return MODE_GREEN_P43;
        }
        final int next = (getMode(stack) == MODE_GREEN_P43) ? MODE_WHITE_P45 : MODE_GREEN_P43;
        setMode(stack, next);
        return next;
    }

    /** Returns {@code true} iff {@code stack} has {@link #TAG_INFINITE_CHARGE} set. */
    public static boolean isInfiniteCharge(final ItemStack stack) {
        if (stack.isEmpty() || !(stack.getItem() instanceof NvgItem)) {
            return false;
        }
        final CompoundTag tag = stack.getTag();
        return tag != null && tag.getBoolean(TAG_INFINITE_CHARGE);
    }

    /** Sets or clears {@link #TAG_INFINITE_CHARGE} on {@code stack}. */
    public static void setInfiniteCharge(final ItemStack stack, final boolean infinite) {
        if (stack.isEmpty() || !(stack.getItem() instanceof NvgItem)) {
            return;
        }
        final CompoundTag tag = stack.getOrCreateTag();
        if (infinite) {
            tag.putBoolean(TAG_INFINITE_CHARGE, true);
        } else {
            tag.remove(TAG_INFINITE_CHARGE);
        }
    }

    /** Returns maximum battery charge of {@code stack}, defaulting to its generation's capacity. */
    public static int getMaxCharge(final ItemStack stack) {
        if (stack.isEmpty() || !(stack.getItem() instanceof NvgItem nvg)) {
            return getDefaultMaxCharge();
        }
        final CompoundTag tag = stack.getTag();
        if (tag != null && tag.contains(TAG_MAX_CHARGE, Tag.TAG_INT)) {
            return Math.max(1, tag.getInt(TAG_MAX_CHARGE));
        }
        return nvg.getTier().defaultMaxCharge();
    }

    /** Returns current charge of {@code stack} in {@code [0, maxCharge]} (defaults to full). */
    public static int getCharge(final ItemStack stack) {
        if (stack.isEmpty() || !(stack.getItem() instanceof NvgItem)) {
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
        if (stack.isEmpty() || !(stack.getItem() instanceof NvgItem)) {
            return;
        }
        final int safeMax = Math.max(1, maxCharge);
        final int safeCharge = Mth.clamp(charge, 0, safeMax);
        final CompoundTag tag = stack.getOrCreateTag();
        tag.putInt(TAG_CHARGE, safeCharge);
        tag.putInt(TAG_MAX_CHARGE, safeMax);
    }

    /** Writes {@code charge} while keeping {@code stack}'s current maximum charge. */
    public static void setCharge(final ItemStack stack, final int charge) {
        setCharge(stack, charge, getMaxCharge(stack));
    }

    /** Returns missing charge needed to reach full capacity ({@code 0} if full or infinite). */
    public static int getMissingCharge(final ItemStack stack) {
        if (stack.isEmpty() || !(stack.getItem() instanceof NvgItem) || isInfiniteCharge(stack)) {
            return 0;
        }
        return Math.max(0, getMaxCharge(stack) - getCharge(stack));
    }

    /** Returns {@code true} iff {@code stack} has infinite charge or remaining charge {@code > 0}. */
    public static boolean hasUsableCharge(final ItemStack stack) {
        return isInfiniteCharge(stack) || getCharge(stack) > 0;
    }

    /** Returns remaining charge as an integer percentage {@code 0..100}. */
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

    /** Returns remaining charge fraction in {@code [0.0, 1.0]}. */
    public static float getChargeFraction(final ItemStack stack) {
        final int max = getMaxCharge(stack);
        return Mth.clamp((float) getCharge(stack) / (float) max, 0.0f, 1.0f);
    }

    /**
     * Transfers up to the NVG's missing charge from {@code battery} into {@code nvg},
     * updating or consuming one battery cell safely (splitting a partial cell when stacked).
     *
     * @return positive charge transferred, or {@code 0} if no transfer was possible
     */
    public static int rechargeFromBattery(
            final ItemStack nvg,
            final ItemStack battery,
            @Nullable final Player player
    ) {
        if (nvg.isEmpty() || !(nvg.getItem() instanceof NvgItem)
                || battery.isEmpty() || !(battery.getItem() instanceof BatteryItem)) {
            return 0;
        }
        if (isInfiniteCharge(nvg)) {
            return 0;
        }
        final int missing = getMissingCharge(nvg);
        final int battCharge = BatteryItem.getCharge(battery);
        if (missing <= 0 || battCharge <= 0) {
            return 0;
        }

        final int battMax = BatteryItem.getMaxCharge(battery);
        final int transfer = Math.min(missing, battCharge);
        setCharge(nvg, getCharge(nvg) + transfer, getMaxCharge(nvg));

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

    // ------------------------------------------------------------------
    // Tick, Use, Inventory Recharge & Armor Rendering Hooks
    // ------------------------------------------------------------------

    /**
     * Shared server-side battery drain tick invoked by both {@link #onArmorTick} (vanilla helmet
     * slot) and {@link CuriosNvgCompat} ({@code ICurioItem#curioTick} in Curios {@code head} slot).
     */
    public static void tickWornNvg(final ItemStack stack, final Level level, final LivingEntity entity) {
        if (level.isClientSide() || !isActive(stack) || isInfiniteCharge(stack)) {
            return;
        }
        if (entity instanceof Player player && player.getAbilities().instabuild) {
            return;
        }
        final int charge = getCharge(stack);
        if (charge <= 0) {
            setActive(stack, false);
            CuriosNvgCompat.syncIfCurio(entity, stack);
            playPowerSound(level, entity, false);
            if (entity instanceof Player player) {
                player.displayClientMessage(
                        Component.translatable("msg.frontmine.nvg.no_battery").withStyle(ChatFormatting.RED),
                        true
                );
            }
            return;
        }
        if (level.getGameTime() % DRAIN_INTERVAL_TICKS != 0L) {
            return;
        }
        final int nextCharge = Math.max(0, charge - DRAIN_INTERVAL_TICKS);
        setCharge(stack, nextCharge);
        if (nextCharge <= 0) {
            setActive(stack, false);
            CuriosNvgCompat.syncIfCurio(entity, stack);
            playPowerSound(level, entity, false);
            if (entity instanceof Player player) {
                player.displayClientMessage(
                        Component.translatable("msg.frontmine.nvg.no_battery").withStyle(ChatFormatting.RED),
                        true
                );
            }
        }
    }

    @Override
    public void onArmorTick(final ItemStack stack, final Level level, final Player player) {
        tickWornNvg(stack, level, player);
    }

    @Override
    public void inventoryTick(
            final ItemStack stack,
            final Level level,
            final Entity entity,
            final int slotId,
            final boolean isSelected
    ) {
        if (level.isClientSide() || !isActive(stack)) {
            return;
        }
        // Automatically stow/deactivate if unequipped from both the vanilla helmet slot and Curios
        if (entity instanceof LivingEntity living
                && living.getItemBySlot(EquipmentSlot.HEAD) != stack
                && !CuriosNvgCompat.isEquippedStack(living, stack)) {
            setActive(stack, false);
        }
    }

    @Override
    public InteractionResultHolder<ItemStack> use(final Level level, final Player player, final InteractionHand hand) {
        final ItemStack stack = player.getItemInHand(hand);
        final InteractionHand otherHand = hand == InteractionHand.MAIN_HAND
                ? InteractionHand.OFF_HAND
                : InteractionHand.MAIN_HAND;
        final ItemStack otherStack = player.getItemInHand(otherHand);

        // Shift + RMB field reload from a BatteryItem held in the other hand
        if (player.isShiftKeyDown()
                && otherStack.getItem() instanceof BatteryItem
                && BatteryItem.getCharge(otherStack) > 0
                && !isInfiniteCharge(stack)
                && getMissingCharge(stack) > 0) {
            if (!level.isClientSide()) {
                final int transferred = rechargeFromBattery(stack, otherStack, player);
                if (transferred > 0) {
                    level.playSound(
                            null,
                            player.getX(), player.getY(), player.getZ(),
                            SoundEvents.PISTON_CONTRACT,
                            SoundSource.PLAYERS,
                            0.45f,
                            1.45f
                    );
                    player.displayClientMessage(
                            Component.translatable("msg.frontmine.nvg.recharged", getChargePercent(stack))
                                    .withStyle(ChatFormatting.GREEN),
                            true
                    );
                    player.getCooldowns().addCooldown(this, RELOAD_COOLDOWN_TICKS);
                }
            }
            return InteractionResultHolder.sidedSuccess(stack, level.isClientSide());
        }

        // Standard helmet equip / swap behavior
        return super.use(level, player, hand);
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
    public boolean isDamageable(final ItemStack stack) {
        return false;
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
    @Nullable
    public String getArmorTexture(final ItemStack stack, final Entity entity, final EquipmentSlot slot, final String type) {
        return PhysMod.MOD_ID + ":" + this.tier.modelTexturePath();
    }

    @Override
    public void initializeClient(final Consumer<IClientItemExtensions> consumer) {
        DistExecutor.unsafeRunWhenOn(Dist.CLIENT,
                () -> () -> com.physmod.nvg.client.ClientNvgSetup.initClientExtensions(consumer));
    }

    @Override
    public void appendHoverText(
            final ItemStack stack,
            @Nullable final Level level,
            final List<Component> tooltip,
            final TooltipFlag flag
    ) {
        final boolean active = isActive(stack);
        tooltip.add(Component.translatable(active
                        ? "tooltip.frontmine.nvg.state.on"
                        : "tooltip.frontmine.nvg.state.off")
                .withStyle(active ? ChatFormatting.GREEN : ChatFormatting.DARK_GRAY));

        final int mode = getMode(stack);
        tooltip.add(Component.translatable(mode == MODE_WHITE_P45
                        ? "tooltip.frontmine.nvg.mode.p45"
                        : "tooltip.frontmine.nvg.mode.p43")
                .withStyle(mode == MODE_WHITE_P45 ? ChatFormatting.AQUA : ChatFormatting.GREEN));

        if (isInfiniteCharge(stack)) {
            tooltip.add(Component.translatable("tooltip.frontmine.nvg.charge_infinite")
                    .withStyle(ChatFormatting.AQUA));
        } else {
            final int pct = getChargePercent(stack);
            final ChatFormatting color = pct > 50
                    ? ChatFormatting.GREEN
                    : (pct > 15 ? ChatFormatting.YELLOW : ChatFormatting.RED);
            tooltip.add(Component.translatable("tooltip.frontmine.nvg.charge", pct).withStyle(color));
        }

        tooltip.add(Component.translatable("tooltip.frontmine.nvg.hint_toggle").withStyle(ChatFormatting.GRAY));
        tooltip.add(Component.translatable("tooltip.frontmine.nvg.hint_mode").withStyle(ChatFormatting.DARK_GRAY));
        tooltip.add(Component.translatable("tooltip.frontmine.nvg.hint_recharge").withStyle(ChatFormatting.DARK_GRAY));
    }

    /** Plays the server-side NVG power-on or power-off sound at {@code entity}. */
    public static void playPowerSound(final Level level, final Entity entity, final boolean turningOn) {
        final SoundEvent sound = turningOn ? ModSounds.NVG_ON.get() : ModSounds.NVG_OFF.get();
        level.playSound(
                null,
                entity.getX(), entity.getY(), entity.getZ(),
                sound,
                SoundSource.PLAYERS,
                0.55f,
                1.0f
        );
    }
}
