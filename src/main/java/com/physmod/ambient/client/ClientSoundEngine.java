package com.physmod.ambient.client;

import com.physmod.PhysMod;
import com.physmod.ambient.content.SoundPlayerBlockEntity;
import com.physmod.ambient.network.S2CClientSoundPlayPacket;
import com.physmod.ambient.pack.AudioDecode;
import com.physmod.ambient.pack.SoundTrack;
import com.physmod.config.PhysModClientConfig;
import com.physmod.config.PhysModServerConfig;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.SourceDataLine;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.Map;

/**
 * Client javax.sound playback engine — the ONLY ambient playback path (the resource pack and the
 * vanilla sound route were removed; all clients are modded). Plays the ORIGINAL WAV/MP3/FLAC/OGG
 * files, decoded via {@link AudioDecode} (direct SPI instantiation, Forge-TCCL-safe) and rendered
 * through a {@link SourceDataLine} on a daemon thread — bypassing the MC sound engine for exact
 * resume, occlusion, fade and software pan.
 *
 * <p><b>File sourcing:</b> the LOCAL library folder {@code frontmine/audio/} in the game dir is
 * the single source — the same folder the server's manifest sync ({@link ClientAudioSync}) and the
 * AutoModpack mirror deliver into. At play time the file is validated by size + SHA-1 from the
 * play packet; a missing file is requested OVER THE MC CONNECTION ({@link ClientFileReceiver},
 * round 6 primary channel — works through NAT/Docker) and the load retries pick it up once the
 * chunked transfer completes. HTTP ({@code /files/<token>/<id>.<ext>}) is only a fallback for an
 * explicit server URL. Load failures are retried and reported to the player, never silently
 * warned away.
 *
 * <p>Features (pattern of the original CustomAmbient {@code CustomSoundManager}, re-implemented):
 * <ul>
 *   <li>per-buffer gain/pan smoothing ({@code current += (target-current)*0.95});</li>
 *   <li>master-volume multiplication ({@code MASTER} ONLY — multiplying by {@code RECORDS}/
 *       {@code AMBIENT} made music silent whenever a player had those sliders at 0; ambient
 *       loudness is MASTER × the Sound Player's volume percent);</li>
 *   <li>mono&rarr;stereo upmix + software L/R pan (the default DirectAudioDevice ignores PAN for mono);</li>
 *   <li>stereo tracks play UNIFORM across the whole zone (no distance/occlusion/pan) — huge
 *       location-wide ambience; positional mono keeps distance fade / occlusion / pan;</li>
 *   <li>resume via {@code SourceDataLine.getLongFramePosition()} + read-and-discard
 *       ({@link AudioDecode#discardPcmFrames} — provider {@code skip()} is broken for MP3/FLAC/non-16-bit WAV);</li>
 *   <li>occlusion via client {@code level.clip} raycast (every {@value #OCCLUSION_INTERVAL_TICKS} ticks),
 *       ONLY while audible (gain &gt; 0 and distance &lt; maxSoundDistance) with the ray end clamped to
 *       maxSoundDistance — mega-zone origins thousands of blocks away never trigger a raycast;</li>
 *   <li>smooth fade-out on zone exit; {@code !mc.isPaused()} guard; cleanup on logout.</li>
 * </ul>
 *
 * <p><b>Threading:</b> {@link #play}/{@link #stop}/{@link #tick}/{@link #shutdown} run on the client main
 * thread (packet {@code enqueueWork} / ClientTickEvent). Each track renders on its own daemon thread which
 * only reads volatile target parameters computed by {@link #tick}. HTTP fetch + decode happen on that
 * background thread, never on the main thread. This class is client-only and is reached exclusively through
 * {@code DistExecutor} from common code, so it never loads on a dedicated server.
 */
public final class ClientSoundEngine {

