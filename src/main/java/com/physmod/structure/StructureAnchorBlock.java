package com.physmod.structure;

import com.physmod.registry.ModBlockEntities;
import com.physmod.registry.ModItems;
import com.physmod.structure.network.StructureNetwork;
import com.physmod.util.EditorPermissions;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BaseEntityBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.HorizontalDirectionalBlock;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityTicker;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.StateDefinition;
import net.minecraft.world.level.block.state.properties.DirectionProperty;
import net.minecraft.world.level.material.PushReaction;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.EntityCollisionContext;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jetbrains.annotations.Nullable;

/**
 * Invisible, pass-through technical anchor block ({@code frontmine:structure_anchor}) carrying a
 * {@link StructureAnchorBlockEntity} with relative templates for bound Loot Spots and Custom Lights.
 *
 * <p>Because all templates live inside the block's NBT and the block exposes a standard horizontal
 * {@link #FACING} property implementing {@link #rotate} and {@link #mirror}, copying, pasting,
 * or rotating a structure via WorldEdit ({@code //copy}, {@code //paste}, {@code //rotate}),
 * vanilla {@code /clone}, Structure Blocks, or a future 3D procedural map generator automatically
 * clones, rotates, spawns, and cleans up every bound Loot Spot and Custom Light at its exact
 * relative offset. Note: horizontal {@link #FACING} encodes 0/90/180/270° rotations around +Y
 * (not mirror reflections).
 */
public class StructureAnchorBlock extends BaseEntityBlock {

    public static final DirectionProperty FACING = HorizontalDirectionalBlock.FACING;
    private static final VoxelShape EDITOR_SHAPE = Block.box(4.0, 4.0, 4.0, 12.0, 12.0, 12.0);

    public StructureAnchorBlock() {
        super(Properties.of()
                .noCollission()
                .noOcclusion()
                .noLootTable()
                .strength(-1.0f, 3600000.0f)
                .pushReaction(PushReaction.DESTROY));
        this.registerDefaultState(this.stateDefinition.any().setValue(FACING, Direction.NORTH));
    }

    @Override
    protected void createBlockStateDefinition(final StateDefinition.Builder<Block, BlockState> builder) {
        builder.add(FACING);
    }

    @Nullable
    @Override
    public BlockState getStateForPlacement(final BlockPlaceContext ctx) {
        return this.defaultBlockState().setValue(FACING, ctx.getHorizontalDirection().getOpposite());
    }

    /**
     * Mapgen 13.1: Creative-only editor interaction. RMB opens the detailed anchor GUI (via an
     * S2C snapshot packet); sneak+RMB cycles the TEMPLATE TYPE through all growable kinds
     * (room → corridor → stairwell → elevator shaft → gate → landmark) with action-bar feedback,
     * keeping the anchor role in sync (LANDMARK template ⇔ LANDMARK anchor role).
     * Sneak+RMB while holding the anchor item or the structure wand is routed here by
     * {@link StructureAnchorItem} / handled by the wand (link) respectively.
     */
    @Override
    public InteractionResult use(final BlockState state, final Level level, final BlockPos pos,
                                 final Player player, final InteractionHand hand, final BlockHitResult hit) {
        if (!EditorPermissions.canUseEditor(player)) {
            return InteractionResult.PASS;
        }
        if (level.isClientSide()) {
            return InteractionResult.SUCCESS;
        }
        if (player.isShiftKeyDown()) {
            if (level instanceof ServerLevel sl) {
                cycleRole(sl, pos, player);
            }
            return InteractionResult.CONSUME;
        }
        if (player instanceof ServerPlayer sp && level.getBlockEntity(pos) instanceof StructureAnchorBlockEntity be) {
            StructureNetwork.openEditor(sp, be);
        }
        return InteractionResult.CONSUME;
    }

