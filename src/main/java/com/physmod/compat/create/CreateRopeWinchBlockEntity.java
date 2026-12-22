package com.physmod.compat.create;

import com.physmod.PhysMod;
import com.physmod.config.PhysModServerConfig;
import com.physmod.content.rope.RopeHolder;
import com.physmod.content.rope.RopeHolderEntity;
import com.physmod.content.rope.RopeWinchBlock;
import com.physmod.content.rope.RopeWinchDrive;
import com.physmod.physics.VsBridge;
import com.physmod.registry.ModBlockEntities;
import com.simibubi.create.content.kinetics.BlockStressValues;
import com.simibubi.create.content.kinetics.base.KineticBlockEntity;
import com.simibubi.create.foundation.utility.Couple;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

/**
 * Create kinetic rope winch block entity (bug 4), instantiated ONLY when Create 0.5.1 is present
 * ({@link CreateCompat}). Extends Create's {@link KineticBlockEntity} so the rotation propagator
 * feeds it shaft speed, and implements the Create-free {@link RopeWinchDrive} / {@link RopeHolderEntity}
 * so {@code RopeManager} and the client renderer treat it exactly like the autonomous winch.
 *
 * <p>It cannot extend {@code RopeHolderBlockEntity} (single inheritance — Create's BE base wins), so
 * the small anchor / render-bbox helpers are reproduced here. The actual length change is applied by
 * {@code RopeManager.tickWinch} (which owns the strand), reading {@link #getMovementSpeed()}: the
 * original {@code clamp(convertToLinear(getSpeed()), -.49, .49)} with {@code convertToLinear =
 * speed/512}. Overstress is handled by Create itself ({@code getSpeed()} collapses to 0 when the
 * network is overstressed), which idles the kinetic drive and leaves the redstone fallback in charge.
 *
 * <p>This class imports Create types and must never be loaded without Create.
 */
public class CreateRopeWinchBlockEntity extends KineticBlockEntity implements RopeWinchDrive, RopeHolderEntity {

    public CreateRopeWinchBlockEntity(final BlockPos pos, final BlockState state) {
        super(ModBlockEntities.ROPE_WINCH.get(), pos, state);
    }

    // ------------------------------------------------------------------------------------------------
    // RopeWinchDrive
    // ------------------------------------------------------------------------------------------------

    @Override
    public double getMovementSpeed() {
        // Original Aeronautics RopeWinchBlockEntity.getMovementSpeed: linear speed clamped to ±0.49
        // blocks/tick. getSpeed() is 0 when overstressed (Create), so the drive idles then.
        return Mth.clamp(convertToLinear(getSpeed()), -0.49f, 0.49f);
    }

    @Override
    public float getRotationSpeed() {
        return getSpeed();
    }

    @Override
    public boolean isKinetic() {
        return true;
    }

    @Override
    public boolean isPowered() {
        return this.level != null && this.level.hasNeighborSignal(this.worldPosition);
    }

    // ------------------------------------------------------------------------------------------------
    // Stress (Create network impact). W1 (bug-4 audit): NO calculateStressApplied() override — the
    // base KineticBlockEntity implementation resolves BlockStressValues.getImpact(getStressConfigKey())
    // through the "frontmine" provider below (the SAME configured value) AND records lastStressApplied,
    // which write() persists as Network.AddedStress and load-time addSilently subtracts from
    // unloadedStress. The former override returned the config value but left lastStressApplied = 0
    // → phantom network stress after reload → false overstress of the whole Create network.
    // The provider also exposes the impact to Create's stressometer / goggles.
    // ------------------------------------------------------------------------------------------------

    /**
     * Registers a {@code frontmine}-namespace stress provider so Create resolves the winch impact
     * (default 4.0 SU/RPM, parity with Create's rope pulley). Called once from common setup, guarded
     * by {@link CreateCompat#isLoaded()}.
     */
    public static void registerStressValues() {
        BlockStressValues.registerProvider(PhysMod.MOD_ID, new BlockStressValues.IStressValueProvider() {
            @Override
            public double getImpact(final Block block) {
                return block instanceof RopeWinchBlock ? PhysModServerConfig.getRopeWinchStressImpact() : 0.0;
            }

            @Override
            public double getCapacity(final Block block) {
                return 0.0;
            }

            @Override
            public boolean hasImpact(final Block block) {
                return block instanceof RopeWinchBlock;
            }

            @Override
            public boolean hasCapacity(final Block block) {
                return false;
            }

            @Override
            @Nullable
            public Couple<Integer> getGeneratedRPM(final Block block) {
                // S2 (bug-4 audit): the contract is @Nullable — null means "no stress capacity".
                // The winch is a consumer, not a generator; Couple.create(0, 0) would advertise a
                // 0-RPM generator instead (BlockStressValues.getGeneratedRPM itself returns null
                // when no provider is registered).
                return null;
            }
        });
    }

    // ------------------------------------------------------------------------------------------------
    // RopeHolderEntity (reproduced from RopeHolderBlockEntity — cannot inherit it)
    // ------------------------------------------------------------------------------------------------

    @Override
    public Vec3 getAnchorWorld() {
        if (this.level == null || !(getBlockState().getBlock() instanceof RopeHolder holder)) {
            return Vec3.atCenterOf(this.worldPosition);
        }
        return VsBridge.toWorldPosition(this.level, holder.getAnchorLocal(this.worldPosition, getBlockState()));
    }

    /** W3: inflate to the maximum rope range in BLOCKS (maxLength counts segments). */
    @Override
    public AABB getRenderBoundingBox() {
        return new AABB(this.worldPosition).inflate(
                PhysModServerConfig.getRopeMaxLength() * PhysModServerConfig.getRopeSegmentLength() + 16.0);
    }
}