    /** Gain/pan smoothing factor per buffer (original CustomSoundManager behavior). */
    private static final float SMOOTHING = 0.95F;
    /** Occlusion raycast cadence (client ticks). */
    private static final int OCCLUSION_INTERVAL_TICKS = 10;
    /** SourceDataLine internal buffer (bytes) — ~46 ms at 44.1 kHz stereo. */
    private static final int LINE_BUFFER_BYTES = 8192;
    /** Per-read source chunk (bytes). */
    private static final int READ_CHUNK = 4096;
    /** Hard cap on a single downloaded original (defense-in-depth; server originals are far smaller). */
    private static final long MAX_DOWNLOAD_BYTES = 1024L * 1024L * 1024L;
    /** Load attempts (local file / HTTP fetch + decode) before giving up loudly. */
    private static final int MAX_LOAD_ATTEMPTS = 3;
    /** Base delay between load attempts (multiplied by the attempt number). */
    private static final long RETRY_BASE_DELAY_MS = 2_000L;

    /** Round 4 fix D: set at client setup when the embedded audio codecs are missing (thin jar). */
    private static volatile boolean codecsMissing;

    /** The single active playback session (server state machine plays one track per player). Volatile for event reads. */
    private static volatile PlayingTrack active;
    /** Per-track resume positions (frames), main thread only. Cleared on logout / natural finish. */
    private static final Map<String, Long> RESUME_FRAMES = new HashMap<>();
    private static int tickCounter;

    /** Round 10: soft-limiter knee and headroom (28000 + 4767 = 32767) for clean 0..300% gain boost. */
    private static final float SOFT_CLIP_KNEE = 28000.0F;
    private static final float SOFT_CLIP_HEADROOM = 4767.0F;

    private ClientSoundEngine() {
    }

    /**
     * Loud-fail: verifies at client setup that the embedded codec classes are loadable. A thin jar
     * without the jarJar codecs used to fail SILENTLY at decode time; now the player gets an explicit
     * log error + chat message on login, and the engine reports itself disabled (there is no vanilla
     * fallback — all clients are modded — so a disabled engine simply stays silent).
     */
    public static void checkCodecs() {
        final String[] required = {
                "javazoom.spi.mpeg.sampled.file.MpegAudioFileReader", // MP3 (mp3spi/jlayer/tritonus)
                "org.jflac.sound.spi.FlacAudioFileReader",            // FLAC (jflac)
                "com.jcraft.jorbis.Info"                              // OGG (jorbis)
        };
        for (final String className : required) {
            try {
                Class.forName(className, false, ClientSoundEngine.class.getClassLoader());
            } catch (ClassNotFoundException | LinkageError e) {
                codecsMissing = true;
                PhysMod.LOGGER.error("[Ambient] AUDIO CODECS MISSING ({}): the installed FrontMine jar is a THIN build "
                        + "without the embedded audio codecs. Reinstall the FULL jar from build/libs "
                        + "(frontmine-forge-1.20.1-<version>.jar — it now embeds the codecs). "
                        + "Ambient music will NOT play on this client.", className);
                return;
            }
        }
        PhysMod.LOGGER.info("[Ambient] Client audio codecs present (MP3/FLAC/OGG decode ready).");
    }

    /** Whether the embedded codecs are missing (thin-jar deploy); read on login to report engine status. */
    public static boolean codecsMissing() {
        return codecsMissing;
    }

    /**
     * Round 10: true while an ambient track is playing or fading out in a zone that has
     * {@code muteVanillaMusic} enabled — suppresses vanilla {@link SoundSource#MUSIC} background
     * music (records and world sounds are untouched).
     */
    public static boolean shouldMuteVanillaMusic() {
        final PlayingTrack current = active;
        return current != null && !current.cancelled && current.muteVanillaMusic;
    }

    // ------------------------------------------------------------------
    // Main-thread entry points
    // ------------------------------------------------------------------

