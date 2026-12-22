package com.physmod.nvg;

import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResultHolder;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.level.Level;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.DistExecutor;
import org.jetbrains.annotations.Nullable;

import java.util.List;

/**
 * Modern Digital Military Tactical Binoculars ({@code frontmine:binoculars}).
 *
 * <p>Holding right-click raises an optical 2x–20x scroll-zoom viewport with Day, Digital NVG P45,
 * and FLIR Thermal channels plus a network-synced 512-block IR Laser Rangefinder whose beam and
 * target dot are visible to all players using NVG or IR optics. Releasing right-click lowers the
 * binoculars; the last rangefinder measurement persists on the HUD. Dedicated-server safe (zero
 * client imports).</p>
 */
public class BinocularsItem extends Item {

    public BinocularsItem() {
        super(new Item.Properties().stacksTo(1));
    }

    /** Returns {@code true} iff {@code entity} is holding a {@link BinocularsItem} in either hand. */
    public static boolean isHoldingBinoculars(@Nullable final LivingEntity entity) {
        if (entity == null) {
            return false;
        }
        return entity.getMainHandItem().getItem() instanceof BinocularsItem
                || entity.getOffhandItem().getItem() instanceof BinocularsItem;
    }

    /**
     * Sustained "using" state (spyglass-like): while RMB is held the entity keeps {@code useItem} set,
     * so vanilla does NOT re-send the use packet every tick (which previously made remote clients see
     * a repeated arm-swing "use" animation instead of a held binoculars pose).
     */
    @Override
    public int getUseDuration(final ItemStack stack) {
        return 72000;
    }

    @Override
    public net.minecraft.world.item.UseAnim getUseAnimation(final ItemStack stack) {
        return net.minecraft.world.item.UseAnim.SPYGLASS;
    }

    @Override
    public InteractionResultHolder<ItemStack> use(
            final Level level,
            final Player player,
            final InteractionHand hand
    ) {
        final ItemStack stack = player.getItemInHand(hand);
        if (level.isClientSide()) {
            DistExecutor.unsafeRunWhenOn(Dist.CLIENT,
                    () -> () -> com.physmod.nvg.client.ClientBinocularsManager.enterFromUse(hand));
        }
        player.startUsingItem(hand);
        return InteractionResultHolder.consume(stack);
    }

    @Override
    public void appendHoverText(
            final ItemStack stack,
            @Nullable final Level level,
            final List<Component> tooltip,
            final TooltipFlag flag
    ) {
        tooltip.add(Component.translatable("tooltip.frontmine.binoculars.line1")
                .withStyle(ChatFormatting.AQUA));
        tooltip.add(Component.translatable("tooltip.frontmine.binoculars.line2")
                .withStyle(ChatFormatting.GREEN));
        tooltip.add(Component.translatable("tooltip.frontmine.binoculars.line3")
                .withStyle(ChatFormatting.GRAY));
    }
}
