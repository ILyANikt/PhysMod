package com.physmod.mapgen.place;

import com.physmod.structure.StructureAnchorBlock;
import com.physmod.structure.StructureAnchorBlockEntity;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.BooleanProperty;
import net.minecraft.world.level.block.state.properties.DirectionProperty;
import net.minecraft.world.level.block.state.properties.EnumProperty;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructurePlaceSettings;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureProcessor;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureProcessorType;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import org.jetbrains.annotations.Nullable;

import java.util.EnumMap;
import java.util.Map;

/**
 * Orientation-fidelity processor for mapgen placement (fix S2).
 *
 * <p><b>Why.</b> Vanilla {@code placeInWorld} transforms each block state with
 * {@code state.mirror(settings.mirror).rotate(settings.rotation)} — but in Forge 1.20.1 the base
 * {@code BlockBehaviour.rotate/mirror} are <b>identity</b>; a block only rotates/mirrors if it overrides
 * them. Many mod blocks override {@code rotate} but NOT {@code mirror} (e.g. Create Deco's
 * {@code CatwalkStairBlock}/{@code CatwalkRailingBlock}), and some override neither. Under a mirrored (or
 * rotated) placement their facing / side-connection properties are therefore left untransformed — the
 * playtest "catwalks lose facing/rotation". Capture stores full states and {@code placeInWorld} DOES call
 * mirror/rotate; the loss is the block's own no-op override.
 *
 * <p><b>How.</b> {@code processBlockInfos} runs processors BEFORE vanilla applies mirror/rotate (the info
 * handed to a processor still carries the ORIGINAL captured state). This processor returns a pre-transformed
 * state {@code S'} such that vanilla's subsequent {@code S'.mirror(m).rotate(r)} yields the correct result:
 * <ul>
 *   <li>block handles both → leave {@code S} (vanilla is correct);</li>
 *   <li>mirror no-op, rotate handled → return {@code genericMirror(S, m)} (vanilla then applies the block's
 *       own rotate);</li>
 *   <li>rotate no-op, mirror handled → return {@code genericRotate(S.mirror(m), r).mirror(m)} (vanilla's
 *       mirror is an involution, its rotate is a no-op, netting {@code genericRotate});</li>
 *   <li>both no-op → return {@code genericRotate(genericMirror(S, m), r)} (vanilla leaves it untouched).</li>
 * </ul>
 * Only <b>standard orientation properties</b> are touched (FACING, HORIZONTAL_FACING, the four side
 * booleans, AXIS/HORIZONTAL_AXIS, ROTATION_16); custom/mod-specific properties are left to the block. A
 * property the block already transformed is never double-applied (whole-state no-op detection). Blocks with
 * no orientation properties fast-path unchanged.
 *
 * <p>Server-safe (no client classes), pure per-block math, deterministic. Never serialized (the placer
 * builds settings in-memory), so {@link #getType()} is unused.
 */
public final class MapgenStateProcessor extends StructureProcessor {

    /** Horizontal side-connection booleans in direction order (NORTH, EAST, SOUTH, WEST). */
    private static final Direction[] SIDES = {Direction.NORTH, Direction.EAST, Direction.SOUTH, Direction.WEST};

    @Override
    public StructureTemplate.StructureBlockInfo processBlock(final LevelReader level, final BlockPos pos,
            final BlockPos pivot, final StructureTemplate.StructureBlockInfo originalInfo,
            final StructureTemplate.StructureBlockInfo processedInfo, final StructurePlaceSettings settings) {
        final Rotation rotation = settings.getRotation();
        final Mirror mirror = settings.getMirror();
        if (rotation == Rotation.NONE && mirror == Mirror.NONE) {
            return processedInfo;
        }
        final BlockState original = processedInfo.state();
        final BlockState corrected = correctState(original, rotation, mirror);
        final CompoundTag nbt = stampAnchorTransform(original, processedInfo.nbt(), rotation, mirror);
        if (corrected == original && nbt == processedInfo.nbt()) {
            return processedInfo;
        }
        return new StructureTemplate.StructureBlockInfo(processedInfo.pos(), corrected, nbt);
    }

