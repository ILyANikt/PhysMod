package com.physmod.ambient.pack;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

/**
 * Minimal read-only OGG Vorbis header probe (pure Java, no external tools; one of the four
 * library format probes alongside {@link WavProbe}/{@link Mp3Probe}/{@link FlacProbe}).
 *
 * <p>Reads the first OGG page to locate the Vorbis identification header (packet type 0x01 +
 * "vorbis"): channel count at packet offset 11, sample rate (uint32 LE) at offset 12. Duration is
 * derived from the granule position of the LAST OGG page (total PCM samples / sample rate); the
 * last page is located by scanning the file tail for an "OggS" capture whose computed page end
 * lands exactly on EOF. Malformed/unsupported files throw {@link IOException} so the library scan
 * can skip them with a warning instead of poisoning the manifest.
 */
public final class OggProbe {

    /** Probed audio facts; {@code durationSeconds} is 0 when the granule position is unavailable. */
    public record Result(int channels, int sampleRate, double durationSeconds) {
    }

    private static final int HEAD_WINDOW = 8192;
    private static final int TAIL_WINDOW = 65800; // max OGG page ~65307 bytes + header margin

    private OggProbe() {
    }

    public static Result probe(Path file) throws IOException {
        try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "r")) {
            long length = raf.length();
            if (length < 64) {
                throw new IOException("File too small to be OGG Vorbis: " + file);
            }

            // --- First page -> identification header ---
            byte[] head = new byte[(int) Math.min(length, HEAD_WINDOW)];
            raf.seek(0);
            raf.readFully(head);
            if (!isCapture(head, 0)) {
                throw new IOException("Missing OGG capture pattern: " + file);
            }
            int segCount = head[26] & 0xFF;
            int dataStart = 27 + segCount;
            if (dataStart + 16 > head.length) {
                throw new IOException("Truncated first OGG page: " + file);
            }
            int packetLen = 0;
            for (int i = 0; i < segCount; i++) {
                int seg = head[27 + i] & 0xFF;
                packetLen += seg;
                if (seg < 255) {
                    break;
                }
            }
            if (packetLen < 16 || dataStart + packetLen > head.length) {
                throw new IOException("Truncated Vorbis identification header: " + file);
            }
            if (head[dataStart] != 0x01
                    || !"vorbis".equals(new String(head, dataStart + 1, 6, StandardCharsets.US_ASCII))) {
                throw new IOException("First packet is not a Vorbis identification header: " + file);
            }
            int channels = head[dataStart + 11] & 0xFF;
            int sampleRate = readIntLE(head, dataStart + 12);
            if (channels < 1 || channels > 2) {
                throw new IOException("Unsupported channel count " + channels + " (playback needs mono/stereo): " + file);
            }
            if (sampleRate <= 0) {
                throw new IOException("Invalid sample rate " + sampleRate + ": " + file);
            }

            // --- Last page -> granule position -> duration ---
            double duration = 0.0;
            int tailLen = (int) Math.min(length, TAIL_WINDOW);
            byte[] tail = new byte[tailLen];
            long tailStart = length - tailLen;
            raf.seek(tailStart);
            raf.readFully(tail);
            for (int i = tailLen - 27; i >= 0; i--) {
                if (!isCapture(tail, i) || tail[i + 4] != 0) {
                    continue;
                }
                int segs = tail[i + 26] & 0xFF;
                if (i + 27 + segs > tailLen) {
                    continue;
                }
                int body = 0;
                for (int s = 0; s < segs; s++) {
                    body += tail[i + 27 + s] & 0xFF;
                }
                long pageEnd = tailStart + i + 27 + segs + body;
                if (pageEnd != length) {
                    continue; // not the final page (or a false capture inside packet data)
                }
                long granule = readLongLE(tail, i + 6);
                if (granule > 0) {
                    duration = granule / (double) sampleRate;
                }
                break;
            }
            return new Result(channels, sampleRate, duration);
        }
    }

    private static boolean isCapture(byte[] buf, int off) {
        return off + 4 <= buf.length
                && buf[off] == 'O' && buf[off + 1] == 'g' && buf[off + 2] == 'g' && buf[off + 3] == 'S';
    }

    private static int readIntLE(byte[] buf, int off) {
        return (buf[off] & 0xFF) | (buf[off + 1] & 0xFF) << 8 | (buf[off + 2] & 0xFF) << 16 | (buf[off + 3] & 0xFF) << 24;
    }

    private static long readLongLE(byte[] buf, int off) {
        return (readIntLE(buf, off) & 0xFFFFFFFFL) | ((long) readIntLE(buf, off + 4) << 32);
    }
}