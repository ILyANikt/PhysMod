package com.physmod.loot.network;

import com.physmod.loot.LootShipHelper;
import com.physmod.loot.data.LootSpotMode;
import com.physmod.loot.entity.LootSpotEntity;
import com.physmod.registry.ModEntities;
import com.physmod.util.EditorPermissions;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/**
 * C2S: Creative-mode mapmaker creates a new {@link LootSpotEntity} from the Inventory Item Picker
 * after right-clicking a block with {@code LootSpotEditorItem}. Supports spawning on VS2 ships via
 * {@link LootShipHelper#resolveSpawnPos} and immediately replies with
 * {@link S2COpenLootSpotEditorPacket}.
 */
public record C2SCreateLootSpotPacket(
        BlockPos hitPos,
        Direction hitFace,
        double hitX,
        double hitY,
        double hitZ,
        ItemStack initialItem,
        int mode,
        int respawnTicks
) {

    private static final double MAX_CREATE_RANGE = 16.0;
    private static final double SURFACE_OFFSET = 0.02;

    public static void encode(final C2SCreateLootSpotPacket msg, final FriendlyByteBuf buf) {
        buf.writeBlockPos(msg.hitPos);
        buf.writeEnum(msg.hitFace);
        buf.writeDouble(msg.hitX);
        buf.writeDouble(msg.hitY);
        buf.writeDouble(msg.hitZ);
        buf.writeItem(msg.initialItem == null ? ItemStack.EMPTY : msg.initialItem);
        buf.writeVarInt(msg.mode);
        buf.writeVarInt(msg.respawnTicks);
    }

    public static C2SCreateLootSpotPacket decode(final FriendlyByteBuf buf) {
        final BlockPos hitPos = buf.readBlockPos();
        final Direction hitFace = buf.readEnum(Direction.class);
        final double hitX = buf.readDouble();
        final double hitY = buf.readDouble();
        final double hitZ = buf.readDouble();
        final ItemStack initialItem = buf.readItem();
        final int mode = buf.readVarInt();
        final int respawnTicks = buf.readVarInt();
        return new C2SCreateLootSpotPacket(hitPos, hitFace, hitX, hitY, hitZ, initialItem, mode, respawnTicks);
    }

    public static void handle(final C2SCreateLootSpotPacket msg, final Supplier<NetworkEvent.Context> ctx) {
        final NetworkEvent.Context context = ctx.get();
        context.enqueueWork(() -> {
            final ServerPlayer sender = context.getSender();
            if (!EditorPermissions.canUseEditor(sender)) {
                return;
            }
            if (!LootNetwork.tryEdit(sender)) {
                return;
            }
            if (!Double.isFinite(msg.hitX) || !Double.isFinite(msg.hitY) || !Double.isFinite(msg.hitZ)) {
                return;
            }
            if (msg.initialItem == null || msg.initialItem.isEmpty()) {
                return;
            }
            final ServerLevel level = sender.serverLevel();
            if (!level.hasChunkAt(msg.hitPos)) {
                return;
            }
            // Validate distance in world space (hitX/Y/Z are world-space hit coordinates from BlockHitResult)
            final Vec3 hitWorld = new Vec3(msg.hitX, msg.hitY, msg.hitZ);
            if (sender.getEyePosition().distanceToSqr(hitWorld) > MAX_CREATE_RANGE * MAX_CREATE_RANGE) {
                return;
            }

            final Vec3 spawnPos = LootShipHelper.resolveSpawnPos(
                    level,
                    msg.hitPos,
                    hitWorld,
                    msg.hitFace.getStepX(),
                    msg.hitFace.getStepY(),
                    msg.hitFace.getStepZ(),
                    SURFACE_OFFSET
            );
            final LootSpotEntity spot = ModEntities.LOOT_SPOT.get().create(level);
            if (spot == null) {
                return;
            }
            spot.setPos(spawnPos.x, spawnPos.y, spawnPos.z);
            final LootSpotMode spotMode = LootSpotMode.byOrdinal(msg.mode);
            spot.setMode(spotMode);
            spot.setRespawnTicks(msg.respawnTicks);
            final ItemStack clone = msg.initialItem.copy();
            spot.setShowcaseItem(clone);
            spot.addPoolEntry(clone, 10);
            spot.setRotation(sender.getYRot(), 0.0f, 0.0f);
            level.addFreshEntity(spot);
            spot.rollAndActivate(level);

            LootNetwork.sendToPlayer(sender, S2COpenLootSpotEditorPacket.fromEntity(spot, false));
        });
        context.setPacketHandled(true);
    }
}
