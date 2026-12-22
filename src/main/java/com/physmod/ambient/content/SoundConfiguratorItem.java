package com.physmod.ambient.content;

import com.physmod.ambient.network.AmbientNetwork;
import com.physmod.ambient.play.SoundPlayerSavedData;
import com.physmod.ambient.zone.AmbientZone;
import com.physmod.config.PhysModServerConfig;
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
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Locale;

/**
 * Sound Configurator wand: the mapmaker tool for editing a Sound Player's composite zones.
 *
 * <p>Item NBT: {@code LinkedPos} (long BlockPos), {@code LinkedDim} (String dimension id — the link
 * is only resolved against that dimension, audit S6), {@code Pos1} (long BlockPos), {@code Mode}
 * (int: 0 = add, 1 = cut, 2 = point source).
 *
 * <p><b>Server-side {@link #useOn}</b> (the original's C2S "sync wand area" was a client-side no-op
 * bug; here the server mutates the linked block entity directly):
 * <ul>
 *   <li>sneak + use on a Sound Player → link the wand to it;</li>
 *   <li>use on a Sound Player (no sneak) → open its GUI;</li>
 *   <li>use on block 1 → store {@code Pos1}; use on block 2 → build the block-aligned cuboid
 *       {@code AABB(min, max+1)} and add/cut it on the linked BE (validated: link, world bounds,
 *       build permission, per-axis span, zone cap — NO distance limit to the Sound Player block,
 *       so mega-zones can be drawn thousands of blocks away);</li>
 *   <li>point-source mode: use on any block → the exact click location becomes the linked player's
 *       3D sound origin; use in air → a point 6 blocks along the look vector (mid-air source);</li>
 *   <li>sneak + use in air (or sneak + mouse wheel, see the client handler) → cycle add/cut/source mode.</li>
 * </ul>
 *
 * <p>Zone outlines are highlighted with server particles ({@code PlaybackEngine.maybeHighlightWand})
 * while the wand is held; clients with the mod additionally get the precise line render
 * ({@code ClientZoneHighlightRenderer}).
 */
public class SoundConfiguratorItem extends Item {

    public static final int MODE_ADD = 0;
    public static final int MODE_CUT = 1;
    /** Point-source mode: use on a block / in air sets the linked player's exact 3D sound origin. */
    public static final int MODE_SOURCE = 2;

    public SoundConfiguratorItem() {
        super(new Item.Properties().stacksTo(1));
    }

    public static int getMode(final ItemStack stack) {
        final CompoundTag tag = stack.getTag();
        final int mode = tag != null ? tag.getInt("Mode") : MODE_ADD;
        return mode == MODE_CUT || mode == MODE_SOURCE ? mode : MODE_ADD;
    }

