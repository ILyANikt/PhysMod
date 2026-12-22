package com.physmod.ambient.pack;

import com.physmod.ambient.content.SoundPlayerBlockEntity;
import org.jetbrains.annotations.Nullable;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * One scanned audio file of the server-side ambient sound library ({@code frontmine/audio/}) plus
 * its derived metadata. There is NO resource pack and NO transcoding: the ORIGINAL file is the
 * only payload, served as-is over HTTP {@code /files/<token>/<id>.<ext>} and mirrored into
 * AutoModpack / the client's local {@code frontmine/audio/} folder. The FrontMine client decodes
 * every format (WAV/MP3/FLAC/OGG) itself via javax.sound.
 *
 * <p>The track {@code id} is the sanitized file base name; it never encodes the format. The
 * manifest entry sent to clients is {@code (id, ext, sizeBytes, sha1)} — the client compares it
 * against its local {@code frontmine/audio/<id>.<ext>} and fetches missing/stale files.
 *
 * <p>Metadata: {@code channels}/{@code sampleRate}/{@code durationSeconds} are probed from the
 * source (OGG headers via {@link OggProbe}, WAV via javax.sound, MP3 via a frame-header parser,
 * FLAC via STREAMINFO). {@code stream} defaults to {@code stereo || duration > 30s} (music
 * heuristic); {@code attenuationDistance} defaults to 16. An optional sidecar
 * {@code <basename>.json} next to the source may override {@code category}, {@code stream},
 * {@code attenuationDistance} and {@code duration}.
 *
 * @param id                sanitized resource-location-safe id ({@code [a-z0-9_.-]+}, ≤64 chars)
 * @param file              absolute path of the ORIGINAL source (.ogg/.wav/.mp3/.flac) on the server
 * @param category          free-form grouping for catalogs/GUI (default {@code ambient},
 *                          clamped to ≤64 UTF-8 bytes — the GUI-sync wire bound)
 * @param format            source container/codec
 * @param channels          probed channel count (1 mono / 2 stereo)
 * @param sampleRate        probed sample rate in Hz (0 if unknown)
 * @param stereo            true for 2-channel files (uniform music), false for mono (positional 3D)
 * @param stream            streaming hint (long/music tracks)
 * @param attenuationDistance positional audibility hint (blocks)
 * @param durationSeconds   probed/overridden duration, 0 if unknown
 * @param sizeBytes         original source file size
 * @param mtime             source last-modified time (millis; library fingerprint input)
 * @param sha1              SHA-1 hex (40 lowercase chars) of the ORIGINAL file content — the
 *                          manifest freshness token compared by the client
 */
