package com.physmod.loot.network;

import com.physmod.loot.data.LootPoolEntry;
import com.physmod.loot.data.LootSpotMode;
import com.physmod.loot.entity.LootSpotEntity;
import com.physmod.util.EditorPermissions;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.network.NetworkEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * C2S: Creative-mode editor mutation packet for a {@link LootSpotEntity}. Supports live
 * transform/pool/marker updates ({@link #ACTION_UPDATE}), immediate respawn
 * ({@link #ACTION_RESPAWN}), and deletion ({@link #ACTION_DELETE}). Server validates Creative mode
 * ({@link EditorPermissions#canUseEditor}), edit cooldown, finite bounds, max per-packet
 * displacement (16 blocks), and pool cap.
 */
public record C2SEditLootSpotPacket(
        int entityId,
        byte action,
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
        List<LootPoolEntry> pool
) {

    public static final byte ACTION_UPDATE = 0;
    public static final byte ACTION_RESPAWN = 1;
    public static final byte ACTION_DELETE = 2;
    public static final byte ACTION_BIND_ANCHOR = 3;

    private static final double MAX_MOVE_PER_PACKET = 16.0;

    public static void encode(final C2SEditLootSpotPacket msg, final FriendlyByteBuf buf) {
        buf.writeVarInt(msg.entityId);
        buf.writeByte(msg.action);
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
        buf.writeUtf(msg.lootTableId == null ? "" : msg.lootTableId, 256);
        buf.writeItem(msg.showcaseItem == null ? ItemStack.EMPTY : msg.showcaseItem);
        final int count = msg.pool == null ? 0 : Math.min(msg.pool.size(), LootSpotEntity.MAX_POOL_ENTRIES);
        buf.writeVarInt(count);
        for (int i = 0; i < count; i++) {
            final LootPoolEntry e = msg.pool.get(i);
            buf.writeItem(e.stack());
            buf.writeVarInt(e.weight());
        }
    }

    public static C2SEditLootSpotPacket decode(final FriendlyByteBuf buf) {
        final int entityId = buf.readVarInt();
        final byte action = buf.readByte();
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
        return new C2SEditLootSpotPacket(
                entityId, action, mode, x, y, z, yaw, pitch, roll, scale,
                respawnTicks, infinite, manualRespawn, ringColor, chargeTicks, ringRadius, showRing, emptyWeight,
                lootTableId, showcaseItem, pool
        );
    }

    public static void handle(final C2SEditLootSpotPacket msg, final Supplier<NetworkEvent.Context> ctx) {
        final NetworkEvent.Context context = ctx.get();
        context.enqueueWork(() -> {
            final ServerPlayer sender = context.getSender();
            if (!EditorPermissions.canUseEditor(sender) || msg.entityId < 0) {
                return;
            }
            final ServerLevel level = sender.serverLevel();
            if (!(level.getEntity(msg.entityId) instanceof LootSpotEntity spot) || !spot.isAlive()) {
                return;
            }
            if (msg.action == ACTION_DELETE) {
                spot.discard();
                return;
            }
            if (msg.action == ACTION_RESPAWN) {
                spot.rollAndActivate(level);
                return;
            }
            if (msg.action == ACTION_BIND_ANCHOR) {
                if (!LootNetwork.tryEdit(sender)) {
                    return;
                }
                // Containment bind: the existing anchor whose bounds zone contains the spot
                // (anchor may stand outside its own zone). Failure carries a specific reason.
                final com.physmod.structure.StructureAnchorBlockEntity.BindResult result =
                        com.physmod.structure.StructureAnchorBlockEntity.bindLootSpotAt(level, spot, null);
                if (result.ok()) {
                    final net.minecraft.core.BlockPos anchorPos = result.anchorPos();
                    sender.displayClientMessage(net.minecraft.network.chat.Component.translatable(
                            "command.frontmine.structure_anchor.loot_bound",
                            spot.getSpotId(), anchorPos.getX(), anchorPos.getY(), anchorPos.getZ()), true);
                } else {
                    sender.displayClientMessage(net.minecraft.network.chat.Component.translatable(result.failureKey()), true);
                }
                return;
            }
            if (msg.action != ACTION_UPDATE || !LootNetwork.tryEdit(sender)) {
                return;
            }

            // Bounded position update (clamped <= 16 blocks per packet to prevent teleport abuse/NaN)
            if (Double.isFinite(msg.x) && Double.isFinite(msg.y) && Double.isFinite(msg.z)) {
                final Vec3 cur = spot.position();
                Vec3 delta = new Vec3(msg.x - cur.x, msg.y - cur.y, msg.z - cur.z);
                final double len = delta.length();
                if (len > MAX_MOVE_PER_PACKET) {
                    delta = delta.scale(MAX_MOVE_PER_PACKET / len);
                }
                if (len > 1.0e-6) {
                    spot.setPos(cur.x + delta.x, cur.y + delta.y, cur.z + delta.z);
                }
            }

            final LootSpotMode prevMode = spot.getMode();
            final ItemStack prevShowcase = spot.getShowcaseItem().copy();
            final boolean prevInfinite = spot.isInfinite();
            final LootSpotMode newMode = LootSpotMode.byOrdinal(msg.mode);

            // Enforce mutual exclusivity (infinite takes precedence if both are ever set)
            final boolean newInfinite = msg.infinite;
            final boolean newManual = !newInfinite && msg.manualRespawn;

            spot.setMode(newMode);
            spot.setRotation(msg.yaw, msg.pitch, msg.roll);
            spot.setScale(msg.scale);
            spot.setRespawnTicks(msg.respawnTicks);
            spot.setInfinite(newInfinite);
            spot.setManualRespawn(newManual);
            spot.setRingColorOverride(msg.ringColor);
            spot.setChargeTicksOverride(msg.chargeTicks);
            spot.setRingRadiusOverride(msg.ringRadius);
            spot.setShowRing(msg.showRing);
            spot.setEmptyWeight(msg.emptyWeight);

            final String tableStr = msg.lootTableId == null ? "" : msg.lootTableId.trim();
            spot.setLootTableId(tableStr.isEmpty() ? null : ResourceLocation.tryParse(tableStr));

            spot.setShowcaseItem(msg.showcaseItem);
            spot.replacePool(msg.pool);

            final boolean newlyInfiniteInactive = !prevInfinite && spot.isInfinite() && !spot.isSpotActive();
            final boolean keepManualInactive = spot.isManualRespawn() && !spot.isSpotActive();
            // Refresh displayed item immediately if mode/showcase changed, infinite was newly
            // enabled on an inactive spot, or display was empty (unless keeping a manual-respawn
            // spot inactive until /fm loot respawn)
            if (newMode == LootSpotMode.SHOWCASE) {
                if (!msg.showcaseItem.isEmpty()
                        && !keepManualInactive
                        && (prevMode != LootSpotMode.SHOWCASE
                            || newlyInfiniteInactive
                            || !ItemStack.isSameItemSameTags(prevShowcase, msg.showcaseItem)
                            || prevShowcase.getCount() != msg.showcaseItem.getCount()
                            || spot.getDisplayItem().isEmpty())) {
                    spot.rollAndActivate(level);
                }
            } else if (!keepManualInactive && (prevMode != LootSpotMode.LOOT_SPOT
                    || (newlyInfiniteInactive && (!spot.getPool().isEmpty() || spot.getLootTableId() != null))
                    || (!spot.isSpotActive() && spot.getReadyAtGameTime() == 0L)
                    || spot.getDisplayItem().isEmpty())) {
                spot.rollAndActivate(level);
            }
        });
        context.setPacketHandled(true);
    }
}
