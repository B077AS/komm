package komm.utils;

import lombok.extern.slf4j.Slf4j;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.SourceDataLine;
import java.io.BufferedInputStream;
import java.io.InputStream;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Bundled notification sounds, played through Java Sound.
 *
 * <p>They used to go through JavaFX Media: probing it at startup booted its GStreamer engine
 * (native libraries, its own threads and buffers, kept for the whole session), and every sound
 * built a new media pipeline. Because Media cannot read jar: URLs, the startup also mounted the
 * whole application jar as a zip file system to extract the mp3s to disk. The clips are a second
 * or two of mp3, so now each is decoded once, on first use, straight from the classpath by
 * mp3spi (pure Java — the decoder the old Linux fallback already used), kept as PCM, and written
 * to a short-lived {@link SourceDataLine}. Volume is applied to the samples (linear amplitude,
 * as MediaPlayer's volume was), so it also works on lines without a gain control.</p>
 */
@Slf4j
public final class NotificationSounds {

    public static final String MESSAGE_RECEIVED = "universfield-new-notification-010-352755.mp3";
    public static final String CHANNEL_JOIN = "universfield-new-notification-07-210334.mp3";
    public static final String STREAM_WATCH_STARTED = "universfield-new-notification-08-352461.mp3";
    public static final String STREAM_WATCH_ENDED = "universfield-new-notification-014-363678.mp3";
    public static final String STREAM_STARTED = "universfield-new-notification-019-363747.mp3";

    private static final String CLASSPATH_DIR = "/sounds";

    /** Decoded 16-bit little-endian PCM of one clip. */
    private record Pcm(AudioFormat format, byte[] data) {}

    /** Decoded clips by file name (a handful, a few hundred KB each). */
    private static final Map<String, Pcm> DECODED = new ConcurrentHashMap<>();

    private NotificationSounds() {}

    /** Plays a bundled sound at {@code volume} (0–1, linear). Returns immediately. */
    public static void play(String fileName, double volume) {
        if (volume <= 0) return;
        Thread.ofVirtual().name("notification-sound").start(() -> {
            Pcm pcm = decoded(fileName);
            if (pcm != null) write(pcm, volume, false, fileName);
        });
    }

    /** Plays a bundled sound backwards. Returns immediately. */
    public static void playReversed(String fileName, double volume) {
        if (volume <= 0) return;
        Thread.ofVirtual().name("notification-sound").start(() -> {
            Pcm pcm = decoded(fileName);
            if (pcm != null) write(pcm, volume, true, fileName);
        });
    }

    private static Pcm decoded(String fileName) {
        return DECODED.computeIfAbsent(fileName, NotificationSounds::decode);
    }

    /** Decodes a bundled mp3 to 16-bit PCM, or null (not cached) if that fails. */
    private static Pcm decode(String fileName) {
        try (InputStream raw = NotificationSounds.class.getResourceAsStream(CLASSPATH_DIR + "/" + fileName)) {
            if (raw == null) {
                log.warn("Bundled notification sound not found on classpath: {}", fileName);
                return null;
            }
            try (AudioInputStream mp3In = AudioSystem.getAudioInputStream(new BufferedInputStream(raw))) {
                AudioFormat src = mp3In.getFormat();
                AudioFormat pcm = new AudioFormat(AudioFormat.Encoding.PCM_SIGNED,
                        src.getSampleRate(), 16, src.getChannels(),
                        src.getChannels() * 2, src.getSampleRate(), false);
                try (AudioInputStream pcmIn = AudioSystem.getAudioInputStream(pcm, mp3In)) {
                    return new Pcm(pcm, pcmIn.readAllBytes());
                }
            }
        } catch (Exception e) {
            log.warn("Failed to decode notification sound {}: {}", fileName, e.getMessage());
            return null;
        }
    }

    /** Blocking playback of a volume-scaled (optionally time-reversed) copy of the clip. */
    private static void write(Pcm pcm, double volume, boolean reversed, String fileName) {
        byte[] src = pcm.data();
        int frameSize = pcm.format().getFrameSize();
        int frames = src.length / frameSize;
        byte[] out = new byte[frames * frameSize];
        double gain = Math.min(volume, 1.0);
        for (int f = 0; f < frames; f++) {
            int from = f * frameSize;
            // Reverse whole sample frames (all channels together), not raw bytes.
            int to = (reversed ? frames - 1 - f : f) * frameSize;
            for (int b = 0; b < frameSize; b += 2) {
                int s = (short) ((src[from + b] & 0xFF) | (src[from + b + 1] << 8));
                s = (int) Math.round(s * gain);
                out[to + b]     = (byte) s;
                out[to + b + 1] = (byte) (s >> 8);
            }
        }
        try (SourceDataLine line = AudioSystem.getSourceDataLine(pcm.format())) {
            line.open(pcm.format());
            line.start();
            line.write(out, 0, out.length);
            line.drain();
        } catch (Exception e) {
            log.warn("Failed to play notification sound {}: {}", fileName, e.getMessage());
        }
    }
}
