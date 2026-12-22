package com.physmod.loot.client;

import com.physmod.loot.data.LootPoolEntry;
import net.minecraft.world.item.ItemStack;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Client-only session clipboard for copying Loot Spot settings (rotation, scale, mode, respawn
 * timer, marker overrides, loot table, showcase item, and weighted item pool) between spots.
 *
 * <p>World/shipyard position {@code (x, y, z)} is intentionally excluded so pasting onto another
 * spot preserves its placement. Cleared on client logout to prevent leaking items across servers.
 */
public final class LootClipboard {

    public record ClipboardData(
            int mode,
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
        public ClipboardData {
            manualRespawn = !infinite && manualRespawn;
            lootTableId = lootTableId == null ? "" : lootTableId;
            showcaseItem = showcaseItem == null ? ItemStack.EMPTY : showcaseItem.copy();
            final List<LootPoolEntry> copy = new ArrayList<>();
            if (pool != null) {
                for (final LootPoolEntry entry : pool) {
                    if (entry != null && !entry.stack().isEmpty()) {
                        copy.add(new LootPoolEntry(entry.stack().copy(), entry.weight()));
                    }
                }
            }
            pool = Collections.unmodifiableList(copy);
        }
    }

    @Nullable
    private static ClipboardData stored;

    private LootClipboard() {
    }

    public static void copy(final ClipboardData data) {
        stored = data;
    }

    @Nullable
    public static ClipboardData get() {
        return stored;
    }

    public static boolean hasData() {
        return stored != null;
    }

    public static void clear() {
        stored = null;
    }
}
