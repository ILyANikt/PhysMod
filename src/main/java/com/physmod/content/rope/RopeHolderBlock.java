package com.physmod.content.rope;

import com.physmod.physics.rope.RopeManager;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.StateDefinition;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.BooleanProperty;
import net.minecraft.world.level.block.state.properties.DirectionProperty;
import net.minecraft.world.level.material.MapColor;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.DistExecutor;
import org.joml.Vector3d;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Shared base for rope holder blocks (winch / connector). Mounts against a solid support face exactly
 * like the Phase 2 handle: {@link #FACING} is the outward normal, the support sits at
 * {@code FACING.getOpposite()} and must have a non-empty collision shape; losing the support breaks
 * the holder ({@link #neighborChanged}). {@link #AXIS_ALONG_FIRST_COORDINATE} selects the drum/hook
 * bar orientation and matches the Aeronautics 12-variant blockstate rotation table.
 *
 * <p>Interaction is initiated client-side ({@code com.physmod.client.rope.ClientRopeHandler}) which
 * sends validated C2S attach/detach/winch packets; {@link #use} itself is a no-op. Breaking the block
 * (or removing it by any other means) severs the rope through {@link RopeManager#onHolderRemoved}
 * and drops the rope coupling item.
 */
public abstract class RopeHolderBlock extends Block implements EntityBlock, RopeHolder {
    public static final DirectionProperty FACING = BlockStateProperties.FACING;
    public static final BooleanProperty AXIS_ALONG_FIRST_COORDINATE = BooleanProperty.create("axis_along_first");

    private final Map<Integer, VoxelShape> shapes = new ConcurrentHashMap<>();

    protected RopeHolderBlock() {
        super(Properties.of()
                .strength(3.0F, 6.0F)
                .sound(SoundType.COPPER)
                .mapColor(MapColor.METAL)
                .noOcclusion()
                .forceSolidOn()
                .requiresCorrectToolForDrops());
        this.registerDefaultState(this.stateDefinition.any()
                .setValue(FACING, Direction.NORTH)
                .setValue(AXIS_ALONG_FIRST_COORDINATE, false));
    }

    /** Canonical (FACING=south) collision boxes in pixel space for the given bar orientation. */
    protected abstract double[][] canonicalBoxes(boolean verticalBar);

    /** Distance from the block center along FACING to the rope anchor (negative = toward the mount). */
    protected abstract double anchorInset();

    @Override
    public Vec3 getAnchorLocal(final BlockPos pos, final BlockState state) {
        final Direction facing = state.getValue(FACING);
        return Vec3.atCenterOf(pos).add(Vec3.atLowerCornerOf(facing.getNormal()).scale(anchorInset()));
    }

    @Override
    protected void createBlockStateDefinition(final StateDefinition.Builder<Block, BlockState> builder) {
        builder.add(FACING, AXIS_ALONG_FIRST_COORDINATE);
    }

    @Override
    public BlockState getStateForPlacement(final BlockPlaceContext context) {
        final Direction facing = context.getClickedFace();
        final boolean alongFirst;
        if (facing.getAxis().isVertical()) {
            alongFirst = context.getHorizontalDirection().getAxis() == Direction.Axis.X;
        } else {
            final boolean verticalBar = context.getClickLocation().y - context.getClickedPos().getY() > 0.5;
            alongFirst = facing.getAxis() == Direction.Axis.Z ? !verticalBar : verticalBar;
        }
        return this.defaultBlockState()
                .setValue(FACING, facing)
                .setValue(AXIS_ALONG_FIRST_COORDINATE, alongFirst);
    }

    @Override
    public boolean canSurvive(final BlockState state, final LevelReader level, final BlockPos pos) {
        final BlockPos supportPos = pos.relative(state.getValue(FACING).getOpposite());
        return !level.getBlockState(supportPos).getCollisionShape(level, supportPos).isEmpty();
    }

    @Override
    public void neighborChanged(
            final BlockState state, final Level level, final BlockPos pos,
            final Block block, final BlockPos fromPos, final boolean isMoving
    ) {
        // VS2 ship assembly/disassembly moves blocks with isMoving=true; the support check must not
        // self-destruct holders mid-move. Client side never decides survival (W4).
        if (isMoving || level.isClientSide()) {
            return;
        }
        if (!state.canSurvive(level, pos)) {
            final BlockEntity blockEntity = level.getBlockEntity(pos);
            dropResources(state, level, pos, blockEntity);
            level.removeBlock(pos, false);
        }
    }

    @Override
    public InteractionResult use(
            final BlockState state, final Level level, final BlockPos pos,
            final Player player, final InteractionHand hand, final BlockHitResult hit
    ) {
        // Attach/detach/winch control is initiated client-side (C2S packets, server-validated).
        return InteractionResult.PASS;
    }

    /**
     * Sever any rope attached to this holder when the block is removed (mined, exploded, replaced,
     * ship disassembly). The manager drops the rope coupling and notifies tracking clients.
     */
    @Override
    public void onRemove(final BlockState state, final Level level, final BlockPos pos, final BlockState newState, final boolean isMoving) {
        if (!state.is(newState.getBlock())) {
            if (level instanceof ServerLevel serverLevel) {
                RopeManager.onHolderRemoved(serverLevel, pos);
            } else if (level.isClientSide()) {
                // R2: prune the client strand locally when a holder is removed (mirror of the original
                // removeClientStrand), so a broken ship holder never leaves a lingering knot even if the
                // server removal packet misses the tracking players. Client class isolated via DistExecutor.
                DistExecutor.unsafeRunWhenOn(Dist.CLIENT,
                        () -> () -> com.physmod.client.rope.ClientRopeManager.removeByHolder(pos));
            }
        }
        super.onRemove(state, level, pos, newState, isMoving);
    }

    // ---------------------------------------------------------------------------------------------
    // Collision shape: canonical boxes rotated per FACING / AXIS state (same frame math as HandleBlock)
    // ---------------------------------------------------------------------------------------------

    @Override
    public VoxelShape getShape(
            final BlockState state, final BlockGetter level, final BlockPos pos, final CollisionContext context
    ) {
        final Direction facing = state.getValue(FACING);
        final boolean alongFirst = state.getValue(AXIS_ALONG_FIRST_COORDINATE);
        final int key = facing.get3DDataValue() * 2 + (alongFirst ? 1 : 0);
        return shapes.computeIfAbsent(key, k -> buildShape(facing, alongFirst));
    }

    private VoxelShape buildShape(final Direction facing, final boolean alongFirst) {
        final Direction.Axis barAxis;
        if (facing.getAxis() == Direction.Axis.Y) {
            barAxis = alongFirst ? Direction.Axis.X : Direction.Axis.Z;
        } else if (facing.getAxis() == Direction.Axis.X) {
            barAxis = alongFirst ? Direction.Axis.Y : Direction.Axis.Z;
        } else {
            barAxis = alongFirst ? Direction.Axis.X : Direction.Axis.Y;
        }
        final boolean vertical = barAxis == Direction.Axis.Y;

        final Vector3d ez = new Vector3d(facing.getStepX(), facing.getStepY(), facing.getStepZ());
        final Vector3d ebar = axisVector(barAxis);
        final Vector3d ix;
        final Vector3d iy;
        if (vertical) {
            iy = ebar;
            ix = new Vector3d(ebar).cross(ez);
        } else {
            ix = ebar;
            iy = new Vector3d(ez).cross(ebar);
        }

        VoxelShape shape = Shapes.empty();
        for (double[] box : canonicalBoxes(vertical)) {
            double minX = Double.POSITIVE_INFINITY, minY = Double.POSITIVE_INFINITY, minZ = Double.POSITIVE_INFINITY;
            double maxX = Double.NEGATIVE_INFINITY, maxY = Double.NEGATIVE_INFINITY, maxZ = Double.NEGATIVE_INFINITY;
            for (int corner = 0; corner < 8; corner++) {
                final double x = (corner & 1) == 0 ? box[0] : box[3];
                final double y = (corner & 2) == 0 ? box[1] : box[4];
                final double z = (corner & 4) == 0 ? box[2] : box[5];
                final Vector3d local = new Vector3d(x - 8.0, y - 8.0, z - 8.0);
                final Vector3d rotated = new Vector3d(
                        ix.x * local.x + iy.x * local.y + ez.x * local.z,
                        ix.y * local.x + iy.y * local.y + ez.y * local.z,
                        ix.z * local.x + iy.z * local.y + ez.z * local.z
                ).add(8.0, 8.0, 8.0);
                minX = Math.min(minX, rotated.x); maxX = Math.max(maxX, rotated.x);
                minY = Math.min(minY, rotated.y); maxY = Math.max(maxY, rotated.y);
                minZ = Math.min(minZ, rotated.z); maxZ = Math.max(maxZ, rotated.z);
            }
            shape = Shapes.or(shape, Shapes.box(minX / 16.0, minY / 16.0, minZ / 16.0, maxX / 16.0, maxY / 16.0, maxZ / 16.0));
        }
        return shape;
    }

    private static Vector3d axisVector(final Direction.Axis axis) {
        return switch (axis) {
            case X -> new Vector3d(1, 0, 0);
            case Y -> new Vector3d(0, 1, 0);
            case Z -> new Vector3d(0, 0, 1);
        };
    }
}