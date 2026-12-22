package com.physmod.postfx.pack;

import com.physmod.PhysMod;
import com.physmod.postfx.network.PostFxNetwork;
import com.physmod.postfx.network.S2CPostFxFileChunkPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.server.ServerAboutToStartEvent;
import net.minecraftforge.event.server.ServerStoppedEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;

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

/**
 * Server-side throttled file streamer for custom PostFX assets ({@code shaders/*.fsh},
 * {@code overlays/*.png}, {@code luts/*.png}) over the existing MC connection.
 *
 * <p>Resolves requested keys strictly via {@link PostFxDeliveryManager#getCatalog()} — wire keys
 * are never resolved against arbitrary filesystem paths. Uses an access-ordered per-player queue
 * map for fair round-robin chunk scheduling across all connected players under the global per-tick
 * budget ({@value #MAX_GLOBAL_CHUNKS_PER_TICK} chunks/tick, ≤{@value #MAX_CHUNKS_PER_TICK_PLAYER}
 * chunks/tick/player, {@value #CHUNK_BYTES} bytes/chunk).
 *
 * <p>Dedicated-server safe (zero client imports). All mutable state is server-thread only.
 * Registered on {@code MinecraftForge.EVENT_BUS} from {@link PhysMod}.
 */
public final class PostFxFileTransferManager {

    /** Maximum payload bytes per chunk (16 KiB). */
    public static final int CHUNK_BYTES = S2CPostFxFileChunkPacket.CHUNK_BYTES;
    /** Maximum pending/active transfers per player. */
    public static final int MAX_QUEUE_PER_PLAYER = 8;
    /** Maximum chunks sent per player per server tick (128 KiB/tick). */
    public static final int MAX_CHUNKS_PER_TICK_PLAYER = 8;
    /** Global chunk budget per server tick across all players (768 KiB/tick). */
    public static final int MAX_GLOBAL_CHUNKS_PER_TICK = 48;

    private static final long FULL_QUEUE_LOG_COOLDOWN_TICKS = 20L;

    /** Shared reusable read buffer — server-thread only, zero per-tick allocation churn. */
    private static final byte[] CHUNK_BUF = new byte[CHUNK_BYTES];

    private static final class Job {
        final String relativeKey;
        final Path file;
        final long totalSize;
        final String sha1;
        final int totalChunks;
        final FileChannel channel;
        int nextSeq;

        Job(final String relativeKey, final Path file, final long totalSize,
            final String sha1, final FileChannel channel) {
            this.relativeKey = relativeKey;
            this.file = file;
            this.totalSize = totalSize;
            this.sha1 = sha1;
            this.totalChunks = (int) ((totalSize + CHUNK_BYTES - 1L) / CHUNK_BYTES);
            this.channel = channel;
        }

        void close() {
            try {
                this.channel.close();
            } catch (final IOException ignored) {
                // best effort
            }
        }
    }

    /** Access-ordered map: serving a player moves them to the tail for fair round-robin rotation. */
    private static final Map<UUID, ArrayDeque<Job>> QUEUES = new LinkedHashMap<>(16, 0.75f, true);
    private static final Map<UUID, Long> LAST_FULL_LOG = new HashMap<>();
    /** W5: per-player request rate limiter (max 16 requests per 20-tick window). */
    private static final Map<UUID, long[]> REQUEST_WINDOW = new HashMap<>();
    private static final int MAX_REQUESTS_PER_SEC = 16;

    private PostFxFileTransferManager() {
    }

    /**
     * Validates and queues a file transfer for {@code player}. Resolves strictly against the
     * published {@link PostFxAssetCatalog.Catalog} (never arbitrary paths). A re-request for an
     * already-queued key restarts that transfer from chunk 0 (frees its own slot first).
     */
    public static void requestFile(final ServerPlayer player, final String relativeKey) {
        if (player == null || !PostFxAssetCatalog.isValidKey(relativeKey)) {
            return;
        }
        final PostFxAssetCatalog.AssetEntry entry = PostFxDeliveryManager.getCatalog().byKey(relativeKey);
        if (entry == null
                || entry.sizeBytes() <= 0L
                || entry.sizeBytes() > entry.kind().maxSizeBytes()
                || entry.sizeBytes() > PostFxAssetCatalog.MAX_ANY_ASSET_BYTES) {
            return;
        }

        final UUID playerId = player.getUUID();
        final long gameTime = player.serverLevel().getGameTime();
        final long[] win = REQUEST_WINDOW.computeIfAbsent(playerId, k -> new long[]{gameTime, 0L});
        if (gameTime < win[0] || gameTime - win[0] >= 20L) {
            win[0] = gameTime;
            win[1] = 0L;
        }
        if (win[1] >= MAX_REQUESTS_PER_SEC) {
            return;
        }
        win[1]++;

        final ArrayDeque<Job> queue = QUEUES.computeIfAbsent(playerId, k -> new ArrayDeque<>());

        // Same-key re-request restarts from chunk 0 and frees its own slot before the cap check.
        for (final Iterator<Job> it = queue.iterator(); it.hasNext(); ) {
            final Job existing = it.next();
            if (existing.relativeKey.equals(entry.relativeKey())) {
                existing.close();
                it.remove();
            }
        }

        if (queue.size() >= MAX_QUEUE_PER_PLAYER) {
            final long now = player.serverLevel().getGameTime();
            final Long last = LAST_FULL_LOG.get(playerId);
            if (last == null || now - last >= FULL_QUEUE_LOG_COOLDOWN_TICKS) {
                LAST_FULL_LOG.put(playerId, now);
                PhysMod.LOGGER.debug("[PostFX] Transfer queue full ({} jobs) for {} — dropping request {}",
                        queue.size(), player.getGameProfile().getName(), entry.relativeKey());
            }
            return;
        }

        final FileChannel channel;
        try {
            channel = FileChannel.open(entry.diskPath(), StandardOpenOption.READ);
        } catch (final IOException e) {
            PhysMod.LOGGER.warn("[PostFX] Transfer: could not open {} for {}: {}",
                    entry.relativeKey(), player.getGameProfile().getName(), e.toString());
            return;
        }

        queue.add(new Job(entry.relativeKey(), entry.diskPath(), entry.sizeBytes(), entry.sha1(), channel));
    }