    /** Handles {@link S2CClientSoundPlayPacket} (client main thread). */
    public static void play(final S2CClientSoundPlayPacket pkt) {
        if (!PhysModClientConfig.isClientSoundEnabled() || codecsMissing) {
            PhysMod.LOGGER.warn("[Ambient] Ignoring play packet for '{}': clientSoundEnabled={}, codecsMissing={}",
                    pkt.trackId(), PhysModClientConfig.isClientSoundEnabled(), codecsMissing);
            return;
        }
        // Defense-in-depth: the id becomes a file name in the local-folder lookup — only the
        // server-sanitized alphabet is accepted (no path separators / traversal).
        if (!pkt.trackId().matches("[a-z0-9_.-]+")) {
            PhysMod.LOGGER.warn("[Ambient] Ignoring play packet with invalid track id '{}'", pkt.trackId());
            return;
        }
        final SoundTrack.Format format = SoundTrack.Format.fromExtension(pkt.format());
        if (format == null) {
            PhysMod.LOGGER.warn("[Ambient] Ignoring play packet for '{}' with unsupported format '{}'",
                    pkt.trackId(), pkt.format());
            return;
        }
        // ALL formats (OGG included) are decoded by the client engine — there is no resource pack.
        final PlayingTrack current = active;
        // W1 (audit): stop vanilla background music ONCE on entering a muted zone or flipping the
        // mute toggle on — NOT every client tick (MusicManager.stopPlaying() adds +100 to
        // nextSongDelay unconditionally, which would push vanilla music out to 20 min after exit).
        // New vanilla tracks are already blocked by ClientAmbientEvents.onPlaySound(PlaySoundEvent).
        if (pkt.muteVanillaMusic() && (current == null || current.cancelled || !current.muteVanillaMusic)) {
            Minecraft.getInstance().getMusicManager().stopPlaying();
        }
        if (current != null && current.trackId.equals(pkt.trackId()) && !current.cancelled) {
            // Seamless re-entry into the same zone mid-fade (or live config update): cancel fade-out, refresh params.
            if (current.fading) {
                current.fading = false;
                if (pkt.fadeIn() && !pkt.spatialFade()) {
                    current.fadingIn = true;
                } else {
                    current.fadingIn = false;
                    current.fadeMul = 1.0F;
                }
            } else if (pkt.spatialFade()) {
                current.fadingIn = false;
                current.fadeMul = 1.0F;
            } else if (!current.fadingIn) {
                current.fadeMul = 1.0F;
            }
            current.applyParams(pkt);
            return;
        }
        if (current != null) {
            finishStop(current, true); // remember the old track's position for a possible later resume
        }
        final boolean hasServerSeek = Float.isFinite(pkt.seekSeconds()) && pkt.seekSeconds() >= 0.0F;
        final long resumeFrames = (!hasServerSeek && pkt.resume())
                ? RESUME_FRAMES.getOrDefault(pkt.trackId(), 0L) : 0L;
        if (!pkt.resume() || hasServerSeek) {
            RESUME_FRAMES.remove(pkt.trackId());
        }
        final PlayingTrack track = new PlayingTrack(pkt, format, resumeFrames);
        active = track;
        final Thread thread = new Thread(track::run, "frontmine-ambient-play-" + pkt.trackId());
        thread.setDaemon(true);
        track.thread = thread;
        thread.start();
    }

    /** Handles {@code S2CClientSoundStopPacket} (client main thread). */
    public static void stop(final String trackId, final boolean fade, final boolean saveResume) {
        final PlayingTrack current = active;
        if (current == null || !current.trackId.equals(trackId) || current.cancelled) {
            return;
        }
        if (fade) {
            current.fadingIn = false;
            current.fading = true; // tick() drives the fade and finishes with saveResume=true
        } else {
            finishStop(current, saveResume);
        }
    }

    /** Stops everything and forgets resume state (logout / dimension change). Client main thread. */
    public static void shutdown() {
        final PlayingTrack current = active;
        if (current != null) {
            current.cancelled = true;
            active = null;
        }
        RESUME_FRAMES.clear();
    }

