package com.physmod.ambient.pack;

import javazoom.spi.mpeg.sampled.convert.MpegFormatConversionProvider;
import javazoom.spi.mpeg.sampled.file.MpegAudioFileReader;
import org.jflac.sound.spi.FlacAudioFileReader;
import org.jflac.sound.spi.FlacFormatConversionProvider;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.UnsupportedAudioFileException;
import java.io.BufferedInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Shared ambient-format decoder (client javax.sound engine): turns a
 * WAV/MP3/FLAC/OGG original into a <b>PCM_SIGNED 16-bit little-endian</b> {@link AudioInputStream} at the
 * source sample rate and channel count (mono/stereo). OGG is decoded via
 * {@link OggVorbisDecoder} (jorbis, decoder-only) — there is no resource pack; every format plays
 * through the client engine.
 *
 * <p><b>Headless-safe / decode-only:</b> this class NEVER opens a {@code SourceDataLine}, mixer or any
 * audio device, so it is safe on a dedicated server as well as on the client (the headless resume
 * regression test uses it). Only {@code javax.sound.sampled} parsing/conversion APIs are used.
 *
 * <p><b>Direct SPI instantiation (Forge TCCL workaround):</b> the MP3/FLAC codecs are embedded via
 * Jar-in-Jar, so {@code ServiceLoader}/{@code AudioSystem} SPI discovery (which walks the thread
 * context classloader) does NOT reliably see them under Forge's transforming classloader. We therefore
 * instantiate the readers/converters directly ({@code new MpegAudioFileReader()},
 * {@code new FlacAudioFileReader()}, ...) instead of going through {@code AudioSystem.getAudioInputStream}
 * for those formats. WAV uses the JDK's built-in reader (always present, platform provider).
 *
 * <p><b>FLAC quirks handled:</b> (1) an optional ID3v2 tag prepended to the {@code fLaC} magic is skipped
 * before handing the stream to jflac (jflac does not skip it); (2) jflac's {@code FlacAudioFormat} reports
 * {@code frameSize}/{@code frameRate} as {@code NOT_SPECIFIED} — we compute explicit values for the PCM
 * target instead of propagating {@code -1}; (3) jflac decodes at the SOURCE bit depth (8/16/24), so the
 * result is normalized to 16-bit here (24-bit &rarr; 16-bit included).
 *
 * <p>LGPL-2.1: mp3spi/jlayer/tritonus-share/jflac/jorbis are embedded as nested jars; see META-INF/licenses.
 */
public final class AudioDecode {

    private AudioDecode() {
    }

    /**
     * Opens {@code file} (WAV/MP3/FLAC/OGG) as PCM_SIGNED 16-bit little-endian at the source rate/channels.
     * OGG is decoded here too (jorbis via {@link OggVorbisDecoder}) — all formats play through the
     * client engine, there is no resource pack.
     *
     * @throws UnsupportedAudioFileException if the file is not decodable
     * @throws IOException                   on read failure
     */
    public static AudioInputStream openPcm16(Path file, SoundTrack.Format format)
            throws IOException, UnsupportedAudioFileException {
        AudioInputStream raw = switch (format) {
            case WAV -> AudioSystem.getAudioInputStream(file.toFile());
            case MP3 -> openMp3(file);
            case FLAC -> openFlac(file);
            case OGG -> OggVorbisDecoder.openPcm16(file);
        };
        return toPcm16(raw);
    }

    /**
     * Opens {@code file} as PCM_SIGNED 16-bit LE and seeks to {@code seekSeconds} (round 10 server sync).
     *
     * <p>For WAV, skips raw frame bytes directly on the underlying stream BEFORE {@link #toPcm16}
     * (&lt;1 ms, exact for 8/16/24/32-bit/float WAV). For MP3/FLAC/OGG, runs a two-pass
     * {@link #discardPcmFrames} with elapsed-time drift compensation so decode time during the seek
     * does not cause sync lag (~20 ms accuracy, zero bit-reservoir artifacts).
     */
    public static AudioInputStream openPcm16At(Path file, SoundTrack.Format format, double seekSeconds)
            throws IOException, UnsupportedAudioFileException {
        if (seekSeconds <= 0.0 || !Double.isFinite(seekSeconds)) {
            return openPcm16(file, format);
        }
        if (format == SoundTrack.Format.WAV) {
            AudioInputStream raw = AudioSystem.getAudioInputStream(file.toFile());
            try {
                AudioFormat srcFmt = raw.getFormat();
                float sampleRate = srcFmt.getSampleRate();
                int srcFrameSize = srcFmt.getFrameSize();
                if (sampleRate > 0.0F && srcFrameSize > 0) {
                    long targetFrames = (long) (seekSeconds * sampleRate);
                    if (targetFrames > 0L) {
                        skipWavFrames(raw, targetFrames, srcFrameSize);
                    }
                }
                return toPcm16(raw);
            } catch (Throwable t) {
                try {
                    raw.close();
                } catch (IOException ignored) {
                    // best effort
                }
                throw t;
            }
        }
        AudioInputStream pcm = openPcm16(file, format);
        try {
            float sampleRate = pcm.getFormat().getSampleRate();
            if (sampleRate > 0.0F) {
                long targetFrames = (long) (seekSeconds * sampleRate);
                if (targetFrames > 0L) {
                    long before = System.nanoTime();
                    discardPcmFrames(pcm, targetFrames);
                    long extraFrames = (long) (((System.nanoTime() - before) / 1.0e9) * sampleRate);
                    if (extraFrames > 0L) {
                        discardPcmFrames(pcm, extraFrames);
                    }
                }
            }
            return pcm;
        } catch (Throwable t) {
            try {
                pcm.close();
            } catch (IOException ignored) {
                // best effort
            }
            throw t;
        }
    }

