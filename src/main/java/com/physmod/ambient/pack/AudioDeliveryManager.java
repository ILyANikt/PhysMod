package com.physmod.ambient.pack;

import com.physmod.PhysMod;
import com.physmod.ambient.network.AmbientNetwork;
import com.physmod.config.PhysModCommonConfig;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.event.server.ServerAboutToStartEvent;
import net.minecraftforge.event.server.ServerStartedEvent;
import net.minecraftforge.event.server.ServerStoppedEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.loading.FMLPaths;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.SecureRandom;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

/**
 * Manifest-sync delivery of the ambient sound library ({@code frontmine/audio/}) to FrontMine
 * clients. There is NO resource pack: every client runs the mod and decodes all formats itself.
 *
 * <p>Flow: {@link SoundLibrary} scan (originals + per-file SHA-1) -&gt; S2C manifest
 * ({@code S2CManifestSyncPacket}: id/ext/size/sha1 + an OPTIONAL HTTP {@code /files} base URL) sent
 * on login AND broadcast to every online player whenever the library changes (watcher / admin
 * {@code /fm sound reload}). The client compares the manifest against its local
 * {@code frontmine/audio/} folder and requests missing/stale originals OVER THE EXISTING MC
 * CONNECTION ({@link AudioFileTransferManager}: C2S FileRequest → throttled S2C FileChunk stream —
 * round 6 PRIMARY channel, works through NAT/Docker/any forwarded MC port). FALLBACKS: HTTP
 * ({@link AudioHttpServer}, {@code /files/<token>/<id>.<ext>}) is only advertised when an explicit
 * {@code [ambient] publicHost}/{@code publicUrl} is configured — the round-5 LAN/container-IP
 * auto-detection was REMOVED (it produced internal URLs like {@code http://172.18.0.25:25580} that
 * timed out for every internet client); and when AutoModpack is present, {@link AutoModpackBridge}
 * mirrors the library into {@code automodpack/host-modpack/main/frontmine/audio/} + runs
 * {@code /automodpack generate} on change, so clients usually already have the files locally.
 *
 * <p>{@code [ambient] soundDir} legacy values ({@code config/frontmine/ambient/sounds},
 * {@code config/physmod/ambient/sounds}, {@code physmod/ambient/sounds}) are normalized to
 * {@code frontmine/audio} (Forge never rewrites an existing toml key), and a ONE-TIME migration
 * moves the legacy files into the canonical folder when it is still empty (background scan thread).
 *
 * <p>Threading: all state transitions happen on the server thread (Forge events, commands, tick).
 * Scan + content hashing run on a single background daemon thread so a large library never stalls
 * the tick loop; results are applied via {@code server.execute}. A generation counter invalidates
 * in-flight jobs across world switches (singleplayer/LAN). Library-change rescans can be
 * debounced through {@link #requestRebuild()} (coalesced on ServerTickEvent END); admin commands
 * rescan immediately.
 *
 * <p>Registered on {@code MinecraftForge.EVENT_BUS} from the FrontMine constructor. HTTP lifecycle:
 * start on ServerStartedEvent, stop on ServerStoppedEvent/ServerAboutToStartEvent. The
 * {@link LibraryWatcher} (config {@code [ambient] watchEnabled}, default true) shares this lifecycle
 * and turns library file changes into debounced {@link #requestRebuild()} calls: drop an audio file
 * into {@code frontmine/audio/} and every online player receives the updated manifest.
 */
public final class AudioDeliveryManager {

