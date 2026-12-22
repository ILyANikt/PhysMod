package com.physmod.postfx.content;

import com.physmod.ambient.zone.AmbientZone;
import com.physmod.ambient.zone.ZoneSet;
import com.physmod.config.PhysModServerConfig;
import com.physmod.postfx.data.VisualFieldSavedData;
import com.physmod.postfx.model.VisualFieldConfig;
import com.physmod.postfx.network.PostFxNetwork;
import com.physmod.postfx.play.PostFxServerEngine;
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
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.phys.AABB;
import org.jetbrains.annotations.Nullable;

import java.util.List;

/**
 * Visual Configurator wand ({@code frontmine:visual_configurator}): strictly Creative-only CSG zone
 * editor for {@link VisualFieldBlock}.
 *
 * <p>Mirrors {@link com.physmod.ambient.content.SoundConfiguratorItem} with unloaded-chunk support
 * via {@link VisualFieldSavedData} (never forces distant chunk loads):
 * <ul>
 *   <li>{@code Shift + RMB} on a Visual Field → link the wand ({@code LinkedPos}/{@code LinkedDim}).</li>
 *   <li>{@code RMB} on a Visual Field → open its editor/summary.</li>
 *   <li>{@code RMB} on two corners → add or cut a block-aligned cuboid on the linked Visual Field.</li>
 *   <li>{@code Shift + RMB} in air (or {@code Shift + wheel} on client) → toggle Add/Cut mode.</li>
 * </ul>
 */
public class VisualConfiguratorItem extends Item {

    public static final int MODE_ADD = 0;
    public static final int MODE_CUT = 1;

    public VisualConfiguratorItem() {
        super(new Item.Properties().stacksTo(1));
    }

    public static int getMode(final ItemStack stack) {
        final CompoundTag tag = stack.getTag();
        return tag != null && tag.getInt("Mode") == MODE_CUT ? MODE_CUT : MODE_ADD;
    }

    /** Toggles add/cut mode in stack NBT (used by sneak+air use and C2S wheel packet). */
    public static void toggleMode(final ItemStack stack) {
        final CompoundTag tag = stack.getOrCreateTag();
        tag.putInt("Mode", getMode(stack) == MODE_CUT ? MODE_ADD : MODE_CUT);
    }

