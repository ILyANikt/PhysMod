package com.physmod.ambient.pack;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

/**
 * Self-contained MP3 (MPEG-1/2/2.5 Layer III) metadata probe (5.3a) — no external codec, no
 * {@code ffprobe} process, headless-safe. Parses the first audio frame header for channels / sample
 * rate / bitrate, then derives duration from a Xing/Info VBR frame count when present, falling back
 * to a CBR estimate ({@code audioBytes * 8 / bitrate}) otherwise. ID3v2 (head) and ID3v1 (tail) tags
 * are skipped so they do not pollute the byte-count estimate: the FULL ID3v2 tag is skipped by
 * seeking past its syncsafe size (album art regularly exceeds the 256 KiB head window), and the
 * frame window is read from the true audio start.
 *
 * <p>This is metadata only (duration/channels/sampleRate for the catalog and the client companion);
 * actual MP3 decoding for playback is the client's job (5.3b, mp3spi). Files with no valid Layer III
 * frame throw {@link IOException} so the library scan skips them with a warning, exactly like
 * {@link OggProbe}. Accuracy is sufficient for loop timing / GUI display; a VBR file without a Xing
 * header gets an approximate CBR duration (documented trade-off vs. spawning ffprobe per file).
 */
public final class Mp3Probe {

    private static final int HEAD_WINDOW = 256 * 1024;
    private static final int MAX_SYNC_SCAN = 64 * 1024;

    // Layer III bitrate tables (kbps), indexed by the 4-bit bitrate index; 0 = free/invalid.
    private static final int[] BITRATE_MPEG1_L3 = {0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 0};
    private static final int[] BITRATE_MPEG2_L3 = {0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160, 0};
    private static final int[] RATE_MPEG1 = {44100, 48000, 32000, 0};
    private static final int[] RATE_MPEG2 = {22050, 24000, 16000, 0};
    private static final int[] RATE_MPEG25 = {11025, 12000, 8000, 0};

    private Mp3Probe() {
    }

