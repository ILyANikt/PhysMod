package com.physmod.postfx.client;

import com.physmod.PhysMod;
import com.physmod.postfx.network.C2SPostFxFileRequestPacket;
import com.physmod.postfx.network.PostFxNetwork;
import com.physmod.postfx.network.S2CPostFxFileChunkPacket;
import com.physmod.postfx.pack.PostFxAssetCatalog;
import net.minecraft.client.Minecraft;
import org.jetbrains.annotations.Nullable;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;

/**
 * Client-side chunked file receiver for server-delivered PostFX assets
 * ({@code shaders/*.fsh}, {@code overlays/*.png}, {@code luts/*.png}).
 *
 * <p>Pipelining &amp; reliability:
 * <ul>
 *   <li>At most {@value #MAX_IN_FLIGHT} concurrent transfers (1 streaming + 1 pre-queued).</li>
 *   <li>Each transfer writes to a unique {@code .mctmp<N>} temp file so background verification
 *       never races a newer transfer for the same key.</li>
 *   <li>{@value #TIMEOUT_TICKS}-tick (5 s) stall timeout with up to {@value #MAX_RETRIES} retries;
 *       pauses cleanly when singleplayer is paused and avoids false timeouts while the head-of-queue
 *       file is actively delivering chunks.</li>
 * </ul>
 *
 * <p>All mutable state is client-main-thread only. Client-only class ({@code Dist.CLIENT}).
 */
public final class ClientPostFxReceiver {

    /** Client ticks without chunk progress before re-requesting a stalled transfer (5 seconds). */
    public static final int TIMEOUT_TICKS = 100;
    /** Maximum retry attempts per asset before giving up. */
    public static final int MAX_RETRIES = 3;
    /** Maximum simultaneous transfers in flight. */
    public static final int MAX_IN_FLIGHT = 2;

    static final String MC_TMP_SUFFIX = ".mctmp";

    private static long tempSeq;

    static final class Transfer {
        final PostFxAssetCatalog.AssetKind kind;
        final String id;
        final String relativeKey;
        final long size;
        final String sha1;
        @Nullable
        final ClientPostFxSync.SyncSession session;
        final Path tmp;
        int totalChunks;
        int nextSeq;
        int retries;
        long lastProgressTick;
        boolean installing;
        OutputStream out;

        Transfer(
                final PostFxAssetCatalog.AssetKind kind,
                final String id,
                final String relativeKey,
                final long size,
                final String sha1,
                @Nullable final ClientPostFxSync.SyncSession session
        ) {
            this.kind = kind;
            this.id = id;
            this.relativeKey = relativeKey;
            this.size = size;
            this.sha1 = sha1;
            this.session = session;
            this.tmp = ClientPostFxSync.cacheDir()
                    .resolve(kind.folderName())
                    .resolve(id + kind.extension() + MC_TMP_SUFFIX + (++tempSeq));
        }
    }

    private static final Map<String, Transfer> ACTIVE = new HashMap<>();
    private static long tickCounter;
    private static long lastAnyChunkTick;

    private ClientPostFxReceiver() {
    }

    static int activeCount() {
        return ACTIVE.size();
    }

    /** Queues and sends a {@link C2SPostFxFileRequestPacket} for one asset (client main thread). */
    static boolean request(
            final PostFxAssetCatalog.AssetKind kind,
            final String id,
            final String relativeKey,
            final long size,
            final String sha1,
            @Nullable final ClientPostFxSync.SyncSession session
    ) {
        if (kind == null
                || !PostFxAssetCatalog.isValidId(id)
                || !PostFxAssetCatalog.isValidKey(relativeKey)
                || !relativeKey.equals(PostFxAssetCatalog.makeKey(kind, id))
                || size <= 0L
                || size > kind.maxSizeBytes()
                || size > PostFxAssetCatalog.MAX_ANY_ASSET_BYTES
                || !PostFxAssetCatalog.isValidSha1(sha1)) {
            PhysMod.LOGGER.warn("[PostFX] Rejected invalid download request: {}", relativeKey);
            return false;
        }
        if (ACTIVE.containsKey(relativeKey) || ACTIVE.size() >= MAX_IN_FLIGHT) {
            return false;
        }
        if (Minecraft.getInstance().getConnection() == null) {
            return false;
        }

        final Transfer transfer = new Transfer(kind, id, relativeKey, size, sha1, session);
        try {
            Files.createDirectories(transfer.tmp.getParent());
            Files.deleteIfExists(transfer.tmp);
        } catch (final IOException e) {
            PhysMod.LOGGER.warn("[PostFX] Could not prepare temp file for {}: {}", relativeKey, e.toString());
            return false;
        }

        ACTIVE.put(relativeKey, transfer);
        transfer.lastProgressTick = tickCounter;
        PostFxNetwork.sendToServer(new C2SPostFxFileRequestPacket(relativeKey));
        return true;
    }