    /** Cycles add → cut → source mode in the stack NBT (sneak+air use and the wheel C2S packet). */
    public static void toggleMode(final ItemStack stack) {
        final CompoundTag tag = stack.getOrCreateTag();
        tag.putInt("Mode", (getMode(stack) + 1) % 3);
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

        // --- Sound Player target: link (sneak) or open GUI ---
        if (level.getBlockState(pos).getBlock() instanceof SoundPlayerBlock) {
            if (player.isShiftKeyDown()) {
                tag.putLong("LinkedPos", pos.asLong());
                // S6: remember the dimension so the link never resolves against another level.
                tag.putString("LinkedDim", level.dimension().location().toString());
                tag.remove("Pos1");
                feedback(player, "message.frontmine.ambient.wand.linked");
            } else if (player instanceof ServerPlayer sp
                    && level.getBlockEntity(pos) instanceof SoundPlayerBlockEntity be) {
                SoundPlayerBlock.openGui(sp, be);
            }
            return InteractionResult.CONSUME;
        }

        // --- Ordinary block: two-corner zone selection ---
        if (!tag.contains("LinkedPos")) {
            feedback(player, "message.frontmine.ambient.wand.nolink");
            return InteractionResult.CONSUME;
        }
        final BlockPos linked = BlockPos.of(tag.getLong("LinkedPos"));
        // S6: the link belongs to its own dimension — refuse to resolve it against the current
        // level when the player travelled elsewhere (the link is kept for the return trip).
        if (tag.contains("LinkedDim")
                && !tag.getString("LinkedDim").equals(level.dimension().location().toString())) {
            feedback(player, "message.frontmine.ambient.wand.wrongdim");
            return InteractionResult.CONSUME;
        }
        // B1 (audit): permission check MUST precede any world/chunk access so players without build
        // rights cannot synchronously load arbitrary unloaded chunks or wipe wand tags.
        if (!player.mayBuild()) {
            feedback(player, "message.frontmine.ambient.wand.nopermission");
            return InteractionResult.CONSUME;
        }
        if (!(level instanceof ServerLevel sl) || !sl.isInWorldBounds(linked)) {
            tag.remove("LinkedPos");
            tag.remove("LinkedDim");
            tag.remove("Pos1");
            feedback(player, "message.frontmine.ambient.wand.lost");
            return InteractionResult.CONSUME;
        }

        // --- Point-source mode: the exact click location becomes the linked player's sound origin ---
        // (may sit on a block face or in the air above it; no Pos1/Pos1 corner selection involved).
        if (getMode(stack) == MODE_SOURCE) {
            if (player instanceof ServerPlayer sp && !AmbientNetwork.tryEdit(sp)) {
                return InteractionResult.CONSUME;
            }
            if (!(sl.getBlockEntity(linked) instanceof SoundPlayerBlockEntity be)) {
                tag.remove("LinkedPos");
                tag.remove("LinkedDim");
                tag.remove("Pos1");
                feedback(player, "message.frontmine.ambient.wand.lost");
                return InteractionResult.CONSUME;
            }
            final Vec3 hit = ctx.getClickLocation();
            be.setPointSource(true, hit.x, hit.y, hit.z);
            tag.remove("Pos1");
            feedback(player, "message.frontmine.ambient.wand.source_set",
                    fmtCoord(hit.x), fmtCoord(hit.y), fmtCoord(hit.z));
            return InteractionResult.CONSUME;
        }

        // W2 (audit): Pos1 does NOT mutate the BE — validate existence via SoundPlayerSavedData
        // without forcing a synchronous distant chunk load. Fall back to getBlockEntity only if the
        // player's chunk is already loaded (e.g. legacy BE not yet in SavedData).
        if (!tag.contains("Pos1")) {
            final boolean known = SoundPlayerSavedData.get(sl).getEntry(linked) != null
                    || (sl.hasChunkAt(linked) && sl.getBlockEntity(linked) instanceof SoundPlayerBlockEntity);
            if (!known) {
                tag.remove("LinkedPos");
                tag.remove("LinkedDim");
                feedback(player, "message.frontmine.ambient.wand.lost");
                return InteractionResult.CONSUME;
            }
            tag.putLong("Pos1", pos.asLong());
            feedback(player, "message.frontmine.ambient.wand.pos1");
            return InteractionResult.CONSUME;
        }

        final BlockPos p1 = BlockPos.of(tag.getLong("Pos1"));
        final AABB box = new AABB(
                Math.min(p1.getX(), pos.getX()), Math.min(p1.getY(), pos.getY()), Math.min(p1.getZ(), pos.getZ()),
                Math.max(p1.getX(), pos.getX()) + 1.0, Math.max(p1.getY(), pos.getY()) + 1.0,
                Math.max(p1.getZ(), pos.getZ()) + 1.0);
        final int maxSpan = PhysModServerConfig.getAmbientPlayMaxZoneSpan();
        if (box.getXsize() > maxSpan || box.getYsize() > maxSpan || box.getZsize() > maxSpan) {
            tag.remove("Pos1");
            feedback(player, "message.frontmine.ambient.wand.toobig", maxSpan);
            return InteractionResult.CONSUME;
        }

        // W2 (audit): rate-limit BEFORE loading the distant anchor chunk.
        if (player instanceof ServerPlayer sp && !AmbientNetwork.tryEdit(sp)) {
            return InteractionResult.CONSUME;
        }
        // Round 10: NO distance limit and NO !hasChunkAt rejection — mega-zones can be set thousands
        // of blocks away from the Sound Player block. ServerLevel.getBlockEntity loads the anchor
        // chunk on demand; the link is cleared ONLY if the block was actually destroyed.
        if (!(sl.getBlockEntity(linked) instanceof SoundPlayerBlockEntity be)) {
            tag.remove("LinkedPos");
            tag.remove("LinkedDim");
            tag.remove("Pos1");
            feedback(player, "message.frontmine.ambient.wand.lost");
            return InteractionResult.CONSUME;
        }
        final AmbientZone zone = new AmbientZone(box);
        final boolean cut = getMode(stack) == MODE_CUT;
        final boolean ok = cut ? be.getZoneSet().cut(zone) : be.getZoneSet().add(zone);
        tag.remove("Pos1");
        if (ok) {
            be.markChanged();
            feedback(player, cut ? "message.frontmine.ambient.wand.cut" : "message.frontmine.ambient.wand.added");
        } else {
            feedback(player, "message.frontmine.ambient.wand.cap");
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
            toggleMode(stack);
            final int mode = getMode(stack);
            feedback(player, mode == MODE_CUT ? "message.frontmine.ambient.wand.mode.cut"
                    : mode == MODE_SOURCE ? "message.frontmine.ambient.wand.mode.source"
                    : "message.frontmine.ambient.wand.mode.add");
            return InteractionResultHolder.consume(stack);
        }
        // Point-source mode + right-click AIR: place the sound origin 6 blocks along the look vector
        // (a true mid-air point — no block hit required).
        final CompoundTag tag = stack.getOrCreateTag();
        // L-5 (v0.1.42 audit): SOURCE mode air-use without a link should say so (matches useOn).
        if (getMode(stack) == MODE_SOURCE && !tag.contains("LinkedPos")) {
            feedback(player, "message.frontmine.ambient.wand.nolink");
            return InteractionResultHolder.consume(stack);
        }
        if (getMode(stack) == MODE_SOURCE && tag.contains("LinkedPos")) {
            if (tag.contains("LinkedDim")
                    && !tag.getString("LinkedDim").equals(level.dimension().location().toString())) {
                feedback(player, "message.frontmine.ambient.wand.wrongdim");
                return InteractionResultHolder.consume(stack);
            }
            if (!player.mayBuild()) {
                feedback(player, "message.frontmine.ambient.wand.nopermission");
                return InteractionResultHolder.consume(stack);
            }
            final BlockPos linked = BlockPos.of(tag.getLong("LinkedPos"));
            if (!(level instanceof ServerLevel sl) || !sl.isInWorldBounds(linked)) {
                tag.remove("LinkedPos");
                tag.remove("LinkedDim");
                tag.remove("Pos1");
                feedback(player, "message.frontmine.ambient.wand.lost");
                return InteractionResultHolder.consume(stack);
            }
            if (player instanceof ServerPlayer sp && !AmbientNetwork.tryEdit(sp)) {
                return InteractionResultHolder.consume(stack);
            }
            if (!(sl.getBlockEntity(linked) instanceof SoundPlayerBlockEntity be)) {
                tag.remove("LinkedPos");
                tag.remove("LinkedDim");
                tag.remove("Pos1");
                feedback(player, "message.frontmine.ambient.wand.lost");
                return InteractionResultHolder.consume(stack);
            }
            final Vec3 air = player.getEyePosition().add(player.getViewVector(1.0F).scale(6.0));
            be.setPointSource(true, air.x, air.y, air.z);
            feedback(player, "message.frontmine.ambient.wand.source_set",
                    fmtCoord(air.x), fmtCoord(air.y), fmtCoord(air.z));
            return InteractionResultHolder.consume(stack);
        }
        return InteractionResultHolder.pass(stack);
    }