    /**
     * Client tick (END phase): recomputes the active track's target gain/pan/occlusion from the local
     * player, drives the fade-out countdown and the pause guard. All {@code level.clip} / options access
     * happens here on the main thread; the render thread only reads the resulting volatile targets.
     */
    public static void tick() {
        final PlayingTrack track = active;
        if (track == null || track.cancelled) {
            return;
        }
        final Minecraft mc = Minecraft.getInstance();
        final LocalPlayer player = mc.player;
        track.paused = mc.isPaused() || player == null || mc.level == null;
        if (track.paused) {
            return; // hold position; render thread pauses the line
        }
        tickCounter++;

        if (track.fading) {
            track.fadeMul -= (float) PhysModServerConfig.getAmbientPlayFadeOutSpeed() * 2.0F;
            if (track.fadeMul <= 0.0F) {
                finishStop(track, true);
                return;
            }
        } else if (track.fadingIn && track.line != null) {
            track.fadeMul += (float) PhysModServerConfig.getAmbientPlayFadeOutSpeed() * 2.0F;
            if (track.fadeMul >= 1.0F) {
                track.fadeMul = 1.0F;
                track.fadingIn = false;
            }
        }

        // Round 4 fix F (RC4): MASTER only. The old MASTER×RECORDS/AMBIENT product muted ALL ambient
        // music whenever a player kept the RECORDS (or AMBIENT) slider at 0 — a very common setting.
        // javax.sound is outside the MC mixer anyway; loudness = MASTER × Sound Player volume percent.
        final float master = mc.options.getSoundSourceVolume(SoundSource.MASTER);
        float gain = track.volume * master;
        float pan = 0.0F;

        if (track.spatialFade || !track.stereo) {
            final Vec3 origin = track.origin;
            final Vec3 pos = player.position();
            final double dist = pos.distanceTo(origin);
            final double spatialRadius = Math.max(1.0, track.fadeDistance);

            if (track.spatialFade) {
                final double t = Mth.clamp(1.0 - dist / spatialRadius, 0.0, 1.0);
                final float spatialMul = (float) (t * t * (3.0 - 2.0 * t));
                gain *= spatialMul;
            }

            if (!track.stereo) {
                // Positional mono: distance envelope + height fade + occlusion + behind attenuation + pan.
                final double maxDist = PhysModServerConfig.getAmbientPlayMaxSoundDistance();
                if (!track.spatialFade && track.fadeMode == 1) { // FADE_BY_DISTANCE (skip when spatialFade owns curve)
                    final double factor = Math.max(0.0, 1.0 - dist / maxDist);
                    final double dy = Math.abs(player.getY() - origin.y);
                    final double heightFactor = Math.max(0.0, 1.0 - dy / (maxDist * 2.0));
                    gain *= (float) (factor * heightFactor);
                }
                // W1 (audio audit): mega-zone mono origins can sit THOUSANDS of blocks away. While the
                // track is inaudible (gain == 0 or beyond audible radius) skip the occlusion raycast
                // and the pan math entirely — the old code clipped eye->origin every 10 ticks regardless
                // of distance, raycasting across unloaded chunks for nothing.
                final double audibleRadius = track.spatialFade ? spatialRadius : maxDist;
                final boolean audible = gain > 0.0F && dist < audibleRadius;
                if (!audible) {
                    track.occlusion = 1.0F; // drop any stale muffling (uniform mono can stay audible far out)
                } else if (PhysModServerConfig.isAmbientPlayOcclusionEnabled()
                        && tickCounter % OCCLUSION_INTERVAL_TICKS == 0) {
                    // W1/S2: clamp the ray end so client main-thread level.clip never exceeds a bounded span
                    final double clipCap = Math.min(audibleRadius, Math.max(maxDist, 64.0));
                    final Vec3 eye = player.getEyePosition();
                    final Vec3 toOrigin = origin.subtract(eye);
                    final double eyeDist = toOrigin.length();
                    final Vec3 end = eyeDist > clipCap ? eye.add(toOrigin.scale(clipCap / eyeDist)) : origin;
                    final ClipContext ctx = new ClipContext(eye, end,
                            ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, player);
                    final BlockHitResult hit = mc.level.clip(ctx);
                    track.occlusion = hit.getType() != HitResult.Type.MISS
                            ? (float) PhysModServerConfig.getAmbientPlayOcclusionFactor() : 1.0F;
                }
                gain *= track.occlusion;

                if (audible) {
                    final Vec3 to = origin.subtract(pos);
                    final double len = to.length();
                    if (len > 1.0E-4) {
                        final Vec3 toDir = to.scale(1.0 / len);
                        final Vec3 forward = player.getLookAngle();
                        final double frontDot = toDir.dot(forward);
                        if (frontDot < 0.0) {
                            gain *= (float) (1.0 + frontDot * 0.25); // up to -25% directly behind
                        }
                        // Horizontal right vector; dot with the 3D direction naturally reduces pan for elevation.
                        final double fhLen = Math.sqrt(forward.x * forward.x + forward.z * forward.z);
                        if (fhLen > 1.0E-4) {
                            final double rx = -forward.z / fhLen;
                            final double rz = forward.x / fhLen;
                            pan = Mth.clamp((float) (toDir.x * rx + toDir.z * rz), -1.0F, 1.0F);
                        }
                    }
                }
            }
        }
        // Stereo without spatialFade = uniform zone-wide music: constant gain, no pan / distance / occlusion.
        track.targetGain = Math.max(0.0F, gain * track.fadeMul);
        track.targetPan = pan;
    }

