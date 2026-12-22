package com.physmod.postfx.pack;

import com.physmod.PhysMod;
import com.physmod.postfx.network.PostFxNetwork;
import com.physmod.postfx.network.S2CPostFxManifestPacket;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.event.server.ServerAboutToStartEvent;
import net.minecraftforge.event.server.ServerStartedEvent;
import net.minecraftforge.event.server.ServerStoppedEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.fml.loading.FMLPaths;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

/**
 * Server-side delivery coordinator for custom PostFX assets under
 * {@code frontmine/postfx/{shaders,overlays,luts,skyboxes}}.
 *
 * <p>Lifecycle:
 * <ul>
 *   <li>{@link ServerAboutToStartEvent}: creates {@code frontmine/postfx/{shaders,overlays,luts,skyboxes}},
 *       writes {@code shaders/EXAMPLE_TEMPLATE.fsh.txt} if absent, performs the initial catalog
 *       scan + optional AutoModpack mirror, and starts {@link PostFxWatcher} (500 ms debounce →
 *       background rescan → server-thread manifest broadcast).</li>
 *   <li>{@link ServerStoppedEvent}: closes the watcher, shuts down the background scan executor,
 *       and resets catalog state cleanly across singleplayer world switches.</li>
 * </ul>
 *
 * <p>Dedicated-server safe (zero client imports). Registered on {@code MinecraftForge.EVENT_BUS}
 * from {@link PhysMod}.
 */
public final class PostFxDeliveryManager {

    private static final String AUTOMODPACK_ID = "automodpack";
    private static final String TEMPLATE_FILE_NAME = "EXAMPLE_TEMPLATE.fsh.txt";

    private static final String EXAMPLE_TEMPLATE_CONTENT = """
            // ============================================================================
            // FrontMine PostFX — Custom Fragment Shader Template (OpenGL 3.2 Core / #version 150)
            // ============================================================================
            // How to use:
            //   1. Copy or rename this file to <my_shader>.fsh in frontmine/postfx/shaders/
            //      (lowercase letters, digits, '_' or '-', max 64 chars; <= 256 KiB).
            //   2. The server file watcher detects changes automatically (~500 ms debounce)
            //      and hot-reloads every connected client (or run /fm fx reload).
            //   3. Apply in-game with:
            //        /fm fx shader @a my_layer my_shader
            //      or select "my_shader" as the Custom Shader ID in any PostFX preset.
            //
            // Available #include:
            //   #include "blend.glsl"  -> exposes blend helpers (applyBlendMode, etc.)
            //
            // Standard uniforms bound automatically by FrontMine PostFX:
            //   sampler2D uSceneColor   - Current scene color buffer (RGB, bottom-up vUv)
            //   sampler2D uWorldDepth   - Linearized/captured world depth (GL_R32F, 0..1)
            //   sampler2D uOverlayTex   - Primary overlay texture (or 1x1 transparent fallback)
            //   vec2      uScreenSize   - Viewport size in pixels (width, height)
            //   float     uTime         - Elapsed shader time in seconds
            //   float     uStrength     - Effective layer strength [0..1] (includes fade & modulators)
            //   vec4      uColor        - Preset customColor RGB in 0..1 (a = 1.0)
            //   vec4      uParams       - Custom shader parameters (p1, p2, p3, p4)
            //   float     uNear         - Camera near clip plane distance
            //   float     uFar          - Camera far clip plane distance
            //   mat4      uInvProj      - Inverse projection matrix (clip -> view space)
            //   mat4      uViewToWorld  - View-to-world transform matrix (view -> world space)
            // ============================================================================
            #version 150
            #include "blend.glsl"

            in vec2 vUv;

            uniform sampler2D uSceneColor;
            uniform sampler2D uWorldDepth;
            uniform sampler2D uOverlayTex;
            uniform vec2  uScreenSize;
            uniform float uTime;
            uniform float uStrength;
            uniform vec4  uColor;
            uniform vec4  uParams;
            uniform float uNear;
            uniform float uFar;
            uniform mat4  uInvProj;
            uniform mat4  uViewToWorld;

            out vec4 fragColor;

            void main() {
                vec3 scene = texture(uSceneColor, vUv).rgb;

                // Example: subtle animated chromatic edge pulse driven by uParams.x (default 1.0)
                float intensity = (uParams.x != 0.0 ? uParams.x : 1.0) * uStrength;
                vec2 centered = vUv - vec2(0.5);
                float dist = length(centered);
                vec2 shift = centered * (0.008 * intensity * (0.6 + 0.4 * sin(uTime * 3.0)));

                vec3 shifted;
                shifted.r = texture(uSceneColor, clamp(vUv + shift, 0.001, 0.999)).r;
                shifted.g = scene.g;
                shifted.b = texture(uSceneColor, clamp(vUv - shift, 0.001, 0.999)).b;

                vec3 tinted = mix(shifted, shifted * mix(vec3(1.0), uColor.rgb, uColor.a), dist * intensity);
                fragColor = vec4(mix(scene, tinted, clamp(uStrength, 0.0, 1.0)), 1.0);
            }
            """;

