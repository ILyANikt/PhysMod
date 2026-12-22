package com.physmod.ambient;

import com.physmod.ambient.pack.AudioDecode;
import com.physmod.ambient.pack.SoundTrack;

import javax.sound.sampled.AudioFileFormat;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Locale;

/**
 * Standalone HEADLESS regression test for the hybrid resume fix (audit W1).
 *
 * <p>Run: {@code gradlew resumeTest} (no Minecraft launch, no audio device — decode-only).
 * Generates deterministic fixtures and decodes them through the REAL
 * {@link AudioDecode#openPcm16}:
 * <ul>
 *   <li>24-bit stereo WAV (javax.sound write/read — exercises the {@code Pcm16Stream} normalizer);</li>
 *   <li>16-bit and 24-bit stereo FLAC (hand-built VERBATIM-subframe stream with valid CRC-8/CRC-16 —
 *       exercises jflac's {@code Flac2PcmAudioInputStream}, whose {@code skip()} always throws);</li>
 *   <li>MP3 (silent MPEG-1 Layer III frames + ID3v2 padding tag — exercises mp3spi's
 *       {@code DecodedMpegAudioInputStream}, whose {@code skip()} overshoots ~10x into EOF).</li>
 * </ul>
 *
 * <p>OGG decode (jorbis) is exercised through the optional real-file arguments (the embedded
 * Vorbis ENCODER was removed with the resource pack, so no synthetic OGG fixture is generated).
 *
 * <p>For each fixture it asserts that {@link AudioDecode#discardPcmFrames} (the read-and-discard
 * resume seek now used by {@code ClientSoundEngine}) lands BYTE-EXACTLY on the same samples as a
 * full decode sliced at the offset — at offsets 1, total/3 and total-1 — and that overshooting EOF
 * is graceful. It also demonstrates that the LEGACY {@code skipFully} path is broken on these
 * formats (regression evidence for why the fix exists).
 *
 * <p>Optional: pass real audio file paths to run the same checks on them, e.g.
 * {@code gradlew resumeTest -PresumeTestArgs="C:\music\real.mp3 C:\music\real.flac"}.
 */
public final class AudioResumeTest {

    private static final float RATE = 44100.0F;
    private static final int CHANNELS = 2;

