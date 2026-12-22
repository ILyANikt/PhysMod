package com.physmod.postfx.client;

import com.physmod.PhysMod;
import com.physmod.ambient.pack.SoundLibrary;
import com.physmod.postfx.network.S2CPostFxManifestPacket;
import com.physmod.postfx.pack.PostFxAssetCatalog;
import net.minecraft.client.Minecraft;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Client-side PostFX asset cache &amp; manifest synchronizer ({@code frontmine/postfx/{shaders,overlays,luts,skyboxes}}).
 *
 * <p>On {@link S2CPostFxManifestPacket}:
 * <ol>
 *   <li>Background IO thread checks local files via {@link SoundLibrary#sha1OfFile(Path)} and
 *       prunes removed managed files (never touching non-managed files such as {@code .txt} templates).</li>
 *   <li>Render thread unregisters removed shaders/overlays/LUTs/skyboxes, immediately loads up-to-date local
 *       files into {@link PostFxRenderer} / {@link PostFxTextures} / {@link ClientAtmosphereRenderer},
 *       and pipelines missing/changed assets through {@link ClientPostFxReceiver}.</li>
 * </ol>
 *
 * <p>Client-only ({@link Dist#CLIENT}).
 */
@Mod.EventBusSubscriber(modid = PhysMod.MOD_ID, value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.FORGE)
public final class ClientPostFxSync {

    private static final Pattern MANAGED_FSH = Pattern.compile("([a-z0-9_-]{1,64})\\.fsh(?:\\.mctmp\\d*)?");
    private static final Pattern MANAGED_PNG = Pattern.compile("([a-z0-9_-]{1,64})\\.png(?:\\.mctmp\\d*)?");

    private static final ExecutorService IO_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        final Thread t = new Thread(r, "frontmine-postfx-io");
        t.setDaemon(true);
        return t;
    });

    private static final Object WORKER_LOCK = new Object();
    private static final AtomicLong SESSION_GENERATION = new AtomicLong();

    private static PendingJob pendingJob;
    private static boolean workerActive;

    // Client main / render thread only:
    private static SyncSession currentSession;
    private static final Map<String, InstalledAsset> INSTALLED = new HashMap<>();

    private record PendingJob(S2CPostFxManifestPacket manifest, boolean localServer, long generation) {
    }

    private record ReadyAsset(
            PostFxAssetCatalog.AssetKind kind,
            String id,
            String relativeKey,
            String sha1,
            Path path
    ) {
    }

    private record MissingAsset(
            PostFxAssetCatalog.AssetKind kind,
            String id,
            String relativeKey,
            long sizeBytes,
            String sha1
    ) {
    }

    private record InstalledAsset(PostFxAssetCatalog.AssetKind kind, String id, String sha1) {
    }

    private ClientPostFxSync() {
    }

    /** Local client cache root: {@code <gameDirectory>/frontmine/postfx}. */
    public static Path cacheDir() {
        return Minecraft.getInstance().gameDirectory.toPath()
                .resolve("frontmine")
                .resolve("postfx")
                .toAbsolutePath()
                .normalize();
    }

    /** Returns sorted IDs of currently installed custom server skyboxes (client main thread). */
    public static List<String> installedSkyboxIds() {
        final List<String> out = new ArrayList<>();
        for (final InstalledAsset asset : INSTALLED.values()) {
            if (asset.kind() == PostFxAssetCatalog.AssetKind.SKYBOX) {
                out.add(asset.id());
            }
        }
        out.sort(String::compareTo);
        return out;
    }

    /** Entry point from {@link S2CPostFxManifestPacket} (client main thread via DistExecutor). */
    public static void onManifest(final S2CPostFxManifestPacket packet) {
        final Minecraft mc = Minecraft.getInstance();
        final boolean localServer = mc.isLocalServer();
        // B3 + W3: bump generation and cancel active downloads on render thread BEFORE dispatching
        // background prune/verify so stale IO moves and open .mctmp handles can never race.
        final long gen = SESSION_GENERATION.incrementAndGet();
        if (currentSession != null) {
            currentSession.cancel();
            currentSession = null;
        }
        ClientPostFxReceiver.cancelAll();
        synchronized (WORKER_LOCK) {
            pendingJob = new PendingJob(packet, localServer, gen);
            if (!workerActive) {
                workerActive = true;
                final Thread worker = new Thread(ClientPostFxSync::runWorker, "frontmine-postfx-sync");
                worker.setDaemon(true);
                worker.start();
            }
        }
    }

    // ------------------------------------------------------------------
    // Forge Client Lifecycle Events
    // ------------------------------------------------------------------

    @SubscribeEvent
    public static void onClientTick(final TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        ClientPostFxReceiver.tick();
    }

    @SubscribeEvent
    public static void onClientLogout(final ClientPlayerNetworkEvent.LoggingOut event) {
        SESSION_GENERATION.incrementAndGet();
        synchronized (WORKER_LOCK) {
            pendingJob = null;
        }
        if (currentSession != null) {
            currentSession.cancel();
            currentSession = null;
        }
        ClientPostFxReceiver.cancelAll();
        for (final InstalledAsset asset : new ArrayList<>(INSTALLED.values())) {
            unregisterAssetOnRenderThread(asset.kind(), asset.id());
        }
        INSTALLED.clear();
        ClientAtmosphereRenderer.onLogout();
    }

    // ------------------------------------------------------------------
    // Background Manifest Diff & Prune Worker
    // ------------------------------------------------------------------

    private static void runWorker() {
        while (true) {
            final PendingJob job;
            synchronized (WORKER_LOCK) {
                job = pendingJob;
                pendingJob = null;
                if (job == null) {
                    workerActive = false;
                    return;
                }
            }
            if (job.generation() != SESSION_GENERATION.get()) {
                continue;
            }
            try {
                processManifest(job);
            } catch (final Throwable t) {
                PhysMod.LOGGER.error("[PostFX] Manifest sync worker failed: {}", t.toString());
            }
        }
    }

    private static void processManifest(final PendingJob job) {
        final Path root = cacheDir();
        try {
            PostFxAssetCatalog.ensureDirectories(root);
        } catch (final IOException e) {
            PhysMod.LOGGER.error("[PostFX] Could not create local cache dir {}: {}", root, e.toString());
            return;
        }

        final S2CPostFxManifestPacket manifest = job.manifest();
        final Set<String> expectedKeys = new HashSet<>();
        final List<ReadyAsset> ready = new ArrayList<>();
        final List<MissingAsset> missing = new ArrayList<>();
        int invalid = 0;

        for (final S2CPostFxManifestPacket.Entry entry : manifest.entries()) {
            final PostFxAssetCatalog.AssetKind kind = entry.kind();
            final String id = entry.id();
            final String key = entry.relativeKey();
            final long size = entry.sizeBytes();
            final String sha1 = entry.sha1();
            if (kind == null
                    || !PostFxAssetCatalog.isValidId(id)
                    || !PostFxAssetCatalog.isValidKey(key)
                    || !key.equals(PostFxAssetCatalog.makeKey(kind, id))
                    || size <= 0L
                    || size > kind.maxSizeBytes()
                    || size > PostFxAssetCatalog.MAX_ANY_ASSET_BYTES
                    || !PostFxAssetCatalog.isValidSha1(sha1)) {
                invalid++;
                PhysMod.LOGGER.warn("[PostFX] Rejected invalid manifest entry: {}", key);
                continue;
            }

            expectedKeys.add(key);
            // W8: on an integrated singleplayer server, resolve directly from the server catalog's
            // authoritative diskPath so raw filenames differing from sanitized IDs never loop back.
            Path localFile = root.resolve(kind.folderName()).resolve(id + kind.extension());
            if (job.localServer()) {
                final PostFxAssetCatalog.AssetEntry localEntry =
                        com.physmod.postfx.pack.PostFxDeliveryManager.getCatalog().byKey(key);
                if (localEntry != null && Files.isRegularFile(localEntry.diskPath())) {
                    localFile = localEntry.diskPath();
                }
            }
            try {
                if (isCurrent(localFile, size, sha1)) {
                    ready.add(new ReadyAsset(kind, id, key, sha1, localFile));
                } else if (!job.localServer()) {
                    missing.add(new MissingAsset(kind, id, key, size, sha1));
                }
            } catch (final IOException e) {
                PhysMod.LOGGER.warn("[PostFX] Could not verify cached {}: {} — re-requesting", key, e.toString());
                if (!job.localServer()) {
                    missing.add(new MissingAsset(kind, id, key, size, sha1));
                }
            }
        }

        final List<String> prunedShaders = new ArrayList<>();
        final List<String> prunedOverlays = new ArrayList<>();
        final List<String> prunedLuts = new ArrayList<>();
        final List<String> prunedSkyboxes = new ArrayList<>();
        final int prunedCount = pruneCache(root, expectedKeys, job.localServer(),
                prunedShaders, prunedOverlays, prunedLuts, prunedSkyboxes);

        if (job.generation() != SESSION_GENERATION.get()) {
            return;
        }

        final int invalidF = invalid;
        final int totalEntries = manifest.entries().size();
        Minecraft.getInstance().execute(() -> applyManifestOnRenderThread(
                job.generation(), totalEntries, expectedKeys, ready, missing,
                prunedShaders, prunedOverlays, prunedLuts, prunedSkyboxes, prunedCount, invalidF));
    }

    private static boolean isCurrent(final Path file, final long expectedSize, final String expectedSha1)
            throws IOException {
        if (!Files.isRegularFile(file) || Files.size(file) != expectedSize) {
            return false;
        }
        return expectedSha1.equals(SoundLibrary.sha1OfFile(file));
    }

    /**
     * Prunes managed files ({@code .fsh}/{@code .png}) and orphaned {@code .mctmpN} temp files not
     * present in the server manifest. On an integrated singleplayer server ({@code localServer=true})
     * the cache directory IS the server's authoritative source directory, so only orphaned temp
     * files are deleted from disk (removed shaders/overlays/LUTs are still unloaded from GPU memory
     * via the tracked {@link #INSTALLED} map).
     */
    private static int pruneCache(
            final Path root,
            final Set<String> expectedKeys,
            final boolean localServer,
            final List<String> prunedShaders,
            final List<String> prunedOverlays,
            final List<String> prunedLuts,
            final List<String> prunedSkyboxes
    ) {
        int pruned = 0;
        for (final PostFxAssetCatalog.AssetKind kind : PostFxAssetCatalog.AssetKind.values()) {
            final Path subDir = root.resolve(kind.folderName());
            if (!Files.isDirectory(subDir)) {
                continue;
            }
            final Pattern pattern = kind == PostFxAssetCatalog.AssetKind.SHADER ? MANAGED_FSH : MANAGED_PNG;
            final List<Path> files;
            try (Stream<Path> list = Files.list(subDir)) {
                files = list.filter(Files::isRegularFile).toList();
            } catch (final IOException e) {
                PhysMod.LOGGER.warn("[PostFX] Could not list {} for prune: {}", subDir, e.toString());
                continue;
            }

            for (final Path file : files) {
                final String name = file.getFileName().toString();
                final Matcher m = pattern.matcher(name);
                if (!m.matches()) {
                    continue; // untouched (e.g. EXAMPLE_TEMPLATE.fsh.txt or user notes)
                }
                final boolean isTemp = name.toLowerCase(Locale.ROOT).contains(ClientPostFxReceiver.MC_TMP_SUFFIX);
                final String id = m.group(1);
                final String key = PostFxAssetCatalog.makeKey(kind, id);
                // W3: always prune orphaned .mctmp* files (active downloads were cancelled on render
                // thread before this worker started); only skip live expectedKeys for final files.
                if (!isTemp && expectedKeys.contains(key)) {
                    continue;
                }
                if (localServer && !isTemp) {
                    continue; // never delete SP host source files
                }
                try {
                    if (Files.deleteIfExists(file)) {
                        pruned++;
                        if (!isTemp) {
                            switch (kind) {
                                case SHADER -> prunedShaders.add(id);
                                case OVERLAY -> prunedOverlays.add(id);
                                case LUT -> prunedLuts.add(id);
                                case SKYBOX -> prunedSkyboxes.add(id);
                            }
                            PhysMod.LOGGER.info("[PostFX] Pruned cached asset {} (removed from server manifest)", key);
                        }
                    }
                } catch (final IOException e) {
                    PhysMod.LOGGER.warn("[PostFX] Could not prune {}: {}", name, e.toString());
                }
            }
        }
        return pruned;
    }

    // ------------------------------------------------------------------
    // Render-Thread Application & Session Pipelining
    // ------------------------------------------------------------------

    private static void applyManifestOnRenderThread(
            final long expectedGen,
            final int totalEntries,
            final Set<String> expectedKeys,
            final List<ReadyAsset> ready,
            final List<MissingAsset> missing,
            final List<String> prunedShaders,
            final List<String> prunedOverlays,
            final List<String> prunedLuts,
            final List<String> prunedSkyboxes,
            final int prunedCount,
            final int invalidCount
    ) {
        if (expectedGen != SESSION_GENERATION.get() || Minecraft.getInstance().getConnection() == null) {
            return;
        }

        // Unregister any previously-installed assets that disappeared from the manifest (works in
        // both multiplayer AND singleplayer).
        final List<String> vanishedKeys = new ArrayList<>();
        for (final Map.Entry<String, InstalledAsset> e : INSTALLED.entrySet()) {
            if (!expectedKeys.contains(e.getKey())) {
                vanishedKeys.add(e.getKey());
            }
        }
        for (final String key : vanishedKeys) {
            final InstalledAsset removed = INSTALLED.remove(key);
            if (removed != null) {
                unregisterAssetOnRenderThread(removed.kind(), removed.id());
            }
        }
        for (final String id : prunedShaders) {
            PostFxRenderer.unregisterCustomShader(id);
        }
        for (final String id : prunedOverlays) {
            PostFxTextures.unloadOverlay(id);
        }
        for (final String id : prunedLuts) {
            PostFxTextures.unloadLut(id);
        }
        for (final String id : prunedSkyboxes) {
            ClientAtmosphereRenderer.unloadSkybox(id);
        }

        // Immediately load up-to-date local files on the render thread.
        for (final ReadyAsset asset : ready) {
            installAssetOnRenderThread(asset.kind(), asset.id(), asset.relativeKey(), asset.sha1(), asset.path());
        }

        // Cancel any previous in-flight transfer session and open a fresh one for missing/changed assets.
        if (currentSession != null) {
            currentSession.cancel();
            currentSession = null;
        }
        ClientPostFxReceiver.cancelAll();

        final SyncSession session = new SyncSession(totalEntries, ready.size(), prunedCount);
        session.failed = invalidCount;
        session.pending = missing.size();
        session.remaining.addAll(missing);
        currentSession = session;

        if (missing.isEmpty()) {
            session.maybeFinish();
            return;
        }

        PhysMod.LOGGER.info("[PostFX] Requesting {} missing/changed PostFX asset(s) over MC connection (<= {} in flight)",
                missing.size(), ClientPostFxReceiver.MAX_IN_FLIGHT);
        pumpSession();
    }

    /** Pipelines pending downloads while active transfers < {@link ClientPostFxReceiver#MAX_IN_FLIGHT}. */
    static void pumpSession() {
        final SyncSession session = currentSession;
        if (session == null || session.cancelled || session.finished) {
            return;
        }
        while (ClientPostFxReceiver.activeCount() < ClientPostFxReceiver.MAX_IN_FLIGHT
                && !session.remaining.isEmpty()) {
            final MissingAsset m = session.remaining.poll();
            if (!ClientPostFxReceiver.request(m.kind(), m.id(), m.relativeKey(), m.sizeBytes(), m.sha1(), session)) {
                session.failure();
            }
        }
    }

    /**
     * Installs a verified asset file on the render thread:
     * <ul>
     *   <li>{@code SHADER}: reads UTF-8 source and calls {@link PostFxRenderer#registerCustomShader(String, String)}.</li>
     *   <li>{@code OVERLAY}: calls {@link PostFxTextures#loadOverlayFromFile(String, Path)}.</li>
     *   <li>{@code LUT}: calls {@link PostFxTextures#loadLut3DFromFile(String, Path)}.</li>
     * </ul>
     */
    static boolean installAssetOnRenderThread(
            final PostFxAssetCatalog.AssetKind kind,
            final String id,
            final String relativeKey,
            final String sha1,
            final Path installedPath
    ) {
        final InstalledAsset prev = INSTALLED.get(relativeKey);
        if (prev != null && prev.sha1().equals(sha1) && isLoadedInGpu(kind, id)) {
            return true; // already active with identical SHA-1 — avoid redundant recompile/reupload
        }

        final boolean ok = switch (kind) {
            case SHADER -> {
                try {
                    final String source = Files.readString(installedPath, StandardCharsets.UTF_8);
                    yield PostFxRenderer.registerCustomShader(id, source);
                } catch (final IOException e) {
                    PhysMod.LOGGER.warn("[PostFX] Failed to read shader {} from {}: {}", id, installedPath, e.toString());
                    yield false;
                }
            }
            case OVERLAY -> PostFxTextures.loadOverlayFromFile(id, installedPath);
            case LUT -> PostFxTextures.loadLut3DFromFile(id, installedPath);
            case SKYBOX -> ClientAtmosphereRenderer.loadSkyboxFromFile(id, installedPath);
        };

        if (ok) {
            INSTALLED.put(relativeKey, new InstalledAsset(kind, id, sha1));
            PhysMod.LOGGER.debug("[PostFX] Installed {} '{}' into renderer", kind.folderName(), id);
        } else {
            INSTALLED.remove(relativeKey);
        }
        return ok;
    }

    private static boolean isLoadedInGpu(final PostFxAssetCatalog.AssetKind kind, final String id) {
        return switch (kind) {
            case SHADER -> PostFxRenderer.hasCustomShader(id);
            case OVERLAY -> PostFxTextures.hasOverlayTexture(id);
            case LUT -> PostFxTextures.getLut(id) != null;
            case SKYBOX -> true;
        };
    }

    private static void unregisterAssetOnRenderThread(final PostFxAssetCatalog.AssetKind kind, final String id) {
        switch (kind) {
            case SHADER -> PostFxRenderer.unregisterCustomShader(id);
            case OVERLAY -> PostFxTextures.unloadOverlay(id);
            case LUT -> PostFxTextures.unloadLut(id);
            case SKYBOX -> ClientAtmosphereRenderer.unloadSkybox(id);
        }
    }

    // ------------------------------------------------------------------
    // Background Verify & Atomic Install for Received Chunks
    // ------------------------------------------------------------------

    static void submitInstall(final ClientPostFxReceiver.Transfer transfer) {
        final long gen = SESSION_GENERATION.get();
        IO_EXECUTOR.execute(() -> {
            // B3: reject stale/cancelled transfers BEFORE touching dest so a logout or newer
            // manifest can never have pruned/updated files overwritten by an old download.
            if (gen != SESSION_GENERATION.get() || transfer.session.cancelled) {
                try {
                    Files.deleteIfExists(transfer.tmp);
                } catch (final IOException ignored) {
                    // best effort
                }
                return;
            }
            final Path dest = cacheDir()
                    .resolve(transfer.kind.folderName())
                    .resolve(transfer.id + transfer.kind.extension());
            boolean ok = false;
            try {
                final long actualSize = Files.size(transfer.tmp);
                if (actualSize != transfer.size) {
                    throw new IOException("Size mismatch: " + actualSize + " != " + transfer.size);
                }
                final String actualSha1 = SoundLibrary.sha1OfFile(transfer.tmp);
                if (!transfer.sha1.equals(actualSha1)) {
                    throw new IOException("SHA-1 mismatch: expected " + transfer.sha1 + " got " + actualSha1);
                }
                if (gen != SESSION_GENERATION.get() || transfer.session.cancelled) {
                    Files.deleteIfExists(transfer.tmp);
                    return;
                }
                Files.createDirectories(dest.getParent());
                try {
                    Files.move(transfer.tmp, dest,
                            StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (final AtomicMoveNotSupportedException e) {
                    Files.move(transfer.tmp, dest, StandardCopyOption.REPLACE_EXISTING);
                }
                ok = true;
            } catch (final Throwable t) {
                PhysMod.LOGGER.warn("[PostFX] Transfer verify/install failed for {}: {}",
                        transfer.relativeKey, t.toString());
                try {
                    Files.deleteIfExists(transfer.tmp);
                } catch (final IOException ignored) {
                    // best effort
                }
            }
            final boolean okF = ok;
            Minecraft.getInstance().execute(() -> {
                if (gen != SESSION_GENERATION.get() || transfer.session.cancelled) {
                    return;
                }
                ClientPostFxReceiver.finishInstall(transfer, okF, dest);
            });
        });
    }

    static final class SyncSession {
        final int totalEntries;
        final int upToDate;
        final int pruned;
        final ArrayDeque<MissingAsset> remaining = new ArrayDeque<>();
        int pending;
        int downloaded;
        int failed;
        volatile boolean cancelled;
        boolean finished;

        SyncSession(final int totalEntries, final int upToDate, final int pruned) {
            this.totalEntries = totalEntries;
            this.upToDate = upToDate;
            this.pruned = pruned;
        }

        void success() {
            this.downloaded++;
            this.pending--;
            maybeFinish();
        }

        void failure() {
            this.failed++;
            this.pending--;
            maybeFinish();
        }

        void cancel() {
            this.cancelled = true;
        }

        void maybeFinish() {
            if (this.cancelled || this.finished || this.pending > 0) {
                return;
            }
            this.finished = true;
            PhysMod.LOGGER.info(
                    "[PostFX] Asset sync complete: {} up to date, {} downloaded, {} failed, {} pruned ({} entries)",
                    this.upToDate, this.downloaded, this.failed, this.pruned, this.totalEntries);
        }
    }
}
