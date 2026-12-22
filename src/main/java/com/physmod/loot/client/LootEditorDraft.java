package com.physmod.loot.client;

import com.physmod.loot.data.LootPoolEntry;
import com.physmod.loot.data.LootSpotMode;
import com.physmod.loot.entity.LootSpotEntity;
import com.physmod.loot.network.C2SEditLootSpotPacket;
import com.physmod.loot.network.S2COpenLootSpotEditorPacket;
import net.minecraft.util.Mth;
import net.minecraft.world.item.ItemStack;

import java.util.ArrayList;
import java.util.List;

/**
 * Mutable client-side editing draft shared between {@link LootSpotEditorScreen} and
 * {@link LootGizmoScreen} so switching between the 3D gizmo and the full editor preserves all
 * unsaved and live edits seamlessly.
 */
final class LootEditorDraft {

    final int entityId;
    final String spotId;
    int mode;
    double x;
    double y;
    double z;
    float yaw;
    float pitch;
    float roll;
    float scale;
    int respawnTicks;
    boolean infinite;
    boolean manualRespawn;
    int ringColor;
    int chargeTicks;
    float ringRadius;
    boolean showRing;
    int emptyWeight;
    String lootTableId;
    ItemStack showcaseItem;
    final List<LootPoolEntry> pool;

    LootEditorDraft(final S2COpenLootSpotEditorPacket pkt) {
        this.entityId = pkt.entityId();
        this.spotId = pkt.spotId() == null ? "" : pkt.spotId();
        this.mode = LootSpotMode.byOrdinal(pkt.mode()).ordinal();
        this.x = pkt.x();
        this.y = pkt.y();
        this.z = pkt.z();
        this.yaw = normalizeAngle(pkt.yaw());
        this.pitch = normalizeAngle(pkt.pitch());
        this.roll = normalizeAngle(pkt.roll());
        this.scale = Mth.clamp(Float.isFinite(pkt.scale()) ? pkt.scale() : 1.0f,
                LootSpotEntity.MIN_SCALE, LootSpotEntity.MAX_SCALE);
        this.respawnTicks = Mth.clamp(pkt.respawnTicks(), 0, LootSpotEntity.MAX_RESPAWN_TICKS);
        this.infinite = pkt.infinite();
        this.manualRespawn = !this.infinite && pkt.manualRespawn();
        this.ringColor = pkt.ringColor() < 0 ? -1 : (pkt.ringColor() & 0xFFFFFF);
        this.chargeTicks = pkt.chargeTicks() < 0 ? -1 : Mth.clamp(pkt.chargeTicks(), 0, 200);
        this.ringRadius = (!Float.isFinite(pkt.ringRadius()) || pkt.ringRadius() <= 0.0f)
                ? -1.0f : Mth.clamp(pkt.ringRadius(), 0.1f, 0.8f);
        this.showRing = pkt.showRing();
        this.emptyWeight = Math.max(0, pkt.emptyWeight());
        this.lootTableId = pkt.lootTableId() == null ? "" : pkt.lootTableId();
        this.showcaseItem = pkt.showcaseItem() == null ? ItemStack.EMPTY : pkt.showcaseItem().copy();
        this.pool = new ArrayList<>();
        if (pkt.pool() != null) {
            final int limit = Math.min(pkt.pool().size(), LootSpotEntity.MAX_POOL_ENTRIES);
            for (int i = 0; i < limit; i++) {
                final LootPoolEntry e = pkt.pool().get(i);
                if (e != null && !e.stack().isEmpty()) {
                    this.pool.add(new LootPoolEntry(e.stack().copy(), e.weight()));
                }
            }
        }
    }

