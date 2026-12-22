package com.physmod.ambient.pack;

import com.jcraft.jogg.Packet;
import com.jcraft.jogg.Page;
import com.jcraft.jogg.StreamState;
import com.jcraft.jogg.SyncState;
import com.jcraft.jorbis.Block;
import com.jcraft.jorbis.Comment;
import com.jcraft.jorbis.DspState;
import com.jcraft.jorbis.Info;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.UnsupportedAudioFileException;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * OGG/Vorbis &rarr; PCM_SIGNED 16-bit little-endian decoder (round 4 fix E): lets the FrontMine client
 * javax.sound engine play OGG originals DIRECTLY. The resource pack and the vanilla sound route were
 * removed, so this decoder is the ONLY OGG playback path (all clients are modded). Headless-safe /
 * decode-only like {@link AudioDecode} — never opens an audio device.
 *
 * <p><b>Why the low-level API:</b> the embedded decoder is {@code com.googlecode.soundlibs:jorbis:0.0.17.4}
 * (LGPL-2.1, decoder-only, pure Java). In that repackage the convenient {@code VorbisFile.read(...)}
 * PCM method is PACKAGE-PRIVATE (a known soundlibs packaging quirk — verified against the sources jar),
 * so this class drives jorbis' PUBLIC low-level pipeline instead: jogg {@link SyncState}/{@link StreamState}
 * page/packet demux &rarr; jorbis {@link Info}/{@link Comment} header parse &rarr; {@link DspState}/
 * {@link Block} synthesis &rarr; float PCM packed to interleaved 16-bit LE. No reflection, no
 * classloader/TCCL tricks (same philosophy as the direct SPI instantiation in {@link AudioDecode}).
 *
 * <p><b>Limitations (documented):</b> only the FIRST logical bitstream of a chained OGG is decoded
 * (music libraries are single-stream; the server scan probes the first stream too), and only mono/stereo
 * is accepted (matches the library scan, which rejects surround). Resume uses the shared
 * read-and-discard seek ({@link AudioDecode#discardPcmFrames}) — this stream implements {@code read()}
 * correctly, never {@code skip()}.
 */
public final class OggVorbisDecoder {

    /** Bytes pulled from the file per Ogg sync-layer refill. */
    private static final int CHUNK = 4096;

    private OggVorbisDecoder() {
    }

    /**
     * Opens {@code file} as PCM_SIGNED 16-bit LE at the source rate/channels. Parses the three Vorbis
     * headers eagerly so a non-Vorbis file fails fast with a clear exception.
     */
    public static AudioInputStream openPcm16(Path file) throws IOException, UnsupportedAudioFileException {
        final BufferedInputStream in = new BufferedInputStream(Files.newInputStream(file), 65536);
        final VorbisPcmStream stream = new VorbisPcmStream(in);
        boolean handedOff = false;
        try {
            stream.readHeaders();
            final AudioFormat fmt = new AudioFormat(AudioFormat.Encoding.PCM_SIGNED,
                    stream.vi.rate, 16, stream.vi.channels, stream.vi.channels * 2, stream.vi.rate, false);
            // Frame length is unknown without a full pass; the client engine reads to EOF and the
            // server duration comes from OggProbe, so NOT_SPECIFIED is fine.
            final AudioInputStream ais = new AudioInputStream(stream, fmt, AudioSystem.NOT_SPECIFIED);
            handedOff = true; // ais now owns (and will close) the stream
            return ais;
        } finally {
            if (!handedOff) {
                stream.close();
            }
        }
    }

    /** Streaming decoder: Ogg pages in, interleaved PCM16 LE bytes out. */
    private static final class VorbisPcmStream extends InputStream {
        private final InputStream in;
        private final SyncState oy = new SyncState();
        private final Page page = new Page();
        private final StreamState os = new StreamState();
        private final Packet packet = new Packet();
        private final Info vi = new Info();
        private final Comment vc = new Comment();
        private final DspState vd = new DspState();
        private final Block vb = new Block(vd);
        private final float[][][] pcmRef = new float[1][][];
        private int[] indexRef = new int[0];

        private boolean started;      // first BOS page seen, serialno locked
        private boolean headerDone;   // 3 header packets parsed, synthesis initialized
        private boolean finished;     // EOS of our logical stream (or input exhausted)
        private boolean closed;
        private int serialno;
        private int headers;

        private byte[] pending = new byte[0];
        private int pendingPos;
        private int pendingLen;
        private final byte[] one = new byte[1];

        VorbisPcmStream(InputStream in) {
            this.in = in;
            oy.init();
            vi.init();
            vc.init();
        }

        /** Parses the identification/comment/setup headers; throws when the file is not Vorbis. */
        void readHeaders() throws IOException, UnsupportedAudioFileException {
            while (!headerDone && fill()) {
                // fill() only returns true once audio PCM is produced (i.e. headers are done)
            }
            if (!headerDone) {
                throw new UnsupportedAudioFileException("Not an OGG/Vorbis file (no complete Vorbis headers)");
            }
        }

        @Override
        public int read() throws IOException {
            final int n = read(one, 0, 1);
            return n < 0 ? -1 : one[0] & 0xFF;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (closed) {
                throw new IOException("Stream closed");
            }
            if (len <= 0) {
                return 0;
            }
            int total = 0;
            while (total < len) {
                if (pendingPos >= pendingLen && !fill()) {
                    break; // EOF
                }
                final int n = Math.min(len - total, pendingLen - pendingPos);
                System.arraycopy(pending, pendingPos, b, off + total, n);
                pendingPos += n;
                total += n;
            }
            return total == 0 ? -1 : total;
        }

        @Override
        public int available() {
            return pendingLen - pendingPos;
        }

        @Override
        public void close() throws IOException {
            if (closed) {
                return;
            }
            closed = true;
            try {
                in.close();
            } finally {
                try {
                    vb.clear();
                    vd.clear();
                    vi.clear();
                    os.clear();
                    oy.clear();
                } catch (RuntimeException ignored) {
                    // best effort — pure Java state, nothing native to leak
                }
            }
        }

        /**
         * Produces the next chunk of PCM into {@link #pending}. Returns false at EOF.
         * Standard jorbis pipeline: refill the Ogg sync layer &rarr; pageout &rarr; pagein &rarr;
         * packetout &rarr; headers (synthesis_headerin) or audio (synthesis/synthesis_blockin)
         * &rarr; synthesis_pcmout &rarr; pack floats to 16-bit LE &rarr; synthesis_read.
         *
         * <p>IMPORTANT: packets already extracted into the stream state are drained BEFORE asking
         * the sync layer for the next page — a single Ogg page can carry MANY audio packets (often
         * ALL of them, terminated by the EOS page), and those queued packets must be consumed even
         * when no further page exists.
         */
        private boolean fill() throws IOException {
            while (true) {
                if (headerDone) {
                    final int samples = vd.synthesis_pcmout(pcmRef, indexRef);
                    if (samples > 0) {
                        packPcm(samples);
                        vd.synthesis_read(samples);
                        return true;
                    }
                }
                if (started) {
                    while (true) {
                        final int r = os.packetout(packet);
                        if (r == 0) {
                            break; // need the next page
                        }
                        if (r < 0) {
                            continue; // hole inside the stream
                        }
                        if (!headerDone) {
                            if (vi.synthesis_headerin(vc, packet) < 0) {
                                throw new IOException("Invalid Vorbis header packet");
                            }
                            if (++headers == 3) {
                                if (vi.channels < 1 || vi.channels > 2) {
                                    throw new IOException("Unsupported Vorbis channel count: " + vi.channels);
                                }
                                if (vi.rate <= 0) {
                                    throw new IOException("Invalid Vorbis sample rate: " + vi.rate);
                                }
                                vd.synthesis_init(vi);
                                vb.init(vd);
                                indexRef = new int[vi.channels];
                                headerDone = true;
                            }
                            continue;
                        }
                        if (vb.synthesis(packet) == 0) {
                            vd.synthesis_blockin(vb);
                        }
                        final int samples = vd.synthesis_pcmout(pcmRef, indexRef);
                        if (samples > 0) {
                            packPcm(samples);
                            vd.synthesis_read(samples);
                            return true;
                        }
                    }
                }
                if (finished) {
                    return false;
                }
                final int pr = oy.pageout(page);
                if (pr == 0) { // need more raw bytes
                    final int idx = oy.buffer(CHUNK);
                    final int n = in.read(oy.data, idx, CHUNK);
                    if (n <= 0) {
                        finished = true; // input exhausted; drain whatever is still queued above
                        continue;
                    }
                    oy.wrote(n);
                    continue;
                }
                if (pr < 0) {
                    continue; // hole / lost sync — skip and resynchronize
                }
                if (!started) {
                    if (page.bos() == 0) {
                        continue; // wait for the first beginning-of-stream page
                    }
                    serialno = page.serialno();
                    os.init(serialno);
                    started = true;
                }
                if (page.serialno() != serialno) {
                    continue; // chained OGG: only the first logical stream is decoded (documented)
                }
                os.pagein(page);
                if (page.eos() != 0) {
                    finished = true;
                }
                // loop back to the top: this page's packets are drained there
            }
        }

        /** Packs {@code samples} frames of jorbis float PCM ([-1,1]) to interleaved 16-bit LE. */
        private void packPcm(int samples) {
            final int channels = vi.channels;
            final int need = samples * channels * 2;
            if (pending.length < need) {
                pending = new byte[need];
            }
            final float[][] pcm = pcmRef[0];
            int o = 0;
            for (int i = 0; i < samples; i++) {
                for (int ch = 0; ch < channels; ch++) {
                    int v = (int) (pcm[ch][indexRef[ch] + i] * 32767.0F);
                    if (v > 32767) {
                        v = 32767;
                    } else if (v < -32768) {
                        v = -32768;
                    }
                    pending[o++] = (byte) (v & 0xFF);
                    pending[o++] = (byte) ((v >> 8) & 0xFF);
                }
            }
            pendingPos = 0;
            pendingLen = need;
        }
    }
}
