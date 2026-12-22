package com.physmod.elevator;

import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.network.syncher.EntityDataSerializers;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.tags.DamageTypeTags;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import net.minecraftforge.network.NetworkHooks;
import org.jetbrains.annotations.Nullable;

/**
 * Native elevator cabin platform (B2, batch-2): a solid-top, gravity-free platform entity that moves
 * vertically between the controller's floor stops. ALL movement is server-authoritative — the
 * {@link ElevatorControllerBlockEntity} tick drives {@code setPos} (smooth {@link ElevatorLogic#SPEED}
 * steps, no overshoot) and carries standing players; the entity itself never runs physics. Clients
 * only interpolate the tracked position (update interval 1).
 *
 * <p>Players stand on the platform ({@link #canBeCollidedWith()}) and are carried while it moves; at a
 * floor stop the platform top is exactly the floor feet level, so walking off is natural. The cabin
 * persists with the chunk; its owning controller re-adopts or respawns it after unload/reload.
 *
 * <p>Dedicated-server safe: zero client imports. The visual is a scaled iron-block platform rendered
 * by the client-only {@code ElevatorCabinRenderer} (no custom texture needed).
 */
public class ElevatorCabinEntity extends Entity {

    private static final EntityDataAccessor<Float> DATA_SIZE_X =
            SynchedEntityData.defineId(ElevatorCabinEntity.class, EntityDataSerializers.FLOAT);
    private static final EntityDataAccessor<Float> DATA_SIZE_Z =
            SynchedEntityData.defineId(ElevatorCabinEntity.class, EntityDataSerializers.FLOAT);

    /** Owning controller (NBT-persisted); used for orphan cleanup when the controller is gone. */
    @Nullable
    private BlockPos controllerPos;

    public ElevatorCabinEntity(final EntityType<? extends ElevatorCabinEntity> type, final Level level) {
        super(type, level);
        this.blocksBuilding = false;
        this.setNoGravity(true);
    }

    @Override
    protected void defineSynchedData() {
        this.entityData.define(DATA_SIZE_X, 1.0f);
        this.entityData.define(DATA_SIZE_Z, 1.0f);
    }

    /** Sets the platform footprint (blocks) to the shaft column size and refreshes the bounding box. */
    public void setColumnSize(final float sizeX, final float sizeZ) {
        this.entityData.set(DATA_SIZE_X, Math.max(0.5f, Math.min(sizeX, ElevatorLogic.MAX_COLUMN_AXIS)));
        this.entityData.set(DATA_SIZE_Z, Math.max(0.5f, Math.min(sizeZ, ElevatorLogic.MAX_COLUMN_AXIS)));
        this.refreshDimensions();
    }

    public float getSizeX() {
        return this.entityData.get(DATA_SIZE_X);
    }

    public float getSizeZ() {
        return this.entityData.get(DATA_SIZE_Z);
    }

    public void setControllerPos(@Nullable final BlockPos pos) {
        this.controllerPos = pos == null ? null : pos.immutable();
    }

    @Nullable
    public BlockPos getControllerPos() {
        return this.controllerPos;
    }

    @Override
    protected AABB makeBoundingBox() {
        final double w = this.entityData.get(DATA_SIZE_X);
        final double d = this.entityData.get(DATA_SIZE_Z);
        final double x = this.getX();
        final double y = this.getY();
        final double z = this.getZ();
        return new AABB(x - w / 2.0d, y, z - d / 2.0d, x + w / 2.0d, y + ElevatorLogic.CABIN_HEIGHT, z + d / 2.0d);
    }

    @Override
    public void onSyncedDataUpdated(final EntityDataAccessor<?> key) {
        super.onSyncedDataUpdated(key);
        if (DATA_SIZE_X.equals(key) || DATA_SIZE_Z.equals(key)) {
            this.refreshDimensions();
        }
    }

    @Override
    public void tick() {
        super.tick();
        // Server-side orphan cleanup (cheap, every 40 ticks): a cabin whose controller block entity no
        // longer exists (broken / regenerated away) discards itself instead of floating forever. A
        // cabin superseded by a re-bind (controller references a different UUID) also discards.
        if (!this.level().isClientSide() && this.controllerPos != null && this.tickCount % 40 == 0) {
            if (this.level().isLoaded(this.controllerPos)) {
                if (!(this.level().getBlockEntity(this.controllerPos) instanceof ElevatorControllerBlockEntity be)) {
                    this.discard();
                } else if (be.getCabinUuid() != null && !be.getCabinUuid().equals(this.getUUID())) {
                    this.discard();
                }
            }
        }
    }

    /** Players can stand on the platform (solid top collision). */
    @Override
    public boolean canBeCollidedWith() {
        return true;
    }

    @Override
    public boolean isPushable() {
        return false;
    }

    /** The crosshair ignores the cabin so block interaction behind it keeps working. */
    @Override
    public boolean isPickable() {
        return false;
    }

    /** Invulnerable platform — only bypass-invulnerability damage (e.g. {@code /kill}) can remove it. */
    @Override
    public boolean hurt(final DamageSource source, final float amount) {
        if (this.isRemoved() || !source.is(DamageTypeTags.BYPASSES_INVULNERABILITY)) {
            return false;
        }
        return super.hurt(source, amount);
    }

    @Override
    public boolean fireImmune() {
        return true;
    }

    @Override
    protected void readAdditionalSaveData(final CompoundTag tag) {
        if (tag.contains("CtrlX", net.minecraft.nbt.Tag.TAG_ANY_NUMERIC)) {
            this.controllerPos = new BlockPos(tag.getInt("CtrlX"), tag.getInt("CtrlY"), tag.getInt("CtrlZ"));
        }
        final float sx = tag.contains("SizeX") ? tag.getFloat("SizeX") : 1.0f;
        final float sz = tag.contains("SizeZ") ? tag.getFloat("SizeZ") : 1.0f;
        setColumnSize(sx, sz);
        this.setNoGravity(true);
    }

    @Override
    protected void addAdditionalSaveData(final CompoundTag tag) {
        if (this.controllerPos != null) {
            tag.putInt("CtrlX", this.controllerPos.getX());
            tag.putInt("CtrlY", this.controllerPos.getY());
            tag.putInt("CtrlZ", this.controllerPos.getZ());
        }
        tag.putFloat("SizeX", getSizeX());
        tag.putFloat("SizeZ", getSizeZ());
    }

    @Override
    public Packet<ClientGamePacketListener> getAddEntityPacket() {
        return NetworkHooks.getEntitySpawningPacket(this);
    }
}