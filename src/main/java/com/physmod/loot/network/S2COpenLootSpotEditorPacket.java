package com.physmod.loot.network;

import com.physmod.loot.data.LootPoolEntry;
import com.physmod.loot.entity.LootSpotEntity;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.DistExecutor;
import net.minecraftforge.network.NetworkEvent;
import org.joml.Vector3f;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * S2C: full authoritative snapshot of a {@link LootSpotEntity} sent exclusively to Creative-mode
 * editors. Opens either {@code LootSpotEditorScreen} or {@code LootGizmoScreen} on the client via
 * {@link DistExecutor} (dedicated-server safe).
 */
public record S2COpenLootSpotEditorPacket(
        int entityId,
        String spotId,
        int mode,
        double x,
        double y,
        double z,
        float yaw,
        float pitch,
        float roll,
        float scale,
        int respawnTicks,
        boolean infinite,
        boolean manualRespawn,
        int ringColor,
        int chargeTicks,
        float ringRadius,
        boolean showRing,
        int emptyWeight,
        String lootTableId,
        ItemStack showcaseItem,
        List<LootPoolEntry> pool,
        boolean openGizmo
) {

    public static S2COpenLootSpotEditorPacket fromEntity(final LootSpotEntity spot, final boolean openGizmo) {
        final Vector3f rot = spot.getRotation();
        final List<LootPoolEntry> poolCopy = new ArrayList<>();
        for (final LootPoolEntry e : spot.getPool()) {
            poolCopy.add(new LootPoolEntry(e.stack().copy(), e.weight()));
        }
        return new S2COpenLootSpotEditorPacket(
                spot.getId(),
                spot.getSpotId(),
                spot.getMode().ordinal(),
                spot.getX(),
                spot.getY(),
                spot.getZ(),
                rot.x,
                rot.y,
                rot.z,
                spot.getScale(),
                spot.getRespawnTicks(),
                spot.isInfinite(),
                spot.isManualRespawn(),
                spot.getRingColorOverride(),
                spot.getChargeTicksOverride(),
                spot.getRingRadiusOverride(),
                spot.isShowRing(),
                spot.getEmptyWeight(),
                spot.getLootTableId() != null ? spot.getLootTableId().toString() : "",
                spot.getShowcaseItem().copy(),
                poolCopy,
                openGizmo
        );
    }

    public static void encode(final S2COpenLootSpotEditorPacket msg, final FriendlyByteBuf buf) {
        buf.writeVarInt(msg.entityId);
        buf.writeUtf(msg.spotId, 64);
        buf.writeVarInt(msg.mode);
        buf.writeDouble(msg.x);
        buf.writeDouble(msg.y);
        buf.writeDouble(msg.z);
        buf.writeFloat(msg.yaw);
        buf.writeFloat(msg.pitch);
        buf.writeFloat(msg.roll);
        buf.writeFloat(msg.scale);
        buf.writeVarInt(msg.respawnTicks);
        buf.writeBoolean(msg.infinite);
        buf.writeBoolean(msg.manualRespawn);
        buf.writeInt(msg.ringColor);
        buf.writeVarInt(msg.chargeTicks);
        buf.writeFloat(msg.ringRadius);
        buf.writeBoolean(msg.showRing);
        buf.writeVarInt(msg.emptyWeight);
        buf.writeUtf(msg.lootTableId, 256);
        buf.writeItem(msg.showcaseItem);
        final int count = Math.min(msg.pool.size(), LootSpotEntity.MAX_POOL_ENTRIES);
        buf.writeVarInt(count);
        for (int i = 0; i < count; i++) {
            final LootPoolEntry e = msg.pool.get(i);
            buf.writeItem(e.stack());
            buf.writeVarInt(e.weight());
        }
        buf.writeBoolean(msg.openGizmo);
    }

    public static S2COpenLootSpotEditorPacket decode(final FriendlyByteBuf buf) {
        final int entityId = buf.readVarInt();
        final String spotId = buf.readUtf(64);
        final int mode = buf.readVarInt();
        final double x = buf.readDouble();
        final double y = buf.readDouble();
        final double z = buf.readDouble();
        final float yaw = buf.readFloat();
        final float pitch = buf.readFloat();
        final float roll = buf.readFloat();
        final float scale = buf.readFloat();
        final int respawnTicks = buf.readVarInt();
        final boolean infinite = buf.readBoolean();
        final boolean manualRespawn = buf.readBoolean();
        final int ringColor = buf.readInt();
        final int chargeTicks = buf.readVarInt();
        final float ringRadius = buf.readFloat();
        final boolean showRing = buf.readBoolean();
        final int emptyWeight = buf.readVarInt();
        final String lootTableId = buf.readUtf(256);
        final ItemStack showcaseItem = buf.readItem();
        final int rawCount = buf.readVarInt();
        final int count = Math.max(0, Math.min(rawCount, LootSpotEntity.MAX_POOL_ENTRIES));
        final List<LootPoolEntry> pool = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            final ItemStack stack = buf.readItem();
            final int weight = Math.max(1, buf.readVarInt());
            if (!stack.isEmpty()) {
                pool.add(new LootPoolEntry(stack, weight));
            }
        }
        final boolean openGizmo = buf.readBoolean();
        return new S2COpenLootSpotEditorPacket(
                entityId, spotId, mode, x, y, z, yaw, pitch, roll, scale,
                respawnTicks, infinite, manualRespawn, ringColor, chargeTicks, ringRadius, showRing, emptyWeight,
                lootTableId, showcaseItem, pool, openGizmo
        );
    }

    public static void handle(final S2COpenLootSpotEditorPacket msg, final Supplier<NetworkEvent.Context> ctx) {
        final NetworkEvent.Context context = ctx.get();
        context.enqueueWork(() -> DistExecutor.unsafeRunWhenOn(Dist.CLIENT,
                () -> () -> com.physmod.loot.client.ClientLootEditorOpener.open(msg)));
        context.setPacketHandled(true);
    }
}