    /** Fair round-robin chunk pump (ServerTickEvent.END, server thread). */
    @SubscribeEvent
    public static void onServerTick(final TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        final MinecraftServer server = event.getServer();
        if (server == null || QUEUES.isEmpty()) {
            return;
        }

        int globalBudget = MAX_GLOBAL_CHUNKS_PER_TICK;
        // Snapshot keys before access-ordered get() reorders the map.
        for (final UUID playerId : new ArrayList<>(QUEUES.keySet())) {
            if (globalBudget <= 0) {
                break;
            }
            final ArrayDeque<Job> queue = QUEUES.get(playerId);
            if (queue == null) {
                continue;
            }
            final ServerPlayer player = server.getPlayerList().getPlayer(playerId);
            if (player == null) {
                closeQueue(queue);
                QUEUES.remove(playerId);
                LAST_FULL_LOG.remove(playerId);
                continue;
            }

            int sentForPlayer = 0;
            while (globalBudget > 0 && sentForPlayer < MAX_CHUNKS_PER_TICK_PLAYER && !queue.isEmpty()) {
                final Job job = queue.peek();
                final int expected = (int) Math.min(CHUNK_BYTES,
                        job.totalSize - (long) job.nextSeq * CHUNK_BYTES);
                if (expected <= 0) {
                    job.close();
                    queue.poll();
                    continue;
                }
                final ByteBuffer bb = ByteBuffer.wrap(CHUNK_BUF, 0, expected);
                boolean eof = false;
                try {
                    while (bb.hasRemaining()) {
                        if (job.channel.read(bb) < 0) {
                            eof = true;
                            break;
                        }
                    }
                } catch (final IOException e) {
                    PhysMod.LOGGER.warn("[PostFX] Transfer read failed for {} (chunk {}): {} — aborting",
                            job.relativeKey, job.nextSeq, e.toString());
                    job.close();
                    queue.poll();
                    continue;
                }
                if (eof || bb.position() != expected) {
                    PhysMod.LOGGER.warn("[PostFX] Transfer {} changed mid-read ({}/{} bytes) — aborting",
                            job.relativeKey, bb.position(), expected);
                    job.close();
                    queue.poll();
                    continue;
                }

                final byte[] payload = Arrays.copyOf(CHUNK_BUF, expected);
                PostFxNetwork.sendToPlayer(player, new S2CPostFxFileChunkPacket(
                        job.relativeKey, job.nextSeq, job.totalChunks, job.totalSize, job.sha1, payload));
                job.nextSeq++;
                sentForPlayer++;
                globalBudget--;

                if (job.nextSeq >= job.totalChunks) {
                    job.close();
                    queue.poll();
                    PhysMod.LOGGER.debug("[PostFX] Transfer complete: {} ({} bytes, {} chunks) -> {}",
                            job.relativeKey, job.totalSize, job.totalChunks, player.getGameProfile().getName());
                }
            }

            if (queue.isEmpty()) {
                QUEUES.remove(playerId);
            }
        }
    }

    /** Cleans up all queued transfers for a disconnected player. Server thread. */
    public static void onPlayerLogout(final UUID playerId) {
        if (playerId == null) {
            return;
        }
        final ArrayDeque<Job> queue = QUEUES.remove(playerId);
        if (queue != null) {
            closeQueue(queue);
        }
        LAST_FULL_LOG.remove(playerId);
        REQUEST_WINDOW.remove(playerId);
    }

    @SubscribeEvent
    public static void onServerAboutToStart(final ServerAboutToStartEvent event) {
        clearAll();
    }

    @SubscribeEvent
    public static void onServerStopped(final ServerStoppedEvent event) {
        clearAll();
    }

    /** Closes all open file handles and clears all transfer queues. Server thread. */
    public static void clearAll() {
        for (final ArrayDeque<Job> queue : QUEUES.values()) {
            closeQueue(queue);
        }
        QUEUES.clear();
        LAST_FULL_LOG.clear();
        REQUEST_WINDOW.clear();
    }

    private static void closeQueue(final ArrayDeque<Job> queue) {
        for (final Job job : queue) {
            job.close();
        }
        queue.clear();
    }
}