    /** Stops a track immediately, recording (or clearing) its resume position. Client main thread. */
    private static void finishStop(final PlayingTrack track, final boolean saveResume) {
        if (track.cancelled) {
            return;
        }
        long position = track.startOffsetFrames;
        final SourceDataLine line = track.line;
        if (line != null) {
            try {
                position += line.getLongFramePosition();
            } catch (RuntimeException ignored) {
                // line already closed by the render thread
            }
        }
        if (saveResume && position > 0) {
            RESUME_FRAMES.put(track.trackId, position);
        } else {
            RESUME_FRAMES.remove(track.trackId);
        }
        track.cancelled = true;
        if (active == track) {
            active = null;
        }
    }

    // ------------------------------------------------------------------
    // Playback session (render thread)
    // ------------------------------------------------------------------

    private static final class PlayingTrack {
        final String trackId;
        final String ext;
        final String fileUrl;
        final SoundTrack.Format format;
        final long sizeBytes;
        final String sha1;
        /** Server-authoritative seek offset in seconds (&lt; 0 = use local {@code startOffsetFrames}). */
        final float seekSeconds;
        /** Monotonic timestamp when the play packet was received (for transfer/decode drift compensation). */
        final long receivedNanos = System.nanoTime();
        volatile long startOffsetFrames;

        // Parameters refreshed on seamless re-entry (main thread writes, render thread reads).
        volatile Vec3 origin;
        volatile float volume;
        volatile int fadeMode;
        volatile boolean stereo;
        volatile boolean muteVanillaMusic;
        volatile boolean spatialFade;
        volatile int fadeDistance = SoundPlayerBlockEntity.DEFAULT_FADE_DISTANCE;

        // Targets computed by tick() (main thread), consumed by the render thread.
        volatile float targetGain;
        volatile float targetPan;
        volatile float occlusion = 1.0F;
        volatile float fadeMul = 1.0F;
        volatile boolean paused;
        volatile boolean fading;
        volatile boolean fadingIn;
        volatile boolean cancelled;

        volatile SourceDataLine line;
        Thread thread;

        PlayingTrack(final S2CClientSoundPlayPacket pkt, final SoundTrack.Format format, final long resumeFrames) {
            this.trackId = pkt.trackId();
            // NORMALIZED lowercase extension from the parsed format, never the raw wire string —
            // local file names are always lowercase (<id>.<ext>), so a raw "MP3"/"WAV" from the
            // packet would miss the local folder.
            this.ext = format.extension();
            this.fileUrl = pkt.fileUrl();
            this.format = format;
            this.sizeBytes = pkt.sizeBytes();
            this.sha1 = pkt.sha1() == null ? "" : pkt.sha1();
            this.seekSeconds = Float.isFinite(pkt.seekSeconds()) ? pkt.seekSeconds() : -1.0F;
            this.startOffsetFrames = resumeFrames;
            if (pkt.fadeIn() && !pkt.spatialFade()) {
                this.fadeMul = 0.0F;
                this.fadingIn = true;
            } else {
                this.fadeMul = 1.0F;
                this.fadingIn = false;
            }
            applyParams(pkt);
        }

        void applyParams(final S2CClientSoundPlayPacket pkt) {
            this.origin = new Vec3(pkt.originX(), pkt.originY(), pkt.originZ());
            this.volume = Float.isFinite(pkt.volume()) ? Mth.clamp(pkt.volume(), 0.0F, 3.0F) : 0.0F;
            this.fadeMode = pkt.fadeMode();
            this.stereo = pkt.stereo();
            this.muteVanillaMusic = pkt.muteVanillaMusic();
            this.spatialFade = pkt.spatialFade();
            this.fadeDistance = Mth.clamp(pkt.fadeDistance(),
                    SoundPlayerBlockEntity.MIN_FADE_DISTANCE, SoundPlayerBlockEntity.MAX_FADE_DISTANCE);
        }

