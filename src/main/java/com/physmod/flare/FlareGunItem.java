package com.physmod.flare;

import com.physmod.registry.ModItems;
import net.minecraft.ChatFormatting;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.stats.Stats;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResultHolder;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.registries.RegistryObject;
import org.jetbrains.annotations.Nullable;

import java.util.List;

/**
 * Native break-action single-shot signal pistol ({@code frontmine:flare_gun}).
 *
 * <p>NBT state keys:
 * <ul>
 *   <li>{@link #TAG_LOADED_COLOR} ({@code "LoadedColor"}): {@code ""} when empty, or {@code "red"}..{@code "ir"}.</li>
 *   <li>{@link #TAG_RELOAD_TICKS} ({@code "ReloadTicks"}): {@code 0} when breech closed/ready, {@code 1..28}
 *       while break-action breech is hinged open and reloading.</li>
 *   <li>{@link #TAG_PENDING_COLOR} ({@code "PendingColor"}): shell color currently being chambered.</li>
 *   <li>{@link #TAG_RECOIL_TICKS} ({@code "RecoilTicks"}): {@code 0..8} smooth recoil kick animation timer.</li>
 * </ul>
 *
 * <p>Dedicated-server safe (zero client-only imports).
 */
public class FlareGunItem extends Item {

    public static final String TAG_LOADED_COLOR = "LoadedColor";
    public static final String TAG_RELOAD_TICKS = "ReloadTicks";
    public static final String TAG_PENDING_COLOR = "PendingColor";
    public static final String TAG_RECOIL_TICKS = "RecoilTicks";

    public static final int RELOAD_DURATION_TICKS = 28;
    public static final int RECOIL_DURATION_TICKS = 8;
    public static final int FIRE_COOLDOWN_TICKS = 10;
    public static final float LAUNCH_SPEED = 1.65f;
    public static final int DEFAULT_BURN_TICKS = FlareProjectileEntity.DEFAULT_BURN_TICKS;

    public FlareGunItem() {
        super(new Item.Properties().stacksTo(1));
    }

    /** Returns {@code true} if {@code stack} is a non-empty {@link FlareGunItem}. */
    public static boolean isFlareGun(final ItemStack stack) {
        return stack != null && !stack.isEmpty() && stack.getItem() instanceof FlareGunItem;
    }

    /** Returns the currently loaded {@link FlareColor}, or {@code null} if the breech is empty. */
    @Nullable
    public static FlareColor getLoadedColor(final ItemStack stack) {
        if (!isFlareGun(stack)) {
            return null;
        }
        final CompoundTag tag = stack.getTag();
        if (tag == null || !tag.contains(TAG_LOADED_COLOR, Tag.TAG_STRING)) {
            return null;
        }
        return FlareColor.byName(tag.getString(TAG_LOADED_COLOR));
    }

    /** Returns {@code true} when a shell is chambered and the breech is not mid-reload. */
    public static boolean isLoaded(final ItemStack stack) {
        return getLoadedColor(stack) != null && !isReloading(stack);
    }

    /** Writes {@link #TAG_LOADED_COLOR} ({@code ""} when {@code color == null}). */
    public static void setLoadedColor(final ItemStack stack, @Nullable final FlareColor color) {
        if (!isFlareGun(stack)) {
            return;
        }
        final CompoundTag tag = stack.getOrCreateTag();
        tag.putString(TAG_LOADED_COLOR, color == null ? "" : color.serializedName());
    }

    /** Returns remaining break-action reload ticks ({@code 0} when closed/ready, {@code 1..28} when open). */
    public static int getReloadTicks(final ItemStack stack) {
        if (!isFlareGun(stack)) {
            return 0;
        }
        final CompoundTag tag = stack.getTag();
        if (tag == null || !tag.contains(TAG_RELOAD_TICKS, Tag.TAG_INT)) {
            return 0;
        }
        return Mth.clamp(tag.getInt(TAG_RELOAD_TICKS), 0, RELOAD_DURATION_TICKS);
    }

    /** Returns {@code true} while the break-action breech is hinged open reloading. */
    public static boolean isReloading(final ItemStack stack) {
        return getReloadTicks(stack) > 0;
    }

    /** Returns the {@link FlareColor} currently being chambered during reload, or {@code null}. */
    @Nullable
    public static FlareColor getPendingColor(final ItemStack stack) {
        if (!isFlareGun(stack)) {
            return null;
        }
        final CompoundTag tag = stack.getTag();
        if (tag == null || !tag.contains(TAG_PENDING_COLOR, Tag.TAG_STRING)) {
            return null;
        }
        return FlareColor.byName(tag.getString(TAG_PENDING_COLOR));
    }

