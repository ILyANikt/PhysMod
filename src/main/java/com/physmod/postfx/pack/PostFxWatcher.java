package com.physmod.postfx.pack;

import com.physmod.PhysMod;

import java.io.IOException;
import java.nio.file.ClosedWatchServiceException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Daemon {@link WatchService} watcher for {@code frontmine/postfx/{shaders,overlays,luts}} with a
 * 500 ms debounce timer. Filters strictly for {@code .fsh} (under {@code shaders/}) and
 * {@code .png} (under {@code overlays/} &amp; {@code luts/}), plus {@code OVERFLOW}, coalescing
 * rapid editor saves into a single rescan callback.
 *
 * <p>Dedicated-server safe. Call {@link #close()} on server stop to cleanly terminate the watch
 * service, watcher thread, and debounce executor.
 */
public final class PostFxWatcher implements AutoCloseable {

    public static final long DEBOUNCE_MS = 500L;

    private final Object debounceLock = new Object();
    private WatchService watchService;
    private Thread watcherThread;
    private ScheduledExecutorService debounceExecutor;
    private ScheduledFuture<?> pendingDebounce;
    private volatile boolean running;

    /**
     * Registers {@code rootDir/{shaders,overlays,luts}} and starts the daemon watcher thread.
     * Idempotent; failures degrade cleanly with a warning (manual {@code /fm fx reload} still works).
     */
    public synchronized void start(final Path rootDir, final Runnable onDebouncedChange) {
        if (this.running) {
            return;
        }
        try {
            PostFxAssetCatalog.ensureDirectories(rootDir);
            final WatchService service = FileSystems.getDefault().newWatchService();
            this.watchService = service;
            final Map<WatchKey, PostFxAssetCatalog.AssetKind> keyKinds = new HashMap<>();
            for (final PostFxAssetCatalog.AssetKind kind : PostFxAssetCatalog.AssetKind.values()) {
                final Path subDir = rootDir.resolve(kind.folderName());
                Files.createDirectories(subDir);
                final WatchKey key = subDir.register(service,
                        StandardWatchEventKinds.ENTRY_CREATE,
                        StandardWatchEventKinds.ENTRY_MODIFY,
                        StandardWatchEventKinds.ENTRY_DELETE);
                keyKinds.put(key, kind);
            }
            final ScheduledExecutorService debouncer = Executors.newSingleThreadScheduledExecutor(r -> {
                final Thread t = new Thread(r, "frontmine-postfx-debounce");
                t.setDaemon(true);
                return t;
            });
            this.debounceExecutor = debouncer;
            this.running = true;
            this.watcherThread = new Thread(
                    () -> runLoop(rootDir, service, keyKinds, debouncer, onDebouncedChange),
                    "frontmine-postfx-watcher");
            this.watcherThread.setDaemon(true);
            this.watcherThread.start();
            PhysMod.LOGGER.info("[PostFX] Asset watcher active on {} (shaders/overlays/luts, {} ms debounce)",
                    rootDir, DEBOUNCE_MS);
        } catch (final IOException | RuntimeException e) {
            this.running = false;
            closeResources();
            PhysMod.LOGGER.warn("[PostFX] Could not start asset watcher on {}: {} — use /fm fx reload manually.",
                    rootDir, e.toString());
        }
    }

    public boolean isRunning() {
        return this.running;
    }

    /** Stops the watcher and releases all OS/thread resources. Idempotent. */
    @Override
    public synchronized void close() {
        this.running = false;
        final Thread t = this.watcherThread;
        this.watcherThread = null;
        closeResources();
        if (t != null) {
            t.interrupt();
        }
    }

    private void runLoop(
            final Path rootDir,
            final WatchService service,
            final Map<WatchKey, PostFxAssetCatalog.AssetKind> keyKinds,
            final ScheduledExecutorService debouncer,
            final Runnable onDebouncedChange
    ) {
        try {
            while (this.running) {
                final WatchKey key;
                try {
                    key = service.take();
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (final ClosedWatchServiceException e) {
                    return;
                }

                final PostFxAssetCatalog.AssetKind kind = keyKinds.get(key);
                boolean relevant = false;
                for (final WatchEvent<?> event : key.pollEvents()) {
                    if (event.kind() == StandardWatchEventKinds.OVERFLOW) {
                        relevant = true;
                        continue;
                    }
                    if (event.context() instanceof Path name) {
                        final String lower = name.getFileName().toString().toLowerCase(Locale.ROOT);
                        if (kind != null) {
                            if (lower.endsWith(kind.extension())) {
                                relevant = true;
                            }
                        } else if (lower.endsWith(".fsh") || lower.endsWith(".png")) {
                            relevant = true;
                        }
                    }
                }

                if (!key.reset()) {
                    keyKinds.remove(key);
                    PhysMod.LOGGER.warn("[PostFX] Watch key invalidated under {} ({} subdirs still watched)",
                            rootDir, keyKinds.size());
                    if (keyKinds.isEmpty()) {
                        return;
                    }
                }

                if (relevant && this.running) {
                    scheduleDebounced(debouncer, onDebouncedChange);
                }
            }
        } finally {
            synchronized (this) {
                if (this.watcherThread == Thread.currentThread()) {
                    this.running = false;
                    this.watcherThread = null;
                }
            }
            try {
                service.close();
            } catch (final IOException ignored) {
                // best effort
            }
        }
    }

    private void scheduleDebounced(final ScheduledExecutorService debouncer, final Runnable callback) {
        synchronized (this.debounceLock) {
            if (!this.running || debouncer.isShutdown()) {
                return;
            }
            if (this.pendingDebounce != null) {
                this.pendingDebounce.cancel(false);
            }
            try {
                this.pendingDebounce = debouncer.schedule(() -> {
                    if (!this.running) {
                        return;
                    }
                    try {
                        callback.run();
                    } catch (final Throwable t) {
                        PhysMod.LOGGER.warn("[PostFX] Watcher rebuild callback failed: {}", t.toString());
                    }
                }, DEBOUNCE_MS, TimeUnit.MILLISECONDS);
            } catch (final RuntimeException ignored) {
                // debouncer shut down concurrently during close()
            }
        }
    }

    private void closeResources() {
        synchronized (this.debounceLock) {
            if (this.pendingDebounce != null) {
                this.pendingDebounce.cancel(false);
                this.pendingDebounce = null;
            }
            if (this.debounceExecutor != null) {
                this.debounceExecutor.shutdownNow();
                this.debounceExecutor = null;
            }
        }
        final WatchService service = this.watchService;
        this.watchService = null;
        if (service != null) {
            try {
                service.close();
            } catch (final IOException ignored) {
                // best effort
            }
        }
    }
}