        void run() {
            AudioInputStream pcm = null;
            SourceDataLine localLine = null;
            boolean naturalEnd = false;
            try {
                pcm = loadWithRetry();
                if (pcm == null || cancelled) {
                    return;
                }
                final AudioFormat sf = pcm.getFormat();
                final int srcChannels = sf.getChannels();
                final int srcFrameSize = sf.getFrameSize();
                // Local-resume path only: server-synced tracks (seekSeconds >= 0) already sought
                // inside loadWithRetry() via AudioDecode.openPcm16At with drift compensation.
                if (seekSeconds < 0.0F && startOffsetFrames > 0) {
                    // W1: READ-AND-DISCARD, never skip() — provider skip() is broken for MP3/FLAC/
                    // non-16-bit WAV (FLAC throws, MP3 overshoots ~10x into EOF, WAV desyncs).
                    AudioDecode.discardPcmFrames(pcm, startOffsetFrames);
                }
                if (cancelled) {
                    return;
                }
                // Always render to a STEREO 16-bit line: mono is upmixed with software pan in software.
                final AudioFormat lineFormat = new AudioFormat(AudioFormat.Encoding.PCM_SIGNED,
                        sf.getSampleRate(), 16, 2, 4, sf.getSampleRate(), false);
                localLine = AudioSystem.getSourceDataLine(lineFormat);
                localLine.open(lineFormat, LINE_BUFFER_BYTES);
                localLine.start();
                this.line = localLine;
                PhysMod.LOGGER.info("[Ambient] Playing {}.{} ({} Hz, {}ch, stereo={}, fade={}, vol={}, seek={}s, muteMC={})",
                        trackId, ext, (int) sf.getSampleRate(), srcChannels, stereo, fadeMode, volume,
                        seekSeconds >= 0.0F ? String.format(java.util.Locale.ROOT, "%.2f", seekSeconds) : "local",
                        muteVanillaMusic);

                final byte[] inBuf = new byte[READ_CHUNK];
                final byte[] outBuf = new byte[READ_CHUNK * 4];
                float curGain = 0.0F;
                float curPan = 0.0F;
                while (!cancelled) {
                    if (paused) {
                        if (localLine.isRunning()) {
                            localLine.stop();
                        }
                        sleepQuietly(50);
                        continue;
                    }
                    if (!localLine.isRunning()) {
                        localLine.start();
                    }
                    final int n = pcm.read(inBuf);
                    if (n < 0) {
                        naturalEnd = true;
                        break;
                    }
                    final int frames = n / srcFrameSize;
                    curGain += (targetGain - curGain) * SMOOTHING;
                    curPan += (targetPan - curPan) * SMOOTHING;
                    final float leftGain = curGain * (curPan <= 0.0F ? 1.0F : 1.0F - curPan);
                    final float rightGain = curGain * (curPan >= 0.0F ? 1.0F : 1.0F + curPan);
                    int o = 0;
                    for (int i = 0; i < frames; i++) {
                        int left;
                        int right;
                        if (srcChannels == 1) {
                            final int s = readShortLE(inBuf, i * 2);
                            left = s;
                            right = s;
                        } else {
                            left = readShortLE(inBuf, i * 4);
                            right = readShortLE(inBuf, i * 4 + 2);
                        }
                        final int l = softClip16(left * leftGain);
                        final int r = softClip16(right * rightGain);
                        outBuf[o++] = (byte) (l & 0xFF);
                        outBuf[o++] = (byte) ((l >> 8) & 0xFF);
                        outBuf[o++] = (byte) (r & 0xFF);
                        outBuf[o++] = (byte) ((r >> 8) & 0xFF);
                    }
                    localLine.write(outBuf, 0, o);
                }
                if (naturalEnd && !cancelled) {
                    localLine.drain();
                }
            } catch (Throwable t) {
                if (!cancelled) {
                    PhysMod.LOGGER.warn("[Ambient] Client sound engine failed for {}: {}", trackId, t.toString());
                }
            } finally {
                if (localLine != null) {
                    try {
                        localLine.stop();
                        localLine.close();
                    } catch (RuntimeException ignored) {
                        // already closed
                    }
                    this.line = null;
                }
                if (pcm != null) {
                    try {
                        pcm.close();
                    } catch (IOException ignored) {
                        // best effort
                    }
                }
                if (!cancelled) {
                    // Natural end OR abnormal death (audit W2): release the session slot. The old code
                    // only cleaned up on naturalEnd, so a failed render thread (decode/line/IO error)
                    // left active pointing at a DEAD track with cancelled=false — the next
                    // play(sameTrackId) hit seamless re-entry and stayed silent forever.
                    // Mark cancelled IMMEDIATELY (volatile, render thread) so a main-thread play/stop/
                    // tick arriving before the cleanup task can never re-enter or fade a dead session,
                    // then finish the cleanup on the main thread.
                    cancelled = true;
                    final PlayingTrack self = this;
                    final boolean ended = naturalEnd;
                    Minecraft.getInstance().execute(() -> {
                        if (ended) {
                            // Track finished on its own: drop any resume position.
                            RESUME_FRAMES.remove(self.trackId);
                        }
                        if (active == self) {
                            active = null;
                        }
                    });
                }
            }
        }