public record SoundTrack(String id, Path file, String category, Format format,
                         int channels, int sampleRate, boolean stereo, boolean stream,
                         int attenuationDistance, double durationSeconds, long sizeBytes,
                         long mtime, String sha1) {

    /** Source audio format. The extension is the lowercase name and the HTTP {@code /files} suffix. */
    public enum Format {
        OGG, WAV, MP3, FLAC;

        public String extension() {
            return name().toLowerCase(Locale.ROOT);
        }

        /** Parses a file extension (without dot, case-insensitive); null when unsupported. */
        @Nullable
        public static Format fromExtension(String ext) {
            return switch (ext.toLowerCase(Locale.ROOT)) {
                case "ogg" -> OGG;
                case "wav" -> WAV;
                case "mp3" -> MP3;
                case "flac" -> FLAC;
                default -> null;
            };
        }
    }

    private static final Pattern VALID_ID = Pattern.compile("[a-z0-9_.-]+");

    /**
     * S2 (audio audit): Windows device names are illegal file names on Windows clients REGARDLESS
     * of extension or further dot-suffixes ({@code con.wav}, {@code nul.foo.mp3} cannot be created).
     * The id becomes the client file name {@code <id>.<ext>}, so a base name whose first dot-segment
     * is reserved must be rejected at scan time (lowercase — ids are already lowercased).
     */
    private static final Set<String> WINDOWS_RESERVED_NAMES = Set.of(
            "con", "prn", "aux", "nul",
            "com1", "com2", "com3", "com4", "com5", "com6", "com7", "com8", "com9",
            "lpt1", "lpt2", "lpt3", "lpt4", "lpt5", "lpt6", "lpt7", "lpt8", "lpt9");

    /**
     * Wire bound for the track id — the SAME cap as the GUI/NBT/network id validation
     * ({@link SoundPlayerBlockEntity#MAX_TRACK_ID_LENGTH}) and {@code S2CLibrarySyncPacket}
     * {@code writeUtf(id, 64)}. Ids are ASCII ({@code [a-z0-9_.-]}), so chars == UTF-8 bytes.
     * Vanilla {@code writeUtf} does NOT truncate: an over-long id would throw EncoderException
     * and break the GUI sync, so the scan truncates instead ({@link #sanitizeId(String)}).
     */
    public static final int MAX_ID_LENGTH = SoundPlayerBlockEntity.MAX_TRACK_ID_LENGTH;

    /** Wire bound for the category string ({@code S2CLibrarySyncPacket writeUtf(category, 64)}), in UTF-8 BYTES. */
    public static final int MAX_CATEGORY_BYTES = 64;

    public SoundTrack {
        if (id == null || !VALID_ID.matcher(id).matches()) {
            throw new IllegalArgumentException("Invalid ambient track id: " + id);
        }
        if (id.length() > MAX_ID_LENGTH) {
            throw new IllegalArgumentException("Ambient track id exceeds " + MAX_ID_LENGTH + " chars: " + id);
        }
        category = category == null || category.isBlank() ? "ambient" : truncateUtf8(category, MAX_CATEGORY_BYTES);
        if (format == null) {
            throw new IllegalArgumentException("Null format for track " + id);
        }
        if (attenuationDistance < 0) {
            throw new IllegalArgumentException("Negative attenuation distance for track " + id);
        }
        if (durationSeconds < 0.0 || !Double.isFinite(durationSeconds)) {
            durationSeconds = 0.0;
        }
        if (channels < 1 || channels > 2) {
            channels = 1;
        }
        if (sampleRate < 0) {
            sampleRate = 0;
        }
        sha1 = sha1 == null ? "" : sha1;
    }

    /** Lowercase extension of the ORIGINAL source, used by the HTTP {@code /files} endpoint. */
    public String fileExtension() {
        return format.extension();
    }

    /** File name of the original inside {@code frontmine/audio/} (server AND client): {@code <id>.<ext>}. */
    public String fileName() {
        return id + "." + fileExtension();
    }

    /**
     * Sanitizes a file base name into a valid id; returns null when nothing usable remains.
     * Truncates to {@link #MAX_ID_LENGTH} chars (the GUI-sync wire bound) so an over-long file
     * name can never make {@code writeUtf(id, 64)} throw; truncation collisions are handled by
     * the scan's duplicate-id skip. Also rejects Windows reserved device base names (S2):
     * {@code con}/{@code nul}/{@code aux}/{@code com1..9}/{@code lpt1..9} (first dot-segment)
     * can never become a creatable client file name on Windows.
     */
    public static String sanitizeId(String baseName) {
        String cleaned = baseName.toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9_.-]", "_");
        cleaned = cleaned.replaceAll("^_+|_+$", "");
        if (cleaned.length() > MAX_ID_LENGTH) {
            cleaned = cleaned.substring(0, MAX_ID_LENGTH).replaceAll("_+$", "");
        }
        if (cleaned.isEmpty()) {
            return null;
        }
        final int firstDot = cleaned.indexOf('.');
        final String deviceSegment = firstDot < 0 ? cleaned : cleaned.substring(0, firstDot);
        if (WINDOWS_RESERVED_NAMES.contains(deviceSegment)) {
            return null;
        }
        return cleaned;
    }

    /**
     * Truncates a string to at most {@code maxBytes} UTF-8 bytes WITHOUT splitting a multi-byte
     * code point (e.g. Cyrillic category names from a sidecar). Returns the input unchanged when
     * it already fits.
     */
    private static String truncateUtf8(String value, int maxBytes) {
        if (value.getBytes(StandardCharsets.UTF_8).length <= maxBytes) {
            return value;
        }
        int bytes = 0;
        int end = 0;
        for (int i = 0; i < value.length(); ) {
            int codePoint = value.codePointAt(i);
            int cpBytes = codePoint <= 0x7F ? 1 : codePoint <= 0x7FF ? 2 : codePoint <= 0xFFFF ? 3 : 4;
            if (bytes + cpBytes > maxBytes) {
                break;
            }
            bytes += cpBytes;
            i += Character.charCount(codePoint);
            end = i;
        }
        return value.substring(0, end);
    }
}
