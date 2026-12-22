package com.physmod.ambient.pack;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.UnsupportedAudioFileException;
import java.io.IOException;
import java.nio.file.Path;

/**
 * WAV metadata probe via {@code javax.sound.sampled} (5.3a). Reads only the file header/format —
 * {@link AudioSystem#getAudioInputStream(java.io.File)} parses the RIFF/WAVE container through the
 * built-in WAV {@code AudioFileReader} SPI and never opens a mixer or {@code SourceDataLine}, so it
 * is safe on a headless dedicated server (no audio device required).
 *
 * <p>Channels and sample rate come from {@link AudioFormat}; duration is
 * {@code frameLength / frameRate} when the header reports a concrete frame count. Malformed or
 * non-WAV files throw {@link IOException} so the library scan skips them with a warning (mirrors
 * {@link OggProbe}). The actual WAV playback engine is the client companion (5.3b), not this class.
 */
public final class WavProbe {

    private WavProbe() {
    }

    public static OggProbe.Result probe(Path file) throws IOException {
        try (AudioInputStream ais = AudioSystem.getAudioInputStream(file.toFile())) {
            AudioFormat format = ais.getFormat();
            int channels = format.getChannels();
            float sampleRate = format.getSampleRate();
            if (channels < 1 || channels > 2) {
                throw new IOException("Unsupported WAV channel count " + channels + " (need mono/stereo): " + file);
            }
            if (sampleRate <= 0.0F || sampleRate == AudioSystem.NOT_SPECIFIED) {
                throw new IOException("Invalid WAV sample rate " + sampleRate + ": " + file);
            }
            long frameLength = ais.getFrameLength();
            float frameRate = format.getFrameRate();
            double duration = 0.0;
            if (frameLength > 0 && frameRate > 0.0F && frameRate != AudioSystem.NOT_SPECIFIED) {
                duration = frameLength / (double) frameRate;
            }
            return new OggProbe.Result(channels, (int) sampleRate, duration);
        } catch (UnsupportedAudioFileException e) {
            throw new IOException("Not a supported WAV file: " + file, e);
        } catch (RuntimeException e) {
            // Defensive: a broken file / SPI must never crash the scan thread.
            throw new IOException("Could not probe WAV file " + file + ": " + e, e);
        }
    }
}