    C2SEditLootSpotPacket toPacket(final byte action) {
        final List<LootPoolEntry> poolCopy = new ArrayList<>(this.pool.size());
        final int limit = Math.min(this.pool.size(), LootSpotEntity.MAX_POOL_ENTRIES);
        for (int i = 0; i < limit; i++) {
            final LootPoolEntry e = this.pool.get(i);
            if (e != null && !e.stack().isEmpty()) {
                poolCopy.add(new LootPoolEntry(e.stack().copy(), Math.max(1, e.weight())));
            }
        }
        return new C2SEditLootSpotPacket(
                this.entityId,
                action,
                this.mode,
                this.x,
                this.y,
                this.z,
                this.yaw,
                this.pitch,
                this.roll,
                Mth.clamp(this.scale, LootSpotEntity.MIN_SCALE, LootSpotEntity.MAX_SCALE),
                Mth.clamp(this.respawnTicks, 0, LootSpotEntity.MAX_RESPAWN_TICKS),
                this.infinite,
                !this.infinite && this.manualRespawn,
                this.ringColor < 0 ? -1 : (this.ringColor & 0xFFFFFF),
                this.chargeTicks < 0 ? -1 : Mth.clamp(this.chargeTicks, 0, 200),
                (!Float.isFinite(this.ringRadius) || this.ringRadius <= 0.0f)
                        ? -1.0f : Mth.clamp(this.ringRadius, 0.1f, 0.8f),
                this.showRing,
                Math.max(0, this.emptyWeight),
                this.lootTableId == null ? "" : this.lootTableId.trim(),
                this.showcaseItem == null ? ItemStack.EMPTY : this.showcaseItem.copy(),
                poolCopy
        );
    }

    LootClipboard.ClipboardData toClipboard() {
        return new LootClipboard.ClipboardData(
                this.mode,
                this.yaw,
                this.pitch,
                this.roll,
                this.scale,
                this.respawnTicks,
                this.infinite,
                !this.infinite && this.manualRespawn,
                this.ringColor,
                this.chargeTicks,
                this.ringRadius,
                this.showRing,
                this.emptyWeight,
                this.lootTableId,
                this.showcaseItem,
                this.pool
        );
    }

    void applyClipboard(final LootClipboard.ClipboardData data) {
        this.mode = LootSpotMode.byOrdinal(data.mode()).ordinal();
        this.yaw = normalizeAngle(data.yaw());
        this.pitch = normalizeAngle(data.pitch());
        this.roll = normalizeAngle(data.roll());
        this.scale = Mth.clamp(data.scale(), LootSpotEntity.MIN_SCALE, LootSpotEntity.MAX_SCALE);
        this.respawnTicks = Mth.clamp(data.respawnTicks(), 0, LootSpotEntity.MAX_RESPAWN_TICKS);
        this.infinite = data.infinite();
        this.manualRespawn = !this.infinite && data.manualRespawn();
        this.ringColor = data.ringColor() < 0 ? -1 : (data.ringColor() & 0xFFFFFF);
        this.chargeTicks = data.chargeTicks() < 0 ? -1 : Mth.clamp(data.chargeTicks(), 0, 200);
        this.ringRadius = data.ringRadius() <= 0.0f ? -1.0f : Mth.clamp(data.ringRadius(), 0.1f, 0.8f);
        this.showRing = data.showRing();
        this.emptyWeight = Math.max(0, data.emptyWeight());
        this.lootTableId = data.lootTableId();
        this.showcaseItem = data.showcaseItem().copy();
        this.pool.clear();
        for (final LootPoolEntry e : data.pool()) {
            if (this.pool.size() >= LootSpotEntity.MAX_POOL_ENTRIES) {
                break;
            }
            this.pool.add(new LootPoolEntry(e.stack().copy(), e.weight()));
        }
    }

    static float normalizeAngle(final float deg) {
        if (!Float.isFinite(deg)) {
            return 0.0f;
        }
        float a = deg % 360.0f;
        if (a > 180.0f) {
            a -= 360.0f;
        } else if (a < -180.0f) {
            a += 360.0f;
        }
        return a;
    }
}
