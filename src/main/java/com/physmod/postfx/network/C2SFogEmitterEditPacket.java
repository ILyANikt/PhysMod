package com.physmod.postfx.network;

import com.physmod.postfx.content.FogEmitterBlockEntity;
import com.physmod.postfx.model.FogEmitterConfig;
import com.physmod.util.EditorPermissions;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/**
 * C2S: saves an updated {@link FogEmitterConfig} to a loaded {@link FogEmitterBlockEntity}.
 * Strictly Creative-only ({@link EditorPermissions#canUseEditor}), distance-checked,
 * chunk-loaded-checked, and rate-limited via {@link PostFxNetwork#tryEdit}.
 */
public record C2SFogEmitterEditPacket(BlockPos pos, FogEmitterConfig config) {

    private static final double MAX_EDIT_DIST_SQR = 64.0 * 64.0;

    public static void encode(final C2SFogEmitterEditPacket msg, final FriendlyByteBuf buf) {
        buf.writeBlockPos(msg.pos);
        msg.config.toBuf(buf);
    }

    public static C2SFogEmitterEditPacket decode(final FriendlyByteBuf buf) {
        final BlockPos pos = buf.readBlockPos().immutable();
        final FogEmitterConfig cfg = FogEmitterConfig.fromBuf(buf);
        return new C2SFogEmitterEditPacket(pos, cfg);
    }

    public static void handle(final C2SFogEmitterEditPacket msg, final Supplier<NetworkEvent.Context> ctx) {
        final NetworkEvent.Context context = ctx.get();
        context.enqueueWork(() -> {
            final ServerPlayer sender = context.getSender();
            if (!EditorPermissions.canUseEditor(sender) || !sender.isAlive() || !sender.mayBuild()) {
                return;
            }
            if (!PostFxNetwork.tryEdit(sender)) {
                return;
            }
            if (!(sender.level() instanceof ServerLevel level)) {
                return;
            }
            if (!level.isInWorldBounds(msg.pos) || !level.hasChunkAt(msg.pos)) {
                return;
            }
            if (sender.distanceToSqr(Vec3.atCenterOf(msg.pos)) > MAX_EDIT_DIST_SQR) {
                return;
            }
            if (level.getBlockEntity(msg.pos) instanceof FogEmitterBlockEntity be) {
                be.applyConfig(msg.config);
            }
        });
        context.setPacketHandled(true);
    }
}