    /**
     * Stamps the real mapgen placement {@link Rotation} and {@link Mirror} onto a
     * {@link StructureAnchorBlock}'s NBT copy once so {@link StructureAnchorBlockEntity} applies the
     * exact reflection+rotation instead of inferring rotation-only from FACING. Never mutates the
     * template's original {@link CompoundTag}.
     */
    @Nullable
    static CompoundTag stampAnchorTransform(final BlockState state, @Nullable final CompoundTag nbt,
                                            final Rotation rotation, final Mirror mirror) {
        if (nbt == null || !(state.getBlock() instanceof StructureAnchorBlock)) {
            return nbt;
        }
        final CompoundTag copy = nbt.copy();
        copy.putInt(StructureAnchorBlockEntity.TAG_PENDING_MAPGEN_ROT, rotation.ordinal() & 3);
        copy.putString(StructureAnchorBlockEntity.TAG_PENDING_MAPGEN_MIRROR, mirror.name());
        return copy;
    }

    @Nullable
    @Override
    protected StructureProcessorType<?> getType() {
        return null; // never serialized; settings are built in-memory by the placer
    }

    // ------------------------------------------------------------------
    // Pure transform logic (unit-tested headlessly)
    // ------------------------------------------------------------------

    /**
     * Pre-transforms {@code original} so vanilla's subsequent {@code .mirror(m).rotate(r)} produces the
     * correct orientation even when the block's own mirror/rotate are no-ops. Returns {@code original}
     * (identity) when the block already handles the transform or has no orientation properties.
     */
    static BlockState correctState(final BlockState original, final Rotation rotation, final Mirror mirror) {
        if ((rotation == Rotation.NONE && mirror == Mirror.NONE) || !hasOrientationProperty(original)) {
            return original;
        }
        final boolean mirrorNoOp = mirror != Mirror.NONE && original.mirror(mirror).equals(original);
        final boolean rotateNoOp = rotation != Rotation.NONE && original.rotate(rotation).equals(original);
        if (!mirrorNoOp && !rotateNoOp) {
            return original; // block handles both — vanilla is correct
        }
        if (mirrorNoOp && !rotateNoOp) {
            return genericMirror(original, mirror); // vanilla applies the block's own rotate afterwards
        }
        if (!mirrorNoOp) { // rotateNoOp, mirror handled
            final BlockState mirrored = original.mirror(mirror);
            return genericRotate(mirrored, rotation).mirror(mirror);
        }
        return genericRotate(genericMirror(original, mirror), rotation); // both no-op
    }

    /** True when the state carries at least one standard orientation property this processor understands. */
    static boolean hasOrientationProperty(final BlockState state) {
        return state.hasProperty(BlockStateProperties.FACING)
                || state.hasProperty(BlockStateProperties.HORIZONTAL_FACING)
                || state.hasProperty(BlockStateProperties.NORTH)
                || state.hasProperty(BlockStateProperties.EAST)
                || state.hasProperty(BlockStateProperties.SOUTH)
                || state.hasProperty(BlockStateProperties.WEST)
                || state.hasProperty(BlockStateProperties.AXIS)
                || state.hasProperty(BlockStateProperties.HORIZONTAL_AXIS)
                || state.hasProperty(BlockStateProperties.ROTATION_16);
    }

    /** Generic mirror of standard orientation properties (vanilla axes: LEFT_RIGHT flips Z, FRONT_BACK flips X). */
    static BlockState genericMirror(final BlockState state, final Mirror mirror) {
        if (mirror == Mirror.NONE) {
            return state;
        }
        BlockState out = state;
        out = mirrorFacing(out, BlockStateProperties.FACING, mirror);
        out = mirrorFacing(out, BlockStateProperties.HORIZONTAL_FACING, mirror);
        out = mirrorSides(out, mirror);
        if (state.hasProperty(BlockStateProperties.ROTATION_16)) {
            final int r = state.getValue(BlockStateProperties.ROTATION_16);
            final int mr = mirror.mirror(r, 16);
            if (mr != r) {
                out = out.setValue(BlockStateProperties.ROTATION_16, mr);
            }
        }
        return out;
    }