    /** Entry point from {@link S2CPostFxFileChunkPacket} (client main thread via DistExecutor). */
    public static void onChunk(final S2CPostFxFileChunkPacket packet) {
        final Transfer t = ACTIVE.get(packet.relativeKey());
        if (t == null || t.installing) {
            return;
        }
        if (packet.totalSize() != t.size || !t.sha1.equals(packet.sha1())) {
            return; // stale transfer for an older asset revision
        }
        if (packet.seq() != t.nextSeq || (t.totalChunks != 0 && packet.totalChunks() != t.totalChunks)) {
            // Overlapping restart: reset assembly and accept fresh chunk 0 without consuming a retry.
            resetAssembly(t);
            if (packet.seq() != 0) {
                return;
            }
        }
        if (t.totalChunks == 0) {
            t.totalChunks = packet.totalChunks();
        }
        try {
            if (t.out == null) {
                t.out = new BufferedOutputStream(Files.newOutputStream(t.tmp,
                        StandardOpenOption.CREATE,
                        StandardOpenOption.TRUNCATE_EXISTING,
                        StandardOpenOption.WRITE), 32768);
            }
            t.out.write(packet.data());
        } catch (final IOException e) {
            PhysMod.LOGGER.warn("[PostFX] Write error while assembling {}: {}", t.relativeKey, e.toString());
            retryOrGiveUp(t, "write error");
            return;
        }

        t.nextSeq++;
        t.lastProgressTick = tickCounter;
        lastAnyChunkTick = tickCounter;

        if (t.nextSeq >= t.totalChunks) {
            closeOut(t);
            t.installing = true;
            ClientPostFxSync.submitInstall(t);
        }
    }

    /** Pumped on {@code ClientTickEvent.END} by {@link ClientPostFxSync}. */
    public static void tick() {
        final Minecraft mc = Minecraft.getInstance();
        if (mc.isPaused()) {
            return;
        }
        tickCounter++;
        if (ACTIVE.isEmpty()) {
            return;
        }
        // Avoid false timeout on pre-queued transfer while the channel is actively streaming chunks.
        if (tickCounter - lastAnyChunkTick <= TIMEOUT_TICKS) {
            return;
        }
        for (final Transfer t : new ArrayList<>(ACTIVE.values())) {
            if (!t.installing && tickCounter - t.lastProgressTick > TIMEOUT_TICKS) {
                retryOrGiveUp(t, "timeout");
            }
        }
    }

    /** Cancels all active transfers and cleans up non-installing temp files. Client main thread. */
    public static void cancelAll() {
        for (final Transfer t : ACTIVE.values()) {
            closeOut(t);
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

    static void finishInstall(final Transfer t, final boolean ok, final Path installedPath) {
        if (ACTIVE.get(t.relativeKey) != t) {
            return; // superseded by newer manifest or cancelled on logout
        }
        t.installing = false;
        if (ok) {
            ACTIVE.remove(t.relativeKey);
            ClientPostFxSync.installAssetOnRenderThread(t.kind, t.id, t.relativeKey, t.sha1, installedPath);
            PhysMod.LOGGER.info("[PostFX] Downloaded & installed {} ({} bytes)", t.relativeKey, t.size);
            if (t.session != null) {
                t.session.success();
            }
            ClientPostFxSync.pumpSession();
            return;
        }

        deleteQuietly(t.tmp);
        if (t.retries < MAX_RETRIES) {
            t.retries++;
            resetAssembly(t);
            t.lastProgressTick = tickCounter;
            reRequest(t);
            PhysMod.LOGGER.warn("[PostFX] Verify failed for {} — retry {}/{}", t.relativeKey, t.retries, MAX_RETRIES);
        } else {
            giveUp(t, "verify failed after retries");
        }
    }

    private static void retryOrGiveUp(final Transfer t, final String reason) {
        if (t.retries < MAX_RETRIES) {
            t.retries++;
            resetAssembly(t);
            t.lastProgressTick = tickCounter;
            reRequest(t);
            PhysMod.LOGGER.warn("[PostFX] Transfer {} for {} — retry {}/{}",
                    reason, t.relativeKey, t.retries, MAX_RETRIES);
        } else {
            giveUp(t, reason);
        }
    }

    private static void reRequest(final Transfer t) {
        if (Minecraft.getInstance().getConnection() == null) {
            ACTIVE.remove(t.relativeKey);
            closeOut(t);
            deleteQuietly(t.tmp);
            if (t.session != null) {
                t.session.failure();
            }
            ClientPostFxSync.pumpSession();
            return;
        }
        PostFxNetwork.sendToServer(new C2SPostFxFileRequestPacket(t.relativeKey));
    }

    private static void giveUp(final Transfer t, final String reason) {
        ACTIVE.remove(t.relativeKey);
        closeOut(t);
        deleteQuietly(t.tmp);
        PhysMod.LOGGER.warn("[PostFX] Giving up on {} ({})", t.relativeKey, reason);
        if (t.session != null) {
            t.session.failure();
        }
        ClientPostFxSync.pumpSession();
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
            } catch (final IOException ignored) {
                // best effort
            }
            t.out = null;
        }
    }

    private static void deleteQuietly(final Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (final IOException ignored) {
            // best effort
        }
    }
}
