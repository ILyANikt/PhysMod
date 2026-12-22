package com.physmod.elevator;

import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.jetbrains.annotations.Nullable;

/**
 * Per-floor call point (B2, batch-2): a small no-collision button block placed at a shaft floor exit
 * by the auto-bind. Stores its owning controller position and the floor feet Y it calls; right-click
 * routes a validated floor request to the controller (server-side). Legacy-absent-safe NBT.
 */
public class ElevatorCallBlockEntity extends BlockEntity {

    private BlockPos controllerPos = BlockPos.ZERO;
    private int floorY;

    public ElevatorCallBlockEntity(final BlockPos pos, final BlockState state) {
        super(ElevatorRegistry.CALL_BE.get(), pos, state);
    }

    /** Bind-time link setup (server). */
    public void setLink(final BlockPos controllerPos, final int floorY) {
        this.controllerPos = controllerPos.immutable();
        this.floorY = floorY;
        setChanged();
    }

    public BlockPos getControllerPos() {
        return this.controllerPos;
    }

    public int getFloorY() {
        return this.floorY;
    }

    /** The linked controller BE, or null when missing/unloaded/not a controller. */
    @Nullable
    public ElevatorControllerBlockEntity findController() {
        if (this.level == null || this.controllerPos.equals(BlockPos.ZERO) || !this.level.isLoaded(this.controllerPos)) {
            return null;
        }
        return this.level.getBlockEntity(this.controllerPos) instanceof ElevatorControllerBlockEntity be ? be : null;
    }

    @Override
    protected void saveAdditional(final CompoundTag tag) {
        super.saveAdditional(tag);
        tag.putInt("CtrlX", this.controllerPos.getX());
        tag.putInt("CtrlY", this.controllerPos.getY());
        tag.putInt("CtrlZ", this.controllerPos.getZ());
        tag.putInt("FloorY", this.floorY);
    }

    @Override
    public void load(final CompoundTag tag) {
        super.load(tag);
        if (tag.contains("CtrlX", Tag.TAG_ANY_NUMERIC)) {
            this.controllerPos = new BlockPos(tag.getInt("CtrlX"), tag.getInt("CtrlY"), tag.getInt("CtrlZ"));
        }
        this.floorY = tag.getInt("FloorY");
    }

    @Override
    public CompoundTag getUpdateTag() {
        return saveWithoutMetadata();
    }

    @Nullable
    @Override
    public ClientboundBlockEntityDataPacket getUpdatePacket() {
        return ClientboundBlockEntityDataPacket.create(this);
    }
}