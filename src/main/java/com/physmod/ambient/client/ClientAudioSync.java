package com.physmod.ambient.client;

import com.physmod.PhysMod;
import com.physmod.ambient.network.S2CManifestSyncPacket;
import com.physmod.ambient.pack.SoundLibrary;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraftforge.fml.loading.FMLPaths;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Client-side manifest sync — the resource-pack-free delivery channel. On login (and on every
 * server library change / {@code /fm sound reload}) the server sends {@link S2CManifestSyncPacket}
 * (id/ext/size/sha1 per original + an OPTIONAL HTTP {@code /files} base URL). This class compares the
 * manifest against the LOCAL library folder {@code frontmine/audio/} in the game dir — the SAME
 * folder AutoModpack mirrors into — and fetches missing/stale originals.
 *
 * <p><b>Round 6 delivery order:</b> the PRIMARY channel is the existing MC connection —
 * missing/stale files are PIPELINED via {@link ClientFileReceiver} (B1 audit fix: at most
 * {@link ClientFileReceiver#MAX_IN_FLIGHT} transfers in flight, {@link #pumpSession()} refills as
 * transfers resolve; C2S FileRequest → throttled S2C FileChunk stream, size+SHA-1 verify, atomic
 * move). This works through NAT/Docker/any forwarded MC port; the round-5 HTTP-only fetch timed out
 * for internet players because the auto-detected URL base was an internal container IP. HTTP is a
 * FALLBACK, used per-file only when the MC transfer exhausted its retries AND the manifest carried
 * an explicit {@code urlBase} (server {@code [ambient] publicHost}/{@code publicUrl} configured).
 * With an EMPTY urlBase the client never attempts HTTP (no timeout spam). AutoModpack-delivered
 * files are simply up to date at comparison time — nothing is requested for them.
 *
 * <p>All comparison/hashing runs on a single background daemon thread (never the client main
 * thread); a newer manifest arriving mid-sync replaces the pending job. Transfer assembly, timeouts
 * and session accounting live on the client main thread ({@link ClientFileReceiver}); the shared
 * {@link #IO_EXECUTOR} runs the heavy verify+move and HTTP fallback IO. After the comparison, local
 * files that vanished from the manifest are pruned (S1) so a renamed/removed track never lingers on
 * disk; partial downloads ({@code .tmp}/{@code .part}/{@code .mctmp<N>}/{@code .fbtmp}) are always
 * cleaned up, even on failure.
 *
 * <p>Client-only: reached exclusively through {@code DistExecutor} from the packet handler.
 */
public final class ClientAudioSync {

    /** The local audio library folder in the game dir (server working dir counterpart). */
    private static final String AUDIO_DIR_REL = "frontmine/audio";
    /** Hard cap on a single downloaded original (defense-in-depth; == SoundLibrary.MAX_FILE_BYTES). */
    private static final long MAX_DOWNLOAD_BYTES = 1024L * 1024L * 1024L;
    private static final int CONNECT_TIMEOUT_MS = 10_000;
    private static final int READ_TIMEOUT_MS = 30_000;
    private static final Pattern TRACK_ID = Pattern.compile("[a-z0-9_.-]+");
    private static final Pattern SHA1_HEX = Pattern.compile("[0-9a-f]{40}");
    private static final Set<String> EXTENSIONS = Set.of("ogg", "wav", "mp3", "flac");
    /**
     * S1 prune scope: a managed library file {@code <id>.<ext>} (group 1), optionally carrying a
     * download temp suffix ({@code .tmp} legacy HTTP sync, {@code .part} play-time fallback fetch,
     * {@code .mctmp<N>} MC-channel assembly — unique per-transfer counter, plain {@code .mctmp}
     * kept for pre-fix leftovers — {@code .fbtmp} HTTP fallback). Only names in the
     * server-sanitized alphabet are ever touched by the prune.
     */
    private static final Pattern MANAGED_FILE =
            Pattern.compile("([a-z0-9_.-]+\\.(?:ogg|wav|mp3|flac))(?:\\.(?:tmp|part|mctmp\\d*|fbtmp))?");

    /** Shared background IO: MC-transfer verify+move and HTTP fallback downloads (daemon). */
    private static final ExecutorService IO_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        final Thread thread = new Thread(r, "frontmine-audio-io");
        thread.setDaemon(true);
        return thread;
    });

    private static final Object LOCK = new Object();
    private static S2CManifestSyncPacket pending;
    private static boolean workerActive;
    /**
     * B1 (audit): the CURRENT manifest-sync session whose pending files are pipelined by
     * {@link #pumpSession()}. Client main thread only; replaced by a newer manifest, cancelled
     * on logout. Play-time transfer resolutions also pump it (they free in-flight slots too).
     */
    private static SyncSession currentSession;

    private ClientAudioSync() {
    }

    /** The local audio library directory ({@code <gameDir>/frontmine/audio}). */
    public static Path audioDir() {
        return FMLPaths.GAMEDIR.get().resolve(AUDIO_DIR_REL);
    }

    /** Handles {@link S2CManifestSyncPacket} (client main thread): queue + wake the sync worker. */
    public static void onManifest(final S2CManifestSyncPacket packet) {
        synchronized (LOCK) {
            pending = packet; // newest manifest wins over a not-yet-started older one
            if (!workerActive) {
                workerActive = true;
                final Thread thread = new Thread(ClientAudioSync::runWorker, "frontmine-audio-sync");
                thread.setDaemon(true);
                thread.start();
            }
        }
    }

    /** Logout: drop any queued manifest (in-flight downloads finish harmlessly into the folder). */
    public static void cancelPending() {
        synchronized (LOCK) {
            pending = null;
        }
    }

    private static void runWorker() {
        while (true) {
            final S2CManifestSyncPacket job;
            synchronized (LOCK) {
                job = pending;
                pending = null;
                if (job == null) {
                    workerActive = false;
                    return;
                }
            }
            try {
                process(job);
            } catch (Throwable t) {
                PhysMod.LOGGER.error("[Ambient] Manifest sync failed: {}", t.toString());
            }
        }
    }

    /** One missing/stale manifest entry queued for MC-channel delivery. */
    private record Missing(String id, String ext, long size, String sha1) {
    }

    private static void process(final S2CManifestSyncPacket manifest) {
        final Path dir = audioDir();
        String urlBase = manifest.urlBase() == null ? "" : manifest.urlBase().trim();
        if (!urlBase.isEmpty()) {
            if (!urlBase.startsWith("http://") && !urlBase.startsWith("https://")) {
                PhysMod.LOGGER.warn("[Ambient] Manifest URL base has unsupported protocol — ignoring: {}", urlBase);
                urlBase = "";
            } else if (!urlBase.endsWith("/")) {
                urlBase = urlBase + "/";
            }
        }
        int upToDate = 0;
        int invalid = 0;
        final List<Missing> missing = new ArrayList<>();
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            PhysMod.LOGGER.error("[Ambient] Could not create local audio dir {}: {}", dir, e.toString());
            return;
        }
        // S1: every VALID manifest entry is expected locally — even one whose transfer fails below
        // (a failed fetch must not make the prune delete an existing copy of a live track).
        final Set<String> expected = new HashSet<>();
        for (final S2CManifestSyncPacket.Entry entry : manifest.entries()) {
            final String id = entry.id();
            final String ext = entry.ext() == null ? "" : entry.ext().toLowerCase(Locale.ROOT);
            final long size = entry.sizeBytes();
            final String sha1 = entry.sha1() == null ? "" : entry.sha1();
            // Defense-in-depth: id/ext become file names — only the server-sanitized alphabet.
            if (id == null || id.isEmpty() || id.length() > 64 || !TRACK_ID.matcher(id).matches()
                    || !EXTENSIONS.contains(ext) || size <= 0 || size > MAX_DOWNLOAD_BYTES
                    || (!sha1.isEmpty() && !SHA1_HEX.matcher(sha1).matches())) {
                PhysMod.LOGGER.warn("[Ambient] Manifest entry rejected (invalid id/ext/size/sha1): {}.{}", id, ext);
                invalid++;
                continue;
            }
            expected.add(id + "." + ext);
            final Path file = dir.resolve(id + "." + ext);
            try {
                if (isCurrent(file, size, sha1)) {
                    upToDate++;
                } else {
                    missing.add(new Missing(id, ext, size, sha1));
                }
            } catch (IOException e) {
                PhysMod.LOGGER.warn("[Ambient] Could not check local {}: {} — requesting a fresh copy",
                        id + "." + ext, e.toString());
                missing.add(new Missing(id, ext, size, sha1));
            }
        }
        final int pruned = prune(dir, expected);
        // Hop onto the client main thread: supersede in-flight transfers, open the sync session and
        // PIPELINE the missing/stale files OVER THE MC CONNECTION (primary channel, ≤8 in flight,
        // refilled as transfers resolve — B1). HTTP is only a per-file fallback after MC retries
        // are exhausted AND urlBase is non-empty.
        final int upToDateF = upToDate;
        final int invalidF = invalid;
        final int prunedF = pruned;
        final String urlBaseF = urlBase;
        Minecraft.getInstance().execute(() ->
                startSession(manifest.entries().size(), upToDateF, invalidF, prunedF, missing, urlBaseF));
    }

    /** Opens a sync session and pipelines the missing files (client main thread). */
    private static void startSession(final int totalEntries, final int upToDate, final int invalid,
                                     final int pruned, final List<Missing> missing, final String urlBase) {
        if (Minecraft.getInstance().getConnection() == null) {
            return; // logged out while the worker was comparing — nothing to deliver
        }
        ClientFileReceiver.cancelAll(); // a newer manifest supersedes any in-flight transfer session
        final SyncSession session = new SyncSession(totalEntries, upToDate, pruned, urlBase);
        session.failed = invalid; // rejected entries count as failed in the summary
        session.pending = missing.size();
        session.remaining.addAll(missing);
        currentSession = session;
        if (missing.isEmpty()) {
            session.maybeFinish();
            return;
        }
        PhysMod.LOGGER.info("[Ambient] Pipelining {} missing/stale audio file(s) over the MC connection "
                        + "(≤{} in flight){}", missing.size(), ClientFileReceiver.MAX_IN_FLIGHT,
                urlBase.isEmpty() ? "" : " (HTTP fallback available: " + urlBase + ")");
        pumpSession();
    }

    /**
     * B1 (audit) pipeline pump: requests pending session files while fewer than
     * {@link ClientFileReceiver#MAX_IN_FLIGHT} transfers are in flight. Called on session start and
     * whenever a transfer RESOLVES (install / give-up / disconnect drop — including play-time
     * transfers, which share the in-flight budget). Large libraries refill continuously instead of
     * bursting N requests that the server queue cap would drop. Client main thread only.
     */
    static void pumpSession() {
        final SyncSession session = currentSession;
        if (session == null || session.cancelled || session.finished) {
            return;
        }
        while (ClientFileReceiver.activeCount() < ClientFileReceiver.MAX_IN_FLIGHT
                && !session.remaining.isEmpty()) {
            final Missing m = session.remaining.poll();
            if (!ClientFileReceiver.request(m.id(), m.ext(), m.size(), m.sha1(), session.urlBase, session)) {
                // invalid/duplicate/disconnected — resolve so the session cannot hang; the loop
                // keeps draining (request() never returns false for the cap here: checked above).
                session.failure();
            }
        }
    }

    /**
     * Accounting of one manifest-sync run. ALL mutations happen on the client main thread (transfer
     * completions, timeouts, fallback hops); the worker only supplies the initial comparison counts.
     * A superseding manifest or logout {@link #cancel()}s the session — no summary/chat is emitted.
     */
    static final class SyncSession {
        final int totalEntries;
        final int upToDate;
        final int pruned;
        final String urlBase;
        /** B1: not-yet-requested files — pipelined by {@link #pumpSession()} as slots free. */
        final ArrayDeque<Missing> remaining = new ArrayDeque<>();
        int pending;
        int downloaded;
        int failed;
        boolean cancelled;
        boolean finished;

        SyncSession(final int totalEntries, final int upToDate, final int pruned, final String urlBase) {
            this.totalEntries = totalEntries;
            this.upToDate = upToDate;
            this.pruned = pruned;
            this.urlBase = urlBase;
        }

        void success() {
            downloaded++;
            pending--;
            maybeFinish();
        }

        void failure() {
            failed++;
            pending--;
            maybeFinish();
        }

        void cancel() {
            cancelled = true;
        }

        void maybeFinish() {
            if (cancelled || finished || pending > 0) {
                return;
            }
            finished = true;
            PhysMod.LOGGER.info("[Ambient] Audio manifest sync: {} up to date, {} downloaded (MC channel), "
                            + "{} failed, {} pruned ({} entries)",
                    upToDate, downloaded, failed, pruned, totalEntries);
            if (downloaded == 0 && failed == 0) {
                return; // nothing transferred — no chat noise (library already current)
            }
            final LocalPlayer player = Minecraft.getInstance().player;
            if (player == null) {
                return;
            }
            if (failed > 0) {
                player.displayClientMessage(Component.translatableWithFallback(
                        "message.frontmine.ambient.sync.failed",
                        "FrontMine: audio library synced, but %s file(s) could not be downloaded. "
                                + "Check the server connection / AutoModpack sync; details in the log.", failed), false);
            } else {
                player.displayClientMessage(Component.translatableWithFallback(
                        "message.frontmine.ambient.sync.done",
                        "FrontMine: audio library synced — %s file(s) downloaded.", downloaded), true);
            }
        }
    }

    // ------------------------------------------------------------------
    // Background IO (verify+move of MC assemblies, HTTP fallback)
    // ------------------------------------------------------------------

    /** Runs a task on the shared background IO executor (never the client main thread). */
    static void submitIo(final Runnable task) {
        IO_EXECUTOR.execute(task);
    }

    /**
     * Verifies a fully-received MC assembly (size + SHA-1) and atomically moves it into the library
     * folder; the result hops back to the main thread ({@link ClientFileReceiver#finishInstall}).
     */
    static void submitInstall(final ClientFileReceiver.Transfer t) {
        submitIo(() -> {
            boolean ok = false;
            try {
                if (Files.size(t.tmp) != t.size) {
                    throw new IOException("MC transfer size mismatch: " + Files.size(t.tmp) + "/" + t.size);
                }
                if (!t.sha1.isEmpty() && !t.sha1.equals(SoundLibrary.sha1OfFile(t.tmp))) {
                    throw new IOException("SHA-1 mismatch after MC transfer");
                }
                final Path file = ClientAudioSync.audioDir().resolve(t.fileName());
                try {
                    Files.move(t.tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                    Files.move(t.tmp, file, StandardCopyOption.REPLACE_EXISTING);
                }
                ok = true;
            } catch (Throwable e) {
                PhysMod.LOGGER.warn("[Ambient] MC transfer install failed for {}: {}", t.fileName(), e.toString());
                try {
                    Files.deleteIfExists(t.tmp);
                } catch (IOException ignored) {
                    // best effort
                }
            }
            final boolean okF = ok;
            Minecraft.getInstance().execute(() -> ClientFileReceiver.finishInstall(t, okF));
        });
    }

    /**
     * HTTP FALLBACK for one file whose MC transfer exhausted its retries (only called when the
     * manifest carried an explicit urlBase — configured publicHost/publicUrl). Downloads into
     * {@code .fbtmp} (distinct from the play-time {@code .part} so concurrent fetches never collide),
     * verifies size+SHA-1, atomic move; the session result hops back to the main thread.
     */
    static void submitHttpFallback(final ClientFileReceiver.Transfer t) {
        submitIo(() -> {
            final Path dir = audioDir();
            final Path file = dir.resolve(t.fileName());
            final Path tmp = dir.resolve(t.fileName() + ".fbtmp");
            boolean ok = false;
            try {
                Files.createDirectories(dir);
                download(t.urlBase + t.fileName(), tmp, t.size);
                if (!t.sha1.isEmpty() && !t.sha1.equals(SoundLibrary.sha1OfFile(tmp))) {
                    throw new IOException("SHA-1 mismatch after HTTP fallback download");
                }
                try {
                    Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
                }
                ok = true;
                PhysMod.LOGGER.info("[Ambient] HTTP fallback installed {} (MC transfer had failed)", t.fileName());
            } catch (Throwable e) {
                PhysMod.LOGGER.warn("[Ambient] HTTP fallback failed for {}: {}", t.fileName(), e.toString());
            } finally {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignored) {
                    // best effort
                }
            }
            final boolean okF = ok;
            Minecraft.getInstance().execute(() -> {
                if (t.session != null) {
                    if (okF) {
                        t.session.success();
                    } else {
                        t.session.failure();
                    }
                }
            });
        });
    }

    /**
     * S1: deletes local library files that disappeared from the manifest (track removed/renamed on
     * the server), including orphaned download leftovers of such tracks. Only managed names
     * ({@link #MANAGED_FILE}) are touched — unrelated files in the folder are left alone, and temps
     * of CURRENT tracks are kept (a transfer/fetch may be writing one). Runs on the sync worker
     * thread. Returns the number of deleted files.
     */
    private static int prune(final Path dir, final Set<String> expected) {
        final List<Path> files;
        try (Stream<Path> list = Files.list(dir)) {
            files = list.filter(Files::isRegularFile).toList();
        } catch (IOException e) {
            PhysMod.LOGGER.warn("[Ambient] Could not list local audio dir for prune: {}", e.toString());
            return 0;
        }
        int pruned = 0;
        for (final Path p : files) {
            final String name = p.getFileName().toString();
            final Matcher m = MANAGED_FILE.matcher(name);
            if (!m.matches() || expected.contains(m.group(1))) {
                continue;
            }
            try {
                if (Files.deleteIfExists(p)) {
                    pruned++;
                    PhysMod.LOGGER.info("[Ambient] Pruned local audio file {} (no longer in the server manifest)", name);
                }
            } catch (IOException e) {
                PhysMod.LOGGER.warn("[Ambient] Could not prune {}: {}", name, e.toString());
            }
        }
        return pruned;
    }

    /** Whether the local file exists with the manifest's size and (when known) content SHA-1. */
    private static boolean isCurrent(final Path file, final long size, final String sha1) throws IOException {
        if (!Files.isRegularFile(file) || Files.size(file) != size) {
            return false;
        }
        return sha1.isEmpty() || sha1.equals(SoundLibrary.sha1OfFile(file));
    }

    /**
     * Downloads exactly {@code expectedBytes} from {@code url} into {@code dest} (blocking,
     * background thread). FALLBACK channel only — shared with {@link ClientSoundEngine}'s play-time
     * fallback fetch and {@link #submitHttpFallback}. Never called with an empty/absent URL base.
     */
    static void download(final String url, final Path dest, final long expectedBytes) throws IOException {
        final URL target = URI.create(url).toURL();
        final String protocol = target.getProtocol();
        if (!"http".equals(protocol) && !"https".equals(protocol)) {
            throw new IOException("Unsupported ambient file URL protocol: " + protocol);
        }
        final HttpURLConnection conn = (HttpURLConnection) target.openConnection();
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);
        conn.setInstanceFollowRedirects(true);
        conn.setRequestMethod("GET");
        try {
            final int code = conn.getResponseCode();
            if (code != 200) {
                throw new IOException("Ambient file download HTTP " + code + " for " + url);
            }
            try (InputStream in = conn.getInputStream();
                 OutputStream out = Files.newOutputStream(dest)) {
                final byte[] buf = new byte[16384];
                long remaining = expectedBytes;
                while (remaining > 0) {
                    final int r = in.read(buf, 0, (int) Math.min(buf.length, remaining));
                    if (r < 0) {
                        break;
                    }
                    out.write(buf, 0, r);
                    remaining -= r;
                }
                if (remaining > 0) {
                    throw new IOException("Truncated ambient download: " + (expectedBytes - remaining)
                            + "/" + expectedBytes + " bytes");
                }
            }
        } finally {
            conn.disconnect();
        }
    }
}