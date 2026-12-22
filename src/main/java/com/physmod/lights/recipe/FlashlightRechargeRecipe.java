package com.physmod.lights.recipe;

import com.physmod.lights.item.BatteryItem;
import com.physmod.lights.item.FlashlightItem;
import com.physmod.nvg.NvgItem;
import com.physmod.registry.ModRecipes;
import net.minecraft.core.NonNullList;
import net.minecraft.core.RegistryAccess;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.inventory.CraftingContainer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.CraftingBookCategory;
import net.minecraft.world.item.crafting.CustomRecipe;
import net.minecraft.world.item.crafting.RecipeSerializer;
import net.minecraft.world.level.Level;

/**
 * Shapeless custom recipe combining {@code 1x} {@link FlashlightItem} with {@code 1+} {@link BatteryItem}s.
 *
 * <p>Preserves 100% of the flashlight's existing NBT (custom {@code FlashlightLight} beam configuration,
 * {@code Lit} state, custom name, {@code MaxCharge}, etc.) while transferring up to the missing charge
 * from the supplied batteries and returning any partially-used or unneeded batteries in
 * {@link #getRemainingItems(CraftingContainer)}. Dedicated-server safe (zero client imports).
 */
public class FlashlightRechargeRecipe extends CustomRecipe {

    public FlashlightRechargeRecipe(final ResourceLocation id, final CraftingBookCategory category) {
        super(id, category);
    }

    private static boolean isRechargeableDevice(final ItemStack stack) {
        return stack.getItem() instanceof FlashlightItem || stack.getItem() instanceof NvgItem;
    }

    private static boolean isDeviceInfinite(final ItemStack stack) {
        return stack.getItem() instanceof NvgItem
                ? NvgItem.isInfiniteCharge(stack)
                : FlashlightItem.isInfiniteCharge(stack);
    }

    private static int getDeviceMissing(final ItemStack stack) {
        return stack.getItem() instanceof NvgItem
                ? NvgItem.getMissingCharge(stack)
                : FlashlightItem.getMissingCharge(stack);
    }

    private static int getDeviceCharge(final ItemStack stack) {
        return stack.getItem() instanceof NvgItem
                ? NvgItem.getCharge(stack)
                : FlashlightItem.getCharge(stack);
    }

    private static int getDeviceMaxCharge(final ItemStack stack) {
        return stack.getItem() instanceof NvgItem
                ? NvgItem.getMaxCharge(stack)
                : FlashlightItem.getMaxCharge(stack);
    }

    private static void setDeviceCharge(final ItemStack stack, final int charge, final int maxCharge) {
        if (stack.getItem() instanceof NvgItem) {
            NvgItem.setCharge(stack, charge, maxCharge);
        } else {
            FlashlightItem.setCharge(stack, charge, maxCharge);
        }
    }

    @Override
    public boolean matches(final CraftingContainer container, final Level level) {
        ItemStack device = null;
        int batteryCount = 0;

        for (int i = 0; i < container.getContainerSize(); i++) {
            final ItemStack stack = container.getItem(i);
            if (stack.isEmpty()) {
                continue;
            }
            if (isRechargeableDevice(stack)) {
                if (device != null) {
                    return false;
                }
                device = stack;
            } else if (stack.getItem() instanceof BatteryItem) {
                if (BatteryItem.getCharge(stack) <= 0) {
                    return false;
                }
                batteryCount++;
            } else {
                return false;
            }
        }

        return device != null
                && batteryCount >= 1
                && !isDeviceInfinite(device)
                && getDeviceMissing(device) > 0;
    }

    @Override
    public ItemStack assemble(final CraftingContainer container, final RegistryAccess registryAccess) {
        ItemStack device = ItemStack.EMPTY;
        for (int i = 0; i < container.getContainerSize(); i++) {
            final ItemStack stack = container.getItem(i);
            if (isRechargeableDevice(stack)) {
                device = stack;
                break;
            }
        }
        if (device.isEmpty()) {
            return ItemStack.EMPTY;
        }

        // Deep-copy preserves 100% of device NBT (FlashlightLight / NVG mode, custom display name, etc.)
        final ItemStack result = device.copyWithCount(1);
        final int maxCharge = getDeviceMaxCharge(result);
        int charge = getDeviceCharge(result);
        int missing = Math.max(0, maxCharge - charge);

        for (int i = 0; i < container.getContainerSize() && missing > 0; i++) {
            final ItemStack stack = container.getItem(i);
            if (stack.getItem() instanceof BatteryItem) {
                final int available = BatteryItem.getCharge(stack);
                if (available <= 0) {
                    continue;
                }
                final int transfer = Math.min(missing, available);
                charge += transfer;
                missing -= transfer;
            }
        }

        setDeviceCharge(result, charge, maxCharge);
        return result;
    }

    @Override
    public NonNullList<ItemStack> getRemainingItems(final CraftingContainer container) {
        final NonNullList<ItemStack> remaining = NonNullList.withSize(container.getContainerSize(), ItemStack.EMPTY);

        ItemStack device = ItemStack.EMPTY;
        for (int i = 0; i < container.getContainerSize(); i++) {
            final ItemStack stack = container.getItem(i);
            if (isRechargeableDevice(stack)) {
                device = stack;
                break;
            }
        }
        int missing = device.isEmpty() ? 0 : getDeviceMissing(device);

        for (int i = 0; i < container.getContainerSize(); i++) {
            final ItemStack stack = container.getItem(i);
            if (stack.isEmpty() || isRechargeableDevice(stack)) {
                continue;
            }
            if (stack.getItem() instanceof BatteryItem) {
                final int available = BatteryItem.getCharge(stack);
                final int maxBatt = BatteryItem.getMaxCharge(stack);
                if (missing <= 0) {
                    // Excess battery not needed to top off the flashlight: preserve it untouched.
                    remaining.set(i, stack.copyWithCount(1));
                } else {
                    final int take = Math.min(missing, available);
                    missing -= take;
                    final int leftoverCharge = available - take;
                    if (leftoverCharge > 0) {
                        final ItemStack partial = stack.copyWithCount(1);
                        BatteryItem.setCharge(partial, leftoverCharge, maxBatt);
                        remaining.set(i, partial);
                    }
                }
            } else if (stack.hasCraftingRemainingItem()) {
                remaining.set(i, stack.getCraftingRemainingItem());
            }
        }

        return remaining;
    }

    @Override
    public boolean canCraftInDimensions(final int width, final int height) {
        return width * height >= 2;
    }

    @Override
    public RecipeSerializer<?> getSerializer() {
        return ModRecipes.FLASHLIGHT_RECHARGE.get();
    }
}
