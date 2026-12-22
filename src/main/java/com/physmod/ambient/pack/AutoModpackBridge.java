package com.physmod.ambient.pack;

import com.physmod.PhysMod;
import com.physmod.config.PhysModCommonConfig;
import net.minecraft.server.MinecraftServer;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.fml.loading.FMLPaths;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Soft, OPTIONAL AutoModpack integration (no compile/runtime dependency on it).
 *
 * <p>AutoModpack (Skidamek) syncs a server-side modpack tree to clients through the MC port itself
 * (TLS handshake, SHA-1 cache, resume) — no separate HTTP port. When AutoModpack is present on the
 * server, this bridge mirrors the ambient sound library ({@code frontmine/audio/}) into
 * {@code automodpack/host-modpack/main/frontmine/audio/} (host-modpack/main mirrors the client's
 * {@code .minecraft/}) and triggers {@code /automodpack generate} whenever the library changes.
 * Clients then find the originals LOCALLY in their own {@code frontmine/audio/} folder and the
 * manifest sync has nothing left to request. The PRIMARY mid-session channel (round 6) is the
 * manifest sync's chunked file transfer over the MC connection itself; HTTP {@code /files} is a
 * fallback only when an explicit {@code publicHost}/{@code publicUrl} is configured.
 *
 * <p><b>The mirror is NON-config on purpose:</b> AutoModpack's default {@code allowEditsInFiles}
 * covers {@code config/**} — files under allowEditsInFiles are downloaded only ONCE and later
 * updates are ignored (one-time sync). The non-config path {@code frontmine/audio/**} re-syncs on
 * every generate.
 *
 * <p><b>Admin setup (documented in HYBRID_DESIGN.md):</b> in {@code automodpack-server.json} make
 * sure {@code syncedFiles} covers the mirror (e.g. {@code "frontmine/audio/**"}) and
 * {@code allowEditsInFiles} does NOT cover it. AutoModpack syncs at launch/join, not mid-session:
 * live library updates for already-connected players use the S2C manifest broadcast + HTTP fetch.
 *
 * <p>When AutoModpack is absent (or {@code [ambient] autoModpackMirror=false}) every method is a
 * no-op and the manifest + MC-channel file transfer remains the primary delivery path. Threading:
 * {@link #mirrorLibrary} runs on the background build thread (file IO never stalls the tick loop);
 * {@link #generate} runs on the server thread (command dispatch).
 */
public final class AutoModpackBridge {

    /** AutoModpack's mod id (presence detected at runtime, never a hard dependency). */
    public static final String AUTOMODPACK_ID = "automodpack";
    /**
     * Mirror location inside the game dir: host-modpack/main mirrors the client .minecraft root,
     * so the files land exactly in the client's own {@code frontmine/audio/} library folder.
     * NON-config on purpose: outside AutoModpack's default {@code allowEditsInFiles}
     * ({@code config/**}) globs, so updates are re-synced on every generate instead of being
     * downloaded once.
     */
    private static final String MIRROR_REL = "automodpack/host-modpack/main/frontmine/audio";
    private static final Set<String> AUDIO_EXTENSIONS = Set.of("ogg", "wav", "mp3", "flac");
    /** Round 6 visibility: last logged active-state (INFO once per state change, not per scan). */
    private static Boolean lastLoggedActive;

    private AutoModpackBridge() {
    }

    /** Whether AutoModpack is installed AND mirroring is enabled in the config. */
    public static boolean isActive() {
        return PhysModCommonConfig.isAmbientAutoModpackMirror() && ModList.get().isLoaded(AUTOMODPACK_ID);
    }

    /** Mirror directory in the game dir (maps to the client's frontmine/audio/). */
    public static Path mirrorDir() {
        return FMLPaths.GAMEDIR.get().resolve(MIRROR_REL);
    }

    /**
     * Copies the catalog's ORIGINALS into the host-modpack mirror as {@code <id>.<ext>} — the
     * exact names the client engine looks up in its local {@code frontmine/audio/}.
     * Background thread; returns true when anything changed in the mirror.
     *
     * <p>Round 6 visibility: logs an INFO line on every mirror pass (and on active-state changes)
     * so the server log shows whether the AutoModpack fallback channel is actually working —
     * user logs previously gave no clue why the mirror never delivered the files.
     */
    public static boolean mirrorLibrary(final SoundLibrary.Catalog catalog) {
        final boolean modPresent = ModList.get().isLoaded(AUTOMODPACK_ID);
        final boolean configEnabled = PhysModCommonConfig.isAmbientAutoModpackMirror();
        final boolean active = modPresent && configEnabled;
        if (lastLoggedActive == null || lastLoggedActive != active) {
            lastLoggedActive = active;
            if (active) {
                PhysMod.LOGGER.info("[Ambient] AutoModpack mirror ACTIVE (additional/fallback channel): library mirrors to {} "
                        + "— ensure automodpack-server.json syncedFiles covers \"frontmine/audio/**\" and allowEditsInFiles "
                        + "does NOT; primary mid-session delivery is the MC-channel file transfer.", mirrorDir());
            } else {
                PhysMod.LOGGER.info("[Ambient] AutoModpack mirror INACTIVE (mod installed: {}, [ambient] autoModpackMirror: {}) "
                        + "— audio delivery relies on the MC-channel file transfer (primary).", modPresent, configEnabled);
            }
        }
        if (!active || catalog == null) {
            return false;
        }
        final boolean changed = mirrorInto(mirrorDir(), catalog);
        PhysMod.LOGGER.info("[Ambient] AutoModpack mirror pass: {} tracks, {} (dir: {})",
                catalog.tracks().size(), changed ? "mirror UPDATED" : "already up to date", mirrorDir());
        return changed;
    }

    /**
     * Mirrors into ONE directory. Skips files whose size+mtime already match; preserves the
     * source mtime on the copy so the client's fingerprint matches even before AutoModpack delivery.
     * Removes stale mirror audio files no longer in the catalog. Per-file errors are logged and
     * skipped (a partial mirror still serves the files it has). Returns true when anything changed.
     */
    private static boolean mirrorInto(final Path dir, final SoundLibrary.Catalog catalog) {
        boolean changed = false;
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            PhysMod.LOGGER.warn("[Ambient] AutoModpack mirror: could not create {}: {}", dir, e.toString());
            return false;
        }
        final Set<String> wanted = new HashSet<>();
        int copied = 0;
        for (final SoundTrack track : catalog.tracks()) {
            final String name = track.id() + "." + track.fileExtension();
            wanted.add(name);
            final Path dest = dir.resolve(name);
            try {
                final long srcSize = Files.size(track.file());
                final long srcMtime = Files.getLastModifiedTime(track.file()).toMillis();
                if (Files.isRegularFile(dest) && Files.size(dest) == srcSize
                        && Files.getLastModifiedTime(dest).toMillis() == srcMtime) {
                    continue; // already up to date
                }
                Files.copy(track.file(), dest, StandardCopyOption.REPLACE_EXISTING);
                Files.setLastModifiedTime(dest, Files.getLastModifiedTime(track.file()));
                copied++;
                changed = true;
            } catch (IOException e) {
                PhysMod.LOGGER.warn("[Ambient] AutoModpack mirror: could not copy {}: {}", name, e.toString());
            }
        }
        // Prune stale audio files (only known audio extensions — never touch unrelated files).
        try (Stream<Path> list = Files.list(dir)) {
            for (final Path file : list.toList()) {
                final String name = file.getFileName().toString();
                final int dot = name.lastIndexOf('.');
                if (dot <= 0 || wanted.contains(name)) {
                    continue;
                }
                final String ext = name.substring(dot + 1).toLowerCase(Locale.ROOT);
                if (!AUDIO_EXTENSIONS.contains(ext) || !Files.isRegularFile(file)) {
                    continue;
                }
                try {
                    Files.delete(file);
                    changed = true;
                    PhysMod.LOGGER.info("[Ambient] AutoModpack mirror: removed stale {}", name);
                } catch (IOException e) {
                    PhysMod.LOGGER.warn("[Ambient] AutoModpack mirror: could not remove {}: {}", name, e.toString());
                }
            }
        } catch (IOException e) {
            PhysMod.LOGGER.warn("[Ambient] AutoModpack mirror: could not list {}: {}", dir, e.toString());
        }
        if (changed) {
            PhysMod.LOGGER.info("[Ambient] AutoModpack mirror updated: {} file(s) copied into {} ({} tracks total)",
                    copied, dir, catalog.tracks().size());
        }
        return changed;
    }

    /**
     * Runs {@code /automodpack generate} as the server console so AutoModpack re-hashes the host
     * modpack and clients pick up the new music files at their next launch/join. Server thread.
     * Any failure (command missing/renamed in a future AutoModpack version) is logged, never thrown.
     */
    public static void generate(final MinecraftServer server) {
        if (!isActive() || server == null) {
            return;
        }
        try {
            final int result = server.getCommands().performPrefixedCommand(
                    server.createCommandSourceStack().withSuppressedOutput().withPermission(4),
                    "automodpack generate");
            PhysMod.LOGGER.info("[Ambient] AutoModpack generate dispatched (result {}) — clients receive the "
                    + "updated music library at next launch/join via the MC port.", result);
        } catch (Throwable t) {
            PhysMod.LOGGER.warn("[Ambient] /automodpack generate failed: {} — run it manually after library changes.",
                    t.toString());
        }
    }
}