    public static OggProbe.Result probe(Path file) throws IOException {
        try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "r")) {
            long length = raf.length();
            if (length < 4) {
                throw new IOException("File too small to be MP3: " + file);
            }
            // Skip the FULL ID3v2 tag by seeking past its declared size: album art can exceed
            // HEAD_WINDOW, and clamping the offset to the head window would hide the first frame.
            long audioStart = id3v2End(raf, length);
            if (length - audioStart < 4) {
                throw new IOException("No audio data after ID3v2 tag: " + file);
            }
            byte[] head = new byte[(int) Math.min(length - audioStart, HEAD_WINDOW)];
            raf.seek(audioStart);
            raf.readFully(head);

            int frameStart = findFrame(head, 0);
            if (frameStart < 0) {
                throw new IOException("No valid MPEG Layer III frame found: " + file);
            }

            int b1 = head[frameStart + 1] & 0xFF;
            int b2 = head[frameStart + 2] & 0xFF;
            int b3 = head[frameStart + 3] & 0xFF;
            int versionBits = (b1 >> 3) & 0x03;       // 3=MPEG1, 2=MPEG2, 0=MPEG2.5
            boolean mpeg1 = versionBits == 3;
            int bitrateIndex = (b2 >> 4) & 0x0F;
            int rateIndex = (b2 >> 2) & 0x03;
            int channelMode = (b3 >> 6) & 0x03;        // 3 = mono
            int channels = channelMode == 3 ? 1 : 2;

            int bitrateKbps = (mpeg1 ? BITRATE_MPEG1_L3 : BITRATE_MPEG2_L3)[bitrateIndex];
            int sampleRate = (mpeg1 ? RATE_MPEG1 : versionBits == 2 ? RATE_MPEG2 : RATE_MPEG25)[rateIndex];
            int samplesPerFrame = mpeg1 ? 1152 : 576;
            if (bitrateKbps <= 0 || sampleRate <= 0) {
                throw new IOException("Invalid MP3 frame header (bitrate/rate): " + file);
            }

            double duration = xingDuration(head, frameStart, mpeg1, channels, samplesPerFrame, sampleRate);
            if (duration <= 0.0) {
                long audioBytes = length - audioStart - (hasId3v1(raf, length) ? 128 : 0);
                if (audioBytes > 0) {
                    duration = audioBytes * 8.0 / (bitrateKbps * 1000.0);
                }
            }
            return new OggProbe.Result(channels, sampleRate, duration);
        }
    }

    /**
     * Returns the byte offset just past the ID3v2 tag (0 when absent), parsed from the 10-byte
     * header (syncsafe size + optional footer). NOT clamped to any read window: the caller seeks
     * to this offset, so tags larger than the head window (album art) are fully skipped.
     */
    private static long id3v2End(RandomAccessFile raf, long length) throws IOException {
        if (length < 10) {
            return 0;
        }
        byte[] header = new byte[10];
        raf.seek(0);
        raf.readFully(header);
        if (header[0] != 'I' || header[1] != 'D' || header[2] != '3') {
            return 0;
        }
        int size = ((header[6] & 0x7F) << 21) | ((header[7] & 0x7F) << 14)
                | ((header[8] & 0x7F) << 7) | (header[9] & 0x7F);
        long total = 10L + size;
        if ((header[5] & 0x10) != 0) {
            total += 10; // footer present
        }
        return Math.min(total, length);
    }

    /** Scans for the first valid Layer III frame sync at/after {@code offset}; -1 when none. */
    private static int findFrame(byte[] head, int offset) {
        int limit = Math.min(head.length - 4, offset + MAX_SYNC_SCAN);
        for (int i = Math.max(0, offset); i < limit; i++) {
            if ((head[i] & 0xFF) != 0xFF || (head[i + 1] & 0xE0) != 0xE0) {
                continue;
            }
            int b1 = head[i + 1] & 0xFF;
            int b2 = head[i + 2] & 0xFF;
            int versionBits = (b1 >> 3) & 0x03;
            int layerBits = (b1 >> 1) & 0x03;
            int bitrateIndex = (b2 >> 4) & 0x0F;
            int rateIndex = (b2 >> 2) & 0x03;
            if (versionBits == 1 || layerBits != 1) {
                continue; // reserved version, or not Layer III
            }
            if (bitrateIndex == 0 || bitrateIndex == 15 || rateIndex == 3) {
                continue; // free/bad bitrate or reserved sample rate
            }
            return i;
        }
        return -1;
    }

    /** Duration from a Xing/Info VBR frame count, or 0 when absent/unreadable. */
    private static double xingDuration(byte[] head, int frameStart, boolean mpeg1, int channels,
                                       int samplesPerFrame, int sampleRate) {
        int sideInfo = mpeg1 ? (channels == 1 ? 17 : 32) : (channels == 1 ? 9 : 17);
        int base = frameStart + 4 + sideInfo;
        // The tag sits right after the side information; tolerate a small encoder-dependent shift.
        for (int off = base; off <= base + 32 && off + 12 <= head.length; off++) {
            if (!isTag(head, off, "Xing") && !isTag(head, off, "Info")) {
                continue;
            }
            int flags = readIntBE(head, off + 4);
            if ((flags & 0x01) != 0 && off + 12 <= head.length) {
                long frames = readIntBE(head, off + 8) & 0xFFFFFFFFL;
                if (frames > 0) {
                    return frames * (double) samplesPerFrame / sampleRate;
                }
            }
            return 0.0;
        }
        return 0.0;
    }

    private static boolean hasId3v1(RandomAccessFile raf, long length) throws IOException {
        if (length < 128) {
            return false;
        }
        byte[] tag = new byte[3];
        raf.seek(length - 128);
        raf.readFully(tag);
        return tag[0] == 'T' && tag[1] == 'A' && tag[2] == 'G';
    }

    private static boolean isTag(byte[] buf, int off, String tag) {
        return off + 4 <= buf.length
                && tag.equals(new String(buf, off, 4, StandardCharsets.US_ASCII));
    }

    private static int readIntBE(byte[] buf, int off) {
        return ((buf[off] & 0xFF) << 24) | ((buf[off + 1] & 0xFF) << 16)
                | ((buf[off + 2] & 0xFF) << 8) | (buf[off + 3] & 0xFF);
    }
}