        /**
         * Round 4 fix F: fetch + decode with retries. Each failure is logged and shown to the player
         * (actionbar while retrying, chat on final failure) — never a silent warn. Returns null when
         * cancelled or when all attempts failed (the caller's finally-block releases the session).
         */
        private AudioInputStream loadWithRetry() {
            Throwable last = null;
            for (int attempt = 1; attempt <= MAX_LOAD_ATTEMPTS && !cancelled; attempt++) {
                try {
                    final Path file = ensureFile();
                    if (cancelled) {
                        return null;
                    }
                    if (seekSeconds >= 0.0F) {
                        final double targetSec = seekSeconds + (System.nanoTime() - receivedNanos) / 1.0e9;
                        final AudioInputStream pcm = AudioDecode.openPcm16At(file, format, targetSec);
                        final float sampleRate = pcm.getFormat().getSampleRate();
                        if (sampleRate > 0.0F) {
                            this.startOffsetFrames = (long) ((seekSeconds + (System.nanoTime() - receivedNanos) / 1.0e9) * sampleRate);
                        }
                        return pcm;
                    }
                    return AudioDecode.openPcm16(file, format);
                } catch (Throwable t) {
                    last = t;
                    if (cancelled) {
                        return null;
                    }
                    if (attempt < MAX_LOAD_ATTEMPTS) {
                        PhysMod.LOGGER.warn("[Ambient] Load attempt {}/{} failed for {}: {} — retrying in {} ms",
                                attempt, MAX_LOAD_ATTEMPTS, trackId, t.toString(), RETRY_BASE_DELAY_MS * attempt);
                        notifyRetry(attempt);
                        sleepQuietly(RETRY_BASE_DELAY_MS * attempt);
                    }
                }
            }
            if (!cancelled && last != null) {
                PhysMod.LOGGER.error("[Ambient] Could not load track {} after {} attempts (local folder + HTTP)",
                        trackId, MAX_LOAD_ATTEMPTS, last);
                notifyLoadFailed(last);
            }
            return null;
        }

        /** Actionbar notice while a load retry is pending (client main thread). */
        private void notifyRetry(final int attempt) {
            final String id = trackId;
            Minecraft.getInstance().execute(() -> {
                final LocalPlayer player = Minecraft.getInstance().player;
                if (player != null) {
                    player.displayClientMessage(Component.translatableWithFallback(
                            "message.frontmine.ambient.retrying",
                            "FrontMine: loading track %s failed — retry %s/%s…", id, attempt, MAX_LOAD_ATTEMPTS), true);
                }
            });
        }

        /** Persistent chat notice when every load attempt failed (client main thread). */
        private void notifyLoadFailed(final Throwable cause) {
            final String id = trackId;
            final String reason = cause.getMessage() == null ? cause.toString() : cause.getMessage();
            Minecraft.getInstance().execute(() -> {
                final LocalPlayer player = Minecraft.getInstance().player;
                if (player != null) {
                    player.displayClientMessage(Component.translatableWithFallback(
                            "message.frontmine.ambient.load_failed",
                            "FrontMine: could not load music track %s (%s). Check AutoModpack sync / server connection; details in the log.",
                            id, reason), false);
                }
            });
        }