    /** Generic CW rotation of standard orientation properties (mirror unaffected; applied after mirror). */
    static BlockState genericRotate(final BlockState state, final Rotation rotation) {
        if (rotation == Rotation.NONE) {
            return state;
        }
        BlockState out = state;
        out = rotateFacing(out, BlockStateProperties.FACING, rotation);
        out = rotateFacing(out, BlockStateProperties.HORIZONTAL_FACING, rotation);
        out = rotateSides(out, rotation);
        out = rotateAxis(out, BlockStateProperties.AXIS, rotation);
        out = rotateAxis(out, BlockStateProperties.HORIZONTAL_AXIS, rotation);
        if (state.hasProperty(BlockStateProperties.ROTATION_16)) {
            final int r = state.getValue(BlockStateProperties.ROTATION_16);
            final int rr = rotation.rotate(r, 16);
            if (rr != r) {
                out = out.setValue(BlockStateProperties.ROTATION_16, rr);
            }
        }
        return out;
    }

    private static BlockState mirrorFacing(final BlockState state, final DirectionProperty prop, final Mirror mirror) {
        if (!state.hasProperty(prop)) {
            return state;
        }
        final Direction dir = state.getValue(prop);
        final Direction mirrored = mirror.mirror(dir);
        return mirrored == dir ? state : state.setValue(prop, mirrored);
    }

    private static BlockState rotateFacing(final BlockState state, final DirectionProperty prop, final Rotation rotation) {
        if (!state.hasProperty(prop)) {
            return state;
        }
        final Direction dir = state.getValue(prop);
        final Direction rotated = rotation.rotate(dir);
        return rotated == dir ? state : state.setValue(prop, rotated);
    }

    /** Reads the present side booleans into a direction map (only properties the state actually has). */
    private static Map<Direction, Boolean> readSides(final BlockState state) {
        final Map<Direction, Boolean> vals = new EnumMap<>(Direction.class);
        for (final Direction d : SIDES) {
            final BooleanProperty prop = sideProperty(d);
            if (state.hasProperty(prop)) {
                vals.put(d, state.getValue(prop));
            }
        }
        return vals;
    }

    /** Applies transformed side booleans: the connection toward {@code d} moves to {@code transform(d)}. */
    private static BlockState writeSides(final BlockState state, final Map<Direction, Boolean> vals,
                                         final java.util.function.UnaryOperator<Direction> transform) {
        if (vals.isEmpty()) {
            return state;
        }
        final Map<Direction, Boolean> moved = new EnumMap<>(Direction.class);
        for (final Map.Entry<Direction, Boolean> e : vals.entrySet()) {
            moved.put(transform.apply(e.getKey()), e.getValue());
        }
        BlockState out = state;
        for (final Direction d : SIDES) {
            final BooleanProperty prop = sideProperty(d);
            if (!state.hasProperty(prop)) {
                continue;
            }
            final Boolean expected = moved.get(d);
            if (expected != null && !expected.equals(state.getValue(prop))) {
                out = out.setValue(prop, expected);
            }
        }
        return out;
    }

    private static BlockState mirrorSides(final BlockState state, final Mirror mirror) {
        return writeSides(state, readSides(state), mirror::mirror);
    }

    private static BlockState rotateSides(final BlockState state, final Rotation rotation) {
        return writeSides(state, readSides(state), rotation::rotate);
    }

    private static BlockState rotateAxis(final BlockState state, final EnumProperty<Direction.Axis> prop, final Rotation rotation) {
        if (!state.hasProperty(prop)) {
            return state;
        }
        final Direction.Axis axis = state.getValue(prop);
        final Direction.Axis rotated = rotateAxis(axis, rotation);
        return rotated == axis ? state : state.setValue(prop, rotated);
    }

    /** Rotates an axis via a representative direction (X→EAST, Y→UP, Z→SOUTH); 90° steps swap X↔Z, Y fixed. */
    private static Direction.Axis rotateAxis(final Direction.Axis axis, final Rotation rotation) {
        final Direction rep = axis == Direction.Axis.X ? Direction.EAST
                : axis == Direction.Axis.Y ? Direction.UP : Direction.SOUTH;
        return rotation.rotate(rep).getAxis();
    }

    private static BooleanProperty sideProperty(final Direction dir) {
        return switch (dir) {
            case NORTH -> BlockStateProperties.NORTH;
            case EAST -> BlockStateProperties.EAST;
            case SOUTH -> BlockStateProperties.SOUTH;
            default -> BlockStateProperties.WEST;
        };
    }
}