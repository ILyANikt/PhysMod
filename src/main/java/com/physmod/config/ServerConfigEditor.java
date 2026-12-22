package com.physmod.config;

import com.electronwill.nightconfig.core.CommentedConfig;
import com.electronwill.nightconfig.core.Config;
import com.electronwill.nightconfig.core.InMemoryCommentedFormat;
import com.electronwill.nightconfig.core.file.CommentedFileConfig;
import com.electronwill.nightconfig.toml.TomlWriter;
import com.physmod.PhysMod;
import com.physmod.network.C2SUpdateServerConfigPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.fml.config.ConfigTracker;
import net.minecraftforge.fml.config.ModConfig;
import net.minecraftforge.server.ServerLifecycleHooks;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Round 7: server-side authority for the in-game SERVER-config GUI edits.
 *
 * <ul>
 *   <li>{@link #canEdit} — OP level 2 ({@code hasPermissions(2)}, same gate as {@code /fm}) OR the
 *       integrated-server host (singleplayer / published LAN), so a solo host can tune without OP.</li>
 *   <li>{@link #tryEdit} — per-player 10-tick anti-spam cooldown (server game time). Cleaned on logout
 *       and server start via {@code ModCommonEvents} so the map never grows unbounded.</li>
 *   <li>{@link #applyBatch} — ATOMIC application of a whole edit batch with ONE file write. Builds an
 *       in-memory {@link CommentedConfig} copy of the authoritative data via {@link #copyConfigTree}
 *       (EVERY key — registered or not — plus every comment, so Forge {@code correct()} does not
 *       rewrite the file again and unregistered keys like {@code [mapgen] defaultZone} /
 *       {@code commandBlockPolicy} survive), coerces/clamps each edit through
 *       {@link ServerConfigRegistry.ConfigEntry#coerce}, then writes the authoritative
 *       {@code frontmine-server.toml} exactly once with {@link TomlWriter}. The existing NightConfig
 *       {@code FileWatcher} picks the change up → {@code load()} → {@code afterReload()} →
 *       {@code ModConfigEvent.Reloading} → {@code PhysModServerConfig.bake()} → {@code pushToClients()}
 *       re-syncs every connected player. No per-key autosave loop, no direct {@code ConfigValue.set}.</li>
 * </ul>
 *
 * <p>Server-thread only (called from the packet handler's {@code enqueueWork}). Never touches
 * client-only classes.
 */
public final class ServerConfigEditor {

    public static final String FILE_NAME = "frontmine-server.toml";
    private static final long EDIT_COOLDOWN_TICKS = 10L;
    private static final Map<UUID, Long> LAST_EDIT = new HashMap<>();

    private ServerConfigEditor() {
    }

    /** OP level 2, or the integrated-server host (singleplayer / published LAN). */
    public static boolean canEdit(final ServerPlayer sender) {
        final MinecraftServer server = ServerLifecycleHooks.getCurrentServer();
        if (server == null) {
            return false;
        }
        if (sender.hasPermissions(2)) {
            return true;
        }
        return !server.isDedicatedServer() && server.isSingleplayerOwner(sender.getGameProfile());
    }

    /** Per-player 10-tick edit cooldown; records the tick and returns true when an edit may proceed. */
    public static boolean tryEdit(final ServerPlayer sender) {
        final long now = sender.serverLevel().getGameTime();
        final Long last = LAST_EDIT.get(sender.getUUID());
        if (last != null && now - last < EDIT_COOLDOWN_TICKS) {
            return false;
        }
        LAST_EDIT.put(sender.getUUID(), now);
        return true;
    }

    public static void onPlayerLogout(final UUID uuid) {
        LAST_EDIT.remove(uuid);
    }

    public static void reset() {
        LAST_EDIT.clear();
    }

    public static ModConfig findServerConfig() {
        final ModConfig byName = ConfigTracker.INSTANCE.fileMap().get(FILE_NAME);
        if (byName != null && byName.getSpec() == PhysModServerConfig.SPEC) {
            return byName;
        }
        final java.util.Set<ModConfig> serverSet = ConfigTracker.INSTANCE.configSets().get(ModConfig.Type.SERVER);
        if (serverSet != null) {
            for (final ModConfig cfg : serverSet) {
                if (cfg.getSpec() == PhysModServerConfig.SPEC) {
                    return cfg;
                }
            }
        }
        return null;
    }

    /**
     * Forces an immediate reload of {@code frontmine-server.toml} from disk, clears all
     * {@code ForgeConfigSpec.ConfigValue} caches, re-bakes volatiles, and pushes to all clients.
     */
    public static boolean reloadFromDisk() {
        final ModConfig config = findServerConfig();
        if (config == null) {
            return false;
        }
        final CommentedConfig data = config.getConfigData();
        if (data instanceof CommentedFileConfig fileConfig) {
            try {
                fileConfig.load();
                if (!PhysModServerConfig.SPEC.isCorrect(fileConfig)) {
                    PhysModServerConfig.SPEC.correct(fileConfig);
                    fileConfig.save();
                }
            } catch (final RuntimeException e) {
                PhysMod.LOGGER.warn("FrontMine: failed to parse {} on manual reload", FILE_NAME, e);
                return false;
            }
        }
        PhysModServerConfig.bake();
        PhysModServerConfig.pushToClients(config);
        PhysMod.LOGGER.info("FrontMine: manually reloaded SERVER config from disk & synced to clients.");
        return true;
    }

    /**
     * Deep-copies EVERY leaf value + comment of {@code src} into {@code dst} via a recursive
     * {@code valueMap()} walk — registered keys AND unregistered ones (String/Enum keys such as
     * {@code [mapgen] defaultZone} / {@code commandBlockPolicy}), plus section comments. Pure
     * NightConfig (no Minecraft classes), so the merge is headless-testable. {@code dst.set} creates
     * fresh subconfigs: the copy never shares mutable state with the authoritative config. The
     * insertion order of {@code src} is preserved (Forge loads the file with
     * {@code preserveInsertionOrder}), keeping the rewritten layout stable.
     */
    public static void copyConfigTree(final CommentedConfig src, final CommentedConfig dst) {
        copySection(src, dst, List.of());
    }

    private static void copySection(final Config src, final CommentedConfig dst, final List<String> prefix) {
        for (final Map.Entry<String, Object> e : src.valueMap().entrySet()) {
            final List<String> path = new ArrayList<>(prefix.size() + 1);
            path.addAll(prefix);
            path.add(e.getKey());
            final String comment = src instanceof CommentedConfig cc ? cc.getComment(List.of(e.getKey())) : null;
            final Object value = e.getValue();
            if (value instanceof Config sub) {
                if (comment != null) {
                    dst.setComment(path, comment);
                }
                copySection(sub, dst, path);
            } else {
                dst.set(path, value);
                if (comment != null) {
                    dst.setComment(path, comment);
                }
            }
        }
    }

    /**
     * Atomically applies a batch of validated edits to the authoritative SERVER config file.
     *
     * @return number of keys written (&gt;0 success), {@code 0} if nothing valid to apply / config not
     *         loaded, {@code -1} if the file write failed.
     */
    public static int applyBatch(final List<C2SUpdateServerConfigPacket.ConfigEdit> edits) {
        final ModConfig config = findServerConfig();
        if (config == null) {
            return 0;
        }
        // Single read of the authoritative data (a double read could race the watcher thread).
        final CommentedConfig data = config.getConfigData();
        if (!(data instanceof CommentedFileConfig fileConfig)) {
            return 0;
        }

        // Insertion-ordered working copy so the rewritten file keeps the original key layout.
        final CommentedConfig working =
                InMemoryCommentedFormat.defaultInstance().createConfig(LinkedHashMap::new);
        // DEEP copy into a FRESH config. NB: Config.putAll is a SHALLOW valueMap().putAll() (verified
        // bytecode) — it would share the section subconfigs with the authoritative data, so a later
        // working.set(path, …) would mutate the live in-memory config (thread-safety + atomicity hazard).
        // Instead copy EVERY leaf value + comment of the authoritative data (recursive valueMap walk),
        // including keys NOT registered in ServerConfigRegistry (e.g. [mapgen] defaultZone /
        // commandBlockPolicy). A registered-only copy would DROP those keys on the atomic rewrite and
        // the FileWatcher reload would silently revert them to spec defaults (13.6 audit H-1).
        // Comments are copied verbatim so Forge correct() sees no drift → no extra watcher reload/broadcast.
        copyConfigTree(data, working);

        int applied = 0;
        for (final C2SUpdateServerConfigPacket.ConfigEdit edit : edits) {
            final ServerConfigRegistry.ConfigEntry entry = ServerConfigRegistry.get(edit.path());
            if (entry == null || entry.type().id() != edit.type()) {
                continue; // unknown key or type mismatch — reject silently
            }
            final Object typed = entry.coerce(edit.value());
            if (typed == null) {
                continue; // non-finite
            }
            working.set(entry.pathList(), typed);
            applied++;
        }

        if (applied == 0) {
            return 0;
        }

        // Write to sibling temp file FIRST while FileWatcher is idle, apply live values + bake()
        // on the server thread with zero concurrent-map race, then atomically replace target file
        // and push the final TOML bytes to all connected clients.
        final Path fullPath = fileConfig.getNioPath();
        final Path tmpPath = fullPath.resolveSibling(fullPath.getFileName().toString() + ".tmp");
        try (BufferedWriter writer = Files.newBufferedWriter(tmpPath)) {
            new TomlWriter().write(working, writer);
        } catch (final IOException | RuntimeException e) {
            PhysMod.LOGGER.warn("FrontMine: failed to stage {} for GUI config edit", FILE_NAME, e);
            try {
                Files.deleteIfExists(tmpPath);
            } catch (final IOException ignored) {
            }
            return -1;
        }
        for (final C2SUpdateServerConfigPacket.ConfigEdit edit : edits) {
            final ServerConfigRegistry.ConfigEntry entry = ServerConfigRegistry.get(edit.path());
            if (entry == null || entry.type().id() != edit.type()) {
                continue;
            }
            final Object typed = entry.coerce(edit.value());
            if (typed != null) {
                data.set(entry.pathList(), typed);
            }
        }
        PhysModServerConfig.bake();
        try {
            try {
                Files.move(tmpPath, fullPath,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            } catch (final java.nio.file.AtomicMoveNotSupportedException ignored) {
                Files.move(tmpPath, fullPath, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (final IOException | RuntimeException e) {
            PhysMod.LOGGER.warn("FrontMine: failed to commit {} for GUI config edit", FILE_NAME, e);
            try {
                Files.deleteIfExists(tmpPath);
            } catch (final IOException ignored) {
            }
            return -1;
        }
        PhysModServerConfig.pushToClients(config);
        PhysMod.LOGGER.info("FrontMine: GUI config edit applied {} key(s) immediately to {}", applied, fullPath);
        return applied;
    }
}
