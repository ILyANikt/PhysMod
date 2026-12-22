package com.physmod.structure;

import com.physmod.structure.network.StructureNetwork;
import com.physmod.util.EditorPermissions;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.InteractionResultHolder;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import org.jetbrains.annotations.Nullable;

import java.util.List;

/**
 * Structure Wand ({@code frontmine:structure_wand}): the mapmaker tool for editing a Structure
 * Anchor's composite multi-box bounds (mapgen 13.1). Mirrors the Sound Configurator workflow but
 * targets {@link StructureAnchorBlockEntity#addBoundsBox}/{@link StructureAnchorBlockEntity#cutBoundsBox}.
 *
 * <p>Item NBT: {@code LinkedPos} (long BlockPos), {@code LinkedDim} (String dimension id — the link
 * only resolves against that dimension), {@code Pos1} (long BlockPos), {@code Mode}
 * (int: 0 = ADD_BOX, 1 = CUT_BOX).
 *
 * <p>Server-side {@link #useOn}:
 * <ul>
 *   <li>sneak + use on a Structure Anchor → link the wand to it;</li>
 *   <li>use on a Structure Anchor (no sneak) → open its detailed GUI;</li>
 *   <li>use on block 1 → store {@code Pos1}; use on block 2 → build the block-aligned cuboid
 *       {@code AABB(min, max+1)} and add/cut it on the linked anchor (validated: link, dimension,
 *       world bounds, build permission, per-axis span, box cap, edit cooldown — NO distance limit
 *       to the anchor, so mega-structure bounds can be drawn far away);</li>
 *   <li>sneak + use in air (or sneak + mouse wheel, see the client handler) → cycle add/cut mode.</li>
 * </ul>
 *
 * <p>H1 (v0.1.44 audit): every mutation and GUI open is strictly Creative-gated via
 * {@link EditorPermissions#canUseEditor} — {@code mayBuild()} alone would pass Survival players
 * (in 1.20.1 it is merely {@code !isSpectator()}). {@code mayBuild()} and spawn-protection
 * ({@code Level.mayInteract}) checks apply on top of the Creative gate.
 */
public class StructureConfiguratorItem extends Item {

    public static final int MODE_ADD_BOX = 0;
    public static final int MODE_CUT_BOX = 1;

    public StructureConfiguratorItem() {
        super(new Item.Properties().stacksTo(1));
    }

    public static int getMode(final ItemStack stack) {
        final CompoundTag tag = stack.getTag();
        final int mode = tag != null ? tag.getInt("Mode") : MODE_ADD_BOX;
        return mode == MODE_CUT_BOX ? MODE_CUT_BOX : MODE_ADD_BOX;
    }

    /** Cycles add → cut mode in the stack NBT (sneak+air use and the wheel C2S packet). */
    public static void toggleMode(final ItemStack stack) {
        final CompoundTag tag = stack.getOrCreateTag();
        tag.putInt("Mode", getMode(stack) == MODE_ADD_BOX ? MODE_CUT_BOX : MODE_ADD_BOX);
    }

