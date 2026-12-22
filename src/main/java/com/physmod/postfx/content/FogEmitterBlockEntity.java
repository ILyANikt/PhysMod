package com.physmod.postfx.content;

import com.physmod.postfx.model.FogEmitterConfig;
import com.physmod.postfx.play.FogEmitterSavedData;
import com.physmod.registry.ModBlockEntities;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.jetbrains.annotations.Nullable;

/**
 * Block entity for {@link FogEmitterBlock}: persists {@link FogEmitterConfig} in block-entity NBT
 * and mirrors changes into per-dimension {@link FogEmitterSavedData} so 3D volumes render across
 * chunks and sync immediately to clients.
 */
public class FogEmitterBlockEntity extends BlockEntity {

    private FogEmitterConfig config = FogEmitterConfig.DEFAULT;

    public FogEmitterBlockEntity(final BlockPos pos, final BlockState state) {
        super(ModBlockEntities.FOG_EMITTER.get(), pos, state);
    }

    public FogEmitterConfig getConfig() {
        return this.config;
    }

    public void applyConfig(@Nullable final FogEmitterConfig next) {
        this.config = next != null ? next.sanitized() : FogEmitterConfig.DEFAULT;
        setChanged();
        if (this.level instanceof ServerLevel sl) {
            FogEmitterSavedData.upsert(sl, this.worldPosition, this.config);
            final BlockState state = getBlockState();
            sl.sendBlockUpdated(this.worldPosition, state, state, 3);
        }
    }

    @Override
    public void onLoad() {
        super.onLoad();
        if (this.level instanceof ServerLevel sl) {
            FogEmitterSavedData.upsert(sl, this.worldPosition, this.config);
        }
    }

    @Override
    protected void saveAdditional(final CompoundTag tag) {
        super.saveAdditional(tag);
        tag.put("Config", this.config.toTag());
    }

    @Override
    public void load(final CompoundTag tag) {
        super.load(tag);
        if (tag.contains("Config", Tag.TAG_COMPOUND)) {
            this.config = FogEmitterConfig.fromTag(tag.getCompound("Config"));
        } else {
            this.config = FogEmitterConfig.DEFAULT;
        }
        if (this.level instanceof ServerLevel sl) {
            FogEmitterSavedData.upsert(sl, this.worldPosition, this.config);
        }
    }

    @Override
    public CompoundTag getUpdateTag() {
        final CompoundTag tag = new CompoundTag();
        tag.put("Config", this.config.toTag());
        return tag;
    }

    @Nullable
    @Override
    public ClientboundBlockEntityDataPacket getUpdatePacket() {
        return ClientboundBlockEntityDataPacket.create(this);
    }
}