    @Override
    public InteractionResult useOn(final UseOnContext ctx) {
        final Player player = ctx.getPlayer();
        if (!EditorPermissions.canUseEditor(player) || !player.isAlive() || !player.mayBuild()) {
            return InteractionResult.PASS;
        }
        final Level level = ctx.getLevel();
        if (level.isClientSide()) {
            return InteractionResult.SUCCESS;
        }
        final BlockPos pos = ctx.getClickedPos();
        final ItemStack stack = ctx.getItemInHand();
        final CompoundTag tag = stack.getOrCreateTag();

        // --- Visual Field target: link (sneak) or open editor ---
        if (level.getBlockState(pos).getBlock() instanceof VisualFieldBlock) {
            if (player.isShiftKeyDown()) {
                tag.putLong("LinkedPos", pos.asLong());
                tag.putString("LinkedDim", level.dimension().location().toString());
                tag.remove("Pos1");
                feedback(player, "message.frontmine.postfx.wand.linked", pos.getX(), pos.getY(), pos.getZ());
            } else if (player instanceof ServerPlayer sp
                    && level.getBlockEntity(pos) instanceof VisualFieldBlockEntity be) {
                VisualFieldBlock.openEditor(sp, be);
            }
            return InteractionResult.CONSUME;
        }

        // --- Ordinary block: two-corner zone selection ---
        if (!tag.contains("LinkedPos")) {
            feedback(player, "message.frontmine.postfx.wand.nolink");
            return InteractionResult.CONSUME;
        }
        final BlockPos linked = BlockPos.of(tag.getLong("LinkedPos"));
        if (tag.contains("LinkedDim")
                && !tag.getString("LinkedDim").equals(level.dimension().location().toString())) {
            feedback(player, "message.frontmine.postfx.wand.wrongdim");
            return InteractionResult.CONSUME;
        }
        if (!(level instanceof ServerLevel sl) || !sl.isInWorldBounds(linked)) {
            clearLink(tag);
            feedback(player, "message.frontmine.postfx.wand.lost");
            return InteractionResult.CONSUME;
        }

        final boolean chunkLoaded = sl.hasChunkAt(linked);
        final BlockEntity rawBe = chunkLoaded ? sl.getBlockEntity(linked) : null;
        if (chunkLoaded && !(rawBe instanceof VisualFieldBlockEntity)) {
            VisualFieldSavedData.remove(sl, linked);
            PostFxServerEngine.invalidateAll();
            clearLink(tag);
            feedback(player, "message.frontmine.postfx.wand.lost");
            return InteractionResult.CONSUME;
        }
        final VisualFieldBlockEntity loadedBe = rawBe instanceof VisualFieldBlockEntity vbe ? vbe : null;
        final VisualFieldSavedData savedData = VisualFieldSavedData.get(sl);
        final VisualFieldSavedData.Entry existing = savedData.getByPos(linked);

        // First corner: validate existence without loading distant chunks
        if (!tag.contains("Pos1")) {
            if (existing == null && loadedBe == null) {
                clearLink(tag);
                feedback(player, "message.frontmine.postfx.wand.lost");
                return InteractionResult.CONSUME;
            }
            tag.putLong("Pos1", pos.asLong());
            feedback(player, "message.frontmine.postfx.wand.pos1", pos.getX(), pos.getY(), pos.getZ());
            return InteractionResult.CONSUME;
        }

        final BlockPos p1 = BlockPos.of(tag.getLong("Pos1"));
        final AABB box = new AABB(
                Math.min(p1.getX(), pos.getX()), Math.min(p1.getY(), pos.getY()), Math.min(p1.getZ(), pos.getZ()),
                Math.max(p1.getX(), pos.getX()) + 1.0, Math.max(p1.getY(), pos.getY()) + 1.0,
                Math.max(p1.getZ(), pos.getZ()) + 1.0);
        final int maxSpan = Math.max(64, PhysModServerConfig.getAmbientPlayMaxZoneSpan());
        if (box.getXsize() > maxSpan || box.getYsize() > maxSpan || box.getZsize() > maxSpan) {
            tag.remove("Pos1");
            feedback(player, "message.frontmine.postfx.wand.toobig", maxSpan);
            return InteractionResult.CONSUME;
        }

        if (player instanceof ServerPlayer sp && !PostFxNetwork.tryEdit(sp)) {
            return InteractionResult.CONSUME;
        }

        // Apply to loaded BE directly, OR to SavedData when the anchor chunk is unloaded!
        final AmbientZone zone = new AmbientZone(box);
        final boolean cut = getMode(stack) == MODE_CUT;
        tag.remove("Pos1");

        if (loadedBe != null) {
            final boolean ok = cut ? loadedBe.getZoneSet().cut(zone) : loadedBe.getZoneSet().add(zone);
            if (ok) {
                loadedBe.markChanged();
                feedback(player, cut ? "message.frontmine.postfx.wand.cut" : "message.frontmine.postfx.wand.added",
                        loadedBe.getZoneSet().size());
            } else {
                feedback(player, "message.frontmine.postfx.wand.cap", ZoneSet.MAX_ZONES);
            }
            return InteractionResult.CONSUME;
        }

        if (existing != null) {
            final ZoneSet copy = existing.zones().copy();
            final boolean ok = cut ? copy.cut(zone) : copy.add(zone);
            if (ok) {
                final VisualFieldConfig cfg = existing.config();
                final VisualFieldSavedData.Entry updated = VisualFieldSavedData.upsertRaw(sl, linked, copy, cfg);
                if (updated == null) {
                    PostFxServerEngine.invalidateAll();
                    clearLink(tag);
                    feedback(player, "message.frontmine.postfx.wand.lost");
                    return InteractionResult.CONSUME;
                }
                PostFxServerEngine.invalidateAll();
                feedback(player, cut ? "message.frontmine.postfx.wand.cut" : "message.frontmine.postfx.wand.added",
                        copy.size());
            } else {
                feedback(player, "message.frontmine.postfx.wand.cap", ZoneSet.MAX_ZONES);
            }
            return InteractionResult.CONSUME;
        }

        clearLink(tag);
        feedback(player, "message.frontmine.postfx.wand.lost");
        return InteractionResult.CONSUME;
    }

    @Override
    public InteractionResultHolder<ItemStack> use(final Level level, final Player player, final InteractionHand hand) {
        final ItemStack stack = player.getItemInHand(hand);
        if (!EditorPermissions.canUseEditor(player)) {
            return InteractionResultHolder.pass(stack);
        }
        if (level.isClientSide()) {
            return InteractionResultHolder.success(stack);
        }
        if (player.isShiftKeyDown()) {
            toggleMode(stack);
            feedback(player, getMode(stack) == MODE_CUT
                    ? "message.frontmine.postfx.wand.mode.cut"
                    : "message.frontmine.postfx.wand.mode.add");
            return InteractionResultHolder.consume(stack);
        }
        return InteractionResultHolder.pass(stack);
    }

    @Override
    public void appendHoverText(final ItemStack stack, @Nullable final Level level,
                                final List<Component> tooltip, final TooltipFlag flag) {
        tooltip.add(Component.translatable(getMode(stack) == MODE_CUT
                ? "item.frontmine.visual_configurator.tooltip.mode.cut"
                : "item.frontmine.visual_configurator.tooltip.mode.add"));
        final CompoundTag tag = stack.getTag();
        if (tag != null && tag.contains("LinkedPos")) {
            final BlockPos linked = BlockPos.of(tag.getLong("LinkedPos"));
            final String dim = tag.contains("LinkedDim") ? tag.getString("LinkedDim") : "";
            tooltip.add(Component.translatable("item.frontmine.visual_configurator.tooltip.linked",
                    linked.getX(), linked.getY(), linked.getZ(), dim));
        } else {
            tooltip.add(Component.translatable("item.frontmine.visual_configurator.tooltip.nolink"));
        }
        tooltip.add(Component.translatable("item.frontmine.visual_configurator.tooltip.use"));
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