    /** Returns remaining recoil kick ticks ({@code 0..8}). */
    public static int getRecoilTicks(final ItemStack stack) {
        if (!isFlareGun(stack)) {
            return 0;
        }
        final CompoundTag tag = stack.getTag();
        if (tag == null || !tag.contains(TAG_RECOIL_TICKS, Tag.TAG_INT)) {
            return 0;
        }
        return Mth.clamp(tag.getInt(TAG_RECOIL_TICKS), 0, RECOIL_DURATION_TICKS);
    }

    @Override
    public InteractionResultHolder<ItemStack> use(final Level level, final Player player, final InteractionHand hand) {
        final ItemStack stack = player.getItemInHand(hand);

        // Already mid-reload: ignore clicks until breech closes
        if (isReloading(stack)) {
            return InteractionResultHolder.pass(stack);
        }

        final FlareColor loaded = getLoadedColor(stack);

        // Case 1: Shift+RMB when loaded -> swap shell with another FlareShellItem in inventory
        if (player.isShiftKeyDown() && loaded != null) {
            final ItemStack swapSource = findShellStack(player, loaded, true);
            if (swapSource.isEmpty()) {
                if (!level.isClientSide) {
                    level.playSound(null, player.getX(), player.getY(), player.getZ(),
                            SoundEvents.DISPENSER_FAIL, SoundSource.PLAYERS, 0.4f, 1.55f);
                    player.displayClientMessage(
                            Component.translatable("msg.frontmine.flare_gun.no_swap_shell")
                                    .withStyle(ChatFormatting.YELLOW),
                            true
                    );
                    player.getCooldowns().addCooldown(this, 6);
                }
                return InteractionResultHolder.consume(stack);
            }
            if (!level.isClientSide) {
                final FlareColor nextColor = ((FlareShellItem) swapSource.getItem()).getFlareColor();
                // Refund currently loaded shell to Survival players
                if (!player.getAbilities().instabuild) {
                    swapSource.shrink(1);
                    refundShell(player, loaded);
                }
                beginReload(level, player, stack, nextColor);
            }
            return InteractionResultHolder.sidedSuccess(stack, level.isClientSide());
        }

        // Case 2: RMB when LOADED & ready -> fire FlareProjectileEntity!
        if (loaded != null) {
            fireFlare(level, player, stack, loaded);
            return InteractionResultHolder.sidedSuccess(stack, level.isClientSide());
        }

        // Case 3: RMB when EMPTY -> search offhand first then main inventory for any FlareShellItem
        final ItemStack shellSource = findShellStack(player, null, false);
        if (shellSource.isEmpty()) {
            if (!level.isClientSide) {
                level.playSound(null, player.getX(), player.getY(), player.getZ(),
                        SoundEvents.DISPENSER_FAIL, SoundSource.PLAYERS, 0.45f, 1.55f);
                player.displayClientMessage(
                        Component.translatable("msg.frontmine.flare_gun.no_shells")
                                .withStyle(ChatFormatting.RED),
                        true
                );
                player.getCooldowns().addCooldown(this, 6);
            }
            return InteractionResultHolder.consume(stack);
        }

        if (!level.isClientSide) {
            final FlareColor nextColor = ((FlareShellItem) shellSource.getItem()).getFlareColor();
            if (!player.getAbilities().instabuild) {
                shellSource.shrink(1);
            }
            beginReload(level, player, stack, nextColor);
        }
        return InteractionResultHolder.sidedSuccess(stack, level.isClientSide());
    }

