package com.physmod.ambient.pack;

import com.physmod.PhysMod;
import com.physmod.ambient.network.AmbientNetwork;
import com.physmod.ambient.network.C2SFileRequestPacket;
import com.physmod.ambient.network.S2CFileChunkPacket;
import com.physmod.config.PhysModCommonConfig;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Server-side queue streaming ambient audio ORIGINALS over the EXISTING MC connection (round 6
 * PRIMARY delivery channel). Replaces the round-5 "HTTP-only" fetch that broke for internet players
 * when the server runs in Docker/NAT: the auto-detected URL base was an internal container IP
 * (e.g. {@code http://172.18.0.25:25580}) and every client download timed out. The MC connection is
 * already established and forwarded — file chunks ride it, no extra port needed. HTTP
 * ({@link AudioHttpServer}, only advertised with an explicit {@code publicHost}/{@code publicUrl})
 * and the {@link AutoModpackBridge} mirror remain FALLBACK channels.
 *
 * <p>Flow: client compares the S2C manifest with its local {@code frontmine/audio/} and PIPELINES
 * {@link C2SFileRequestPacket}(id)s (≤{@value #MAX_QUEUE_PER_PLAYER} in flight, refilling as
 * transfers install — B1 audit fix) → {@link #requestFile} validates and enqueues a job →
 * {@link #tickAll} (ServerTickEvent END, driven by {@link AudioDeliveryManager}) streams up to
 * {@value #CHUNKS_PER_TICK} {@link S2CFileChunkPacket}s (≤16 KiB each) per player, bounded by a
 * global {@value #GLOBAL_CHUNKS_PER_TICK} chunk budget per tick. W1 audit fix: the queues map is
 * ACCESS-ORDERED — serving a player moves it to the tail, so the next tick starts from the
 * least-recently-served player and nobody beyond the global budget starves. A client re-request
 * RESTARTS that id's transfer from chunk 0 (simple loss recovery — the client times out after 5 s
 * without progress and re-requests THAT transfer only, up to 3 times).
 *
 * <p>Validation (fail-closed, silent drop): alive/non-spectator sender (packet handler), subsystem
 * enabled, id matches {@code [a-z0-9_.-]+} ≤64 AND survives {@link SoundTrack#sanitizeId} unchanged
 * (Windows reserved device names rejected), the id must resolve to a REAL published catalog track
 * (never a filesystem path from the wire), per-file size ≤ {@link SoundLibrary#MAX_FILE_BYTES}
 * (1 GiB), and the per-player queue cap ({@value #MAX_QUEUE_PER_PLAYER}) — B1 audit fix: the cap is
 * the ONLY acceptance gate, legitimate burst requests are accepted up to it (the old blanket
 * {@value #REQUEST_COOLDOWN_TICKS}-tick cooldown dropped N−1 of a burst and broke libraries with
 * more than 4 tracks). The cooldown now applies ONLY to full-queue probes (debug-log throttle).
 * S4 audit fix: {@code LAST_REQUEST} is recorded AFTER a successful enqueue, never before.
 *
 * <p>Threading: ALL state is server-thread only (packet {@code enqueueWork}, tick, lifecycle events).
 * Chunk bytes are read from an open {@link FileChannel} into ONE shared reusable buffer (no per-tick
 * heap churn beyond the packet payload copies); the per-tick read budget is ≤1 MiB total, so disk IO
 * never stalls the tick loop noticeably. Queues are cleaned on logout and on server stop/start
 * (world switch) — no unbounded maps keyed by player.
 */
public final class AudioFileTransferManager {

    /** Chunks sent per player per tick (8 × 16 KiB = 128 KiB/tick ≈ 2.5 MiB/s per player). */
    public static final int CHUNKS_PER_TICK = 8;
    /** Global chunk budget per tick across ALL players (64 × 16 KiB = 1 MiB/tick ≈ 20 MiB/s). */
    public static final int GLOBAL_CHUNKS_PER_TICK = 64;
    /**
     * Maximum queued transfers per player (pending + active); extra NEW-id requests are dropped.
     * B1 (audit): this cap is the ONLY spam limiter on acceptance — the client pipelines up to this
     * many requests and refills as transfers install. A same-id re-request (restart) always frees
     * its own slot first, so client loss-recovery is never blocked by the cap.
     */
    public static final int MAX_QUEUE_PER_PLAYER = 8;
    /**
     * B1 (audit): NO blanket acceptance cooldown anymore. This window applies ONLY to full-queue
     * probes (throttles the debug log for a client hammering a full queue); it never gates
     * acceptance while slots are free.
     */
    public static final long REQUEST_COOLDOWN_TICKS = 20L;

    private static final Pattern TRACK_ID = Pattern.compile("[a-z0-9_.-]+");
    /** Shared read buffer — server-thread only, reused across jobs (no per-tick allocation). */
    private static final byte[] CHUNK_BUF = new byte[S2CFileChunkPacket.CHUNK_BYTES];

    /** One in-flight transfer: an open file channel + the next chunk sequence to send. */
    private static final class Job {
        final String id;
        final Path file;
        final long size;
        final String sha1;
        final int totalChunks;
        final FileChannel channel;
        int nextSeq;

        Job(String id, Path file, long size, String sha1, FileChannel channel) {
            this.id = id;
            this.file = file;
            this.size = size;
            this.sha1 = sha1;
            this.totalChunks = (int) ((size + S2CFileChunkPacket.CHUNK_BYTES - 1) / S2CFileChunkPacket.CHUNK_BYTES);
            this.channel = channel;
        }

        void close() {
            try {
                channel.close();
            } catch (IOException ignored) {
                // best effort
            }
        }
    }

    /**
     * W1 (audit): ACCESS-ORDERED per-player queues — {@code get()} moves the served player to the
     * tail, so iteration always starts from the least-recently-served player and players beyond
     * the global chunk budget rotate into service instead of starving. Server thread only.
     */
    private static final Map<UUID, ArrayDeque<Job>> QUEUES = new LinkedHashMap<>(16, 0.75f, true);
    /** S4 (audit): last SUCCESSFUL enqueue tick per player (recorded after enqueue, never before). */
    private static final Map<UUID, Long> LAST_REQUEST = new HashMap<>();

    private AudioFileTransferManager() {
    }

    /**
     * Handles a validated {@link C2SFileRequestPacket} (server thread). A request for an id already
     * queued RESTARTS it (client loss recovery — always accepted, it frees its own slot). Legitimate
     * burst requests are accepted up to {@link #MAX_QUEUE_PER_PLAYER} (B1: no blanket cooldown);
     * unknown/invalid requests and new ids beyond a full queue are silently dropped.
     */
    public static void requestFile(final ServerPlayer player, final String id) {
        if (!PhysModCommonConfig.isAmbientEnabled()) {
            return;
        }
        if (id == null || id.isEmpty() || id.length() > C2SFileRequestPacket.MAX_ID_LENGTH
                || !TRACK_ID.matcher(id).matches() || !id.equals(SoundTrack.sanitizeId(id))) {
            return; // invalid alphabet / over-long / Windows reserved device name
        }
        final SoundLibrary.Catalog catalog = AudioDeliveryManager.getCatalog();
        if (catalog == null) {
            return; // initial scan still running — the client gets the manifest (and re-requests) later
        }
        final SoundTrack track = catalog.byId().get(id);
        if (track == null || track.sizeBytes() <= 0 || track.sizeBytes() > SoundLibrary.MAX_FILE_BYTES) {
            return; // only REAL catalog tracks are served — never a wire-supplied path
        }
        final UUID uuid = player.getUUID();
        final ArrayDeque<Job> queue = QUEUES.computeIfAbsent(uuid, k -> new ArrayDeque<>());
        // Re-request = restart: drop any queued job for the same id (closes its channel). This
        // frees a slot FIRST, so a client retry of a stalled transfer is accepted even at the cap.
        for (final Iterator<Job> it = queue.iterator(); it.hasNext(); ) {
            final Job job = it.next();
            if (job.id.equals(id)) {
                job.close();
                it.remove();
            }
        }
        if (queue.size() >= MAX_QUEUE_PER_PLAYER) {
            // B1 (audit): the queue cap is the ONLY acceptance gate — the old blanket cooldown
            // here dropped legitimate bursts (client requests every missing file at once) and
            // broke libraries with >4 tracks. The cooldown applies ONLY to this full-queue case,
            // throttling the debug log for a client hammering a full queue; the pipelined client
            // simply refills when a slot frees.
            final long now = player.serverLevel().getGameTime();
            final Long last = LAST_REQUEST.get(uuid);
            if (last == null || now - last >= REQUEST_COOLDOWN_TICKS) {
                PhysMod.LOGGER.debug("[Ambient] File transfer queue full ({} jobs) for {} — dropping request {}",
                        queue.size(), player.getGameProfile().getName(), id);
            }
            return;
        }
        final FileChannel channel;
        try {
            channel = FileChannel.open(track.file(), StandardOpenOption.READ);
        } catch (IOException e) {
            PhysMod.LOGGER.warn("[Ambient] File transfer: could not open {} for {}: {}",
                    track.fileName(), player.getGameProfile().getName(), e.toString());
            return;
        }
        queue.add(new Job(id, track.file(), track.sizeBytes(), track.sha1(), channel));
        // S4 (audit): record the request timestamp only AFTER a successful enqueue.
        LAST_REQUEST.put(uuid, player.serverLevel().getGameTime());
    }

    /**
     * Streams queued chunks (ServerTickEvent END, server thread). Each player's HEAD job advances
     * up to {@value #CHUNKS_PER_TICK} chunks; the global budget is {@value #GLOBAL_CHUNKS_PER_TICK}.
     * W1 (audit): the key snapshot iterates head&rarr;tail of the ACCESS-ORDERED map and every
     * served player is moved to the tail ({@code QUEUES.get}), so the rotation point advances each
     * tick — players beyond the budget are served next tick instead of starving past the client
     * timeout. Completed/failed jobs are removed and their channels closed; offline players are
     * cleaned up.
     */
    public static void tickAll(final MinecraftServer server) {
        if (server == null || QUEUES.isEmpty()) {
            return;
        }
        int budget = GLOBAL_CHUNKS_PER_TICK;
        // Snapshot the keys FIRST: get() below reorders the access-ordered map (structural change),
        // which would invalidate a live entrySet iterator. The snapshot fixes this tick's order.
        for (final UUID uuid : new ArrayList<>(QUEUES.keySet())) {
            if (budget <= 0) {
                break; // unserved players stay at the head — first in line next tick (W1)
            }
            final ArrayDeque<Job> queue = QUEUES.get(uuid); // access-order: move served player to tail
            if (queue == null) {
                continue; // removed earlier in this tick
            }
            final ServerPlayer player = server.getPlayerList().getPlayer(uuid);
            if (player == null) {
                // Logged out (or never fully joined): drop the queue, close channels.
                for (final Job job : queue) {
                    job.close();
                }
                QUEUES.remove(uuid);
                LAST_REQUEST.remove(uuid);
                continue;
            }
            int sent = 0;
            while (budget > 0 && sent < CHUNKS_PER_TICK && !queue.isEmpty()) {
                final Job job = queue.peek();
                final int expected = (int) Math.min(S2CFileChunkPacket.CHUNK_BYTES,
                        job.size - (long) job.nextSeq * S2CFileChunkPacket.CHUNK_BYTES);
                final ByteBuffer bb = ByteBuffer.wrap(CHUNK_BUF, 0, expected);
                boolean eof = false;
                try {
                    while (bb.hasRemaining()) {
                        if (job.channel.read(bb) < 0) {
                            eof = true;
                            break;
                        }
                    }
                } catch (IOException e) {
                    PhysMod.LOGGER.warn("[Ambient] File transfer: read failed for {} (chunk {}): {} — aborting transfer",
                            job.id, job.nextSeq, e.toString());
                    job.close();
                    queue.poll();
                    continue;
                }
                if (eof || bb.position() != expected) {
                    // File truncated/replaced mid-transfer — abort; the client re-requests after timeout.
                    PhysMod.LOGGER.warn("[Ambient] File transfer: {} changed on disk mid-transfer (read {}/{} bytes) — aborting",
                            job.id, bb.position(), expected);
                    job.close();
                    queue.poll();
                    continue;
                }
                final byte[] data = Arrays.copyOf(CHUNK_BUF, expected);
                AmbientNetwork.sendToPlayer(player, new S2CFileChunkPacket(
                        job.id, job.nextSeq, job.totalChunks, job.size, job.sha1, data));
                job.nextSeq++;
                sent++;
                budget--;
                if (job.nextSeq >= job.totalChunks) {
                    job.close();
                    queue.poll();
                    PhysMod.LOGGER.info("[Ambient] File transfer complete: {} ({} bytes, {} chunks) → {}",
                            job.id, job.size, job.totalChunks, player.getGameProfile().getName());
                }
            }
            if (queue.isEmpty()) {
                QUEUES.remove(uuid);
            }
        }
    }

    /** Logout cleanup (called from {@code AmbientNetwork.onPlayerLoggedOut}). Server thread. */
    public static void onLogout(final UUID uuid) {
        final ArrayDeque<Job> queue = QUEUES.remove(uuid);
        if (queue != null) {
            for (final Job job : queue) {
                job.close();
            }
        }
        LAST_REQUEST.remove(uuid);
    }

    /** Full reset on server stop / about-to-start (world switch). Server thread. */
    public static void clearAll() {
        for (final ArrayDeque<Job> queue : QUEUES.values()) {
            for (final Job job : queue) {
                job.close();
            }
        }
        QUEUES.clear();
        LAST_REQUEST.clear();
    }
}