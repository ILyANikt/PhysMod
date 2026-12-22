package com.physmod.loot.item;

import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Rarity;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.level.Level;
import org.jetbrains.annotations.Nullable;

import java.util.List;

/**
 * Creative-only mapmaker tool for creating and editing {@code LootSpotEntity} instances in-world.
 *
 * <p>Interactions are driven by {@code LootClientHandler} (so clicks work cleanly on both active
 * and cooldown/inactive spots, and on moving VS2 ships) and strictly gated to Creative mode
 * ({@code EditorPermissions.canUseEditor}) on both client and server in
 * {@code C2SRequestLootSpotEditPacket} / {@code C2SCreateLootSpotPacket}:
 * <ul>
 *   <li>RMB on a block: opens Inventory Item Picker to spawn a new Loot Spot with full NBT.</li>
 *   <li>RMB on a spot: opens the full {@code LootSpotEditorScreen}.</li>
 *   <li>Shift + RMB on a spot: opens the in-world 3D {@code LootGizmoScreen}.</li>
 * </ul>
 */
public class LootSpotEditorItem extends Item {

    public LootSpotEditorItem() {
        super(new Item.Properties().stacksTo(1).rarity(Rarity.UNCOMMON));
    }

    @Override
    public void appendHoverText(
            final ItemStack stack,
            @Nullable final Level level,
            final List<Component> tooltip,
            final TooltipFlag flag
    ) {
        tooltip.add(Component.translatable("tooltip.frontmine.loot_spot_editor.line1")
                .withStyle(ChatFormatting.GRAY));
        tooltip.add(Component.translatable("tooltip.frontmine.loot_spot_editor.line2")
                .withStyle(ChatFormatting.DARK_AQUA));
    }
}
