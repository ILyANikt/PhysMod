package com.physmod.ambient.content;

import com.physmod.ambient.network.AmbientNetwork;
import com.physmod.ambient.play.PlaybackEngine;
import com.physmod.ambient.play.SoundPlayerSavedData;
import com.physmod.util.EditorPermissions;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BaseEntityBlock;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.MapColor;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraftforge.network.NetworkHooks;
import org.jetbrains.annotations.Nullable;

/**
 * Sound Player block: a mapmaker anchor that plays a configured ambient playlist inside its composite
 * zones. Right-click opens the configuration GUI ({@code SoundPlayerMenu}); the wand
 * ({@link SoundConfiguratorItem}) edits its zones.
 *
 * <p>Playback is server-authoritative ({@code PlaybackEngine}); breaking the block stops every
 * player currently hearing it ({@link PlaybackEngine#stopForBlock}).
 */
public class SoundPlayerBlock extends BaseEntityBlock {

    public SoundPlayerBlock() {
        super(Properties.of()
                .mapColor(MapColor.METAL)
                .strength(3.0F, 6.0F)
                .sound(SoundType.METAL)
                .requiresCorrectToolForDrops());
    }

    @Override
    public RenderShape getRenderShape(final BlockState state) {
        return RenderShape.MODEL;
    }

    @Nullable
    @Override
    public BlockEntity newBlockEntity(final BlockPos pos, final BlockState state) {
        return new SoundPlayerBlockEntity(pos, state);
    }

    /** Shared open-GUI helper used by both {@link #use} and {@link SoundConfiguratorItem#useOn}. */
    public static void openGui(final ServerPlayer serverPlayer, final SoundPlayerBlockEntity be) {
        // Push the current library catalog so the GUI track list is populated, then open the menu
        // with a full config snapshot (the client menu cannot read the server BE directly).
        AmbientNetwork.sendLibrary(serverPlayer);
        NetworkHooks.openScreen(serverPlayer, be, buf -> {
            buf.writeBlockPos(be.getBlockPos());
            buf.writeVarInt(be.getMode().id());
            buf.writeVarInt(be.getVolumePercent());
            buf.writeVarInt(be.getFadeMode());
            buf.writeVarInt(be.getTimeGate());
            buf.writeVarInt(be.getWeatherGate());
            buf.writeBoolean(be.isMuteVanillaMusic());
            buf.writeBoolean(be.isServerSync());
            buf.writeBoolean(be.isFadeInOnEnter());
            buf.writeBoolean(be.isSpatialFade());
            buf.writeVarInt(be.getFadeDistance());
            buf.writeVarInt(be.getDelayMinTicks());
            buf.writeVarInt(be.getDelayMaxTicks());
            buf.writeBoolean(be.isDelayRandom());
            final var tracks = be.getTracks();
            buf.writeVarInt(tracks.size());
            for (final String track : tracks) {
                buf.writeUtf(track, 64);
            }
        });
    }

    @Override
    public InteractionResult use(final BlockState state, final Level level, final BlockPos pos,
                                 final Player player, final InteractionHand hand, final BlockHitResult hit) {
        if (level.isClientSide()) {
            return InteractionResult.SUCCESS;
        }
        if (player instanceof ServerPlayer serverPlayer
                && EditorPermissions.canUseEditor(serverPlayer)
                && level.getBlockEntity(pos) instanceof SoundPlayerBlockEntity be) {
            openGui(serverPlayer, be);
            return InteractionResult.CONSUME;
        }
        return InteractionResult.PASS;
    }

    @Override
    public void onRemove(final BlockState state, final Level level, final BlockPos pos,
                         final BlockState newState, final boolean isMoving) {
        if (!state.is(newState.getBlock()) && level instanceof ServerLevel sl) {
            SoundPlayerSavedData.remove(sl, pos);
            PlaybackEngine.stopForBlock(sl, pos);
        }
        super.onRemove(state, level, pos, newState, isMoving);
    }
}