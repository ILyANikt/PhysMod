package com.physmod.nvg;

import com.physmod.PhysMod;
import com.physmod.lights.item.BatteryItem;
import com.physmod.registry.ModItems;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.fml.ModList;
import org.jetbrains.annotations.Nullable;
import top.theillusivec4.curios.api.CuriosApi;
import top.theillusivec4.curios.api.SlotContext;
import top.theillusivec4.curios.api.SlotResult;
import top.theillusivec4.curios.api.type.capability.ICurio;
import top.theillusivec4.curios.api.type.capability.ICurioItem;

/**
 * Soft-compatibility bridge for optional Curios {@code head} slot support across all 5 FrontMine
 * NVG models (PNV-10T, AN/PVS-14, AN/PVS-23, GPNVG-18 Black, GPNVG-18 Tan).
 *
 * <p>All references to {@code top.theillusivec4.curios.*} live strictly inside {@link Impl} and
 * are only class-loaded when {@code ModList.get().isLoaded("curios")} is {@code true}. Zero
 * {@link NoClassDefFoundError} when Curios is absent. Dedicated-server safe (zero client imports).</p>
 */
public final class CuriosNvgCompat {

    private static final boolean CURIOS_LOADED = ModList.get().isLoaded("curios");

    private CuriosNvgCompat() {
    }

    public static boolean isLoaded() {
        return CURIOS_LOADED;
    }

    /** Registers Curios {@link ICurioItem} behavior for all 5 NVG items during common setup. */
    public static void registerCommon() {
        if (!CURIOS_LOADED) {
            return;
        }
        try {
            Impl.registerCommon();
        } catch (final Throwable t) {
            PhysMod.LOGGER.warn("FrontMine NVG: failed to register Curios common compatibility", t);
        }
    }

    /** Returns the first equipped {@link NvgItem} in {@code entity}'s Curios slots, or {@link ItemStack#EMPTY}. */
    public static ItemStack findWornNvg(@Nullable final LivingEntity entity) {
        if (!CURIOS_LOADED || entity == null) {
            return ItemStack.EMPTY;
        }
        return Impl.findWornNvg(entity);
    }

    /** Returns {@code true} iff the exact {@code stack} reference is currently equipped in a Curios slot. */
    public static boolean isEquippedStack(@Nullable final LivingEntity entity, final ItemStack stack) {
        if (!CURIOS_LOADED || entity == null || stack.isEmpty()) {
            return false;
        }
        return Impl.isEquippedStack(entity, stack);
    }

    /** Marks the matching Curios slot dirty after server-side NBT mutations so Curios syncs to tracking clients. */
    public static void syncIfCurio(@Nullable final LivingEntity entity, final ItemStack stack) {
        if (!CURIOS_LOADED || entity == null || stack.isEmpty()) {
            return;
        }
        Impl.syncIfCurio(entity, stack);
    }

    private static final class Impl {

        private static final ICurioItem NVG_CURIO = new ICurioItem() {
            @Override
            public void curioTick(final SlotContext ctx, final ItemStack stack) {
                final LivingEntity entity = ctx.entity();
                if (entity != null) {
                    NvgItem.tickWornNvg(stack, entity.level(), entity);
                }
            }

            @Override
            public void onUnequip(final SlotContext ctx, final ItemStack newStack, final ItemStack stack) {
                final LivingEntity entity = ctx.entity();
                if (entity != null && !entity.level().isClientSide()
                        && (newStack.isEmpty() || newStack.getItem() != stack.getItem())
                        && NvgItem.isActive(stack)) {
                    NvgItem.setActive(stack, false);
                }
            }

            @Override
            public boolean canEquipFromUse(final SlotContext ctx, final ItemStack stack) {
                final LivingEntity entity = ctx.entity();
                if (entity instanceof Player player && player.isShiftKeyDown()) {
                    // Preserve Shift+RMB field battery reload when holding a BatteryItem in the other hand
                    if (player.getMainHandItem().getItem() instanceof BatteryItem
                            || player.getOffhandItem().getItem() instanceof BatteryItem) {
                        return false;
                    }
                }
                return true;
            }

            @Override
            public ICurio.SoundInfo getEquipSound(final SlotContext ctx, final ItemStack stack) {
                return new ICurio.SoundInfo(SoundEvents.ARMOR_EQUIP_IRON, 1.0f, 1.0f);
            }
        };

        static void registerCommon() {
            CuriosApi.registerCurio(ModItems.PNV10T.get(), NVG_CURIO);
            CuriosApi.registerCurio(ModItems.PVS14.get(), NVG_CURIO);
            CuriosApi.registerCurio(ModItems.PVS23.get(), NVG_CURIO);
            CuriosApi.registerCurio(ModItems.GPNVG.get(), NVG_CURIO);
            CuriosApi.registerCurio(ModItems.GPNVG_TAN.get(), NVG_CURIO);
            PhysMod.LOGGER.info("Curios detected — registered head-slot NVG compatibility for all 5 NVG units.");
        }

        static ItemStack findWornNvg(final LivingEntity entity) {
            return CuriosApi.getCuriosInventory(entity)
                    .map(handler -> handler.findFirstCurio(s -> !s.isEmpty() && s.getItem() instanceof NvgItem)
                            .map(SlotResult::stack)
                            .orElse(ItemStack.EMPTY))
                    .orElse(ItemStack.EMPTY);
        }

        static boolean isEquippedStack(final LivingEntity entity, final ItemStack stack) {
            return CuriosApi.getCuriosInventory(entity)
                    .map(handler -> handler.findFirstCurio(s -> s == stack).isPresent())
                    .orElse(false);
        }

        static void syncIfCurio(final LivingEntity entity, final ItemStack stack) {
            CuriosApi.getCuriosInventory(entity).ifPresent(handler ->
                    handler.findFirstCurio(s -> s == stack).ifPresent(result -> {
                        final SlotContext sc = result.slotContext();
                        handler.getStacksHandler(sc.identifier()).ifPresent(stacksHandler -> {
                            final int idx = sc.index();
                            if (idx >= 0 && idx < stacksHandler.getStacks().getSlots()) {
                                stacksHandler.getStacks().setStackInSlot(idx, stack);
                            }
                        });
                    })
            );
        }
    }
}