    @Override
    public void appendHoverText(final ItemStack stack, @Nullable final Level level,
                                final List<Component> tooltip, final TooltipFlag flag) {
        final int mode = getMode(stack);
        tooltip.add(Component.translatable(mode == MODE_CUT
                ? "item.frontmine.sound_configurator.tooltip.mode.cut"
                : mode == MODE_SOURCE
                ? "item.frontmine.sound_configurator.tooltip.mode.source"
                : "item.frontmine.sound_configurator.tooltip.mode.add"));
        final CompoundTag tag = stack.getTag();
        if (tag != null && tag.contains("LinkedPos")) {
            final BlockPos linked = BlockPos.of(tag.getLong("LinkedPos"));
            tooltip.add(Component.translatable("item.frontmine.sound_configurator.tooltip.linked",
                    linked.getX(), linked.getY(), linked.getZ()));
            // Show the linked player's current point source when set (client BE lookup only reads
            // already-loaded chunks; dimension-guarded so a foreign link never shows stale data).
            if (level != null
                    && (!tag.contains("LinkedDim")
                            || tag.getString("LinkedDim").equals(level.dimension().location().toString()))
                    && level.getBlockEntity(linked) instanceof SoundPlayerBlockEntity be
                    && be.hasPointSource()) {
                tooltip.add(Component.translatable("item.frontmine.sound_configurator.tooltip.point",
                        fmtCoord(be.getPointX()), fmtCoord(be.getPointY()), fmtCoord(be.getPointZ())));
            }
        } else {
            tooltip.add(Component.translatable("item.frontmine.sound_configurator.tooltip.nolink"));
        }
        tooltip.add(Component.translatable("item.frontmine.sound_configurator.tooltip.use"));
    }

    /** Locale-stable 2-decimal coordinate formatting for feedback / tooltips. */
    private static String fmtCoord(final double v) {
        return String.format(Locale.ROOT, "%.2f", v);
    }

    private static void feedback(final Player player, final String key, final Object... args) {
        player.displayClientMessage(Component.translatable(key, args), true);
    }
}