    private void fireFlare(final Level level, final Player player, final ItemStack stack, final FlareColor color) {
        final Vec3 look = player.getLookAngle();
        final double muzzleX = player.getX() + look.x * 0.55d;
        final double muzzleY = player.getEyeY() - 0.08d + look.y * 0.55d;
        final double muzzleZ = player.getZ() + look.z * 0.55d;

        player.getCooldowns().addCooldown(this, FIRE_COOLDOWN_TICKS);

        if (!level.isClientSide) {
            final FlareProjectileEntity projectile = new FlareProjectileEntity(
                    level,
                    muzzleX,
                    muzzleY,
                    muzzleZ,
                    color,
                    DEFAULT_BURN_TICKS
            );
            projectile.setOwner(player);
            projectile.shootFromShooter(player, player.getXRot(), player.getYRot(), LAUNCH_SPEED, 0.75f);
            level.addFreshEntity(projectile);

            // Punchy flare-gun launch sound: firework launch crack + low-vol explosive thump
            level.playSound(
                    null,
                    player.getX(),
                    player.getY(),
                    player.getZ(),
                    SoundEvents.FIREWORK_ROCKET_LAUNCH,
                    SoundSource.PLAYERS,
                    1.0f,
                    0.84f + level.random.nextFloat() * 0.14f
            );
            level.playSound(
                    null,
                    player.getX(),
                    player.getY(),
                    player.getZ(),
                    SoundEvents.GENERIC_EXPLODE,
                    SoundSource.PLAYERS,
                    0.30f,
                    1.65f + level.random.nextFloat() * 0.18f
            );

            // Muzzle smoke & flash burst synced to nearby players
            if (level instanceof ServerLevel serverLevel) {
                serverLevel.sendParticles(
                        ParticleTypes.CAMPFIRE_COSY_SMOKE,
                        muzzleX, muzzleY, muzzleZ,
                        5,
                        0.08d, 0.08d, 0.08d,
                        0.025d
                );
                if (!color.isInfrared()) {
                    serverLevel.sendParticles(
                            ParticleTypes.FLAME,
                            muzzleX, muzzleY, muzzleZ,
                            4,
                            0.06d, 0.06d, 0.06d,
                            0.05d
                    );
                }
            }

            // Empty breech & trigger smooth recoil kick
            final CompoundTag tag = stack.getOrCreateTag();
            tag.putString(TAG_LOADED_COLOR, "");
            tag.putInt(TAG_RECOIL_TICKS, RECOIL_DURATION_TICKS);
            tag.putInt(TAG_RELOAD_TICKS, 0);
            tag.remove(TAG_PENDING_COLOR);

            player.awardStat(Stats.ITEM_USED.get(this));
        } else {
            // Subtle immediate client camera kick + low-latency muzzle smoke puff
            player.setXRot(Mth.clamp(player.getXRot() - 3.2f, -90.0f, 90.0f));
            for (int i = 0; i < 4; i++) {
                final double vx = look.x * (0.12d + level.random.nextDouble() * 0.08d)
                        + (level.random.nextDouble() - 0.5d) * 0.05d;
                final double vy = look.y * (0.12d + level.random.nextDouble() * 0.08d)
                        + 0.02d + (level.random.nextDouble() - 0.5d) * 0.04d;
                final double vz = look.z * (0.12d + level.random.nextDouble() * 0.08d)
                        + (level.random.nextDouble() - 0.5d) * 0.05d;
                level.addParticle(ParticleTypes.SMOKE, muzzleX, muzzleY, muzzleZ, vx, vy, vz);
            }
        }
    }

    private static void beginReload(
            final Level level,
            final Player player,
            final ItemStack stack,
            final FlareColor nextColor
    ) {
        final CompoundTag tag = stack.getOrCreateTag();
        tag.putString(TAG_LOADED_COLOR, "");
        tag.putString(TAG_PENDING_COLOR, nextColor.serializedName());
        tag.putInt(TAG_RELOAD_TICKS, RELOAD_DURATION_TICKS);
        tag.putInt(TAG_RECOIL_TICKS, 0);

        // Breech-open metallic click
        level.playSound(
                null,
                player.getX(),
                player.getY(),
                player.getZ(),
                SoundEvents.IRON_TRAPDOOR_OPEN,
                SoundSource.PLAYERS,
                0.60f,
                1.45f
        );
    }

    private static void refundShell(final Player player, final FlareColor color) {
        final RegistryObject<Item> reg = ModItems.FLARE_SHELLS_BY_COLOR.get(color);
        if (reg == null) {
            return;
        }
        final ItemStack refund = new ItemStack(reg.get(), 1);
        if (!player.getInventory().add(refund)) {
            player.drop(refund, false);
        }
    }

    /**
     * Searches offhand first, then main inventory (hotbar &amp; bag) for a {@link FlareShellItem}.
     * When {@code excludeLoaded} is true, skips shells matching {@code loadedColor}.
     */
    private static ItemStack findShellStack(
            final Player player,
            @Nullable final FlareColor loadedColor,
            final boolean excludeLoaded
    ) {
        final ItemStack offhand = player.getOffhandItem();
        if (matchesShell(offhand, loadedColor, excludeLoaded)) {
            return offhand;
        }
        final Inventory inv = player.getInventory();
        final int size = inv.items.size();
        for (int i = 0; i < size; i++) {
            final ItemStack candidate = inv.items.get(i);
            if (matchesShell(candidate, loadedColor, excludeLoaded)) {
                return candidate;
            }
        }
        return ItemStack.EMPTY;
    }

