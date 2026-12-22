package com.physmod.postfx.content;

import com.physmod.postfx.play.FogEmitterSavedData;
import com.physmod.util.EditorPermissions;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BaseEntityBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.PushReaction;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.EntityCollisionContext;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.DistExecutor;
import org.jetbrains.annotations.Nullable;

/**
 * Collisionless, Survival-invisible 3D volumetric fog, dust, and light-shaft emitter block
 * ({@code frontmine:fog_emitter}).
 *
 * <p>In Survival/Adventure/Spectator mode the block has an empty selection &amp; collision shape
 * and {@link RenderShape#INVISIBLE}. In Creative mode ({@link EditorPermissions#canUseEditor})
 * it exposes a clickable 4..12 center cube for easy RMB GUI editing or removal while always
 * keeping {@link #getCollisionShape} completely walk-through ({@link Shapes#empty()}).</p>
 */
public class FogEmitterBlock extends BaseEntityBlock {

    private static final VoxelShape EDITOR_SHAPE = Block.box(4.0, 4.0, 4.0, 12.0, 12.0, 12.0);

    public FogEmitterBlock() {
        super(Properties.of()
                .noCollission()
                .noOcclusion()
                .noLootTable()
                .strength(-1.0f, 3600000.0f)
                .pushReaction(PushReaction.DESTROY));
    }

    @Override
    public RenderShape getRenderShape(final BlockState state) {
        return RenderShape.INVISIBLE;
    }

    @Override
    public boolean propagatesSkylightDown(final BlockState state, final BlockGetter level, final BlockPos pos) {
        return true;
    }

    @Override
    public float getShadeBrightness(final BlockState state, final BlockGetter level, final BlockPos pos) {
        return 1.0f;
    }

    @Override
    public VoxelShape getCollisionShape(final BlockState state, final BlockGetter level,
                                        final BlockPos pos, final CollisionContext ctx) {
        return Shapes.empty();
    }

    @Override
    public VoxelShape getShape(final BlockState state, final BlockGetter level,
                               final BlockPos pos, final CollisionContext ctx) {
        if (ctx instanceof EntityCollisionContext ecc
                && ecc.getEntity() instanceof Player player
                && EditorPermissions.canUseEditor(player)) {
            return EDITOR_SHAPE;
        }
        return Shapes.empty();
    }

    @Nullable
    @Override
    public BlockEntity newBlockEntity(final BlockPos pos, final BlockState state) {
        return new FogEmitterBlockEntity(pos, state);
    }

    @Override
    public InteractionResult use(final BlockState state, final Level level, final BlockPos pos,
                                 final Player player, final InteractionHand hand, final BlockHitResult hit) {
        if (!EditorPermissions.canUseEditor(player)) {
            return InteractionResult.PASS;
        }
        if (hand != InteractionHand.MAIN_HAND) {
            return InteractionResult.PASS;
        }
        if (level.isClientSide()) {
            final BlockPos targetPos = pos.immutable();
            DistExecutor.unsafeRunWhenOn(Dist.CLIENT,
                    () -> () -> com.physmod.postfx.client.ClientFogEmitterManager.openEditorScreen(targetPos));
            return InteractionResult.SUCCESS;
        }
        return InteractionResult.CONSUME;
    }

    @Override
    public void onRemove(final BlockState state, final Level level, final BlockPos pos,
                         final BlockState newState, final boolean isMoving) {
        if (!state.is(newState.getBlock()) && level instanceof ServerLevel sl) {
            FogEmitterSavedData.remove(sl, pos);
        }
        super.onRemove(state, level, pos, newState, isMoving);
    }
}