    private static final AudioHttpServer HTTP = new AudioHttpServer();
    private static final LibraryWatcher WATCHER = new LibraryWatcher();
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final AtomicBoolean BUILDING = new AtomicBoolean();
    private static final AtomicLong GENERATION = new AtomicLong();
    private static final ExecutorService BUILD_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "frontmine-ambient-build");
        thread.setDaemon(true);
        return thread;
    });

    /** Canonical library folder (round 6): soundDir is ALWAYS frontmine/audio/ in the game dir. */
    private static final String CANONICAL_SOUND_DIR = "frontmine/audio";
    /**
     * Legacy soundDir values still present in old frontmine-common.toml files (Forge does NOT
     * rewrite existing keys). Normalized to {@link #CANONICAL_SOUND_DIR} on every resolve; files
     * are migrated once when the canonical folder is still empty ({@link #migrateLegacyLibraries}).
     */
    private static final Set<String> LEGACY_SOUND_DIRS = Set.of(
            "config/frontmine/ambient/sounds",
            "config/physmod/ambient/sounds",
            "physmod/ambient/sounds");
    /** One-shot INFO log flag for the legacy soundDir normalization (reset per server lifecycle). */
    private static boolean legacyDirLogged;

    // Server-thread state (events/commands/tick only). currentServer is volatile so
    // requestRebuild() can read it safely from background threads (file watcher).
    private static volatile MinecraftServer currentServer;
    private static String token;
    private static String baseUrl;
    private static String lastFingerprint = "";
    private static boolean rebuildPending;
    private static long rebuildDueTick;
    /**
     * Players who joined before the first catalog was published (server-thread only): they get
     * the manifest as soon as the initial scan completes, even if the fingerprint did not change.
     * Cleaned on logout / reset.
     */
    private static final Set<UUID> PENDING_MANIFEST = new HashSet<>();

    // Published from the server thread, read by HTTP workers / commands / playback.
    private static volatile SoundLibrary.Catalog catalog;

    private AudioDeliveryManager() {
    }

    // ------------------------------------------------------------------
    // Forge events
    // ------------------------------------------------------------------

    /** Fresh state on every server start / world switch (singleplayer, LAN). */
    @SubscribeEvent
    public static void onServerAboutToStart(final ServerAboutToStartEvent event) {
        reset();
    }

    @SubscribeEvent
    public static void onServerStarted(final ServerStartedEvent event) {
        MinecraftServer server = event.getServer();
        currentServer = server;
        if (!PhysModCommonConfig.isAmbientEnabled()) {
            PhysMod.LOGGER.info("[Ambient] Sound delivery disabled by config.");
            return;
        }
        try {
            ensureLibraryDirs();
        } catch (IOException e) {
            PhysMod.LOGGER.warn("[Ambient] Could not create library directories: {}", e.getMessage());
        }
        token = newToken();
        try {
            int port = HTTP.start(PhysModCommonConfig.getAmbientHttpPort(), token);
            baseUrl = computeBaseUrl(port);
            if (baseUrl == null) {
                PhysMod.LOGGER.info("[Ambient] Audio HTTP fallback listening on port {} — NO publicHost/publicUrl configured, "
                        + "so no HTTP URL is advertised to clients. Audio files are delivered over the MC connection "
                        + "(primary channel, works through NAT/Docker).", port);
            } else {
                PhysMod.LOGGER.info("[Ambient] Audio HTTP fallback listening on port {} (url base: {})", port, baseUrl);
            }
        } catch (IOException e) {
            baseUrl = null;
            PhysMod.LOGGER.error("[Ambient] Could not start audio HTTP fallback on port {}: {} — HTTP fetch disabled until restart "
                    + "(MC-channel delivery is unaffected).", PhysModCommonConfig.getAmbientHttpPort(), e.getMessage());
        }
        startRebuild(false, true, null);
        if (PhysModCommonConfig.isAmbientWatchEnabled()) {
            WATCHER.start(resolveSoundDir());
        } else {
            PhysMod.LOGGER.info("[Ambient] Library file watcher disabled by config ([ambient] watchEnabled); use /fm sound scan.");
        }
    }

    @SubscribeEvent
    public static void onServerStopped(final ServerStoppedEvent event) {
        reset();
    }

    /** Send the current manifest to a joining player (client fetches whatever it lacks). */
    @SubscribeEvent
    public static void onPlayerLoggedIn(final PlayerEvent.PlayerLoggedInEvent event) {
        if (event.getEntity() instanceof ServerPlayer player) {
            if (!PhysModCommonConfig.isAmbientEnabled()) {
                return;
            }
            if (catalog != null) {
                AmbientNetwork.sendManifest(player);
            } else {
                PENDING_MANIFEST.add(player.getUUID()); // initial scan still running
            }
        }
    }

    @SubscribeEvent
    public static void onPlayerLoggedOut(final PlayerEvent.PlayerLoggedOutEvent event) {
        if (event.getEntity() instanceof ServerPlayer player) {
            PENDING_MANIFEST.remove(player.getUUID());
        }
    }

    /** Debounced library-change rescans (see {@link #requestRebuild()}) + MC-channel file streaming. */
    @SubscribeEvent
    public static void onServerTick(final TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        if (rebuildPending && currentServer != null && currentServer.getTickCount() >= rebuildDueTick) {
            rebuildPending = false;
            startRebuild(false, true, null);
        }
        // Round 6 primary delivery: stream queued audio file chunks over the MC connection
        // (throttled, server-thread; no-op when no transfers are queued).
        AudioFileTransferManager.tickAll(currentServer);
    }

    // ------------------------------------------------------------------
    // Public API (commands / playback / file watcher)
    // ------------------------------------------------------------------

    /**
     * Schedules a debounced rescan + manifest broadcast; repeated calls within the configured
     * window coalesce into one. Safe to call from any thread: the state mutation hops onto the
     * server thread (file watcher).
     */
    public static void requestRebuild() {
        MinecraftServer server = currentServer;
        if (server == null) {
            return;
        }
        server.execute(() -> {
            if (currentServer != server) {
                return; // world switched while queued
            }
            rebuildDueTick = server.getTickCount() + Math.max(0, PhysModCommonConfig.getAmbientDebounceTicks());
            rebuildPending = true;
        });
    }

    /**
     * Immediate rescan (admin scan/reload). {@code force} broadcasts the manifest to all online
     * players even when the library fingerprint is unchanged (reload = "push again to everyone").
     */
    public static void rebuildNow(boolean force, @Nullable CommandSourceStack source) {
        startRebuild(force, true, source);
    }

    @Nullable
    public static SoundLibrary.Catalog getCatalog() {
        return catalog;
    }

    /**
     * Full direct-download URL of a track's ORIGINAL file ({@code /files/<token>/<id>.<ext>}) —
     * the HTTP FALLBACK channel. Null unless an explicit {@code publicHost}/{@code publicUrl} is
     * configured (round 6: no LAN/internal auto-detection). The client plays from its local
     * {@code frontmine/audio/} folder or requests the file over the MC connection, so callers
     * send an empty URL instead of dropping the track.
     */
    @Nullable
    public static String getFileUrl(final SoundTrack track) {
        String base = getFilesBaseUrl();
        if (base == null || track == null) {
            return null;
        }
        return base + track.fileName();
    }

    /**
     * Base URL of the {@code /files/<token>/} HTTP FALLBACK endpoint (trailing slash), or null when
     * no explicit publicHost/publicUrl is configured (the normal case — delivery rides the MC channel).
     */
    @Nullable
    public static String getFilesBaseUrl() {
        String base = baseUrl;
        String t = token;
        return base == null || t == null ? null : base + "/files/" + t + "/";
    }

    public static boolean isHttpRunning() {
        return HTTP.isRunning();
    }

    /** Whether the library file watcher thread is active (auto-rescan on file change). */
    public static boolean isWatcherRunning() {
        return WATCHER.isRunning();
    }

    public static int getHttpPort() {
        return HTTP.getBoundPort();
    }

    // ------------------------------------------------------------------
    // Internals
    // ------------------------------------------------------------------

    private static void reset() {
        GENERATION.incrementAndGet();
        WATCHER.stop();
        HTTP.stop();
        catalog = null;
        currentServer = null;
        token = null;
        baseUrl = null;
        lastFingerprint = "";
        rebuildPending = false;
        rebuildDueTick = 0;
        legacyDirLogged = false;
        PENDING_MANIFEST.clear();
        BUILDING.set(false);
    }

    private static void startRebuild(boolean force, boolean broadcast, @Nullable CommandSourceStack source) {
        MinecraftServer server = currentServer;
        if (server == null) {
            replyFailure(source, "command.frontmine.ambient.unavailable");
            return;
        }
        if (!PhysModCommonConfig.isAmbientEnabled()) {
            replyFailure(source, "command.frontmine.ambient.disabled");
            return;
        }
        if (!BUILDING.compareAndSet(false, true)) {
            replyFailure(source, "command.frontmine.ambient.busy");
            return;
        }
        long generation = GENERATION.get();
        Path soundDir = resolveSoundDir();
        long rawMaxBytes = PhysModCommonConfig.getAmbientMaxRawSizeMiB() * 1024L * 1024L;
        BUILD_EXECUTOR.execute(() -> {
            if (generation != GENERATION.get()) {
                return; // world switched while queued; reset() already cleared BUILDING
            }
            SoundLibrary.Catalog newCatalog = null;
            String error = null;
            try {
                // One-time legacy migration BEFORE the scan (background IO — never stalls the tick
                // loop): old config/frontmine/ambient/sounds/ etc. → frontmine/audio/ when empty.
                migrateLegacyLibraries(soundDir);
                newCatalog = SoundLibrary.scan(soundDir, rawMaxBytes);
                // Mirror the originals into AutoModpack's host-modpack (background IO) so modded
                // clients receive them via the MC port; no-op without AutoModpack.
                AutoModpackBridge.mirrorLibrary(newCatalog);
            } catch (Throwable t) {
                // Throwable, not Exception: an Error (OOM/StackOverflow) must still reach the
                // completion lambda below, otherwise BUILDING stays true forever (permanent busy).
                error = t.getMessage() == null ? t.toString() : t.getMessage();
                PhysMod.LOGGER.warn("[Ambient] Library scan failed: {}", error);
            } finally {
                // Guaranteed completion enqueue on ANY outcome of the try/catch above.
                final SoundLibrary.Catalog doneCatalog = newCatalog;
                final String doneError = error;
                try {
                    server.execute(() -> {
                        if (generation != GENERATION.get()) {
                            return; // stale job; BUILDING belongs to the new generation now
                        }
                        BUILDING.set(false);
                        if (!server.isRunning() || server != currentServer) {
                            return;
                        }
                        if (doneError != null) {
                            replyFailure(source, "command.frontmine.ambient.error", doneError);
                            return;
                        }
                        applyResult(server, doneCatalog, force, broadcast, source);
                    });
                } catch (RuntimeException e) {
                    // Completion could not be enqueued (e.g. server shutting down): release the
                    // flag here so the manager does not stay permanently busy.
                    if (generation == GENERATION.get()) {
                        BUILDING.set(false);
                    }
                    PhysMod.LOGGER.warn("[Ambient] Could not enqueue scan completion: {}", e.toString());
                }
            }
        });
    }

    private static void applyResult(MinecraftServer server, SoundLibrary.Catalog newCatalog,
                                    boolean force, boolean broadcast, @Nullable CommandSourceStack source) {
        catalog = newCatalog;
        HTTP.setCatalog(newCatalog); // /files originals resolve against the published catalog
        boolean libraryChanged = !newCatalog.fingerprint().equals(lastFingerprint);
        lastFingerprint = newCatalog.fingerprint();

        // Library changed -> re-generate the AutoModpack modpack (server thread) so clients pick
        // up the new/changed music at their next launch/join. No-op without AutoModpack.
        if (libraryChanged) {
            AutoModpackBridge.generate(server);
        }

        int delivered = 0;
        if (PhysModCommonConfig.isAmbientEnabled()) {
            for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                boolean pending = PENDING_MANIFEST.remove(player.getUUID());
                if (pending || (broadcast && (libraryChanged || force))) {
                    AmbientNetwork.sendManifest(player);
                    delivered++;
                }
            }
        }
        PENDING_MANIFEST.clear();

        if (newCatalog.isEmpty()) {
            replySuccess(source, "command.frontmine.ambient.empty", newCatalog.directory().toString());
        } else {
            replySuccess(source, "command.frontmine.ambient.result",
                    newCatalog.tracks().size(),
                    String.format(Locale.ROOT, "%.2f", newCatalog.totalBytes() / (1024.0 * 1024.0)),
                    newCatalog.fingerprint(),
                    delivered);
        }
        PhysMod.LOGGER.info("[Ambient] Library ready: {} tracks, {} MiB, fingerprint={} (changed: {}, manifest sent to {} players)",
                newCatalog.tracks().size(),
                String.format(Locale.ROOT, "%.2f", newCatalog.totalBytes() / (1024.0 * 1024.0)),
                newCatalog.fingerprint(), libraryChanged, delivered);
    }

    private static void ensureLibraryDirs() throws IOException {
        Path soundDir = resolveSoundDir();
        Files.createDirectories(soundDir);
        Path frontmineRoot = soundDir.getParent();
        if (frontmineRoot != null) {
            Path readme = frontmineRoot.resolve("README.txt");
            if (!Files.exists(readme)) {
                Files.writeString(readme, """
                        FrontMine Custom Ambient sound library
                        ====================================
                        Put OGG Vorbis, WAV, MP3 or FLAC files (mono or stereo) into the audio/ folder
                        (frontmine/audio/ in the SERVER working directory). No resource pack and no
                        transcoding: every FrontMine client decodes all formats itself.
                        The server watches this folder automatically: new/changed/removed files
                        rescan the library and push an updated manifest to all online players
                        (debounced, no command needed). Manual alternative: /fm sound scan, or
                        /fm sound reload to force a manifest broadcast to everyone.
                        Delivery: on join (and on every library change) the server sends a manifest
                        (id, extension, size, SHA-1). The client compares it with its own
                        frontmine/audio/ folder in the game directory and requests missing/stale
                        files OVER THE EXISTING MC CONNECTION (chunked transfer, primary channel —
                        works through NAT/Docker/any forwarded MC port, no extra port needed).
                        FALLBACKS: HTTP (/files endpoint) is only used when [ambient] publicHost or
                        publicUrl is explicitly configured AND the MC transfer fails; with
                        AutoModpack installed the library is ALSO mirrored into
                        automodpack/host-modpack/main/frontmine/audio/ and /automodpack generate
                        runs on every change — clients then receive the files through the MC port
                        at launch/join. Ensure automodpack-server.json syncedFiles covers
                        "frontmine/audio/**" and allowEditsInFiles does NOT.
                        Stereo files play uniform across the whole zone (music); mono files are
                        positional 3D effects with distance fade / occlusion / pan on the client.
                        Optional per-file metadata: audio/<name>.json with fields category (string),
                        stream (bool), attenuationDistance (int), duration (seconds).
                        Config: frontmine-common.toml [ambient] (httpPort, publicHost/publicUrl,
                        soundDir, maxRawSizeMiB, watchEnabled, debounceTicks, autoModpackMirror).
                        soundDir legacy values (config/frontmine/ambient/sounds etc.) are
                        normalized to frontmine/audio automatically and old files migrated once.
                        REMOTE players: nothing to configure — the MC connection carries the files.
                        Only set [ambient] publicHost/publicUrl when you ALSO want the optional
                        HTTP fallback reachable from the internet (public IP/DNS + forwarded
                        httpPort); LAN/internal addresses are never auto-detected anymore.
                        Client loudness = MASTER slider x Sound Player volume (RECORDS/AMBIENT
                        sliders do not affect the client engine).
                        """, StandardCharsets.UTF_8);
            }
        }
    }

    /**
     * Resolves {@code [ambient] soundDir}. Legacy values (old toml keys Forge never rewrites) are
     * NORMALIZED to the canonical {@code frontmine/audio/} — relative or absolute, any separator
     * case — with a one-shot INFO log. A custom non-legacy directory is still honored.
     */
    private static Path resolveSoundDir() {
        String raw = PhysModCommonConfig.getAmbientSoundDir();
        String cleaned = raw == null ? "" : raw.trim().replace('\\', '/');
        while (cleaned.endsWith("/")) {
            cleaned = cleaned.substring(0, cleaned.length() - 1);
        }
        if (cleaned.isEmpty()) {
            cleaned = CANONICAL_SOUND_DIR;
        }
        Path configured = Path.of(cleaned);
        // On a dedicated server GAMEDIR is the server working directory; in singleplayer it is
        // the client game dir — the same frontmine/audio/ folder serves both roles there.
        Path gameDir = FMLPaths.GAMEDIR.get().toAbsolutePath().normalize();
        Path resolved = (configured.isAbsolute() ? configured : gameDir.resolve(configured))
                .toAbsolutePath().normalize();
        if (resolved.startsWith(gameDir)) {
            String rel = gameDir.relativize(resolved).toString().replace('\\', '/').toLowerCase(Locale.ROOT);
            if (LEGACY_SOUND_DIRS.contains(rel)) {
                if (!legacyDirLogged) {
                    legacyDirLogged = true;
                    PhysMod.LOGGER.info("[Ambient] Legacy soundDir '{}' normalized to '{}' (round 6: the library root is "
                            + "always frontmine/audio/; existing files are migrated automatically when it is empty).",
                            raw, CANONICAL_SOUND_DIR);
                }
                resolved = gameDir.resolve(CANONICAL_SOUND_DIR);
            }
        }
        return resolved;
    }

    /** Whether the directory holds at least one audio original (migration emptiness check). */
    private static boolean hasAudioFiles(final Path dir) {
        if (!Files.isDirectory(dir)) {
            return false;
        }
        try (Stream<Path> list = Files.list(dir)) {
            return list.anyMatch(p -> {
                if (!Files.isRegularFile(p)) {
                    return false;
                }
                final String name = p.getFileName().toString().toLowerCase(Locale.ROOT);
                return name.endsWith(".ogg") || name.endsWith(".wav") || name.endsWith(".mp3")
                        || name.endsWith(".flac");
            });
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * ONE-TIME migration of legacy library folders into the canonical {@code frontmine/audio/}
     * (round 6). Runs on the background build thread BEFORE the scan, only when the target is the
     * canonical folder and still holds NO audio originals. Moves audio files + {@code .json}
     * sidecars (copy+delete fallback for cross-device moves); per-file errors are logged and
     * skipped. After a successful move the legacy folder is empty, so later scans are a cheap
     * no-op. A non-empty canonical folder is NEVER touched (no clobbering of a live library).
     */
    private static void migrateLegacyLibraries(final Path target) {
        final Path gameDir = FMLPaths.GAMEDIR.get().toAbsolutePath().normalize();
        if (!target.equals(gameDir.resolve(CANONICAL_SOUND_DIR))) {
            return; // custom non-legacy soundDir configured — respect it, no migration
        }
        if (hasAudioFiles(target)) {
            return; // canonical library already populated
        }
        for (final String legacyRel : LEGACY_SOUND_DIRS) {
            final Path legacy = gameDir.resolve(legacyRel);
            if (!Files.isDirectory(legacy) || !hasAudioFiles(legacy)) {
                continue;
            }
            int moved = 0;
            try {
                Files.createDirectories(target);
                final java.util.List<Path> files;
                try (Stream<Path> list = Files.list(legacy)) {
                    files = list.filter(Files::isRegularFile).toList();
                }
                for (final Path p : files) {
                    final String name = p.getFileName().toString();
                    final String lower = name.toLowerCase(Locale.ROOT);
                    if (!(lower.endsWith(".ogg") || lower.endsWith(".wav") || lower.endsWith(".mp3")
                            || lower.endsWith(".flac") || lower.endsWith(".json"))) {
                        continue; // only audio originals + metadata sidecars
                    }
                    final Path dest = target.resolve(name);
                    try {
                        try {
                            Files.move(p, dest);
                        } catch (IOException moveFailed) {
                            // Cross-device / locked move: copy + delete fallback.
                            Files.copy(p, dest, StandardCopyOption.REPLACE_EXISTING);
                            Files.deleteIfExists(p);
                        }
                        moved++;
                    } catch (IOException e) {
                        PhysMod.LOGGER.warn("[Ambient] Legacy migration: could not move {}: {}", name, e.toString());
                    }
                }
            } catch (IOException e) {
                PhysMod.LOGGER.warn("[Ambient] Legacy migration from {} failed: {}", legacy, e.toString());
                continue;
            }
            if (moved > 0) {
                PhysMod.LOGGER.info("[Ambient] Migrated {} audio file(s) from legacy {} to {} (one-time; "
                        + "soundDir is always frontmine/audio/ now)", moved, legacy, target);
            }
        }
    }

    /**
     * HTTP fallback URL base — ONLY from an explicit {@code [ambient] publicUrl} or
     * {@code publicHost}. Round 6: the LAN/internal-IP auto-detection was REMOVED — inside
     * Docker/NAT it produced unreachable URLs (e.g. {@code http://172.18.0.25:25580}) and every
     * internet client timed out on all tracks. Returns null when nothing explicit is configured:
     * the manifest then carries an EMPTY urlBase, the client never attempts HTTP, and delivery
     * rides the MC connection ({@link AudioFileTransferManager}).
     */
    @Nullable
    private static String computeBaseUrl(int actualPort) {
        String publicUrl = PhysModCommonConfig.getAmbientPublicUrl().trim();
        if (!publicUrl.isEmpty()) {
            return publicUrl.endsWith("/") ? publicUrl.substring(0, publicUrl.length() - 1) : publicUrl;
        }
        String host = PhysModCommonConfig.getAmbientPublicHost().trim();
        if (host.isEmpty()) {
            return null; // no explicit public address — MC-channel delivery only, no HTTP URL advertised
        }
        if (host.indexOf(':') >= 0 && !host.startsWith("[")) {
            host = "[" + host + "]"; // IPv6 literals must be bracketed in URLs
        }
        return "http://" + host + ":" + actualPort;
    }

    private static String newToken() {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    private static void replySuccess(@Nullable CommandSourceStack source, String key, Object... args) {
        if (source != null) {
            source.sendSuccess(() -> Component.translatable(key, args), false);
        }
    }

    private static void replyFailure(@Nullable CommandSourceStack source, String key, Object... args) {
        if (source != null) {
            source.sendFailure(Component.translatable(key, args));
        }
    }
}
