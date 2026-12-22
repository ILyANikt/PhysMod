package com.physmod.util;

import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import org.jetbrains.annotations.Nullable;

/**
 * Shared permission helpers for in-world mapmaker editors (Loot Spots, Custom Lights, Zones, etc.).
 *
 * <p>Dedicated-server safe (zero client imports). In-world editor tools, markers, gizmos, and GUI
 * mutations strictly require Creative mode ({@link Player#isCreative()}), never Survival,
 * Adventure, or Spectator mode.
 */
public final class EditorPermissions {

    private EditorPermissions() {
    }

    /**
     * Returns {@code true} iff {@code player} is non-null and strictly in Creative mode.
     * Works identically on both client ({@code LocalPlayer}) and server ({@code ServerPlayer}).
     */
    public static boolean canUseEditor(@Nullable final Player player) {
        return player != null && player.isCreative();
    }

    /**
     * Returns {@code true} iff {@code source} is permitted to run editor/admin commands
     * (OP level 2 for server console, command blocks, and players).
     */
    public static boolean canRunEditorCommand(@Nullable final CommandSourceStack source) {
        return source != null && source.hasPermission(2);
    }

    /**
     * Returns {@code true} iff {@code source} is a {@link ServerPlayer} strictly in Creative mode,
     * suitable for commands that open an in-world client editor UI.
     */
    public static boolean canOpenEditorFromCommand(@Nullable final CommandSourceStack source) {
        return source != null
                && source.getEntity() instanceof ServerPlayer sp
                && sp.isCreative();
    }
}
