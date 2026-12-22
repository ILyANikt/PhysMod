package com.physmod.ambient.pack;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonSyntaxException;
import com.physmod.PhysMod;
import com.physmod.ambient.pack.SoundTrack.Format;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Server-side ambient sound library: scans {@code frontmine/audio/*.ogg|*.wav|*.mp3|*.flac}
 * (top level, config {@code [ambient] soundDir}) into an immutable {@link Catalog} of
 * {@link SoundTrack}s. There is NO resource pack and NO transcoding — the originals are the
 * only payload; the FrontMine client decodes every format itself.
 *
 * <p>Per-file metadata is probed from the source: OGG via {@link OggProbe}, WAV via {@link WavProbe}
 * (javax.sound header parse), MP3 via {@link Mp3Probe} (MPEG frame-header parser), FLAC via
 * {@link FlacProbe} (STREAMINFO parse). An optional sidecar {@code <basename>.json} may override
 * {@code category} (string), {@code stream} (bool), {@code attenuationDistance} (int) and
 * {@code duration} (seconds, double). A malformed sidecar degrades to defaults with a warning —
 * it never invalidates the track. Files that cannot be probed, whose names sanitize to nothing,
 * whose ids collide, or that exceed the per-file {@link #MAX_FILE_BYTES} cap (matched to the client
 * download cap) are skipped with a warning so one bad file cannot poison the manifest.
 *
 * <p><b>Manifest:</b> every track carries the SHA-1 of its ORIGINAL content plus size/mtime.
 * The S2C manifest ({@code S2CManifestSyncPacket}) is built from these entries; the client
 * compares them against its local {@code frontmine/audio/} folder and HTTP-fetches whatever is
 * missing or stale. The catalog fingerprint hashes id/size/mtime/sha1 of every source and
 * sidecar, so metadata-only edits are detected as library changes too.
 *
 * <p>Scanning runs on the ambient build thread (content hashing of a large library never stalls
 * the tick loop) and is side-effect free apart from creating the audio directory.
 */
public final class SoundLibrary {

    /**
     * Immutable scan result. {@code tracks} is sorted by id; {@code fingerprint} changes with
     * content or metadata; {@code byId} is an immutable id-&gt;track index for O(1) lookups
     * (HTTP {@code /files} original serving).
     */
    public record Catalog(List<SoundTrack> tracks, long totalBytes, String fingerprint, Path directory,
                          Map<String, SoundTrack> byId) {
        public Catalog {
            tracks = List.copyOf(tracks);
            byId = Map.copyOf(byId);
        }

        /** Builds the id index from the track list (ids are unique — the scan skips duplicates). */
        public Catalog(List<SoundTrack> tracks, long totalBytes, String fingerprint, Path directory) {
            this(tracks, totalBytes, fingerprint, directory, indexById(tracks));
        }

        private static Map<String, SoundTrack> indexById(List<SoundTrack> tracks) {
            Map<String, SoundTrack> index = new HashMap<>();
            for (SoundTrack track : tracks) {
                index.put(track.id(), track);
            }
            return index;
        }

        public boolean isEmpty() {
            return tracks.isEmpty();
        }
    }

    private static final Gson GSON = new Gson();
    private static final double STREAM_DURATION_THRESHOLD_SECONDS = 30.0;
    private static final int DEFAULT_ATTENUATION = 16;
    private static final int HASH_BUFFER_BYTES = 65536;
    /**
     * W2 (audio audit): per-file size cap, MUST stay equal to the client download cap
     * ({@code ClientAudioSync.MAX_DOWNLOAD_BYTES} / {@code ClientSoundEngine.MAX_DOWNLOAD_BYTES},
     * 1 GiB). The cumulative {@code maxRawSizeMiB} budget alone let a single &gt;1 GiB WAV pass the
     * scan; the client then refused to download it and the track stayed PERMANENTLY silent.
     * Oversized files are skipped with a warning at scan time (one bad file never poisons the rest).
     */
    public static final long MAX_FILE_BYTES = 1024L * 1024L * 1024L;

    private SoundLibrary() {
    }

    /**
     * Scans the directory, enforcing the per-file {@link #MAX_FILE_BYTES} cap (skip + warn) and the
     * cumulative source size limit while walking.
     *
     * <p>{@code rawMaxBytes} budgets the ORIGINALS (OGG/WAV/MP3/FLAC) — config
     * {@code [ambient] maxRawSizeMiB}. There is no pack limit anymore: nothing is zipped.
     *
     * @throws IOException if the directory cannot be read or the library exceeds {@code rawMaxBytes}
     */
    public static Catalog scan(Path directory, long rawMaxBytes) throws IOException {
        Files.createDirectories(directory);
        List<Path> files;
        try (Stream<Path> list = Files.list(directory)) {
            files = list.filter(Files::isRegularFile)
                    .filter(p -> {
                        String name = p.getFileName().toString().toLowerCase(Locale.ROOT);
                        return name.endsWith(".ogg") || name.endsWith(".wav") || name.endsWith(".mp3")
                                || name.endsWith(".flac");
                    })
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();
        }

        List<SoundTrack> tracks = new ArrayList<>();
        Set<String> usedIds = new HashSet<>();
        long totalBytes = 0;
        StringBuilder fingerprintInput = new StringBuilder();
        for (Path file : files) {
            String fileName = file.getFileName().toString();
            int dot = fileName.lastIndexOf('.');
            if (dot <= 0 || dot == fileName.length() - 1) {
                continue;
            }
            Format format = Format.fromExtension(fileName.substring(dot + 1));
            if (format == null) {
                continue;
            }
            String baseName = fileName.substring(0, dot);
            String id = SoundTrack.sanitizeId(baseName);
            if (id == null) {
                PhysMod.LOGGER.warn("[Ambient] Skipping sound file with unusable name: {}", fileName);
                continue;
            }
            // W2: per-file cap BEFORE probing/hashing (and before the id is claimed) — clients refuse
            // downloads above MAX_FILE_BYTES, so such a file could never play anyway.
            long size = Files.size(file);
            if (size > MAX_FILE_BYTES) {
                PhysMod.LOGGER.warn("[Ambient] Skipping oversized sound file {} ({} bytes > {} MiB per-file cap; "
                        + "clients refuse to download it)", fileName, size, MAX_FILE_BYTES / (1024 * 1024));
                continue;
            }
            if (!usedIds.add(id)) {
                PhysMod.LOGGER.warn("[Ambient] Skipping duplicate track id '{}' (file {})", id, fileName);
                continue;
            }

            OggProbe.Result probe;
            try {
                probe = switch (format) {
                    case OGG -> OggProbe.probe(file);
                    case WAV -> WavProbe.probe(file);
                    case MP3 -> Mp3Probe.probe(file);
                    case FLAC -> FlacProbe.probe(file);
                };
            } catch (IOException e) {
                PhysMod.LOGGER.warn("[Ambient] Skipping invalid {} file {}: {}", format, fileName, e.getMessage());
                continue;
            }

            long mtime = Files.getLastModifiedTime(file).toMillis();
            totalBytes += size;
            if (totalBytes > rawMaxBytes) {
                throw new IOException(String.format(Locale.ROOT,
                        "Ambient sound library exceeds the source size limit (%d MiB)", rawMaxBytes / (1024 * 1024)));
            }
            String sha1 = sha1OfFile(file);

            Path sidecar = directory.resolve(baseName + ".json");
            JsonObject meta = readSidecar(sidecar);
            String category = optString(meta, "category", "ambient");
            int channels = probe.channels();
            boolean stereo = channels == 2;
            double duration = optDouble(meta, "duration", probe.durationSeconds());
            boolean stream = optBoolean(meta, "stream", stereo || duration > STREAM_DURATION_THRESHOLD_SECONDS);
            int attenuation = optInt(meta, "attenuationDistance", DEFAULT_ATTENUATION);

            Path original = file.toAbsolutePath().normalize();
            tracks.add(new SoundTrack(id, original, category, format, channels, probe.sampleRate(),
                    stereo, stream, attenuation, duration, size, mtime, sha1));
            fingerprintInput.append(id).append(':').append(size).append(':').append(mtime)
                    .append(':').append(sha1);
            if (Files.isRegularFile(sidecar)) {
                fingerprintInput.append(":meta:").append(Files.size(sidecar)).append(':')
                        .append(Files.getLastModifiedTime(sidecar).toMillis());
            }
            fingerprintInput.append('\n');
        }

        tracks.sort(Comparator.comparing(SoundTrack::id));
        return new Catalog(tracks, totalBytes, sha1Hex(fingerprintInput.toString()), directory);
    }

    /** Streaming SHA-1 of a file's content (manifest freshness token; background build thread). */
    public static String sha1OfFile(Path file) throws IOException {
        MessageDigest digest = newDigest();
        byte[] buf = new byte[HASH_BUFFER_BYTES];
        try (InputStream in = Files.newInputStream(file)) {
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (n > 0) {
                    digest.update(buf, 0, n);
                }
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static JsonObject readSidecar(Path sidecar) {
        if (!Files.isRegularFile(sidecar)) {
            return null;
        }
        try {
            String text = Files.readString(sidecar, StandardCharsets.UTF_8);
            return GSON.fromJson(text, JsonObject.class);
        } catch (IOException | JsonSyntaxException e) {
            PhysMod.LOGGER.warn("[Ambient] Ignoring malformed metadata sidecar {}: {}", sidecar.getFileName(), e.getMessage());
            return null;
        }
    }

    private static String optString(JsonObject obj, String key, String fallback) {
        try {
            if (obj != null && obj.has(key) && obj.get(key).isJsonPrimitive()) {
                String value = obj.get(key).getAsString();
                if (!value.isBlank()) {
                    return value;
                }
            }
        } catch (RuntimeException ignored) {
            // wrong type -> default
        }
        return fallback;
    }

    private static boolean optBoolean(JsonObject obj, String key, boolean fallback) {
        try {
            if (obj != null && obj.has(key) && obj.get(key).isJsonPrimitive()) {
                return obj.get(key).getAsBoolean();
            }
        } catch (RuntimeException ignored) {
            // wrong type -> default
        }
        return fallback;
    }

    private static int optInt(JsonObject obj, String key, int fallback) {
        try {
            if (obj != null && obj.has(key) && obj.get(key).isJsonPrimitive()) {
                return Math.max(0, obj.get(key).getAsInt());
            }
        } catch (RuntimeException ignored) {
            // wrong type -> default
        }
        return fallback;
    }

    private static double optDouble(JsonObject obj, String key, double fallback) {
        try {
            if (obj != null && obj.has(key) && obj.get(key).isJsonPrimitive()) {
                double value = obj.get(key).getAsDouble();
                if (Double.isFinite(value) && value >= 0.0) {
                    return value;
                }
            }
        } catch (RuntimeException ignored) {
            // wrong type -> default
        }
        return fallback;
    }

    private static MessageDigest newDigest() {
        try {
            return MessageDigest.getInstance("SHA-1");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-1 unavailable", e);
        }
    }

    private static String sha1Hex(String input) {
        return HexFormat.of().formatHex(newDigest().digest(input.getBytes(StandardCharsets.UTF_8)));
    }
}