    public static void main(String[] args) throws Exception {
        final Path dir = Files.createTempDirectory("frontmine-resume-test");
        int failures = 0;
        try {
            final Path wav24 = dir.resolve("sine24.wav");
            writeWav24(wav24);
            final Path flac16 = dir.resolve("sine16.flac");
            writeFlac(flac16, 16);
            final Path flac24 = dir.resolve("sine24.flac");
            writeFlac(flac24, 24);
            final Path mp3 = dir.resolve("silence.mp3");
            writeMp3(mp3);

            failures += check("WAV 24-bit stereo", wav24, SoundTrack.Format.WAV, true);
            failures += check("FLAC 16-bit stereo", flac16, SoundTrack.Format.FLAC, true);
            failures += check("FLAC 24-bit stereo", flac24, SoundTrack.Format.FLAC, true);
            failures += check("MP3 (silent frames + ID3v2)", mp3, SoundTrack.Format.MP3, true);

            // Optional real files: same byte-exact resume checks (old-path brokenness not asserted
            // for WAV/OGG — their legacy skip() path can legitimately work).
            for (final String arg : args) {
                final Path file = Path.of(arg);
                final String name = file.getFileName().toString();
                final int dot = name.lastIndexOf('.');
                final SoundTrack.Format format = dot < 0 ? null
                        : SoundTrack.Format.fromExtension(name.substring(dot + 1).toLowerCase(Locale.ROOT));
                if (format == null || !Files.isRegularFile(file)) {
                    System.out.println("SKIP arg (not a WAV/MP3/FLAC/OGG file): " + arg);
                    continue;
                }
                failures += check("REAL " + name, file, format,
                        format != SoundTrack.Format.WAV && format != SoundTrack.Format.OGG);
            }
        } finally {
            try (var walk = Files.walk(dir)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try {
                        Files.deleteIfExists(p);
                    } catch (IOException ignored) {
                        // best effort
                    }
                });
            }
        }
        if (failures > 0) {
            System.out.println("RESUME TEST FAILED (" + failures + " fixture(s))");
            System.exit(1);
        }
        System.out.println("ALL RESUME TESTS PASSED");
    }

    // ------------------------------------------------------------------
    // Checks
    // ------------------------------------------------------------------

    /** @return 0 on pass, 1 on failure. */
    private static int check(final String name, final Path file, final SoundTrack.Format format,
                             final boolean expectOldBroken) throws Exception {
        final byte[] full;
        final int frameSize;
        try (AudioInputStream pcm = AudioDecode.openPcm16(file, format)) {
            frameSize = pcm.getFormat().getFrameSize();
            full = drain(pcm);
        }
        if (full.length == 0 || frameSize != CHANNELS * 2 || full.length % frameSize != 0) {
            System.out.println("FAIL " + name + ": bad full decode (bytes=" + full.length
                    + ", frameSize=" + frameSize + ")");
            return 1;
        }
        final long totalFrames = full.length / frameSize;
        final long[] offsets = {1L, totalFrames / 3, totalFrames - 1};
        for (final long k : offsets) {
            if (k <= 0 || k >= totalFrames) {
                continue;
            }
            final byte[] tail;
            try (AudioInputStream pcm = AudioDecode.openPcm16(file, format)) {
                AudioDecode.discardPcmFrames(pcm, k);
                tail = drain(pcm);
            }
            final byte[] want = Arrays.copyOfRange(full, (int) (k * frameSize), full.length);
            if (!Arrays.equals(tail, want)) {
                System.out.println("FAIL " + name + ": resume offset " + k + " -> tail " + tail.length
                        + " B != expected " + want.length + " B (byte-exact mismatch)");
                return 1;
            }
        }
        // Overshooting EOF must be graceful (no exception, empty remainder).
        try (AudioInputStream pcm = AudioDecode.openPcm16(file, format)) {
            AudioDecode.discardPcmFrames(pcm, totalFrames + 1000);
            if (drain(pcm).length != 0) {
                System.out.println("FAIL " + name + ": data after EOF overshoot");
                return 1;
            }
        }
        // Regression evidence: the LEGACY skipFully path must be broken on these providers.
        final String old = oldPathOutcome(file, format, totalFrames / 3, full, frameSize);
        System.out.println("PASS " + name + " (" + totalFrames + " frames, ~"
                + String.format(Locale.ROOT, "%.2f", totalFrames / RATE) + "s; legacy skip(): " + old + ")");
        if (expectOldBroken && old.startsWith("MATCH")) {
            System.out.println("FAIL " + name + ": legacy skip path unexpectedly correct — re-investigate");
            return 1;
        }
        return 0;
    }

    private static String oldPathOutcome(final Path file, final SoundTrack.Format format, final long k,
                                         final byte[] full, final int frameSize) {
        try (AudioInputStream pcm = AudioDecode.openPcm16(file, format)) {
            AudioDecode.skipFully(pcm, k * frameSize);
            final byte[] tail = drain(pcm);
            final byte[] want = Arrays.copyOfRange(full, (int) (k * frameSize), full.length);
            if (Arrays.equals(tail, want)) {
                return "MATCH (unexpected)";
            }
            return tail.length != want.length
                    ? "broken: tail " + tail.length + " B vs expected " + want.length + " B"
                    : "broken: same length, desynced samples";
        } catch (Throwable t) {
            return "threw " + t.getClass().getSimpleName() + ": " + t.getMessage();
        }
    }

    private static byte[] drain(final AudioInputStream in) throws IOException {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        final byte[] buf = new byte[65536];
        while (true) {
            final int n = in.read(buf);
            if (n < 0) {
                break;
            }
            if (n > 0) {
                out.write(buf, 0, n);
            }
        }
        return out.toByteArray();
    }

    // ------------------------------------------------------------------
    // Deterministic fixtures
    // ------------------------------------------------------------------

    /** Same two-sine waveform for every fixture (per-channel), scaled to the target bit depth. */
    private static int sample(final int channel, final int i, final int bits) {
        final double max = (1L << (bits - 1)) - 1;
        final double t = 2.0 * Math.PI * i / RATE;
        final double f1 = channel == 0 ? 440.0 : 660.0;
        final double f2 = channel == 0 ? 1320.0 : 880.0;
        return (int) (Math.sin(t * f1) * 0.55 * max + Math.sin(t * f2) * 0.20 * max);
    }

    /** 1-second 24-bit stereo LE WAV via javax.sound (exercises the Pcm16Stream 24->16 normalizer). */
    private static void writeWav24(final Path file) throws Exception {
        final int frames = 44100;
        final byte[] data = new byte[frames * CHANNELS * 3];
        for (int i = 0; i < frames; i++) {
            for (int c = 0; c < CHANNELS; c++) {
                final int v = sample(c, i, 24);
                final int o = (i * CHANNELS + c) * 3;
                data[o] = (byte) (v & 0xFF);
                data[o + 1] = (byte) ((v >> 8) & 0xFF);
                data[o + 2] = (byte) ((v >> 16) & 0xFF);
            }
        }
        final AudioFormat fmt = new AudioFormat(AudioFormat.Encoding.PCM_SIGNED, RATE, 24, CHANNELS,
                CHANNELS * 3, RATE, false);
        try (AudioInputStream ais = new AudioInputStream(new ByteArrayInputStream(data), fmt, frames)) {
            AudioSystem.write(ais, AudioFileFormat.Type.WAVE, file.toFile());
        }
    }

    /**
     * Minimal spec-valid FLAC: STREAMINFO + fixed-blocksize frames with VERBATIM subframes (unencoded
     * samples), correct CRC-8 (header) and CRC-16 (frame). jflac decodes it like any real FLAC file.
     */
    private static void writeFlac(final Path file, final int bits) throws Exception {
        final int blockSize = 1024;
        final int numFrames = 64;
        final long totalSamples = (long) blockSize * numFrames;

        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(new byte[]{'f', 'L', 'a', 'C'});
        // STREAMINFO metadata block, length 34. NOT marked last: jflac's FlacAudioFileReader consumes
        // STREAMINFO itself, then Flac2PcmAudioInputStream.initDecoder reads the REMAINING metadata
        // blocks — a trailing PADDING block (as in real files) terminates that pass before the audio.
        out.write(0x00);
        out.write(new byte[]{0, 0, 34});
        final ByteArrayOutputStream si = new ByteArrayOutputStream();
        writeShortBE(si, blockSize);              // min blocksize
        writeShortBE(si, blockSize);              // max blocksize
        si.write(new byte[]{0, 0, 0});            // min framesize (unknown)
        si.write(new byte[]{0, 0, 0});            // max framesize (unknown)
        final long packed = ((long) RATE << 44) | ((long) (CHANNELS - 1) << 41)
                | ((long) (bits - 1) << 36) | totalSamples;
        for (int s = 56; s >= 0; s -= 8) {
            si.write((int) ((packed >> s) & 0xFF));
        }
        si.write(new byte[16]);                   // MD5 (unknown)
        out.write(si.toByteArray());
        // PADDING block (type 1), marked last, 16 zero bytes.
        out.write(0x81);
        out.write(new byte[]{0, 0, 16});
        out.write(new byte[16]);

        final int sizeCode = bits == 16 ? 0b100 : 0b110; // 16 / 24 bits
        for (int f = 0; f < numFrames; f++) {
            final ByteArrayOutputStream frame = new ByteArrayOutputStream();
            // Frame header: sync 0xFFF8 (fixed blocksize), blocksize code 1010 (1024) + rate code
            // 1001 (44100), stereo-independent (0001) + sample-size code, UTF-8 frame number (<128).
            frame.write(new byte[]{(byte) 0xFF, (byte) 0xF8, (byte) 0xA9,
                    (byte) ((0b0001 << 4) | (sizeCode << 1)), (byte) f});
            frame.write(crc8(frame.toByteArray()));
            for (int c = 0; c < CHANNELS; c++) {
                frame.write(0x02); // subframe header: 0 | VERBATIM (000001) | no wasted bits
                for (int i = 0; i < blockSize; i++) {
                    final int v = sample(c, f * blockSize + i, bits) & ((1 << bits) - 1);
                    for (int s = bits - 8; s >= 0; s -= 8) {
                        frame.write((v >> s) & 0xFF); // MSB-first (FLAC is big-endian)
                    }
                }
            }
            final byte[] body = frame.toByteArray();
            out.write(body);
            writeShortBE(out, crc16(body));
        }
        Files.write(file, out.toByteArray());
    }

    /**
     * Silent but structurally real MP3: ID3v2.3 padding tag + 100 MPEG-1 Layer III frames
     * (44.1 kHz, 128 kbps, stereo; 417 B each: header FF FB 90 00 + 32 B zero side info + zero
     * main data). Decodes deterministically through mp3spi/jlayer — exactly the provider whose
     * skip() overshoots into EOF.
     */
    private static void writeMp3(final Path file) throws Exception {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        // ID3v2.3 header + 256 bytes of padding (syncsafe size 256 = 0x100).
        out.write(new byte[]{'I', 'D', '3', 3, 0, 0, 0, 0, 2, 0});
        out.write(new byte[256]);
        final byte[] frame = new byte[417];
        frame[0] = (byte) 0xFF;
        frame[1] = (byte) 0xFB; // MPEG-1, Layer III, no CRC
        frame[2] = (byte) 0x90; // bitrate index 9 (128 kbps), rate index 0 (44100), no padding
        frame[3] = (byte) 0x00; // stereo, no mode ext, no copyright, original, no emphasis
        for (int f = 0; f < 100; f++) {
            out.write(frame);
        }
        Files.write(file, out.toByteArray());
    }

    // ------------------------------------------------------------------
    // Small helpers
    // ------------------------------------------------------------------

    private static void writeShortBE(final ByteArrayOutputStream out, final int v) {
        out.write((v >> 8) & 0xFF);
        out.write(v & 0xFF);
    }

    /** FLAC CRC-8: polynomial 0x07, init 0, MSB-first. */
    private static int crc8(final byte[] data) {
        int crc = 0;
        for (final byte datum : data) {
            crc ^= datum & 0xFF;
            for (int b = 0; b < 8; b++) {
                crc = (crc & 0x80) != 0 ? ((crc << 1) ^ 0x07) & 0xFF : (crc << 1) & 0xFF;
            }
        }
        return crc;
    }

    /** FLAC CRC-16: polynomial 0x8005, init 0, MSB-first. */
    private static int crc16(final byte[] data) {
        int crc = 0;
        for (final byte datum : data) {
            crc ^= (datum & 0xFF) << 8;
            for (int b = 0; b < 8; b++) {
                crc = (crc & 0x8000) != 0 ? ((crc << 1) ^ 0x8005) & 0xFFFF : (crc << 1) & 0xFFFF;
            }
        }
        return crc;
    }

    private AudioResumeTest() {
    }
}