    @Override
    public InteractionResult useOn(final UseOnContext ctx) {
        final Level level = ctx.getLevel();
        if (level.isClientSide()) {
            return InteractionResult.SUCCESS;
        }
        final Player player = ctx.getPlayer();
        if (player == null) {
            return InteractionResult.PASS;
        }
        final BlockPos pos = ctx.getClickedPos();
        final ItemStack stack = ctx.getItemInHand();
        final CompoundTag tag = stack.getOrCreateTag();

        // --- Structure Anchor target: link (sneak) or open GUI ---
        if (level.getBlockState(pos).getBlock() instanceof StructureAnchorBlock) {
            // H1 (v0.1.44 audit): in-world editor tools are strictly Creative (EditorPermissions
            // invariant) — gate BOTH the sneak-link and the openEditor branch, not just mayBuild().
            if (!EditorPermissions.canUseEditor(player)) {
                feedback(player, "message.frontmine.structure.wand.creative_only");
                return InteractionResult.CONSUME;
            }
            if (player.isShiftKeyDown()) {
                tag.putLong("LinkedPos", pos.asLong());
                tag.putString("LinkedDim", level.dimension().location().toString());
                tag.remove("Pos1");
                feedback(player, "message.frontmine.structure.wand.linked");
            } else if (player instanceof ServerPlayer sp
                    && level.getBlockEntity(pos) instanceof StructureAnchorBlockEntity be) {
                StructureNetwork.openEditor(sp, be);
            }
            return InteractionResult.CONSUME;
        }

        // --- Ordinary block: two-corner bounds selection ---
        if (!tag.contains("LinkedPos")) {
            feedback(player, "message.frontmine.structure.wand.nolink");
            return InteractionResult.CONSUME;
        }
        final BlockPos linked = BlockPos.of(tag.getLong("LinkedPos"));
        // The link belongs to its own dimension — refuse to resolve it elsewhere (kept for the return trip).
        if (tag.contains("LinkedDim")
                && !tag.getString("LinkedDim").equals(level.dimension().location().toString())) {
            feedback(player, "message.frontmine.structure.wand.wrongdim");
            return InteractionResult.CONSUME;
        }
        // Permission check precedes any world/chunk access (no synchronous chunk loads for non-builders).
        // H1 (v0.1.44 audit): strictly Creative FIRST (mayBuild() passes Survival in 1.20.1);
        // mayBuild() is kept as an additional guard on top of the Creative gate.
        if (!EditorPermissions.canUseEditor(player)) {
            feedback(player, "message.frontmine.structure.wand.creative_only");
            return InteractionResult.CONSUME;
        }
        if (!player.mayBuild()) {
            feedback(player, "message.frontmine.structure.wand.nopermission");
            return InteractionResult.CONSUME;
        }
        if (!(level instanceof ServerLevel sl) || !sl.isInWorldBounds(linked)) {
            clearLink(tag);
            feedback(player, "message.frontmine.structure.wand.lost");
            return InteractionResult.CONSUME;
        }

        // Pos1 does NOT mutate the BE — validate existence without forcing a distant chunk load.
        if (!tag.contains("Pos1")) {
            if (!sl.hasChunkAt(linked) || !(sl.getBlockEntity(linked) instanceof StructureAnchorBlockEntity)) {
                clearLink(tag);
                feedback(player, "message.frontmine.structure.wand.lost");
                return InteractionResult.CONSUME;
            }
            tag.putLong("Pos1", pos.asLong());
            feedback(player, "message.frontmine.structure.wand.pos1");
            return InteractionResult.CONSUME;
        }

        final BlockPos p1 = BlockPos.of(tag.getLong("Pos1"));
        final AABB box = new AABB(
                Math.min(p1.getX(), pos.getX()), Math.min(p1.getY(), pos.getY()), Math.min(p1.getZ(), pos.getZ()),
                Math.max(p1.getX(), pos.getX()) + 1.0, Math.max(p1.getY(), pos.getY()) + 1.0,
                Math.max(p1.getZ(), pos.getZ()) + 1.0);
        if (box.getXsize() > StructureAnchorBlockEntity.MAX_BOX_SPAN
                || box.getYsize() > StructureAnchorBlockEntity.MAX_BOX_SPAN
                || box.getZsize() > StructureAnchorBlockEntity.MAX_BOX_SPAN) {
            tag.remove("Pos1");
            feedback(player, "message.frontmine.structure.wand.toobig",
                    (int) StructureAnchorBlockEntity.MAX_BOX_SPAN);
            return InteractionResult.CONSUME;
        }

        // Rate-limit BEFORE loading the distant anchor chunk.
        if (player instanceof ServerPlayer sp && !StructureNetwork.tryEdit(sp)) {
            return InteractionResult.CONSUME;
        }
        // NO distance limit — mega-structure bounds can be drawn far from the anchor block.
        // getBlockEntity loads the anchor chunk on demand; the link is cleared only if it is gone.
        if (!(sl.getBlockEntity(linked) instanceof StructureAnchorBlockEntity be)) {
            clearLink(tag);
            feedback(player, "message.frontmine.structure.wand.lost");
            return InteractionResult.CONSUME;
        }
        // M2 (v0.1.44 audit): the anchor being mutated must be interactable — spawn protection /
        // block-interaction protection (OP bypass included) applies on top of Creative + mayBuild.
        // Pos1 is kept so the selection can be retried once the player leaves the protected area.
        if (!sl.mayInteract(player, linked)) {
            feedback(player, "message.frontmine.structure.wand.nopermission");
            return InteractionResult.CONSUME;
        }
        tag.remove("Pos1");
        if (getMode(stack) == MODE_CUT_BOX) {
            final int result = be.cutBoundsBox(box);
            if (result == 1) {
                feedback(player, "message.frontmine.structure.wand.cut");
            } else if (result == -1) {
                feedback(player, "message.frontmine.structure.wand.cap");
            } else {
                feedback(player, "message.frontmine.structure.wand.cut_empty");
            }
        } else if (be.addBoundsBox(box)) {
            feedback(player, "message.frontmine.structure.wand.added");
        } else {
            feedback(player, "message.frontmine.structure.wand.cap");
        }
        return InteractionResult.CONSUME;
    }

    @Override
    public InteractionResultHolder<ItemStack> use(final Level level, final Player player, final InteractionHand hand) {
        final ItemStack stack = player.getItemInHand(hand);
        if (level.isClientSide()) {
            return InteractionResultHolder.success(stack);
        }
        if (player.isShiftKeyDown()) {
            // H1 (v0.1.44 audit): same Creative gate as the wheel C2S packet — the sneak+air
            // toggle is its server-side twin and must not be a Survival bypass.
            if (!EditorPermissions.canUseEditor(player)) {
                feedback(player, "message.frontmine.structure.wand.creative_only");
                return InteractionResultHolder.consume(stack);
            }
            toggleMode(stack);
            feedback(player, getMode(stack) == MODE_CUT_BOX
                    ? "message.frontmine.structure.wand.mode.cut"
                    : "message.frontmine.structure.wand.mode.add");
            return InteractionResultHolder.consume(stack);
        }
        return InteractionResultHolder.pass(stack);
    }

    @Override
    public void appendHoverText(final ItemStack stack, @Nullable final Level level,
                                final List<Component> tooltip, final TooltipFlag flag) {
        tooltip.add(Component.translatable(getMode(stack) == MODE_CUT_BOX
                ? "item.frontmine.structure_wand.tooltip.mode.cut"
                : "item.frontmine.structure_wand.tooltip.mode.add"));
        final CompoundTag tag = stack.getTag();
        if (tag != null && tag.contains("LinkedPos")) {
            final BlockPos linked = BlockPos.of(tag.getLong("LinkedPos"));
            tooltip.add(Component.translatable("item.frontmine.structure_wand.tooltip.linked",
                    linked.getX(), linked.getY(), linked.getZ()));
        } else {
            tooltip.add(Component.translatable("item.frontmine.structure_wand.tooltip.nolink"));
        }
        tooltip.add(Component.translatable("item.frontmine.structure_wand.tooltip.use"));
    }

    private static void clearLink(final CompoundTag tag) {
        tag.remove("LinkedPos");
        tag.remove("LinkedDim");
        tag.remove("Pos1");
    }

    private static void feedback(final Player player, final String key, final Object... args) {
        player.displayClientMessage(Component.translatable(key, args), true);
    }
}
