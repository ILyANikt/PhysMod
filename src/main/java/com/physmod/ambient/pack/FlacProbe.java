package com.physmod.ambient.pack;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

/**
 * Self-contained FLAC metadata probe (round 3 B8) — pure-Java header parse, no external tools,
 * headless-safe (same pattern as {@link OggProbe}/{@link WavProbe}/{@link Mp3Probe}).
 *
 * <p>Parses the mandatory STREAMINFO metadata block (type 0, 34 bytes): sample rate (20 bits),
 * channel count (3 bits + 1) and total sample count (36 bits) → duration = totalSamples / rate
 * (0 when the encoder left the count unknown). An optional ID3v2 tag prepended to the {@code fLaC}
 * magic is skipped by seeking past its syncsafe size (album art can be large). Malformed files
 * throw {@link IOException} so the library scan skips them with a warning instead of poisoning the
 * manifest.
 *
 * <p>This is metadata only; actual FLAC decoding happens on the CLIENT (jflac via the javax.sound
 * engine) — there is no server transcode. Like the OGG probe, surround files (&gt;2
 * channels) are rejected — playback needs mono/stereo.
 */
public final class FlacProbe {

    private static final int STREAMINFO_BYTES = 34;
    /** Safety bound on the metadata-block walk (STREAMINFO is first per spec; be lenient but bounded). */
    private static final int MAX_METADATA_BLOCKS = 64;

    private FlacProbe() {
    }

    public static OggProbe.Result probe(Path file) throws IOException {
        try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "r")) {
            long length = raf.length();
            if (length < 8) {
                throw new IOException("File too small to be FLAC: " + file);
            }
            long start = id3v2End(raf, length);
            if (length - start < 8) {
                throw new IOException("No FLAC data after ID3v2 tag: " + file);
            }
            byte[] magic = new byte[4];
            raf.seek(start);
            raf.readFully(magic);
            if (!"fLaC".equals(new String(magic, StandardCharsets.US_ASCII))) {
                throw new IOException("Missing fLaC capture pattern: " + file);
            }

            long pos = start + 4;
            for (int block = 0; block < MAX_METADATA_BLOCKS; block++) {
                if (pos + 4 > length) {
                    throw new IOException("Truncated FLAC metadata block header: " + file);
                }
                byte[] header = new byte[4];
                raf.seek(pos);
                raf.readFully(header);
                boolean last = (header[0] & 0x80) != 0;
                int type = header[0] & 0x7F;
                int size = ((header[1] & 0xFF) << 16) | ((header[2] & 0xFF) << 8) | (header[3] & 0xFF);
                if (type == 0) { // STREAMINFO
                    if (size < STREAMINFO_BYTES || pos + 4 + size > length) {
                        throw new IOException("Truncated FLAC STREAMINFO block: " + file);
                    }
                    byte[] si = new byte[STREAMINFO_BYTES];
                    raf.seek(pos + 4);
                    raf.readFully(si);
                    // Bytes 10..17: sampleRate(20) | channels-1(3) | bps-1(5) | totalSamples(36)
                    int sampleRate = ((si[10] & 0xFF) << 12) | ((si[11] & 0xFF) << 4) | ((si[12] & 0xFF) >> 4);
                    int channels = ((si[12] >> 1) & 0x07) + 1;
                    long totalSamples = ((long) (si[13] & 0x0F) << 32)
                            | ((si[14] & 0xFFL) << 24) | ((si[15] & 0xFFL) << 16)
                            | ((si[16] & 0xFFL) << 8) | (si[17] & 0xFFL);
                    if (sampleRate <= 0) {
                        throw new IOException("Invalid FLAC sample rate " + sampleRate + ": " + file);
                    }
                    if (channels < 1 || channels > 2) {
                        throw new IOException("Unsupported FLAC channel count " + channels
                                + " (playback needs mono/stereo): " + file);
                    }
                    double duration = totalSamples > 0 ? totalSamples / (double) sampleRate : 0.0;
                    return new OggProbe.Result(channels, sampleRate, duration);
                }
                pos += 4L + size;
                if (last) {
                    break;
                }
            }
            throw new IOException("No FLAC STREAMINFO block found: " + file);
        }
    }

    /**
     * Byte offset just past an optional prepended ID3v2 tag (0 when absent), parsed from the
     * 10-byte header (syncsafe size + optional footer) — same approach as {@code Mp3Probe}.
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
}