package com.physmod.postfx.pack;

import com.physmod.PhysMod;
import com.physmod.ambient.pack.SoundLibrary;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Immutable catalog of server-side custom PostFX assets under {@code frontmine/postfx/}:
 * <ul>
 *   <li>{@code shaders/*.fsh} (custom GLSL {@code #version 150} fragment passes, ≤ 256 KiB)</li>
 *   <li>{@code overlays/*.png} (fullscreen RGBA overlays, ≤ 8 MiB)</li>
 *   <li>{@code luts/*.png} (horizontal 2D-strip 3D LUTs, ≤ 4 MiB)</li>
 *   <li>{@code skyboxes/*.png} (equirectangular custom skybox panoramas, ≤ 16 MiB)</li>
 * </ul>
 *
 * <p>Dedicated-server safe (zero client imports). Reuses {@link SoundLibrary#sha1OfFile(Path)}
 * verbatim for streaming per-file SHA-1 digests.
 */
public final class PostFxAssetCatalog {

    public static final int MAX_ASSETS = 256;
    public static final int MAX_ID_LENGTH = 64;
    public static final int MAX_KEY_LENGTH = 96;
    public static final long MAX_ANY_ASSET_BYTES = 16L * 1024L * 1024L;

    private static final Pattern VALID_ID = Pattern.compile("[a-z0-9_-]{1," + MAX_ID_LENGTH + "}");
    private static final Pattern VALID_SHA1 = Pattern.compile("[0-9a-f]{40}");
    private static final Set<String> WINDOWS_RESERVED = Set.of(
            "con", "prn", "aux", "nul",
            "com1", "com2", "com3", "com4", "com5", "com6", "com7", "com8", "com9",
            "lpt1", "lpt2", "lpt3", "lpt4", "lpt5", "lpt6", "lpt7", "lpt8", "lpt9"
    );

    public enum AssetKind {
        SHADER((byte) 0, "shaders", ".fsh", 256 * 1024),
        OVERLAY((byte) 1, "overlays", ".png", 8 * 1024 * 1024),
        LUT((byte) 2, "luts", ".png", 4 * 1024 * 1024),
        SKYBOX((byte) 3, "skyboxes", ".png", 16 * 1024 * 1024);

        private final byte kindId;
        private final String folderName;
        private final String extension;
        private final long maxSizeBytes;

        AssetKind(final byte kindId, final String folderName, final String extension, final long maxSizeBytes) {
            this.kindId = kindId;
            this.folderName = folderName;
            this.extension = extension;
            this.maxSizeBytes = maxSizeBytes;
        }

        public byte kindId() {
            return this.kindId;
        }

        public String folderName() {
            return this.folderName;
        }

        public String extension() {
            return this.extension;
        }

        public long maxSizeBytes() {
            return this.maxSizeBytes;
        }

        @Nullable
        public static AssetKind fromId(final byte id) {
            for (final AssetKind k : values()) {
                if (k.kindId == id) {
                    return k;
                }
            }
            return null;
        }

        @Nullable
        public static AssetKind fromFolder(final String folder) {
            if (folder == null) {
                return null;
            }
            for (final AssetKind k : values()) {
                if (k.folderName.equals(folder)) {
                    return k;
                }
            }
            return null;
        }
    }

    /** Single scanned asset entry with sanitized id, canonical relative key, size, SHA-1, and disk path. */
    public record AssetEntry(
            AssetKind kind,
            String id,
            String relativeKey,
            long sizeBytes,
            String sha1,
            Path diskPath
    ) {
    }

    /** Immutable snapshot of a full {@code frontmine/postfx/} scan. */
    public record Catalog(
            List<AssetEntry> entries,
            Map<String, AssetEntry> byKey,
            String fingerprint,
            Path rootDir,
            int shaderCount,
            int overlayCount,
            int lutCount,
            int skyboxCount,
            long totalBytes
    ) {
        public Catalog {
            entries = List.copyOf(entries);
            byKey = Map.copyOf(byKey);
        }

        @Nullable
        public AssetEntry byKey(@Nullable final String relativeKey) {
            if (relativeKey == null || relativeKey.isEmpty()) {
                return null;
            }
            return this.byKey.get(relativeKey);
        }

        public List<String> idsOf(final AssetKind kind) {
            if (kind == null || this.entries.isEmpty()) {
                return List.of();
            }
            final List<String> out = new ArrayList<>();
            for (final AssetEntry e : this.entries) {
                if (e.kind() == kind) {
                    out.add(e.id());
                }
            }
            return out;
        }

        public boolean isEmpty() {
            return this.entries.isEmpty();
        }

        public int size() {
            return this.entries.size();
        }

        public static Catalog empty(final Path rootDir) {
            return new Catalog(List.of(), Map.of(), sha1Hex(""), rootDir, 0, 0, 0, 0, 0L);
        }
    }

    private PostFxAssetCatalog() {
    }

    /**
     * Sanitizes a raw file base name into a safe asset id ({@code [a-z0-9_-]}, ≤ 64 chars, no
     * extension, no Windows reserved device names). Returns {@code ""} if unusable.
     */
    public static String sanitizeId(@Nullable final String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        final String lower = raw.trim().toLowerCase(Locale.ROOT);
        final StringBuilder sb = new StringBuilder(Math.min(lower.length(), MAX_ID_LENGTH));
        for (int i = 0; i < lower.length() && sb.length() < MAX_ID_LENGTH; i++) {
            final char c = lower.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '-') {
                sb.append(c);
            } else if (c == ' ' || c == '.') {
                sb.append('_');
            }
        }
        final String out = sb.toString();
        if (out.isEmpty() || WINDOWS_RESERVED.contains(out)) {
            return "";
        }
        return out;
    }

    /** Strict check that an already-sanitized id contains only {@code [a-z0-9_-]} and is safe on Windows/POSIX. */
    public static boolean isValidId(@Nullable final String id) {
        return id != null && VALID_ID.matcher(id).matches() && !WINDOWS_RESERVED.contains(id);
    }

    /** Strict check that a SHA-1 string is 40 lowercase hex chars. */
    public static boolean isValidSha1(@Nullable final String sha1) {
        return sha1 != null && VALID_SHA1.matcher(sha1).matches();
    }

    /** Builds the canonical relative key {@code <folder>/<id><ext>} (e.g. {@code shaders/rain.fsh}). */
    public static String makeKey(final AssetKind kind, final String id) {
        return kind.folderName() + "/" + id + kind.extension();
    }

    /** Validates that a wire key strictly matches {@code <folder>/<validId><ext>} with no traversal. */
    public static boolean isValidKey(@Nullable final String key) {
        if (key == null || key.isEmpty() || key.length() > MAX_KEY_LENGTH) {
            return false;
        }
        final int slash = key.indexOf('/');
        if (slash <= 0 || slash != key.lastIndexOf('/')) {
            return false;
        }
        final AssetKind kind = AssetKind.fromFolder(key.substring(0, slash));
        if (kind == null) {
            return false;
        }
        final String file = key.substring(slash + 1);
        if (!file.endsWith(kind.extension())) {
            return false;
        }
        final String id = file.substring(0, file.length() - kind.extension().length());
        return isValidId(id) && key.equals(makeKey(kind, id));
    }

    /** Ensures {@code rootDir/{shaders,overlays,luts}} exist on disk. */
    public static void ensureDirectories(final Path rootDir) throws IOException {
        Files.createDirectories(rootDir);
        for (final AssetKind kind : AssetKind.values()) {
            Files.createDirectories(rootDir.resolve(kind.folderName()));
        }
    }

    /**
     * Scans {@code rootDir/{shaders,overlays,luts}} (flat regular files matching each kind's
     * extension and max size), computes per-file SHA-1 via {@link SoundLibrary#sha1OfFile(Path)},
     * sorts deterministically by {@code relativeKey}, caps at {@value #MAX_ASSETS}, and computes
     * the combined catalog SHA-1 fingerprint.
     */
    public static Catalog scan(final Path rootDir) throws IOException {
        final Path normalizedRoot = rootDir.toAbsolutePath().normalize();
        ensureDirectories(normalizedRoot);

        final List<AssetEntry> entries = new ArrayList<>();
        final Set<String> seenKeys = new HashSet<>();
        int shaders = 0;
        int overlays = 0;
        int luts = 0;
        int skyboxes = 0;
        long totalBytes = 0L;
        boolean capWarned = false;

        for (final AssetKind kind : AssetKind.values()) {
            final Path subDir = normalizedRoot.resolve(kind.folderName());
            final List<Path> files;
            try (Stream<Path> stream = Files.list(subDir)) {
                files = stream
                        .filter(Files::isRegularFile)
                        .sorted(Comparator.comparing(p -> p.getFileName().toString().toLowerCase(Locale.ROOT)))
                        .toList();
            }

            final String ext = kind.extension();
            for (final Path file : files) {
                if (entries.size() >= MAX_ASSETS) {
                    if (!capWarned) {
                        capWarned = true;
                        PhysMod.LOGGER.warn("[PostFX] Asset cap reached (max {} files) — remaining files under {} skipped.",
                                MAX_ASSETS, normalizedRoot);
                    }
                    break;
                }
                final String fileName = file.getFileName().toString();
                final String lowerName = fileName.toLowerCase(Locale.ROOT);
                if (!lowerName.endsWith(ext) || fileName.length() <= ext.length()) {
                    continue; // ignore .txt templates, temp files, unrelated extensions
                }
                final String baseName = fileName.substring(0, fileName.length() - ext.length());
                final String id = sanitizeId(baseName);
                if (!isValidId(id)) {
                    PhysMod.LOGGER.warn("[PostFX] Skipping {} file with unusable name: {}", kind.folderName(), fileName);
                    continue;
                }
                final String relativeKey = makeKey(kind, id);
                if (!seenKeys.add(relativeKey)) {
                    PhysMod.LOGGER.warn("[PostFX] Skipping duplicate asset id '{}' in {} (file {})",
                            id, kind.folderName(), fileName);
                    continue;
                }
                final long size;
                try {
                    size = Files.size(file);
                } catch (final IOException e) {
                    PhysMod.LOGGER.warn("[PostFX] Could not stat {}: {}", relativeKey, e.toString());
                    continue;
                }
                if (size <= 0L) {
                    PhysMod.LOGGER.warn("[PostFX] Skipping empty asset file: {}", relativeKey);
                    continue;
                }
                if (size > kind.maxSizeBytes()) {
                    PhysMod.LOGGER.warn("[PostFX] Skipping oversized {} asset {} ({} bytes > {} bytes cap)",
                            kind.folderName(), fileName, size, kind.maxSizeBytes());
                    continue;
                }
                final String sha1;
                try {
                    sha1 = SoundLibrary.sha1OfFile(file);
                } catch (final IOException e) {
                    PhysMod.LOGGER.warn("[PostFX] Could not hash {}: {}", relativeKey, e.toString());
                    continue;
                }
                final Path absPath = file.toAbsolutePath().normalize();
                entries.add(new AssetEntry(kind, id, relativeKey, size, sha1, absPath));
                totalBytes += size;
                switch (kind) {
                    case SHADER -> shaders++;
                    case OVERLAY -> overlays++;
                    case LUT -> luts++;
                    case SKYBOX -> skyboxes++;
                }
            }
        }

        entries.sort(Comparator.comparing(AssetEntry::relativeKey));
        final Map<String, AssetEntry> byKey = new HashMap<>(entries.size() * 2);
        final StringBuilder fpBuilder = new StringBuilder(entries.size() * 64);
        for (final AssetEntry e : entries) {
            byKey.put(e.relativeKey(), e);
            fpBuilder.append(e.relativeKey())
                    .append(':')
                    .append(e.sizeBytes())
                    .append(':')
                    .append(e.sha1())
                    .append('\n');
        }
        final String fingerprint = sha1Hex(fpBuilder.toString());
        return new Catalog(entries, byKey, fingerprint, normalizedRoot, shaders, overlays, luts, skyboxes, totalBytes);
    }

    private static String sha1Hex(final String input) {
        try {
            final MessageDigest digest = MessageDigest.getInstance("SHA-1");
            return HexFormat.of().formatHex(digest.digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (final NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-1 unavailable", e);
        }
    }
}
