package com.physmod.postfx.content;

import com.physmod.ambient.zone.ZoneSet;
import com.physmod.postfx.data.VisualFieldSavedData;
import com.physmod.postfx.model.VisualFieldConfig;
import com.physmod.postfx.play.PostFxServerEngine;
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
 * Block entity for {@link VisualFieldBlock}: stores the composite CSG {@link ZoneSet} and
 * {@link VisualFieldConfig}, mirroring both to {@link VisualFieldSavedData} on the server and
 * syncing update tags to clients for 3D wand zone visualization.
 */
public class VisualFieldBlockEntity extends BlockEntity {

    private final ZoneSet zones = new ZoneSet();
    private VisualFieldConfig config = VisualFieldConfig.DEFAULT;

    public VisualFieldBlockEntity(final BlockPos pos, final BlockState state) {
        super(ModBlockEntities.VISUAL_FIELD.get(), pos, state);
    }

    public ZoneSet getZoneSet() {
        return this.zones;
    }

    public VisualFieldConfig getConfig() {
        return this.config;
    }

    public void applyConfig(final VisualFieldConfig next) {
        this.config = next != null ? next.sanitized() : VisualFieldConfig.DEFAULT;
        markChanged();
    }

    /**
     * Reconciles this BE from {@link VisualFieldSavedData} (used after unloaded-chunk wand or
     * command edits). Does not recurse back into {@code SavedData.upsertRaw}.
     */
    public void applyFromSavedData(final ZoneSet nextZones, final VisualFieldConfig nextConfig) {
        this.zones.clear();
        this.zones.load(nextZones.save());
        this.config = nextConfig != null ? nextConfig.sanitized() : VisualFieldConfig.DEFAULT;
        setChanged();
        if (this.level instanceof ServerLevel sl) {
            final BlockState state = getBlockState();
            sl.sendBlockUpdated(this.worldPosition, state, state, 3);
        }
    }

    /** Marks dirty, persists to {@link VisualFieldSavedData}, syncs clients, and invalidates player state. */
    public void markChanged() {
        setChanged();
        if (this.level instanceof ServerLevel sl) {
            VisualFieldSavedData.upsert(sl, this);
            final BlockState state = getBlockState();
            sl.sendBlockUpdated(this.worldPosition, state, state, 3);
            PostFxServerEngine.invalidateAll();
        }
    }

    @Override
    public void onLoad() {
        super.onLoad();
        if (this.level instanceof ServerLevel sl) {
            final VisualFieldSavedData.Entry existing = VisualFieldSavedData.get(sl).getByPos(this.worldPosition);
            if (existing != null && existing.isDirtyForBe()) {
                // Reconcile edits made while this anchor chunk was unloaded.
                applyFromSavedData(existing.zones(), existing.config());
                VisualFieldSavedData.clearDirtyForBe(sl, this.worldPosition);
            } else {
                VisualFieldSavedData.upsert(sl, this);
            }
        }
    }

    // ------------------------------------------------------------------
    // NBT
    // ------------------------------------------------------------------

    @Override
    protected void saveAdditional(final CompoundTag tag) {
        super.saveAdditional(tag);
        tag.put("Zones", this.zones.save());
        tag.put("Config", this.config.toTag());
    }

    @Override
    public void load(final CompoundTag tag) {
        super.load(tag);
        if (tag.contains("Zones", Tag.TAG_LIST)) {
            this.zones.load(tag.getList("Zones", Tag.TAG_COMPOUND));
        }
        if (tag.contains("Config", Tag.TAG_COMPOUND)) {
            this.config = VisualFieldConfig.fromTag(tag.getCompound("Config"));
        }
        if (this.level instanceof ServerLevel sl) {
            VisualFieldSavedData.upsert(sl, this);
            PostFxServerEngine.invalidateAll();
        }
    }

    // ------------------------------------------------------------------
    // Client sync (compact Zones-only update tag for 3D wand highlight;
    // full VisualFieldConfig is sent exclusively to Creative editors via S2COpenVisualFieldPacket)
    // ------------------------------------------------------------------

    @Override
    public CompoundTag getUpdateTag() {
        final CompoundTag tag = new CompoundTag();
        tag.put("Zones", this.zones.save());
        return tag;
    }

    @Nullable
    @Override
    public ClientboundBlockEntityDataPacket getUpdatePacket() {
        return ClientboundBlockEntityDataPacket.create(this);
    }
}
