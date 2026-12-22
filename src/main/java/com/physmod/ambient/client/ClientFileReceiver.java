package com.physmod.ambient.client;

import com.physmod.PhysMod;
import com.physmod.ambient.network.AmbientNetwork;
import com.physmod.ambient.network.C2SFileRequestPacket;
import com.physmod.ambient.network.S2CFileChunkPacket;
import com.physmod.ambient.pack.SoundLibrary;
import com.physmod.ambient.pack.SoundTrack;
import net.minecraft.client.Minecraft;
import org.jetbrains.annotations.Nullable;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Client-side assembly of ambient audio originals streamed OVER THE MC CONNECTION (round 6 primary
 * delivery channel — works through NAT/Docker/any forwarded MC port; the round-5 HTTP fetch timed
 * out for internet players because the auto-detected URL base was an internal container IP).
 *
 * <p>Flow: {@link ClientAudioSync} compares the manifest with the local {@code frontmine/audio/}
 * folder and PIPELINES the missing/stale files (B1 audit fix): at most {@value #MAX_IN_FLIGHT}
 * transfers are in flight (matching the server queue cap); {@link ClientAudioSync#pumpSession()}
 * requests the next pending file whenever a slot frees (install / give-up), so libraries larger
 * than the cap keep refilling instead of dropping the burst. C2S {@link C2SFileRequestPacket} →
 * the server streams S2C {@link S2CFileChunkPacket}s (≤16 KiB, 8 chunks/tick/player, in TCP
 * order). Chunks are appended to a UNIQUE per-transfer temp {@code <id>.<ext>.mctmp<N>} (S1 audit
 * fix — a superseded transfer's background install can never race a newer transfer on the same
 * path); after the last chunk the file is size+SHA-1-verified and atomically moved into place
 * (verification runs on the shared background IO executor, never on the main thread).
 *
 * <p><b>Loss recovery:</b> a transfer that receives no chunk for {@value #TIMEOUT_TICKS} client
 * ticks (5 s) is RE-REQUESTED INDIVIDUALLY (the server restarts that id from chunk 0 — no more
 * synchronized retry bursts), up to {@value #MAX_RETRIES} times; a sequence mismatch (overlapping
 * server restart) resets the assembly without consuming a retry. After the retries are exhausted
 * the file falls back to HTTP when the manifest carried an explicit {@code urlBase} (configured
 * publicHost/publicUrl) — otherwise it is reported as failed. {@link ClientSoundEngine} also
 * requests missing play-time files through {@link #requestFromPlay} (its load retries pick the
 * file up once the transfer completes).
 *
 * <p><b>Threading:</b> ALL state is client-main-thread only (packet {@code enqueueWork} +
 * {@code DistExecutor}, ClientTickEvent END, {@code Minecraft.execute} hops). Timeouts freeze while
 * the game is paused (singleplayer). Logout / a newer manifest cancels everything
 * ({@link #cancelAll()}): temp files of NON-installing transfers are deleted (an INSTALLING
 * transfer's temp is owned by the IO executor — S1), and pending sync sessions are cancelled
 * silently. Client-only class — never loaded on a dedicated server.
 */
public final class ClientFileReceiver {

    /** Client ticks without chunk progress before a transfer is re-requested (5 seconds). */
    public static final int TIMEOUT_TICKS = 100;
    /** Re-request attempts per file before giving up (then HTTP fallback / failed report). */
    public static final int MAX_RETRIES = 3;
    /**
     * Round 8 (log-proven head-of-line fix): keep at most 2 MC transfers in flight (1 streaming at
     * full server rate 8 chunks/tick ≈ 2.5 MiB/s + 1 pre-queued for zero inter-file gap). With 8 in
     * flight while the server streams FIFO head-only, large FLACs (>5s) starved transfers #2..#8 past
     * TIMEOUT_TICKS and caused cascading timeout/give-up failures across 54-file libraries.
     */
    public static final int MAX_IN_FLIGHT = 2;

    private static final Pattern TRACK_ID = Pattern.compile("[a-z0-9_.-]+");
    private static final Pattern SHA1_HEX = Pattern.compile("[0-9a-f]{40}");
    private static final Set<String> EXTENSIONS = Set.of("ogg", "wav", "mp3", "flac");
    /** Temp suffix for MC-channel assemblies (pruned by ClientAudioSync when orphaned). */
    static final String MC_TMP_SUFFIX = ".mctmp";
    /** S1 (audit): monotonic temp-name counter — every transfer gets a UNIQUE .mctmpN path. */
    private static long tempSeq;

    /** One in-flight MC transfer. Client main thread only. */
    static final class Transfer {
        final String id;
        final String ext;
        final long size;
        final String sha1;
        final String urlBase;
        @Nullable final ClientAudioSync.SyncSession session;
        final Path tmp;
        int totalChunks;      // 0 until the first chunk confirms it
        int nextSeq;
        int retries;
        long lastProgressTick;
        boolean installing;   // last chunk received; background verify+move in flight
        OutputStream out;

        Transfer(String id, String ext, long size, String sha1, String urlBase,
                 @Nullable ClientAudioSync.SyncSession session) {
            this.id = id;
            this.ext = ext;
            this.size = size;
            this.sha1 = sha1;
            this.urlBase = urlBase;
            this.session = session;
            // S1 (audit): unique per-transfer temp — a superseded transfer's in-flight install
            // (verify+move on the IO executor) can never race a newer transfer on the same path.
            this.tmp = ClientAudioSync.audioDir().resolve(id + "." + ext + MC_TMP_SUFFIX + (++tempSeq));
        }

        String fileName() {
            return id + "." + ext;
        }
    }

    private static final Map<String, Transfer> ACTIVE = new HashMap<>();
    private static long tickCounter;
    /** Round 8: last client tick any valid chunk arrived (prevents false timeout of queued files
     *  while the server is actively streaming a large head-of-queue FLAC/MP3). */
    private static long lastAnyChunkTick;

    private ClientFileReceiver() {
    }

    /** Number of in-flight transfers (manifest session + play-time). Client main thread. */
    static int activeCount() {
        return ACTIVE.size();
    }

    /**
     * Requests one file over the MC connection (client main thread). Returns false when the request
     * is invalid, a transfer for the id is already in flight, or the {@link #MAX_IN_FLIGHT} cap is
     * reached (the session pipeline retries when a slot frees; the caller resolves its session).
     */
    static boolean request(final String id, final String ext, final long size, final String sha1,
                           final String urlBase, @Nullable final ClientAudioSync.SyncSession session) {
        final String normalizedExt = ext == null ? "" : ext.toLowerCase(Locale.ROOT);
        final String normalizedSha1 = sha1 == null ? "" : sha1;
        if (id == null || id.isEmpty() || id.length() > C2SFileRequestPacket.MAX_ID_LENGTH
                || !TRACK_ID.matcher(id).matches() || !id.equals(SoundTrack.sanitizeId(id))
                || !EXTENSIONS.contains(normalizedExt)
                || size <= 0 || size > SoundLibrary.MAX_FILE_BYTES
                || (!normalizedSha1.isEmpty() && !SHA1_HEX.matcher(normalizedSha1).matches())) {
            PhysMod.LOGGER.warn("[Ambient] MC file request rejected (invalid id/ext/size/sha1): {}.{}", id, ext);
            return false;
        }
        if (ACTIVE.containsKey(id)) {
            return false; // already in flight (manifest session or play-time request)
        }
        if (ACTIVE.size() >= MAX_IN_FLIGHT) {
            return false; // B1: pipeline cap — the session pumps the next file when a slot frees
        }
        if (Minecraft.getInstance().getConnection() == null) {
            return false; // disconnected (logout race) — nothing to request over
        }
        final Transfer t = new Transfer(id, normalizedExt, size, normalizedSha1,
                urlBase == null ? "" : urlBase, session);
        try {
            Files.createDirectories(ClientAudioSync.audioDir());
            Files.deleteIfExists(t.tmp); // stale partial from an earlier session
        } catch (IOException e) {
            PhysMod.LOGGER.warn("[Ambient] Could not prepare MC transfer temp for {}: {}", t.fileName(), e.toString());
            return false;
        }
        ACTIVE.put(id, t);
        t.lastProgressTick = tickCounter;
        AmbientNetwork.sendToServer(new C2SFileRequestPacket(id));
        return true;
    }

    /**
     * Play-time request from {@link ClientSoundEngine}'s background load thread: hops onto the
     * client main thread. No sync session / no HTTP fallback — the engine's load retries pick the
     * file up once the transfer completes.
     */
    public static void requestFromPlay(final String id, final String ext, final long size, final String sha1) {
        Minecraft.getInstance().execute(() -> request(id, ext, size, sha1, "", null));
    }

    /** Handles one {@link S2CFileChunkPacket} (client main thread via enqueueWork + DistExecutor). */
    public static void onChunk(final S2CFileChunkPacket p) {
        final Transfer t = ACTIVE.get(p.id());
        if (t == null || t.installing) {
            return; // completed/cancelled/unsolicited chunk — ignore
        }
        if (p.sizeBytes() != t.size || (!t.sha1.isEmpty() && !t.sha1.equals(p.sha1()))) {
            return; // stale stream for an older version of the file — the new manifest re-requests
        }
        if (p.seq() != t.nextSeq || (t.totalChunks != 0 && p.totalChunks() != t.totalChunks)) {
            // Overlapping server restart (late chunks of a previous run): reset the assembly and
            // only accept the fresh run's chunk 0. Does NOT consume a retry (TCP delivers in order).
            resetAssembly(t);
            if (p.seq() != 0) {
                return;
            }
        }
        if (t.totalChunks == 0) {
            t.totalChunks = p.totalChunks();
        }
        try {
            if (t.out == null) {
                t.out = new BufferedOutputStream(Files.newOutputStream(t.tmp,
                        java.nio.file.StandardOpenOption.CREATE,
                        java.nio.file.StandardOpenOption.TRUNCATE_EXISTING,
                        java.nio.file.StandardOpenOption.WRITE), 32768);
            }
            t.out.write(p.data());
        } catch (IOException e) {
            PhysMod.LOGGER.warn("[Ambient] MC transfer write failed for {}: {}", t.fileName(), e.toString());
            retryOrGiveUp(t, "write error");
            return;
        }
        t.nextSeq++;
        t.lastProgressTick = tickCounter;
        lastAnyChunkTick = tickCounter;
        if (t.nextSeq >= t.totalChunks) {
            closeOut(t);
            t.installing = true;
            ClientAudioSync.submitInstall(t); // background size+SHA-1 verify + atomic move
        }
    }

    /** ClientTickEvent END (client main thread): stall detection + re-request / fallback. */
    public static void tick() {
        final Minecraft mc = Minecraft.getInstance();
        if (mc.isPaused()) {
            return; // singleplayer pause freezes the integrated server too — do not time out
        }
        tickCounter++;
        if (ACTIVE.isEmpty()) {
            return;
        }
        // Round 8: while the MC transfer channel is actively delivering chunks for the head-of-queue
        // file, pre-queued transfers behind it are NOT stalled — only run per-transfer timeouts when
        // the whole channel has gone silent for > TIMEOUT_TICKS.
        if (tickCounter - lastAnyChunkTick <= TIMEOUT_TICKS) {
            return;
        }
        for (final Transfer t : new ArrayList<>(ACTIVE.values())) {
            if (!t.installing && tickCounter - t.lastProgressTick > TIMEOUT_TICKS) {
                retryOrGiveUp(t, "timeout");
            }
        }
    }

    /** Cancels every in-flight transfer (logout / newer manifest). Client main thread. */
    public static void cancelAll() {
        for (final Transfer t : ACTIVE.values()) {
            closeOut(t);
            // S1 (audit): an INSTALLING transfer's temp is owned by the IO executor (it moves it
            // on success or deletes it on failure) — do NOT delete it here. Unique per-transfer
            // temp names mean a newer transfer never shares this path anyway.
            if (!t.installing) {
                deleteQuietly(t.tmp);
            }
            if (t.session != null) {
                t.session.cancel();
            }
        }
        ACTIVE.clear();
    }

    // ------------------------------------------------------------------
    // Internals (client main thread)
    // ------------------------------------------------------------------

    /** Called by the IO executor's completion hop after verify+move (main thread). */
    static void finishInstall(final Transfer t, final boolean ok) {
        if (ACTIVE.get(t.id) != t) {
            // Superseded by a newer manifest / cancelled while the IO was in flight: the old
            // session is already cancelled. The temp was moved (ok) or deleted (failure) by
            // submitInstall — do NOT touch a possibly-new transfer's temp or the ACTIVE map.
            return;
        }
        t.installing = false;
        if (ok) {
            ACTIVE.remove(t.id);
            PhysMod.LOGGER.info("[Ambient] MC file transfer installed: {} ({} bytes)", t.fileName(), t.size);
            if (t.session != null) {
                t.session.success();
            }
            ClientAudioSync.pumpSession(); // B1: slot freed — request the next pending file
            return;
        }
        deleteQuietly(t.tmp);
        if (t.retries < MAX_RETRIES) {
            t.retries++;
            resetAssembly(t);
            t.lastProgressTick = tickCounter;
            reRequest(t); // t STAYS in ACTIVE — the restarted stream must keep being assembled
            PhysMod.LOGGER.warn("[Ambient] MC transfer verify failed for {} — re-request {}", t.fileName(), t.retries);
        } else {
            giveUp(t, "verify failed after retries"); // removes from ACTIVE / resolves the session
        }
    }

    private static void retryOrGiveUp(final Transfer t, final String reason) {
        if (t.retries < MAX_RETRIES) {
            t.retries++;
            resetAssembly(t);
            t.lastProgressTick = tickCounter;
            reRequest(t);
            PhysMod.LOGGER.warn("[Ambient] MC transfer {} for {} ({}) — re-request {}/{}",
                    reason, t.fileName(), t.id, t.retries, MAX_RETRIES);
        } else {
            giveUp(t, reason);
        }
    }

    /** Re-request with a disconnect guard (logout race): drop the transfer instead of sending. */
    private static void reRequest(final Transfer t) {
        if (Minecraft.getInstance().getConnection() == null) {
            ACTIVE.remove(t.id);
            closeOut(t);
            deleteQuietly(t.tmp);
            if (t.session != null) {
                t.session.failure(); // no-op when the session was cancelled by logout
            }
            ClientAudioSync.pumpSession(); // slot freed (drains as failed while disconnected)
            return;
        }
        AmbientNetwork.sendToServer(new C2SFileRequestPacket(t.id));
    }

    /** Retries exhausted: HTTP fallback when an explicit urlBase exists, otherwise report failed. */
    private static void giveUp(final Transfer t, final String reason) {
        ACTIVE.remove(t.id);
        closeOut(t);
        deleteQuietly(t.tmp);
        if (!t.urlBase.isEmpty()) {
            PhysMod.LOGGER.warn("[Ambient] MC transfer failed for {} ({}) — falling back to HTTP {}",
                    t.fileName(), reason, t.urlBase);
            ClientAudioSync.submitHttpFallback(t);
        } else {
            PhysMod.LOGGER.warn("[Ambient] MC transfer failed for {} ({}) and no HTTP fallback URL was "
                    + "configured (publicHost/publicUrl empty) — file missing", t.fileName(), reason);
            if (t.session != null) {
                t.session.failure();
            }
        }
        // B1: the in-flight slot is freed NOW (the HTTP fallback, if any, runs in the background
        // and resolves the session later) — pipeline the next pending file immediately.
        ClientAudioSync.pumpSession();
    }

    private static void resetAssembly(final Transfer t) {
        closeOut(t);
        deleteQuietly(t.tmp);
        t.nextSeq = 0;
        t.totalChunks = 0;
    }

    private static void closeOut(final Transfer t) {
        if (t.out != null) {
            try {
                t.out.close();
            } catch (IOException ignored) {
                // best effort
            }
            t.out = null;
        }
    }

    private static void deleteQuietly(final Path p) {
        try {
            Files.deleteIfExists(p);
        } catch (IOException ignored) {
            // best effort
        }
    }
}