    private static final PostFxWatcher WATCHER = new PostFxWatcher();
    private static final AtomicLong GENERATION = new AtomicLong();
    private static final AtomicLong SCAN_SEQ = new AtomicLong();
    private static final AtomicLong APPLIED_SCAN_SEQ = new AtomicLong();
    private static final Object STATE_LOCK = new Object();
    private static final Object MIRROR_LOCK = new Object();

    private static volatile MinecraftServer currentServer;
    private static volatile PostFxAssetCatalog.Catalog catalog = PostFxAssetCatalog.Catalog.empty(Path.of("frontmine", "postfx"));
    private static volatile boolean pendingInitialAutoModpackGenerate;
    private static String lastFingerprint = "";
    @Nullable
    private static ExecutorService scanExecutor;

    private PostFxDeliveryManager() {
    }

    // ------------------------------------------------------------------
    // Public API
    // ------------------------------------------------------------------

    /** Canonical server-side PostFX asset root directory ({@code frontmine/postfx}). */
    public static Path rootDir() {
        final Path gameDir = FMLPaths.GAMEDIR.get();
        if (gameDir != null) {
            return gameDir.resolve("frontmine").resolve("postfx").toAbsolutePath().normalize();
        }
        return Path.of("frontmine", "postfx");
    }

    /** Current immutable asset catalog snapshot (never null). */
    public static PostFxAssetCatalog.Catalog getCatalog() {
        final PostFxAssetCatalog.Catalog current = catalog;
        return current != null ? current : PostFxAssetCatalog.Catalog.empty(rootDir());
    }

    /** Whether the background file watcher is currently active. */
    public static boolean isWatcherRunning() {
        return WATCHER.isRunning();
    }

    /** Sends the current catalog manifest to a single connected player. */
    public static void sendManifestTo(final ServerPlayer player) {
        if (player == null) {
            return;
        }
        final PostFxAssetCatalog.Catalog current = getCatalog();
        PostFxNetwork.sendToPlayer(player, S2CPostFxManifestPacket.fromCatalog(current));
    }

    /**
     * Synchronously rescans {@code frontmine/postfx/}, mirrors into AutoModpack if
     * {@code automodpack/host-modpack/main} exists, and broadcasts {@link S2CPostFxManifestPacket}
     * to all connected players if the catalog fingerprint changed or {@code forceBroadcast} is true.
     */
    public static PostFxAssetCatalog.Catalog rebuildNow(
            final boolean forceBroadcast,
            @Nullable final CommandSourceStack feedbackSource
    ) {
        final Path root = rootDir();
        final PostFxAssetCatalog.Catalog scanned;
        try {
            PostFxAssetCatalog.ensureDirectories(root);
            ensureExampleTemplate(root);
            scanned = PostFxAssetCatalog.scan(root);
        } catch (final IOException e) {
            PhysMod.LOGGER.warn("[PostFX] Asset catalog scan failed in {}: {}", root, e.toString());
            if (feedbackSource != null) {
                feedbackSource.sendFailure(Component.translatableWithFallback(
                        "command.frontmine.postfx.assets.scan_failed",
                        "Failed to scan PostFX assets: %s",
                        e.getMessage() != null ? e.getMessage() : e.toString()));
            }
            return getCatalog();
        }

        final long seq = SCAN_SEQ.incrementAndGet();
        final boolean mirrorChanged = mirrorToAutoModpack(scanned, seq);
        final MinecraftServer server = currentServer;
        applyCatalog(server, scanned, seq, mirrorChanged, forceBroadcast, feedbackSource);
        return scanned;
    }

