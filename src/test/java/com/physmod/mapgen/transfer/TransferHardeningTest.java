package com.physmod.mapgen.transfer;

import com.physmod.compat.create.CreateElevatorAssembler;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;

/**
 * Standalone HEADLESS regression for the v0.1.55 stage-13.5 audit hardening of the Create contact
 * facing selection (C-1): {@code create:elevator_contact} / {@code create:redstone_contact} extend
 * vanilla {@code DirectionalBlock} (6-dir {@code FACING}), so the old
 * {@code setValue(HORIZONTAL_FACING, ...)} threw {@link IllegalArgumentException} and crashed the
 * server tick. {@link CreateElevatorAssembler#withContactFacing} must select the property the state
 * ACTUALLY carries, horizontal values only.
 *
 * <p>Vanilla stand-ins exercise both property kinds without Create on the classpath:
 * {@code minecraft:piston} carries 6-dir FACING (like the Create contacts), {@code minecraft:furnace}
 * carries HORIZONTAL_FACING (like the elevator pulley). The wrong-property crash is reproduced
 * explicitly so the regression can never silently reappear.
 *
 * <p>Run: {@code java -cp <test runtime classpath> com.physmod.mapgen.transfer.TransferHardeningTest}
 * (no Minecraft launch / ServerLevel; mirrors the MapgenFidelityTest harness). Exits non-zero on any
 * failed assertion.
 */
public final class TransferHardeningTest {

    private static int failures = 0;
    private static int checks = 0;

    public static void main(final String[] args) {
        partA();
        System.out.println();
        System.out.println("TransferHardeningTest: " + checks + " checks, " + failures + " failures");
        if (failures > 0) {
            System.out.println("RESULT: FAIL");
            System.exit(1);
        }
        System.out.println("RESULT: PASS");
    }

    // ------------------------------------------------------------------
    // Part A — contact facing-property selection (C-1)
    // ------------------------------------------------------------------

    private static void partA() {
        // Vanilla registry bootstrap (same probe as ElevatorTest): late init steps (sounds etc.) can
        // fail headless with NoSuchMethodError AFTER the block registry is usable — ignore those.
        try {
            net.minecraft.SharedConstants.tryDetectVersion();
            try {
                net.minecraft.server.Bootstrap.bootStrap();
            } catch (final Throwable late) {
                System.out.println("A: late bootstrap init ignored (" + late.getClass().getSimpleName() + ")");
            }
            check("A piston state usable", Blocks.PISTON.defaultBlockState() != null);
        } catch (final Throwable t) {
            check("A registry bootstrap available", false);
            return;
        }
        final BlockState sixDir = Blocks.PISTON.defaultBlockState();       // DirectionalBlock stand-in
        final BlockState horizontal = Blocks.FURNACE.defaultBlockState();  // HorizontalDirectionalBlock stand-in
        check("A piston carries FACING", sixDir.hasProperty(BlockStateProperties.FACING));
        check("A piston lacks HORIZONTAL_FACING", !sixDir.hasProperty(BlockStateProperties.HORIZONTAL_FACING));
        check("A furnace carries HORIZONTAL_FACING", horizontal.hasProperty(BlockStateProperties.HORIZONTAL_FACING));

        // Bug reproduction: the OLD code path (HORIZONTAL_FACING on a 6-dir state) throws.
        boolean threw = false;
        try {
            sixDir.setValue(BlockStateProperties.HORIZONTAL_FACING, Direction.NORTH);
        } catch (final IllegalArgumentException expected) {
            threw = true;
        }
        check("A wrong property throws (C-1 bug repro)", threw);

        // The helper selects FACING for the 6-dir contact stand-in — never throws.
        final BlockState fixed = CreateElevatorAssembler.withContactFacing(sixDir, Direction.NORTH);
        check("A FACING selected for 6-dir state", fixed.getValue(BlockStateProperties.FACING) == Direction.NORTH);
        // ...and HORIZONTAL_FACING for the horizontal stand-in (pulley path).
        final BlockState fixedH = CreateElevatorAssembler.withContactFacing(horizontal, Direction.EAST);
        check("A HORIZONTAL_FACING selected for horizontal state",
                fixedH.getValue(BlockStateProperties.HORIZONTAL_FACING) == Direction.EAST);

        // All four horizontal directions work on BOTH property kinds (axis != Y guaranteed by callers).
        for (final Direction side : new Direction[]{Direction.NORTH, Direction.EAST, Direction.SOUTH, Direction.WEST}) {
            final BlockState s = CreateElevatorAssembler.withContactFacing(sixDir, side);
            check("A 6-dir side " + side, s.getValue(BlockStateProperties.FACING) == side);
            final BlockState h = CreateElevatorAssembler.withContactFacing(horizontal, side);
            check("A horizontal side " + side, h.getValue(BlockStateProperties.HORIZONTAL_FACING) == side);
        }

        // Guards: vertical sides are rejected (contacts are horizontal-only), null-safe, and a state
        // with neither property passes through unchanged.
        check("A vertical UP guarded", CreateElevatorAssembler.withContactFacing(sixDir, Direction.UP) == sixDir);
        check("A vertical DOWN guarded", CreateElevatorAssembler.withContactFacing(sixDir, Direction.DOWN) == sixDir);
        check("A null side guarded", CreateElevatorAssembler.withContactFacing(sixDir, null) == sixDir);
        check("A null state guarded", CreateElevatorAssembler.withContactFacing(null, Direction.NORTH) == null);
        final BlockState plain = Blocks.STONE.defaultBlockState();
        check("A no-facing state untouched", CreateElevatorAssembler.withContactFacing(plain, Direction.NORTH) == plain);

        // Idempotence: applying the same side twice is stable.
        final BlockState once = CreateElevatorAssembler.withContactFacing(sixDir, Direction.SOUTH);
        final BlockState twice = CreateElevatorAssembler.withContactFacing(once, Direction.SOUTH);
        check("A idempotent", once.equals(twice));
    }

    // ------------------------------------------------------------------

    private static void check(final String name, final boolean ok) {
        checks++;
        if (!ok) {
            failures++;
            System.out.println("FAIL: " + name);
        }
    }

    private TransferHardeningTest() {
    }
}