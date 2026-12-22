package com.physmod.ambient.pack;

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
import java.util.Locale;

/**
 * File-system watcher for the ambient sound library directory (the auto-delivery key requirement:
 * dropping a new audio file into {@code frontmine/audio/} rescans the library and pushes an updated
 * manifest to every online player without any admin command).
 *
 * <p>A single daemon thread blocks on {@link WatchService#take()}. ENTRY_CREATE/MODIFY/DELETE events
 * for {@code *.ogg} / {@code *.wav} / {@code *.mp3} / {@code *.flac} / {@code *.json} (metadata sidecar)
 * entries — and OVERFLOW (lost events) — trigger
 * {@link AudioDeliveryManager#requestRebuild()}, which is server-thread-safe and debounced through
 * {@code [ambient] debounceTicks}: a burst of events (e.g. a large file being copied) coalesces into
 * one rescan once writes settle. The manifest broadcast is fingerprint-gated, so unrelated or
 * unchanged content never re-syncs players.
 *
 * <p>Lifecycle is owned by {@link AudioDeliveryManager}: {@link #start(Path)} on ServerStartedEvent
 * (after the library directories exist), {@link #stop()} on ServerStoppedEvent/ServerAboutToStartEvent.
 * {@code stop()} closes the watch service (unblocking {@code take()} with
 * {@link ClosedWatchServiceException}) and interrupts the daemon thread, so nothing leaks across
 * world switches (singleplayer/LAN). If the watched directory is deleted mid-session the watch key
 * becomes invalid: the watcher logs a warning and exits cleanly (command-driven scan/reload still
 * works; the watcher resumes on the next server start).
 */
public final class LibraryWatcher {

    private WatchService watchService;
    private Thread thread;
    private volatile boolean running;

    /**
     * Registers the directory and starts the daemon watcher thread. Idempotent; failures degrade to
     * a warning (delivery stays available through {@code /fm sound scan/reload}).
     */
    public synchronized void start(final Path directory) {
        if (running) {
            return;
        }
        try {
            Files.createDirectories(directory);
            final WatchService service = FileSystems.getDefault().newWatchService();
            directory.register(service,
                    StandardWatchEventKinds.ENTRY_CREATE,
                    StandardWatchEventKinds.ENTRY_MODIFY,
                    StandardWatchEventKinds.ENTRY_DELETE);
            watchService = service;
            running = true;
            // The loop owns this exact service instance: stop() may null/close the field concurrently,
            // and a later start() must never be affected by this thread's cleanup.
            thread = new Thread(() -> run(directory, service), "frontmine-ambient-watcher");
            thread.setDaemon(true);
            thread.start();
            PhysMod.LOGGER.info("[Ambient] Library watcher active on {} (auto-rebuild on file change)", directory);
        } catch (IOException | RuntimeException e) {
            running = false;
            closeService();
            PhysMod.LOGGER.warn("[Ambient] Could not start library watcher on {}: {} — auto-rebuild disabled, use /fm sound scan.",
                    directory, e.toString());
        }
    }

    /** Closes the watch service and interrupts the daemon thread. Idempotent, server-thread safe. */
    public synchronized void stop() {
        running = false;
        final Thread t = thread;
        thread = null;
        closeService();
        if (t != null) {
            t.interrupt();
        }
    }

    public boolean isRunning() {
        return running;
    }

    private void run(final Path directory, final WatchService service) {
        try {
            while (running) {
                final WatchKey key;
                try {
                    key = service.take();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (ClosedWatchServiceException e) {
                    return; // stop() closed the service
                }
                boolean rebuild = false;
                for (final WatchEvent<?> event : key.pollEvents()) {
                    if (event.kind() == StandardWatchEventKinds.OVERFLOW) {
                        rebuild = true; // events were lost: force a full rescan
                        continue;
                    }
                    if (event.context() instanceof Path name) {
                        final String fileName = name.toString().toLowerCase(Locale.ROOT);
                        // Only library-relevant entries: OGG/WAV/MP3/FLAC audio + JSON metadata sidecars.
                        // Anything else (temp files, subdirectories) cannot change the catalog.
                        if (fileName.endsWith(".ogg") || fileName.endsWith(".wav")
                                || fileName.endsWith(".mp3") || fileName.endsWith(".flac")
                                || fileName.endsWith(".json")) {
                            rebuild = true;
                        }
                    }
                }
                if (!key.reset()) {
                    PhysMod.LOGGER.warn("[Ambient] Library watch key no longer valid ({} deleted?) — watcher stopping; use /fm sound scan.",
                            directory);
                    return;
                }
                if (rebuild) {
                    AudioDeliveryManager.requestRebuild();
                }
            }
        } finally {
            synchronized (this) {
                // Only clear state if this thread is still the active watcher (a concurrent
                // stop()/start() cycle may already have replaced it).
                if (thread == Thread.currentThread()) {
                    running = false;
                    thread = null;
                }
            }
            try {
                service.close(); // idempotent; stop() may have closed it already
            } catch (IOException ignored) {
                // best effort: the daemon thread is exiting regardless
            }
        }
    }

    private void closeService() {
        final WatchService service = watchService;
        watchService = null;
        if (service != null) {
            try {
                service.close();
            } catch (IOException ignored) {
                // best effort: the daemon thread exits on close/interrupt regardless
            }
        }
    }
}