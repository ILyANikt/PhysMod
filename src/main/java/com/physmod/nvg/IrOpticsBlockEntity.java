package com.physmod.nvg;

import com.physmod.registry.ModBlockEntities;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import org.jetbrains.annotations.Nullable;

/**
 * Block entity for {@link IrOpticsBlock} ({@code frontmine:ir_optics}).
 *
 * <p>Remembers the optics unit's last selected vision channel ({@code 0 = Day},
 * {@code 1 = Green NVG}, {@code 2 = White NVG}, {@code 3 = Thermal}). Dedicated-server safe
 * (zero client imports).</p>
 */
public class IrOpticsBlockEntity extends BlockEntity {

    public static final int MODE_DAY = 0;
    public static final int MODE_GREEN_NVG = 1;
    public static final int MODE_WHITE_NVG = 2;
    public static final int MODE_THERMAL = 3;

    private int lastVisionMode = MODE_DAY;

    public IrOpticsBlockEntity(final BlockPos pos, final BlockState state) {
        super(ModBlockEntities.IR_OPTICS.get(), pos, state);
    }

    public int getLastVisionMode() {
        return this.lastVisionMode;
    }

    public void setLastVisionMode(final int mode) {
        this.lastVisionMode = Mth.clamp(mode, MODE_DAY, MODE_THERMAL);
        setChanged();
    }

    @Override
    protected void saveAdditional(final CompoundTag tag) {
        super.saveAdditional(tag);
        tag.putInt("VisionMode", this.lastVisionMode);
    }

    @Override
    public void load(final CompoundTag tag) {
        super.load(tag);
        this.lastVisionMode = tag.contains("VisionMode", Tag.TAG_INT)
                ? Mth.clamp(tag.getInt("VisionMode"), MODE_DAY, MODE_THERMAL)
                : MODE_DAY;
    }

    @Override
    public CompoundTag getUpdateTag() {
        final CompoundTag tag = new CompoundTag();
        saveAdditional(tag);
        return tag;
    }

    @Nullable
    @Override
    public ClientboundBlockEntityDataPacket getUpdatePacket() {
        return ClientboundBlockEntityDataPacket.create(this);
    }
}
