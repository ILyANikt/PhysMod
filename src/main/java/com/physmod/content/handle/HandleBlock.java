package com.physmod.content.handle;

import com.physmod.physics.VsBridge;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.DyeColor;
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
import org.jetbrains.annotations.Nullable;
import org.joml.Vector3d;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Grab handle block (18 variants: iron, copper, 16 dye). Mounts against a solid support face and
 * exposes a grab point for the FrontMine hold mechanic ({@code com.physmod.physics.handle}).
 *
 * <p>Properties (per {@code docs/mechanics/HANDLE.md}):
 * <ul>
 *   <li>{@link #FACING} — outward normal of the mounting face (all 6 directions); the support block
 *       sits at {@code FACING.getOpposite()} and must have a non-empty collision shape
 *       ({@link #canSurvive}); removing the support breaks the handle ({@link #neighborChanged}).</li>
 *   <li>{@link #AXIS_ALONG_FIRST_COORDINATE} — grip bar orientation. "First coordinate" = X: when the
 *       bar can lie along X it does for {@code true}; otherwise {@code true} selects the vertical
 *       (Y) bar and {@code false} the remaining horizontal axis. Matches the Aeronautics blockstate
 *       rotation table.</li>
 *   <li>Stone base, {@link SoundType#COPPER}, {@code noOcclusion}, {@code forceSolidOn} (solid inside
 *       VS2 ships), comparator output 15 while at least one player holds it.</li>
 *   <li>Grab center = block center − 0.1875 · facingNormal (3/16 toward the mounting face).</li>
 * </ul>
 *
 * <p>Interaction is handled client-side ({@code com.physmod.client.handle.ClientHandleHandler})
 * which sends validated C2S start/stop/scroll packets; {@link #use} itself is a no-op.
 */
public class HandleBlock extends Block implements EntityBlock {
    public static final DirectionProperty FACING = BlockStateProperties.FACING;
    public static final BooleanProperty AXIS_ALONG_FIRST_COORDINATE = BooleanProperty.create("axis_along_first");

    /** Distance from the block center toward the mounting face of the grab point (3/16 block). */
    public static final double GRAB_CENTER_INSET = 0.1875;

    private static final Map<Integer, VoxelShape> SHAPES = new ConcurrentHashMap<>();

    private final HandleVariant variant;
    @Nullable
    private final DyeColor dye;

    public HandleBlock(final HandleVariant variant, @Nullable final DyeColor dye) {
        super(properties(dye));
        this.variant = variant;
        this.dye = dye;
        this.registerDefaultState(this.stateDefinition.any()
                .setValue(FACING, Direction.NORTH)
                .setValue(AXIS_ALONG_FIRST_COORDINATE, false));
    }

    private static Properties properties(@Nullable final DyeColor dye) {
        Properties properties = Properties.of()
                .strength(3.0F, 6.0F)
                .sound(SoundType.COPPER)
                .noOcclusion()
                .forceSolidOn()
                .requiresCorrectToolForDrops();
        if (dye != null) {
            return properties.mapColor(dye);
        }
        return properties.mapColor(MapColor.METAL);
    }

    public HandleVariant getVariant() {
        return variant;
    }

    @Nullable
    public DyeColor getDye() {
        return dye;
    }

    @Override
    protected void createBlockStateDefinition(final StateDefinition.Builder<Block, BlockState> builder) {
        builder.add(FACING, AXIS_ALONG_FIRST_COORDINATE);
    }

    @Override
    @Nullable
    public BlockState getStateForPlacement(final BlockPlaceContext context) {
        final Direction facing = context.getClickedFace();
        final boolean alongFirst;
        if (facing.getAxis().isVertical()) {
            // Floor/ceiling mount: bar along X when the placer looks along X, else along Z.
            alongFirst = context.getHorizontalDirection().getAxis() == Direction.Axis.X;
        } else {
            // Wall mount: clicking the upper half of the face gives a vertical bar, lower half horizontal.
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
        // self-destruct handles mid-move. Client side never decides survival (W4).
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
        // Grabbing is initiated client-side (mode selection + C2S packet); nothing vanilla happens here.
        return InteractionResult.PASS;
    }

    // ---------------------------------------------------------------------------------------------
    // Comparator: 15 while at least one player holds this handle
    // ---------------------------------------------------------------------------------------------

    @Override
    public boolean hasAnalogOutputSignal(final BlockState state) {
        return true;
    }

    @Override
    public int getAnalogOutputSignal(final BlockState state, final Level level, final BlockPos pos) {
        if (level.isClientSide()) {
            return 0;
        }
        return com.physmod.physics.handle.HandleHoldController.countHolders(level.dimension(), pos) > 0 ? 15 : 0;
    }

    // ---------------------------------------------------------------------------------------------
    // Grab point
    // ---------------------------------------------------------------------------------------------

    /** Grab point in shipyard (model) coordinates: center − 0.1875 · facingNormal. */
    public static Vec3 grabCenterLocal(final BlockPos pos, final BlockState state) {
        final Direction facing = state.getValue(FACING);
        return Vec3.atCenterOf(pos).subtract(Vec3.atLowerCornerOf(facing.getNormal()).scale(GRAB_CENTER_INSET));
    }

    /** Grab point in world coordinates (identity transform outside the shipyard). */
    public static Vec3 grabCenterWorld(final Level level, final BlockPos pos, final BlockState state) {
        return VsBridge.toWorldPosition(level, grabCenterLocal(pos, state));
    }

    // ---------------------------------------------------------------------------------------------
    // Collision shape: grip bar + two mounting feet, rotated per FACING / AXIS state
    // ---------------------------------------------------------------------------------------------

    @Override
    public VoxelShape getShape(
            final BlockState state, final BlockGetter level, final BlockPos pos, final CollisionContext context
    ) {
        final Direction facing = state.getValue(FACING);
        final boolean alongFirst = state.getValue(AXIS_ALONG_FIRST_COORDINATE);
        final int key = facing.get3DDataValue() * 2 + (alongFirst ? 1 : 0);
        return SHAPES.computeIfAbsent(key, k -> buildShape(facing, alongFirst));
    }

    /**
     * Builds the collision shape by rotating the canonical (FACING=south) model boxes around the
     * block center. All rotations are multiples of 90°, so axis-aligned boxes stay exact.
     */
    private static VoxelShape buildShape(final Direction facing, final boolean alongFirst) {
        // Target bar axis for this state (matches the blockstate rotation table).
        final Direction.Axis barAxis;
        if (facing.getAxis() == Direction.Axis.Y) {
            barAxis = alongFirst ? Direction.Axis.X : Direction.Axis.Z;
        } else if (facing.getAxis() == Direction.Axis.X) {
            barAxis = alongFirst ? Direction.Axis.Y : Direction.Axis.Z;
        } else {
            barAxis = alongFirst ? Direction.Axis.X : Direction.Axis.Y;
        }
        final boolean vertical = barAxis == Direction.Axis.Y;

        // Canonical boxes (pixels): FACING=south (+Z), bar along X (horizontal) or Y (vertical).
        final double[][] boxes = vertical
                ? new double[][]{
                        {6.5, 1, 4, 9.5, 15, 6},     // grip bar
                        {6, 0, 0, 10, 4, 2},         // mounting foot
                        {6, 12, 0, 10, 16, 2}}       // mounting foot
                : new double[][]{
                        {1, 6.5, 4, 15, 9.5, 6},     // grip bar
                        {0, 6, 0, 4, 10, 2},         // mounting foot
                        {12, 6, 0, 16, 10, 2}};      // mounting foot

        // Rotation images of the canonical basis. Canonical facing +Z maps to the target facing
        // normal; the canonical bar axis (X horizontal / Y vertical) maps to the target bar axis;
        // the third image completes a right-handed frame.
        final Vector3d ez = new Vector3d(facing.getStepX(), facing.getStepY(), facing.getStepZ());
        final Vector3d ebar = axisVector(barAxis);
        final Vector3d ix;
        final Vector3d iy;
        if (vertical) {
            iy = ebar;
            ix = new Vector3d(ebar).cross(ez);   // X = Y × Z
        } else {
            ix = ebar;
            iy = new Vector3d(ez).cross(ebar);   // Y = Z × X
        }

        VoxelShape shape = Shapes.empty();
        for (double[] box : boxes) {
            double minX = Double.POSITIVE_INFINITY, minY = Double.POSITIVE_INFINITY, minZ = Double.POSITIVE_INFINITY;
            double maxX = Double.NEGATIVE_INFINITY, maxY = Double.NEGATIVE_INFINITY, maxZ = Double.NEGATIVE_INFINITY;
            for (int corner = 0; corner < 8; corner++) {
                final double x = (corner & 1) == 0 ? box[0] : box[3];
                final double y = (corner & 2) == 0 ? box[1] : box[4];
                final double z = (corner & 4) == 0 ? box[2] : box[5];
                // Rotate around the block center (8, 8, 8) in pixel space.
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

    // ---------------------------------------------------------------------------------------------
    // Block entity
    // ---------------------------------------------------------------------------------------------

    @Override
    @Nullable
    public BlockEntity newBlockEntity(final BlockPos pos, final BlockState state) {
        return new HandleBlockEntity(pos, state);
    }
}