        /**
         * Returns the original file to decode from the LOCAL library folder
         * {@code frontmine/audio/} (game dir) — the same folder the manifest sync and AutoModpack
         * deliver into. Validated by size + SHA-1 from the play packet. A missing file with an
         * empty {@code fileUrl} is requested OVER THE MC CONNECTION (round 6 primary channel,
         * {@link ClientFileReceiver#requestFromPlay}) and this attempt fails so the load retries
         * pick the file up once the chunked transfer completes. A stale file with a URL is
         * HTTP-fetched (fallback); a stale file without a URL degrades with a warning rather than
         * silence.
         */
        private Path ensureFile() throws IOException {
            final Path dir = ClientAudioSync.audioDir();
            final String name = trackId + "." + ext;
            final Path file = dir.resolve(name);
            boolean localPresent = false;
            if (sizeBytes > 0 && Files.isRegularFile(file) && Files.size(file) == sizeBytes) {
                localPresent = true;
                if (sha1.isEmpty() || sha1.equals(com.physmod.ambient.pack.SoundLibrary.sha1OfFile(file))) {
                    return file; // current
                }
                if (fileUrl == null || fileUrl.isEmpty()) {
                    PhysMod.LOGGER.warn("[Ambient] Local {} is stale (SHA-1 mismatch) and no HTTP URL was sent — playing it anyway", name);
                    return file;
                }
                // stale + URL available -> re-download below
            }
            if (fileUrl == null || fileUrl.isEmpty()) {
                // Round 6: no HTTP URL (the default — urlBase is only advertised with an explicit
                // publicHost/publicUrl). Request the original over the EXISTING MC connection; the
                // transfer runs in the background and the load retries below pick the file up.
                ClientFileReceiver.requestFromPlay(trackId, ext, sizeBytes, sha1);
                throw new IOException("No local copy of " + name + " in frontmine/audio/ — "
                        + "requested over the MC connection (transfer in flight, retry pending)");
            }
            if (sizeBytes <= 0 || sizeBytes > MAX_DOWNLOAD_BYTES) {
                throw new IOException("Refusing to download original of implausible size " + sizeBytes);
            }
            Files.createDirectories(dir);
            final Path tmp = dir.resolve(name + ".part");
            try {
                ClientAudioSync.download(fileUrl, tmp, sizeBytes);
                if (!sha1.isEmpty() && !sha1.equals(com.physmod.ambient.pack.SoundLibrary.sha1OfFile(tmp))) {
                    throw new IOException("SHA-1 mismatch after downloading " + name);
                }
                try {
                    Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                // S1: never leave a partial download behind (no-op after a successful move).
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException ignored) {
                    // best effort
                }
            }
            if (localPresent) {
                PhysMod.LOGGER.info("[Ambient] Refreshed stale local file {}", name);
            }
            return file;
        }
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private static int readShortLE(final byte[] b, final int p) {
        return (short) ((b[p] & 0xFF) | (b[p + 1] << 8));
    }

    /**
     * Round 10 soft limiter above &plusmn;28000 into [-32767, 32767]: strictly linear inside
     * [-28000, 28000] (zero distortion at normal levels), C1-smooth hyperbolic asymptote above
     * so boosting quiet tracks up to 200-300% sounds clean and loud without hard-clipping crackle.
     */
    private static int softClip16(final float v) {
        if (!Float.isFinite(v)) {
            return 0;
        }
        if (v > SOFT_CLIP_KNEE) {
            final float excess = v - SOFT_CLIP_KNEE;
            return Math.min(32767, (int) (SOFT_CLIP_KNEE + SOFT_CLIP_HEADROOM * excess / (excess + SOFT_CLIP_HEADROOM)));
        }
        if (v < -SOFT_CLIP_KNEE) {
            final float excess = -v - SOFT_CLIP_KNEE;
            return Math.max(-32767, -(int) (SOFT_CLIP_KNEE + SOFT_CLIP_HEADROOM * excess / (excess + SOFT_CLIP_HEADROOM)));
        }
        return (int) v;
    }

    private static void sleepQuietly(final long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}