    // ------------------------------------------------------------------
    // Per-format openers (direct SPI instantiation)
    // ------------------------------------------------------------------

    /** MP3: MpegAudioFileReader (handles ID3v2 itself) -> MpegFormatConversionProvider -> PCM16. */
    private static AudioInputStream openMp3(Path file) throws IOException, UnsupportedAudioFileException {
        AudioInputStream mpeg = new MpegAudioFileReader().getAudioInputStream(file.toFile());
        AudioFormat src = mpeg.getFormat();
        AudioFormat target = pcm16(src.getSampleRate(), src.getChannels());
        return new MpegFormatConversionProvider().getAudioInputStream(target, mpeg);
    }

    /**
     * FLAC: skip a prepended ID3v2 tag, FlacAudioFileReader -> FlacFormatConversionProvider -> PCM at the
     * source bit depth (8/16/24). The conversion provider requires target bits == source bits, so we keep
     * the source depth here and let {@link #toPcm16} normalize to 16-bit afterwards.
     */
    private static AudioInputStream openFlac(Path file) throws IOException, UnsupportedAudioFileException {
        BufferedInputStream in = new BufferedInputStream(Files.newInputStream(file), 65536);
        boolean handedOff = false;
        try {
            skipId3v2(in);
            AudioInputStream flac = new FlacAudioFileReader().getAudioInputStream(in);
            AudioFormat src = flac.getFormat();
            int bits = src.getSampleSizeInBits();
            if (bits == AudioSystem.NOT_SPECIFIED || bits <= 0) {
                throw new IOException("FLAC STREAMINFO reports no usable bit depth: " + file.getFileName());
            }
            int channels = src.getChannels();
            float rate = src.getSampleRate();
            // NOT_SPECIFIED fix: jflac leaves frameSize/frameRate = -1; compute them explicitly.
            AudioFormat target = new AudioFormat(AudioFormat.Encoding.PCM_SIGNED, rate, bits, channels,
                    channels * ((bits + 7) / 8), rate, false);
            AudioInputStream pcm = new FlacFormatConversionProvider().getAudioInputStream(target, flac);
            handedOff = true; // pcm now owns (and will close) the underlying stream
            return pcm;
        } finally {
            if (!handedOff) {
                in.close();
            }
        }
    }

    // ------------------------------------------------------------------
    // Normalization to PCM_SIGNED 16-bit LE
    // ------------------------------------------------------------------

    private static AudioFormat pcm16(float rate, int channels) {
        return new AudioFormat(AudioFormat.Encoding.PCM_SIGNED, rate, 16, channels, channels * 2, rate, false);
    }

    /** Returns {@code raw} unchanged if already PCM_SIGNED 16-bit LE, else wraps it in a normalizer. */
    private static AudioInputStream toPcm16(AudioInputStream raw) throws IOException {
        AudioFormat f = raw.getFormat();
        if (AudioFormat.Encoding.PCM_SIGNED.equals(f.getEncoding())
                && f.getSampleSizeInBits() == 16 && !f.isBigEndian()
                && f.getChannels() > 0 && f.getFrameSize() == f.getChannels() * 2) {
            return raw;
        }
        if (f.getChannels() <= 0 || f.getSampleSizeInBits() <= 0) {
            raw.close();
            throw new IOException("Unsupported PCM layout for normalization: " + f);
        }
        AudioFormat target = pcm16(f.getSampleRate(), f.getChannels());
        // Frame COUNT is unchanged by bit-depth normalization; keep the source frame length.
        return new AudioInputStream(new Pcm16Stream(raw, f), target, raw.getFrameLength());
    }