    // ------------------------------------------------------------------
    // Forge Lifecycle Events
    // ------------------------------------------------------------------

    @SubscribeEvent
    public static void onServerAboutToStart(final ServerAboutToStartEvent event) {
        shutdownRuntime();
        final long gen = GENERATION.incrementAndGet();
        final long seq = SCAN_SEQ.incrementAndGet();
        APPLIED_SCAN_SEQ.set(seq);
        pendingInitialAutoModpackGenerate = false;
        final MinecraftServer server = event.getServer();
        currentServer = server;

        final Path root = rootDir();
        try {
            PostFxAssetCatalog.ensureDirectories(root);
            ensureExampleTemplate(root);
            final PostFxAssetCatalog.Catalog initial = PostFxAssetCatalog.scan(root);
            final boolean mirrorChanged = mirrorToAutoModpack(initial, seq);
            synchronized (STATE_LOCK) {
                catalog = initial;
                lastFingerprint = initial.fingerprint();
            }
            if (mirrorChanged) {
                // W1: defer /automodpack generate until ServerStartedEvent when commands & AutoModpack are ready.
                pendingInitialAutoModpackGenerate = true;
            }
            PhysMod.LOGGER.info(
                    "[PostFX] Asset catalog ready: {} asset(s) ({} shaders, {} overlays, {} LUTs, {} skyboxes, {} KiB, fp={})",
                    initial.size(), initial.shaderCount(), initial.overlayCount(), initial.lutCount(),
                    initial.skyboxCount(),
                    String.format(Locale.ROOT, "%.1f", initial.totalBytes() / 1024.0),
                    initial.fingerprint());
        } catch (final IOException e) {
            synchronized (STATE_LOCK) {
                catalog = PostFxAssetCatalog.Catalog.empty(root);
                lastFingerprint = catalog.fingerprint();
            }
            PhysMod.LOGGER.warn("[PostFX] Initial asset scan failed in {}: {}", root, e.toString());
        }

        final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
            final Thread t = new Thread(r, "frontmine-postfx-scan");
            t.setDaemon(true);
            return t;
        });
        synchronized (STATE_LOCK) {
            scanExecutor = executor;
        }
        WATCHER.start(root, () -> scheduleWatcherRescan(gen, server));
    }

    @SubscribeEvent
    public static void onServerStarted(final ServerStartedEvent event) {
        if (pendingInitialAutoModpackGenerate) {
            pendingInitialAutoModpackGenerate = false;
            triggerAutoModpackGenerate(event.getServer());
        }
    }

    @SubscribeEvent
    public static void onServerStopped(final ServerStoppedEvent event) {
        GENERATION.incrementAndGet();
        shutdownRuntime();
        currentServer = null;
        synchronized (STATE_LOCK) {
            catalog = PostFxAssetCatalog.Catalog.empty(rootDir());
            lastFingerprint = "";
        }
    }

    // ------------------------------------------------------------------
    // Internals
    // ------------------------------------------------------------------

    private static void shutdownRuntime() {
        WATCHER.close();
        final ExecutorService exec;
        synchronized (STATE_LOCK) {
            exec = scanExecutor;
            scanExecutor = null;
        }
        if (exec != null) {
            exec.shutdownNow();
        }
    }

    private static void scheduleWatcherRescan(final long expectedGen, final MinecraftServer server) {
        if (expectedGen != GENERATION.get() || server == null || server != currentServer) {
            return;
        }
        final ExecutorService exec;
        synchronized (STATE_LOCK) {
            exec = scanExecutor;
        }
        if (exec == null || exec.isShutdown()) {
            return;
        }
        try {
            exec.execute(() -> runBackgroundScan(expectedGen, server));
        } catch (final RuntimeException ignored) {
            // executor shut down concurrently during ServerStoppedEvent
        }
    }

    private static void runBackgroundScan(final long expectedGen, final MinecraftServer server) {
        if (expectedGen != GENERATION.get() || server != currentServer) {
            return;
        }
        final long seq = SCAN_SEQ.incrementAndGet();
        final Path root = rootDir();
        final PostFxAssetCatalog.Catalog scanned;
        try {
            scanned = PostFxAssetCatalog.scan(root);
        } catch (final Throwable t) {
            PhysMod.LOGGER.warn("[PostFX] Watcher rescan failed in {}: {}", root, t.toString());
            return;
        }
        final boolean mirrorChanged = mirrorToAutoModpack(scanned, seq);
        if (expectedGen != GENERATION.get() || server != currentServer || seq < APPLIED_SCAN_SEQ.get()) {
            return;
        }
        try {
            server.execute(() -> {
                if (expectedGen != GENERATION.get() || server != currentServer || !server.isRunning()) {
                    return;
                }
                applyCatalog(server, scanned, seq, mirrorChanged, false, null);
            });
        } catch (final RuntimeException e) {
            PhysMod.LOGGER.warn("[PostFX] Could not enqueue watcher manifest broadcast: {}", e.toString());
        }
    }

    private static void applyCatalog(
            @Nullable final MinecraftServer server,
            final PostFxAssetCatalog.Catalog scanned,
            final long seq,
            final boolean mirrorChanged,
            final boolean forceBroadcast,
            @Nullable final CommandSourceStack feedbackSource
    ) {
        final boolean changed;
        synchronized (STATE_LOCK) {
            if (seq < APPLIED_SCAN_SEQ.get()) {
                return; // W2: discard stale background scan beaten by a newer /fm fx reload
            }
            APPLIED_SCAN_SEQ.set(seq);
            changed = !scanned.fingerprint().equals(lastFingerprint);
            catalog = scanned;
            lastFingerprint = scanned.fingerprint();
        }

        if ((changed || mirrorChanged) && server != null) {
            triggerAutoModpackGenerate(server);
        }

        int broadcastCount = 0;
        if (server != null && (changed || forceBroadcast)) {
            final S2CPostFxManifestPacket packet = S2CPostFxManifestPacket.fromCatalog(scanned);
            for (final ServerPlayer player : server.getPlayerList().getPlayers()) {
                PostFxNetwork.sendToPlayer(player, packet);
                broadcastCount++;
            }
        }

        PhysMod.LOGGER.info(
                "[PostFX] Catalog updated: {} asset(s) ({} shaders, {} overlays, {} LUTs, {} skyboxes, fp={}, changed={}, sent to {} player(s))",
                scanned.size(), scanned.shaderCount(), scanned.overlayCount(), scanned.lutCount(),
                scanned.skyboxCount(), scanned.fingerprint(), changed, broadcastCount);

        if (feedbackSource != null) {
            final int sentPlayers = broadcastCount;
            feedbackSource.sendSuccess(() -> Component.translatableWithFallback(
                    "command.frontmine.postfx.assets.reloaded",
                    "[FrontMine PostFX] Scanned %s asset(s) (%s shaders, %s overlays, %s LUTs, %s skyboxes) — manifest sent to %s player(s).",
                    scanned.size(), scanned.shaderCount(), scanned.overlayCount(), scanned.lutCount(),
                    scanned.skyboxCount(), sentPlayers),
                    false);
        }
    }

    private static void ensureExampleTemplate(final Path root) {
        final Path template = root.resolve(PostFxAssetCatalog.AssetKind.SHADER.folderName())
                .resolve(TEMPLATE_FILE_NAME);
        if (Files.exists(template)) {
            return;
        }
        try {
            Files.createDirectories(template.getParent());
            Files.writeString(template, EXAMPLE_TEMPLATE_CONTENT, StandardCharsets.UTF_8);
        } catch (final IOException e) {
            PhysMod.LOGGER.warn("[PostFX] Could not write {}: {}", template, e.toString());
        }
    }

    /**
     * Mirrors {@code frontmine/postfx/{shaders,overlays,luts}} into
     * {@code automodpack/host-modpack/main/frontmine/postfx/} whenever
     * {@code automodpack/host-modpack/main} exists. Returns {@code true} if any file was added,
     * updated, or pruned.
     */
    private static boolean mirrorToAutoModpack(final PostFxAssetCatalog.Catalog current, final long seq) {
        synchronized (MIRROR_LOCK) {
            if (seq < APPLIED_SCAN_SEQ.get()) {
                return false;
            }
            return mirrorToAutoModpackLocked(current);
        }
    }

    private static boolean mirrorToAutoModpackLocked(final PostFxAssetCatalog.Catalog current) {
        final Path gameDir = FMLPaths.GAMEDIR.get();
        final Path base = (gameDir != null ? gameDir : Path.of(".")).toAbsolutePath().normalize();
        final Path amMain = base.resolve("automodpack").resolve("host-modpack").resolve("main");
        if (!Files.isDirectory(amMain)) {
            return false;
        }
        final Path mirrorRoot = amMain.resolve("frontmine").resolve("postfx");
        boolean changed = false;
        int copied = 0;

        for (final PostFxAssetCatalog.AssetKind kind : PostFxAssetCatalog.AssetKind.values()) {
            final Path subDir = mirrorRoot.resolve(kind.folderName());
            try {
                Files.createDirectories(subDir);
            } catch (final IOException e) {
                PhysMod.LOGGER.warn("[PostFX] AutoModpack mirror: could not create {}: {}", subDir, e.toString());
                continue;
            }

            final Set<String> wanted = new HashSet<>();
            for (final PostFxAssetCatalog.AssetEntry entry : current.entries()) {
                if (entry.kind() != kind) {
                    continue;
                }
                final String fileName = entry.id() + kind.extension();
                wanted.add(fileName);
                final Path dest = subDir.resolve(fileName);
                try {
                    final long srcSize = Files.size(entry.diskPath());
                    final FileTime srcMtime = Files.getLastModifiedTime(entry.diskPath());
                    if (Files.isRegularFile(dest)
                            && Files.size(dest) == srcSize
                            && Files.getLastModifiedTime(dest).toMillis() == srcMtime.toMillis()) {
                        continue;
                    }
                    Files.copy(entry.diskPath(), dest, StandardCopyOption.REPLACE_EXISTING);
                    Files.setLastModifiedTime(dest, srcMtime);
                    copied++;
                    changed = true;
                } catch (final IOException e) {
                    PhysMod.LOGGER.warn("[PostFX] AutoModpack mirror: could not copy {}: {}",
                            entry.relativeKey(), e.toString());
                }
            }

            // Prune stale managed files no longer present in the catalog.
            final String ext = kind.extension();
            try (Stream<Path> list = Files.list(subDir)) {
                for (final Path file : list.toList()) {
                    if (!Files.isRegularFile(file)) {
                        continue;
                    }
                    final String name = file.getFileName().toString();
                    if (!name.toLowerCase(Locale.ROOT).endsWith(ext) || wanted.contains(name)) {
                        continue;
                    }
                    try {
                        if (Files.deleteIfExists(file)) {
                            changed = true;
                        }
                    } catch (final IOException e) {
                        PhysMod.LOGGER.warn("[PostFX] AutoModpack mirror: could not prune {}: {}",
                                name, e.toString());
                    }
                }
            } catch (final IOException e) {
                PhysMod.LOGGER.warn("[PostFX] AutoModpack mirror: could not list {}: {}", subDir, e.toString());
            }
        }

        if (changed) {
            PhysMod.LOGGER.info("[PostFX] AutoModpack mirror updated: {} file(s) copied into {} ({} assets total)",
                    copied, mirrorRoot, current.size());
        }
        return changed;
    }

    private static void triggerAutoModpackGenerate(final MinecraftServer server) {
        if (!ModList.get().isLoaded(AUTOMODPACK_ID)) {
            return;
        }
        try {
            final int result = server.getCommands().performPrefixedCommand(
                    server.createCommandSourceStack().withSuppressedOutput().withPermission(4),
                    "automodpack generate");
            PhysMod.LOGGER.info("[PostFX] AutoModpack generate dispatched (result {})", result);
        } catch (final Throwable t) {
            PhysMod.LOGGER.warn("[PostFX] /automodpack generate failed: {}", t.toString());
        }
    }
}
