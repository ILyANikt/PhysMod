package com.physmod.structure;

import com.physmod.util.EditorPermissions;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;

/**
 * Block item for {@link StructureAnchorBlock}. Placement/FACING behavior is inherited unchanged;
 * the only addition is sneak+RMB on an existing anchor cycling its TEMPLATE TYPE
 * (room → corridor → stairwell → elevator shaft → gate → landmark, anchor role synced;
 * vanilla skips {@code Block.use} while sneaking with an item, so the cycle is routed here).
 */
public class StructureAnchorItem extends BlockItem {

    public StructureAnchorItem(final Block block, final Properties properties) {
        super(block, properties);
    }

    @Override
    public InteractionResult useOn(final UseOnContext ctx) {
        final Level level = ctx.getLevel();
        final Player player = ctx.getPlayer();
        final BlockPos pos = ctx.getClickedPos();
        if (player != null && player.isShiftKeyDown()
                && level.getBlockState(pos).getBlock() instanceof StructureAnchorBlock) {
            if (level.isClientSide()) {
                return InteractionResult.SUCCESS;
            }
            if (EditorPermissions.canUseEditor(player) && level instanceof ServerLevel sl) {
                StructureAnchorBlock.cycleRole(sl, pos, player);
            }
            return InteractionResult.CONSUME;
        }
        return super.useOn(ctx);
    }
}
