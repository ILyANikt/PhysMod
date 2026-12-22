package com.physmod.content.rope;

import net.minecraft.network.chat.Component;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.level.Level;
import org.jetbrains.annotations.Nullable;

import java.util.List;

/**
 * Rope coupling item ({@code frontmine:rope_coupling}). Consumed when a rope is attached between two
 * holders; dropped when the rope is severed (holder broken, endpoint lost) or returned on explicit
 * detach. Mirrors the original {@code SimItems.ROPE_COUPLING} role.
 *
 * <p>Usage (client-initiated, server-validated):
 * use on holder A then holder B attaches; shift-use on a roped holder detaches.
 */
public class RopeItem extends Item {
    public RopeItem() {
        super(new Item.Properties().stacksTo(16));
    }

    @Override
    public void appendHoverText(final ItemStack stack, final @Nullable Level level, final List<Component> tooltip, final TooltipFlag flag) {
        tooltip.add(Component.translatable("item.frontmine.rope_coupling.tooltip.use"));
        tooltip.add(Component.translatable("item.frontmine.rope_coupling.tooltip.detach"));
    }
}