    /**
     * Streaming normalizer: reads the source PCM (signed 8/16/24/32-bit LE/BE, unsigned 8-bit, or
     * 32-bit float) and emits 16-bit signed little-endian samples. One output sample per source sample
     * (channel count and sample rate are preserved).
     */
    private static final class Pcm16Stream extends FilterInputStream {
        private final AudioFormat fmt;
        private final int bytesPerSample;
        private final boolean bigEndian;
        private final boolean isFloat;
        private final boolean unsigned8;
        private byte[] srcBuf = new byte[8192];
        private final byte[] one = new byte[2];
        private int onePos = 2; // stash for single-byte reads

        Pcm16Stream(InputStream in, AudioFormat fmt) {
            super(in);
            this.fmt = fmt;
            this.bytesPerSample = (fmt.getSampleSizeInBits() + 7) / 8;
            this.bigEndian = fmt.isBigEndian();
            this.isFloat = AudioFormat.Encoding.PCM_FLOAT.equals(fmt.getEncoding());
            this.unsigned8 = AudioFormat.Encoding.PCM_UNSIGNED.equals(fmt.getEncoding());
        }

        @Override
        public int read() throws IOException {
            if (onePos >= 2) {
                int n = read(one, 0, 2);
                if (n < 2) {
                    return -1;
                }
                onePos = 0;
            }
            return one[onePos++] & 0xFF;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (len <= 0) {
                return 0;
            }
            int outSamples = len / 2;
            if (outSamples == 0) {
                return read(); // odd single-byte request
            }
            int need = outSamples * bytesPerSample;
            if (need > srcBuf.length) {
                srcBuf = new byte[need];
            }
            int got = 0;
            while (got < need) {
                int r = in.read(srcBuf, got, need - got);
                if (r < 0) {
                    break;
                }
                got += r;
            }
            if (got < bytesPerSample) {
                return -1;
            }
            int samples = got / bytesPerSample;
            for (int i = 0; i < samples; i++) {
                int v = sample(srcBuf, i * bytesPerSample);
                int o = off + i * 2;
                b[o] = (byte) (v & 0xFF);
                b[o + 1] = (byte) ((v >> 8) & 0xFF);
            }
            return samples * 2;
        }

        /** Decodes one source sample at {@code pos} to a signed 16-bit value. */
        private int sample(byte[] buf, int pos) throws IOException {
            int bits = fmt.getSampleSizeInBits();
            if (isFloat) {
                int raw = readInt(buf, pos);
                float fv = Float.intBitsToFloat(raw);
                if (Float.isNaN(fv)) {
                    return 0;
                }
                fv = Math.max(-1.0F, Math.min(1.0F, fv));
                return (int) (fv * 32767.0F);
            }
            if (bits == 8) {
                int v = buf[pos] & 0xFF;
                if (!unsigned8) {
                    v = buf[pos]; // signed
                } else {
                    v -= 128;
                }
                return v << 8;
            }
            if (bits == 16) {
                return readShort(buf, pos);
            }
            if (bits == 24) {
                int v = bigEndian
                        ? ((buf[pos] << 16) | ((buf[pos + 1] & 0xFF) << 8) | (buf[pos + 2] & 0xFF))
                        : ((buf[pos] & 0xFF) | ((buf[pos + 1] & 0xFF) << 8) | (buf[pos + 2] << 16));
                return v >> 8; // 24 -> 16 (drop the low byte, keep sign)
            }
            if (bits == 32) {
                return readInt(buf, pos) >> 16;
            }
            throw new IOException("Unsupported PCM bit depth: " + bits);
        }

        private int readShort(byte[] b, int p) {
            return bigEndian
                    ? ((b[p] << 8) | (b[p + 1] & 0xFF))
                    : ((b[p] & 0xFF) | (b[p + 1] << 8));
        }

        private int readInt(byte[] b, int p) {
            return bigEndian
                    ? ((b[p] << 24) | ((b[p + 1] & 0xFF) << 16) | ((b[p + 2] & 0xFF) << 8) | (b[p + 3] & 0xFF))
                    : ((b[p] & 0xFF) | ((b[p + 1] & 0xFF) << 8) | ((b[p + 2] & 0xFF) << 16) | (b[p + 3] << 24));
        }

        @Override
        public int available() throws IOException {
            return in.available() / bytesPerSample * 2;
        }
    }

    // ------------------------------------------------------------------
    // ID3v2 helpers
    // ------------------------------------------------------------------