    /**
     * Cycles the TEMPLATE TYPE on the anchor at {@code pos} (server thread) through
     * room → corridor → stairwell → elevator shaft → gate → landmark, syncing the anchor role
     * (LANDMARK template ⇔ LANDMARK anchor role, ROOT otherwise) with action-bar feedback.
     */
    public static void cycleRole(final ServerLevel level, final BlockPos pos, final Player player) {
        // M2 (v0.1.44 audit): spawn protection / block-interaction protection applies here too
        // (OP bypass included) — callers already enforce the Creative gate, but not protection.
        if (!level.mayInteract(player, pos)) {
            player.displayClientMessage(Component.translatable("message.frontmine.structure.wand.nopermission"), true);
            return;
        }
        if (level.getBlockEntity(pos) instanceof StructureAnchorBlockEntity be) {
            final com.physmod.mapgen.model.TemplateRole next = be.getTemplateRole().nextInCycle();
            be.setTemplateRole(next); // also syncs the anchor role (LANDMARK ⇔ LANDMARK)
            player.displayClientMessage(Component.translatable("message.frontmine.anchor.tplrole_set",
                    Component.translatable(next.translationKey())), true);
        }
    }

    @Override
    public BlockState rotate(final BlockState state, final Rotation rot) {
        return state.setValue(FACING, rot.rotate(state.getValue(FACING)));
    }

    @Override
    public BlockState mirror(final BlockState state, final Mirror mirror) {
        return state.rotate(mirror.getRotation(state.getValue(FACING)));
    }

    @Override
    public RenderShape getRenderShape(final BlockState state) {
        return RenderShape.INVISIBLE;
    }

    @Override
    public VoxelShape getCollisionShape(final BlockState state, final BlockGetter level,
                                        final BlockPos pos, final CollisionContext ctx) {
        return Shapes.empty();
    }

    @Override
    public VoxelShape getShape(final BlockState state, final BlockGetter level,
                               final BlockPos pos, final CollisionContext ctx) {
        if (ctx instanceof EntityCollisionContext ecc && ecc.getEntity() instanceof Player player
                && EditorPermissions.canUseEditor(player)) {
            if (isHoldingAnchorTool(player)) {
                return EDITOR_SHAPE;
            }
        }
        return Shapes.empty();
    }

    private static boolean isHoldingAnchorTool(final Player player) {
        return player.getMainHandItem().is(ModItems.LOOT_SPOT_EDITOR.get())
                || player.getOffhandItem().is(ModItems.LOOT_SPOT_EDITOR.get())
                || player.getMainHandItem().is(ModItems.LIGHT_EDITOR.get())
                || player.getOffhandItem().is(ModItems.LIGHT_EDITOR.get())
                || player.getMainHandItem().is(ModItems.STRUCTURE_ANCHOR.get())
                || player.getOffhandItem().is(ModItems.STRUCTURE_ANCHOR.get())
                || player.getMainHandItem().is(ModItems.STRUCTURE_WAND.get())
                || player.getOffhandItem().is(ModItems.STRUCTURE_WAND.get());
    }

    @Nullable
    @Override
    public BlockEntity newBlockEntity(final BlockPos pos, final BlockState state) {
        return new StructureAnchorBlockEntity(pos, state);
    }

    @Nullable
    @Override
    public <T extends BlockEntity> BlockEntityTicker<T> getTicker(
            final Level level, final BlockState state, final BlockEntityType<T> type
    ) {
        if (level.isClientSide()) {
            return null;
        }
        return createTickerHelper(type, ModBlockEntities.STRUCTURE_ANCHOR.get(),
                StructureAnchorBlockEntity::serverTick);
    }

    @Override
    public void onRemove(final BlockState state, final Level level, final BlockPos pos,
                         final BlockState newState, final boolean isMoving) {
        if (!state.is(newState.getBlock()) && level instanceof ServerLevel sl) {
            if (level.getBlockEntity(pos) instanceof StructureAnchorBlockEntity be) {
                be.onAnchorRemoved(sl);
            }
        }
        super.onRemove(state, level, pos, newState, isMoving);
    }
}
