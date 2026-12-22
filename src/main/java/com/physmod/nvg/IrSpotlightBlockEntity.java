package com.physmod.nvg;

import com.physmod.registry.ModBlockEntities;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.DistExecutor;
import org.jetbrains.annotations.Nullable;

/**
 * Block entity for {@link IrSpotlightBlock} ({@code frontmine:ir_spotlight} and
 * {@code frontmine:spotlight}).
 *
 * <p>Persists optional beam parameters ({@code Range}, {@code Angle}, {@code Intensity}) and
 * registers/unregisters itself in the client-side {@code ClientIrSpotlightLights} tracker on load
 * and unload so visible &amp; IR beams and 128-block lens glare collect in {@code O(loaded spotlights)}
 * with zero chunk scanning. Dedicated-server safe (zero client imports).</p>
 */
public class IrSpotlightBlockEntity extends BlockEntity {

    public static final float DEFAULT_RANGE = 32.0f;
    public static final float DEFAULT_ANGLE = 46.0f;
    public static final float DEFAULT_INTENSITY = 0.62f;

    public static final float DEFAULT_VISIBLE_RANGE = 36.0f;
    public static final float DEFAULT_VISIBLE_ANGLE = 48.0f;
    public static final float DEFAULT_VISIBLE_INTENSITY = 1.05f;

    private static final float MIN_INTENSITY = 0.15f;
    private static final float MAX_INTENSITY = 1.50f;

    // Negative sentinel = use block-variant default (visible vs IR) lazily
    private float range = -1.0f;
    private float angle = -1.0f;
    private float intensity = -1.0f;

    public IrSpotlightBlockEntity(final BlockPos pos, final BlockState state) {
        super(ModBlockEntities.IR_SPOTLIGHT.get(), pos, state);
    }

    public boolean isInfrared() {
        return this.getBlockState().getBlock() instanceof IrSpotlightBlock b ? b.isInfrared() : true;
    }

    private float defaultRange() {
        return isInfrared() ? DEFAULT_RANGE : DEFAULT_VISIBLE_RANGE;
    }

    private float defaultAngle() {
        return isInfrared() ? DEFAULT_ANGLE : DEFAULT_VISIBLE_ANGLE;
    }

    private float defaultIntensity() {
        return isInfrared() ? DEFAULT_INTENSITY : DEFAULT_VISIBLE_INTENSITY;
    }

    public float getRange() {
        return this.range > 0.0f ? this.range : defaultRange();
    }

    public float getAngle() {
        return this.angle > 0.0f ? this.angle : defaultAngle();
    }

    public float getIntensity() {
        return this.intensity > 0.0f ? this.intensity : defaultIntensity();
    }

    public float getEffectiveIntensity() {
        return getIntensity();
    }

    public void setBeamParams(final float range, final float angle, final float intensity) {
        this.range = Float.isFinite(range) ? Mth.clamp(range, 4.0f, 96.0f) : defaultRange();
        this.angle = Float.isFinite(angle) ? Mth.clamp(angle, 10.0f, 120.0f) : defaultAngle();
        this.intensity = Float.isFinite(intensity) ? Mth.clamp(intensity, MIN_INTENSITY, MAX_INTENSITY) : defaultIntensity();
        setChanged();
        if (this.level != null && !this.level.isClientSide()) {
            final BlockState state = getBlockState();
            this.level.sendBlockUpdated(this.worldPosition, state, state, 3);
        }
    }

    @Override
    public void onLoad() {
        super.onLoad();
        if (this.level != null && this.level.isClientSide()) {
            DistExecutor.unsafeRunWhenOn(Dist.CLIENT,
                    () -> () -> com.physmod.nvg.client.ClientIrSpotlightLights.register(this));
        }
    }

    @Override
    public void setRemoved() {
        super.setRemoved();
        if (this.level != null && this.level.isClientSide()) {
            DistExecutor.unsafeRunWhenOn(Dist.CLIENT,
                    () -> () -> com.physmod.nvg.client.ClientIrSpotlightLights.unregister(this));
        }
    }

    @Override
    public void onChunkUnloaded() {
        super.onChunkUnloaded();
        if (this.level != null && this.level.isClientSide()) {
            DistExecutor.unsafeRunWhenOn(Dist.CLIENT,
                    () -> () -> com.physmod.nvg.client.ClientIrSpotlightLights.unregister(this));
        }
    }

    @Override
    protected void saveAdditional(final CompoundTag tag) {
        super.saveAdditional(tag);
        if (this.range > 0.0f) {
            tag.putFloat("Range", this.range);
        }
        if (this.angle > 0.0f) {
            tag.putFloat("Angle", this.angle);
        }
        if (this.intensity > 0.0f) {
            tag.putFloat("Intensity", this.intensity);
        }
    }

    @Override
    public void load(final CompoundTag tag) {
        super.load(tag);
        if (tag.contains("Range", Tag.TAG_FLOAT)) {
            final float r = tag.getFloat("Range");
            this.range = Float.isFinite(r) ? Mth.clamp(r, 4.0f, 96.0f) : -1.0f;
        } else {
            this.range = -1.0f;
        }
        if (tag.contains("Angle", Tag.TAG_FLOAT)) {
            final float a = tag.getFloat("Angle");
            this.angle = Float.isFinite(a) ? Mth.clamp(a, 10.0f, 120.0f) : -1.0f;
        } else {
            this.angle = -1.0f;
        }
        if (tag.contains("Intensity", Tag.TAG_FLOAT)) {
            final float i = tag.getFloat("Intensity");
            this.intensity = Float.isFinite(i) ? Mth.clamp(i, MIN_INTENSITY, MAX_INTENSITY) : -1.0f;
        } else {
            this.intensity = -1.0f;
        }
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
