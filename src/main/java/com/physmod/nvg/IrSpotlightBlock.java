package com.physmod.nvg;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BaseEntityBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.StateDefinition;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.BooleanProperty;
import net.minecraft.world.level.block.state.properties.DirectionProperty;
import net.minecraft.world.level.material.MapColor;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jetbrains.annotations.Nullable;

/**
 * 6-way directional placeable Tactical Spotlight block ({@code frontmine:spotlight}) and Infrared
 * (IR) Spotlight block ({@code frontmine:ir_spotlight}).
 *
 * <p>Works on both ground fortifications and Valkyrien Skies 2 vehicles. Can be toggled ON/OFF via
 * right-click or redstone signal ({@link #LIT} / {@link #POWERED}). When lit, visible spotlights
 * emit a 36-block shadowed warm-white beam and halogen lens glare, while IR spotlights emit a
 * 32-block shadowed infrared beam visible through NVG/IR optics plus a subtle 850nm cherry-red
 * diode glow to the naked eye. Dedicated-server safe (zero client imports).</p>
 */
public class IrSpotlightBlock extends BaseEntityBlock {

    public static final DirectionProperty FACING = BlockStateProperties.FACING;
    public static final BooleanProperty LIT = BlockStateProperties.LIT;
    public static final BooleanProperty POWERED = BlockStateProperties.POWERED;

    // Compact armored tactical spotlight housing mounted against the rear face (6 orientations)
    private static final VoxelShape SHAPE_NORTH = Block.box(4.0, 4.0, 8.0, 12.0, 12.0, 16.0);
    private static final VoxelShape SHAPE_SOUTH = Block.box(4.0, 4.0, 0.0, 12.0, 12.0, 8.0);
    private static final VoxelShape SHAPE_WEST  = Block.box(8.0, 4.0, 4.0, 16.0, 12.0, 12.0);
    private static final VoxelShape SHAPE_EAST  = Block.box(0.0, 4.0, 4.0, 8.0, 12.0, 12.0);
    private static final VoxelShape SHAPE_UP    = Block.box(4.0, 0.0, 4.0, 12.0, 8.0, 12.0);
    private static final VoxelShape SHAPE_DOWN  = Block.box(4.0, 8.0, 4.0, 12.0, 16.0, 12.0);

    private final boolean infrared;

    public IrSpotlightBlock() {
        this(true);
    }

    public IrSpotlightBlock(final boolean infrared) {
        super(Properties.of()
                .mapColor(MapColor.METAL)
                .sound(SoundType.METAL)
                .strength(2.5f, 6.0f)
                .noOcclusion());
        this.infrared = infrared;
        this.registerDefaultState(this.stateDefinition.any()
                .setValue(FACING, Direction.NORTH)
                .setValue(LIT, false)
                .setValue(POWERED, false));
    }

    public boolean isInfrared() {
        return this.infrared;
    }

    @Override
    protected void createBlockStateDefinition(final StateDefinition.Builder<Block, BlockState> builder) {
        builder.add(FACING, LIT, POWERED);
    }

    @Override
    public RenderShape getRenderShape(final BlockState state) {
        return RenderShape.MODEL;
    }

    @Override
    public VoxelShape getShape(
            final BlockState state,
            final BlockGetter level,
            final BlockPos pos,
            final CollisionContext context
    ) {
        return switch (state.getValue(FACING)) {
            case SOUTH -> SHAPE_SOUTH;
            case EAST -> SHAPE_EAST;
            case WEST -> SHAPE_WEST;
            case UP -> SHAPE_UP;
            case DOWN -> SHAPE_DOWN;
            case NORTH -> SHAPE_NORTH;
        };
    }

    @Nullable
    @Override
    public BlockState getStateForPlacement(final BlockPlaceContext ctx) {
        // Click a vehicle bumper/wall to aim outward along the clicked face; sneak to aim where looking.
        final Direction dir = ctx.isSecondaryUseActive()
                ? ctx.getNearestLookingDirection()
                : ctx.getClickedFace();
        final boolean powered = ctx.getLevel().hasNeighborSignal(ctx.getClickedPos());
        return this.defaultBlockState()
                .setValue(FACING, dir)
                .setValue(POWERED, powered)
                .setValue(LIT, powered);
    }

    @Override
    public InteractionResult use(
            final BlockState state,
            final Level level,
            final BlockPos pos,
            final Player player,
            final InteractionHand hand,
            final BlockHitResult hit
    ) {
        if (hand != InteractionHand.MAIN_HAND || player.isShiftKeyDown()) {
            return InteractionResult.PASS;
        }
        if (!level.isClientSide()) {
            final boolean nextLit = !state.getValue(LIT);
            level.setBlock(pos, state.setValue(LIT, nextLit), Block.UPDATE_ALL);
            level.playSound(
                    null,
                    pos,
                    SoundEvents.LEVER_CLICK,
                    SoundSource.BLOCKS,
                    0.45f,
                    nextLit ? 1.35f : 0.90f
            );
        }
        return InteractionResult.sidedSuccess(level.isClientSide());
    }

    @Override
    public void neighborChanged(
            final BlockState state,
            final Level level,
            final BlockPos pos,
            final Block neighborBlock,
            final BlockPos neighborPos,
            final boolean movedByPiston
    ) {
        if (level.isClientSide()) {
            return;
        }
        final boolean hasSignal = level.hasNeighborSignal(pos);
        if (hasSignal != state.getValue(POWERED)) {
            level.setBlock(pos, state.setValue(POWERED, hasSignal).setValue(LIT, hasSignal), Block.UPDATE_ALL);
        }
    }

    @Override
    public BlockState rotate(final BlockState state, final Rotation rotation) {
        return state.setValue(FACING, rotation.rotate(state.getValue(FACING)));
    }

    @Override
    public BlockState mirror(final BlockState state, final Mirror mirror) {
        return state.rotate(mirror.getRotation(state.getValue(FACING)));
    }

    @Nullable
    @Override
    public BlockEntity newBlockEntity(final BlockPos pos, final BlockState state) {
        return new IrSpotlightBlockEntity(pos, state);
    }
}
