package com.physmod.lights.item;

import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.InteractionResultHolder;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Rarity;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.Level;
import org.jetbrains.annotations.Nullable;

import java.util.List;

/**
 * Creative-only mapmaker tool ({@code frontmine:light_editor}) for placing, inspecting, and
 * editing decorative Custom Lights in-world.
 *
 * <p>Interactions are handled client-side (gated strictly by
 * {@link com.physmod.util.EditorPermissions#canUseEditor}) and validated server-side:
 * <ul>
 *   <li>Holding the item in Creative displays 3D light origin frames, direction arrows, and ID labels.</li>
 *   <li>Right-click (air or aimed light): opens the docked Light Editor focused on the aimed light.</li>
 *   <li>Shift + Right-click (block or air): spawns a new light at the hit point (or 3 blocks ahead,
 *       auto-attaching to VS2 ships) and immediately opens the editor on it.</li>
 * </ul>
 */
public class LightEditorItem extends Item {

    public LightEditorItem() {
        super(new Item.Properties().stacksTo(1).rarity(Rarity.UNCOMMON));
    }

    @Override
    public InteractionResult useOn(final UseOnContext ctx) {
        // Prevent vanilla block interaction / placement side effects while holding the Creative wand
        final Player p = ctx.getPlayer();
        if (p != null && com.physmod.util.EditorPermissions.canUseEditor(p)) {
            return InteractionResult.sidedSuccess(ctx.getLevel().isClientSide());
        }
        return InteractionResult.PASS;
    }

    @Override
    public InteractionResultHolder<ItemStack> use(final Level level, final Player player, final InteractionHand hand) {
        final ItemStack stack = player.getItemInHand(hand);
        if (com.physmod.util.EditorPermissions.canUseEditor(player)) {
            return InteractionResultHolder.sidedSuccess(stack, level.isClientSide());
        }
        return InteractionResultHolder.pass(stack);
    }

    @Override
    public void appendHoverText(
            final ItemStack stack,
            @Nullable final Level level,
            final List<Component> tooltip,
            final TooltipFlag flag
    ) {
        tooltip.add(Component.translatable("tooltip.frontmine.light_editor.line1")
                .withStyle(ChatFormatting.GRAY));
        tooltip.add(Component.translatable("tooltip.frontmine.light_editor.line2")
                .withStyle(ChatFormatting.GOLD));
    }
}
