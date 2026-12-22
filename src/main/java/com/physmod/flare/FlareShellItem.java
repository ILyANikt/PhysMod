package com.physmod.flare;

import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.level.Level;
import org.jetbrains.annotations.Nullable;

import java.util.List;

/**
 * Signal flare shell cartridge ({@code frontmine:<color>_flare_shell}, 6 {@link FlareColor} variants).
 *
 * <p>Stacks to 16, carries a color-coded tooltip (with an IR / NVG notice for {@link FlareColor#IR}),
 * and uses {@code tintIndex == 0} for hull tinting on the client. Dedicated-server safe (zero client imports).
 */
public class FlareShellItem extends Item {

    private final FlareColor flareColor;

    public FlareShellItem(final FlareColor flareColor) {
        super(new Item.Properties().stacksTo(16));
        this.flareColor = flareColor == null ? FlareColor.RED : flareColor;
    }

    public FlareColor getFlareColor() {
        return this.flareColor;
    }

    @Override
    public void appendHoverText(
            final ItemStack stack,
            @Nullable final Level level,
            final List<Component> tooltip,
            final TooltipFlag flag
    ) {
        final Component colorName = Component.translatable(this.flareColor.translationKey())
                .withStyle(Style.EMPTY.withColor(this.flareColor.rgb()));
        tooltip.add(Component.translatable("tooltip.frontmine.flare_shell.color", colorName)
                .withStyle(ChatFormatting.GRAY));
        if (this.flareColor.isInfrared()) {
            tooltip.add(Component.translatable("tooltip.frontmine.flare_shell.ir")
                    .withStyle(ChatFormatting.GREEN));
        }
        tooltip.add(Component.translatable("tooltip.frontmine.flare_shell.hint")
                .withStyle(ChatFormatting.DARK_GRAY));
    }
}