    /** Skips a prepended ID3v2 tag (syncsafe size + optional footer) so the stream sits at the audio magic. */
    private static void skipId3v2(BufferedInputStream in) throws IOException {
        in.mark(10);
        byte[] header = new byte[10];
        int read = 0;
        while (read < 10) {
            int r = in.read(header, read, 10 - read);
            if (r < 0) {
                break;
            }
            read += r;
        }
        in.reset();
        if (read < 10 || header[0] != 'I' || header[1] != 'D' || header[2] != '3') {
            return;
        }
        int size = ((header[6] & 0x7F) << 21) | ((header[7] & 0x7F) << 14)
                | ((header[8] & 0x7F) << 7) | (header[9] & 0x7F);
        long total = 10L + size;
        if ((header[5] & 0x10) != 0) {
            total += 10; // footer present
        }
        skipFully(in, total);
    }

    /**
     * Discards exactly {@code frames} frames from an ALREADY-normalized PCM16 stream (as returned by
     * {@link #openPcm16}) via READ-AND-DISCARD through {@link AudioInputStream#read(byte[], int, int)}.
     * This is the resume seek used by the client engine (audit W1).
     *
     * <p><b>Why not {@code skip()}:</b> the embedded providers' skip implementations are broken for
     * PCM-byte counts (verified by bytecode): jflac's {@code RingedAudioInputStream.skip} ALWAYS throws
     * {@code IOException("skip not supported")}; mp3spi's {@code DecodedMpegAudioInputStream.skip}
     * scales the requested bytes by the COMPRESSED MP3 size ({@code byteslength}) and overshoots ~10x
     * into EOF; {@code Pcm16Stream} inherits {@code FilterInputStream.skip}, which skips bytes of the
     * UNDERLYING (e.g. 24-bit) format and desynchronizes the normalizer. {@code read()} is the one path
     * every provider implements correctly (it is the main playback path), so resume uses it.
     *
     * <p>Stops early at EOF; {@code frames <= 0} is a no-op. O(frames) — acceptable for a one-shot seek.
     */
    public static void discardPcmFrames(AudioInputStream pcm, long frames) throws IOException {
        if (frames <= 0) {
            return;
        }
        final int frameSize = pcm.getFormat().getFrameSize();
        if (frameSize <= 0) {
            return;
        }
        // B2 (audit): overflow-safe frame->byte conversion + frame-aligned read chunk.
        long remaining = frames > Long.MAX_VALUE / frameSize ? Long.MAX_VALUE : frames * (long) frameSize;
        final int chunkSize = Math.max(frameSize, (8192 / frameSize) * frameSize);
        final byte[] drop = new byte[chunkSize];
        while (remaining > 0) {
            final int toRead = (int) Math.min(drop.length, remaining);
            final int aligned = toRead >= frameSize ? (toRead / frameSize) * frameSize : frameSize;
            final int r = pcm.read(drop, 0, aligned);
            if (r < 0) {
                break;
            }
            if (r == 0) {
                break;
            }
            remaining -= r;
        }
    }

    /**
     * B2 (audit): fast frame-aligned skip on a raw WAV {@link AudioInputStream} without ever calling
     * 0-arg {@code AudioInputStream.read()} (which throws {@code IOException} for {@code frameSize > 1}
     * when {@code skip()} returns 0 at EOF). Clamps to {@code frameLength} when known and avoids
     * {@code long} multiplication overflow.
     */
    private static void skipWavFrames(AudioInputStream raw, long targetFrames, int frameSize) throws IOException {
        long clampedFrames = targetFrames;
        long totalFrames = raw.getFrameLength();
        if (totalFrames != AudioSystem.NOT_SPECIFIED && totalFrames >= 0L && clampedFrames > totalFrames) {
            clampedFrames = totalFrames;
        }
        long remaining = clampedFrames > Long.MAX_VALUE / frameSize
                ? Long.MAX_VALUE : clampedFrames * (long) frameSize;
        final int chunkSize = Math.max(frameSize, (8192 / frameSize) * frameSize);
        byte[] drop = null;
        while (remaining > 0L) {
            long skipped = raw.skip(remaining);
            if (skipped > 0L) {
                remaining -= skipped;
                continue;
            }
            if (drop == null) {
                drop = new byte[chunkSize];
            }
            int toRead = (int) Math.min(drop.length, remaining);
            int aligned = toRead >= frameSize ? (toRead / frameSize) * frameSize : frameSize;
            int r = raw.read(drop, 0, aligned);
            if (r <= 0) {
                break; // clean EOF
            }
            remaining -= r;
        }
    }

    /** Skips exactly {@code n} bytes (InputStream.skip may skip less). Raw-byte streams ONLY (ID3v2). */
    public static void skipFully(InputStream in, long n) throws IOException {
        long remaining = n;
        while (remaining > 0) {
            long skipped = in.skip(remaining);
            if (skipped <= 0) {
                if (in.read() < 0) {
                    break;
                }
                remaining--;
            } else {
                remaining -= skipped;
            }
        }
    }
}