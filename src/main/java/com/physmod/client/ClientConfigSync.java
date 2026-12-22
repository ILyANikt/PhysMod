package com.physmod.client;

import com.physmod.config.PhysModServerConfig;
import net.minecraft.client.Minecraft;
import net.minecraftforge.fml.config.ConfigTracker;
import net.minecraftforge.fml.config.ModConfig;

/**
 * Client-side application of the runtime SERVER-config re-sync
 * ({@link com.physmod.network.S2CServerConfigSyncPacket}, W1 round-2 audit).
 *
 * <p>Mirrors Forge's own login-time path ({@code ConfigSync.receiveSyncedConfig}): look up the
 * ModConfig by file name and feed it the raw TOML bytes via {@code acceptSyncedConfig}, which
 * fires {@code ModConfigEvent.Reloading} so {@code PhysModServerConfig.bake()} updates the
 * volatile caches the client gates read.
 *
 * <ul>
 *   <li>Integrated server (singleplayer OR published LAN): skipped — client and server share ONE
 *       config instance, already updated by the file watcher. The guard uses
 *       {@code hasSingleplayerServer()}, NOT {@code isSingleplayer()}: the latter is false on a
 *       published-LAN host, which would let the host client replace the shared configData with a
 *       non-file-backed parsed config and crash the next watcher push with ClassCastException
 *       (W-A, config audit round 3).</li>
 *   <li>Only the FrontMine SERVER config may be targeted: the packet's file name is untrusted, and
 *       without a spec check a hostile server could name {@code frontmine-common.toml} /
 *       {@code frontmine-client.toml} and overwrite the client's COMMON/CLIENT values in memory
 *       (W-B, config audit round 3).</li>
 *   <li>The apply runs inside {@link PhysModServerConfig#withRemoteApplyGuard} so the Reloading
 *       event it fires does not push the config back to clients (loop guard for LAN hosts, where
 *       a server runs inside the client process).</li>
 * </ul>
 */
public final class ClientConfigSync {
    private ClientConfigSync() {
    }

    public static void applyServerConfig(final String fileName, final byte[] toml) {
        if (Minecraft.getInstance().hasSingleplayerServer()) {
            // Integrated server (singleplayer OR published LAN): shared config instance — the
            // server's file watcher already applied the edit. Applying here would swap the shared
            // configData for a non-file-backed parsed config (W-A: CCE in the next watcher push).
            return;
        }
        final ModConfig config = ConfigTracker.INSTANCE.fileMap().get(fileName);
        if (config == null || config.getSpec() != PhysModServerConfig.SPEC) {
            return; // unknown file, or not OUR server config — never apply foreign configs (W-B)
        }
        PhysModServerConfig.withRemoteApplyGuard(() -> {
            config.acceptSyncedConfig(toml);
            PhysModServerConfig.bake();
        });
    }
}