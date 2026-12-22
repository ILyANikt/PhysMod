package com.physmod.ambient.pack;

import com.physmod.PhysMod;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.NoSuchFileException;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Read-only embedded HTTP server (JDK {@code jdk.httpserver}) serving the ORIGINAL ambient audio
 * files of {@code frontmine/audio/} — the FALLBACK download channel (round 6: the primary channel
 * is the chunked file transfer over the MC connection, {@code AudioFileTransferManager}; this HTTP
 * endpoint is only advertised to clients when an explicit {@code publicHost}/{@code publicUrl} is
 * configured). There is NO resource pack endpoint anymore.
 *
 * <p>Security/robustness: the only served path is {@code /files/<token>/<id>.<ext>}, gated by an
 * unguessable 128-bit random token regenerated on every server start; any other path/method gets
 * 404/405. The id is resolved against the published catalog (never a filesystem path from the
 * URL), so path traversal is impossible. Responses are direct downloads (no redirects) with the
 * correct {@code Content-Type} and exact {@code Content-Length}. The catalog reference is
 * volatile, so a rescan can publish a new library while old downloads finish.
 * Each request opens its file handle BEFORE sending response headers: a concurrent rescan that
 * replaces a file can then never truncate an in-flight download (Windows blocks deletion of an
 * open file; on Linux unlink leaves the open handle readable).
 *
 * <p>Lifecycle is owned by {@link AudioDeliveryManager}: start on ServerStartedEvent, stop on
 * ServerStoppedEvent/ServerAboutToStartEvent. Requires the {@code jdk.httpserver} module (present
 * in standard JDK 17 runtimes; custom jlink images must include it).
 */
public final class AudioHttpServer {

    private static final int BACKLOG = 16;
    private static final int WORKER_THREADS = 4;

    private HttpServer http;
    private ExecutorService executor;
    private volatile SoundLibrary.Catalog catalog;
    private volatile String filesPrefix = "";
    private volatile int boundPort = -1;

    private static final java.util.regex.Pattern TRACK_ID = java.util.regex.Pattern.compile("[a-z0-9_.-]+");

    /**
     * Binds and starts the server. Port 0 lets the OS pick a free port.
     *
     * @return the actual bound port
     * @throws IOException when the port cannot be bound
     */
    public synchronized int start(int port, String token) throws IOException {
        stop();
        filesPrefix = "/files/" + token + "/";
        HttpServer server = HttpServer.create(new InetSocketAddress(port), BACKLOG);
        executor = Executors.newFixedThreadPool(WORKER_THREADS, new ThreadFactory() {
            private final AtomicInteger counter = new AtomicInteger();

            @Override
            public Thread newThread(Runnable r) {
                Thread thread = new Thread(r, "frontmine-ambient-http-" + counter.incrementAndGet());
                thread.setDaemon(true);
                thread.setUncaughtExceptionHandler((t, e) ->
                        PhysMod.LOGGER.warn("[Ambient] HTTP worker {} crashed: {}", t.getName(), e.toString()));
                return thread;
            }
        });
        server.createContext("/", this::handle);
        server.setExecutor(executor);
        server.start();
        http = server;
        boundPort = server.getAddress().getPort();
        return boundPort;
    }

    public synchronized void stop() {
        if (http != null) {
            http.stop(0);
            http = null;
        }
        if (executor != null) {
            executor.shutdownNow();
            executor = null;
        }
        boundPort = -1;
        catalog = null;
        filesPrefix = "";
    }

    /** Publishes the catalog used to resolve {@code /files/<token>/<id>.<ext>} original downloads. */
    public void setCatalog(SoundLibrary.Catalog catalog) {
        this.catalog = catalog;
    }

    public synchronized boolean isRunning() {
        return http != null;
    }

    public int getBoundPort() {
        return boundPort;
    }

    private void handle(HttpExchange exchange) throws IOException {
        try {
            String method = exchange.getRequestMethod();
            if (!"GET".equals(method) && !"HEAD".equals(method)) {
                exchange.getResponseHeaders().set("Allow", "GET, HEAD");
                exchange.sendResponseHeaders(405, -1);
                return;
            }
            String path = exchange.getRequestURI().getPath();
            String prefix = filesPrefix;
            if (!prefix.isEmpty() && path.startsWith(prefix)) {
                serveOriginal(exchange, method, path.substring(prefix.length()));
                return;
            }
            exchange.sendResponseHeaders(404, -1);
        } catch (IOException e) {
            // Client disconnects mid-download are normal; anything else is worth a debug line.
            PhysMod.LOGGER.debug("[Ambient] HTTP exchange failed: {}", e.getMessage());
            try {
                exchange.sendResponseHeaders(500, -1);
            } catch (IOException ignored) {
                // headers already sent / connection gone
            }
        } finally {
            exchange.close();
        }
    }

    /**
     * Serves an ORIGINAL library file (WAV/MP3/FLAC/OGG) at {@code /files/<token>/<id>.<ext>}.
     * The id is resolved against the published catalog — the URL never maps to a filesystem
     * path, so traversal is impossible; the extension must match the track's format.
     * The file handle is opened BEFORE headers so a concurrent rescan cannot truncate the body.
     */
    private void serveOriginal(HttpExchange exchange, String method, String name) throws IOException {
        if (name.isEmpty() || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0) {
            exchange.sendResponseHeaders(404, -1);
            return;
        }
        int dot = name.lastIndexOf('.');
        if (dot <= 0 || dot == name.length() - 1) {
            exchange.sendResponseHeaders(404, -1);
            return;
        }
        String id = name.substring(0, dot);
        String ext = name.substring(dot + 1).toLowerCase(java.util.Locale.ROOT);
        if (!TRACK_ID.matcher(id).matches()) {
            exchange.sendResponseHeaders(404, -1);
            return;
        }
        SoundLibrary.Catalog currentCatalog = catalog;
        if (currentCatalog == null) {
            exchange.sendResponseHeaders(404, -1);
            return;
        }
        SoundTrack track = currentCatalog.byId().get(id); // O(1) catalog index
        if (track == null || !track.fileExtension().equals(ext)) {
            exchange.sendResponseHeaders(404, -1);
            return;
        }
        try (FileChannel channel = FileChannel.open(track.file(), StandardOpenOption.READ)) {
            long size = channel.size();
            exchange.getResponseHeaders().set("Content-Type", contentType(ext));
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            streamFile(exchange, method, channel, size);
        } catch (NoSuchFileException | AccessDeniedException e) {
            exchange.sendResponseHeaders(404, -1);
        }
    }

    /** Sends exact Content-Length headers then (for GET) streams the open channel body. */
    private void streamFile(HttpExchange exchange, String method, FileChannel channel, long size) throws IOException {
        if ("HEAD".equals(method)) {
            exchange.getResponseHeaders().set("Content-Length", Long.toString(size));
            exchange.sendResponseHeaders(200, -1);
            return;
        }
        exchange.sendResponseHeaders(200, size);
        try (InputStream in = Channels.newInputStream(channel);
             OutputStream out = exchange.getResponseBody()) {
            in.transferTo(out);
        }
    }

    private static String contentType(String ext) {
        return switch (ext) {
            case "ogg" -> "audio/ogg";
            case "wav" -> "audio/wav";
            case "mp3" -> "audio/mpeg";
            case "flac" -> "audio/flac";
            default -> "application/octet-stream";
        };
    }
}