    private static boolean matchesShell(
            final ItemStack stack,
            @Nullable final FlareColor loadedColor,
            final boolean excludeLoaded
    ) {
        if (stack.isEmpty() || !(stack.getItem() instanceof FlareShellItem shell)) {
            return false;
        }
        if (excludeLoaded && loadedColor != null && shell.getFlareColor() == loadedColor) {
            return false;
        }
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
        if (level.isClientSide) {
            return;
        }
        final CompoundTag tag = stack.getTag();
        if (tag == null) {
            return;
        }

        // Tick down recoil kick animation
        final int recoil = tag.getInt(TAG_RECOIL_TICKS);
        if (recoil > 0) {
            tag.putInt(TAG_RECOIL_TICKS, recoil - 1);
        }

        // Tick down 28-tick break-action reload animation
        final int reload = tag.getInt(TAG_RELOAD_TICKS);
        if (reload > 0) {
            final int nextReload = reload - 1;
            if (nextReload == RELOAD_DURATION_TICKS / 2) {
                // Midpoint shell-seating click
                level.playSound(
                        null,
                        entity.getX(),
                        entity.getY(),
                        entity.getZ(),
                        SoundEvents.LEVER_CLICK,
                        SoundSource.PLAYERS,
                        0.38f,
                        1.72f
                );
            }
            if (nextReload <= 0) {
                tag.putInt(TAG_RELOAD_TICKS, 0);
                final FlareColor chambered = FlareColor.byName(tag.getString(TAG_PENDING_COLOR));
                tag.remove(TAG_PENDING_COLOR);
                if (chambered != null) {
                    tag.putString(TAG_LOADED_COLOR, chambered.serializedName());
                }
                // Crisp latch-shut metallic click
                level.playSound(
                        null,
                        entity.getX(),
                        entity.getY(),
                        entity.getZ(),
                        SoundEvents.IRON_TRAPDOOR_CLOSE,
                        SoundSource.PLAYERS,
                        0.65f,
                        1.60f
                );
            } else {
                tag.putInt(TAG_RELOAD_TICKS, nextReload);
            }
        }
    }

    @Override
    public boolean shouldCauseReequipAnimation(
            final ItemStack oldStack,
            final ItemStack newStack,
            final boolean slotChanged
    ) {
        return slotChanged || oldStack.getItem() != newStack.getItem();
    }

    @Override
    public boolean isBarVisible(final ItemStack stack) {
        return isReloading(stack);
    }

    @Override
    public int getBarWidth(final ItemStack stack) {
        final int rem = getReloadTicks(stack);
        final float progress = Mth.clamp(1.0f - (float) rem / (float) RELOAD_DURATION_TICKS, 0.0f, 1.0f);
        return Mth.clamp(Math.round(progress * 13.0f), 0, 13);
    }

    @Override
    public int getBarColor(final ItemStack stack) {
        final FlareColor pending = getPendingColor(stack);
        return pending != null ? pending.rgb() : 0xFFAA22;
    }

    @Override
    public void appendHoverText(
            final ItemStack stack,
            @Nullable final Level level,
            final List<Component> tooltip,
            final TooltipFlag flag
    ) {
        if (isReloading(stack)) {
            final FlareColor pending = getPendingColor(stack);
            if (pending != null) {
                final Component colorComp = Component.translatable(pending.translationKey())
                        .withStyle(Style.EMPTY.withColor(pending.rgb()));
                tooltip.add(Component.translatable("tooltip.frontmine.flare_gun.reloading", colorComp)
                        .withStyle(ChatFormatting.YELLOW));
            }
            return;
        }

        final FlareColor loaded = getLoadedColor(stack);
        if (loaded != null) {
            final Component colorComp = Component.translatable(loaded.translationKey())
                    .withStyle(Style.EMPTY.withColor(loaded.rgb()));
            tooltip.add(Component.translatable("tooltip.frontmine.flare_gun.loaded", colorComp)
                    .withStyle(ChatFormatting.GRAY));
            if (loaded.isInfrared()) {
                tooltip.add(Component.translatable("tooltip.frontmine.flare_shell.ir")
                        .withStyle(ChatFormatting.GREEN));
            }
            tooltip.add(Component.translatable("tooltip.frontmine.flare_gun.hint_fire")
                    .withStyle(ChatFormatting.DARK_GRAY));
        } else {
            tooltip.add(Component.translatable("tooltip.frontmine.flare_gun.empty")
                    .withStyle(ChatFormatting.YELLOW));
        }
    }

    /** Convenience check for third-person arm-aiming mixins ({@code HumanoidModelFlashlightMixin}). */
    public static boolean isHeldBy(final LivingEntity entity) {
        return entity != null && (isFlareGun(entity.getMainHandItem()) || isFlareGun(entity.getOffhandItem()));
    }
}
