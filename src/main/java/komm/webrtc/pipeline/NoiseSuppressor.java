package komm.webrtc.pipeline;

import de.maxhenkel.rnnoise4j.Denoiser;
import dev.onvoid.webrtc.media.audio.AudioProcessing;
import dev.onvoid.webrtc.media.audio.AudioProcessingConfig;
import dev.onvoid.webrtc.media.audio.AudioProcessingStreamConfig;
import lombok.extern.slf4j.Slf4j;

/**
 * Noise suppression with two backends:
 *  1. RNNoise (via rnnoise4j) — primary, 48 kHz native, bundles native library
 *  2. WebRTC NS              — fallback when rnnoise4j fails to load
 *
 * RNNoise processes 480-sample (10 ms) frames; our 960-sample (20 ms) pipeline
 * frame is split into two halves before inference.
 *
 * Denoising runs inline on the pipeline thread: RNNoise needs a fraction of a millisecond
 * per 10 ms of audio, far inside the 20 ms frame budget. It used to run on its own
 * inference thread behind two ring buffers, which cost a thread that woke 50+ times a
 * second (10 times a second even outside voice), two hand-offs and ~15 short-lived arrays
 * per frame. The output keeps that design's steady-state timing exactly: each call returns
 * the denoised PREVIOUS frame (one frame, 20 ms, of delay; silence for the very first
 * frame), because the VAD gate downstream was tuned against that alignment.
 *
 * Ported from Java-vad reference project.
 */
@Slf4j
public class NoiseSuppressor implements AutoCloseable {

    private static final int SAMPLE_RATE   = 48_000;
    private static final int FRAME_SIZE    = 960;    // 20 ms @ 48 kHz
    private static final int RNNOISE_FRAME = 480;    // 10 ms — RNNoise native frame size
    private static final int HALF_BYTES    = 480 * 2;

    // ── RNNoise primary backend ───────────────────────────────────────────────
    private Denoiser denoiser;
    private boolean  rnnoiseLoaded = false;

    // ── WebRTC NS fallback ────────────────────────────────────────────────────
    private AudioProcessing fallbackApm;
    private final AudioProcessingStreamConfig streamCfg =
            new AudioProcessingStreamConfig(SAMPLE_RATE, 1);

    // ── Reused buffers (pipeline thread only) ─────────────────────────────────
    /** Denoised previous frame — what the next call returns. Silence until the first frame. */
    private short[] delayed = new short[FRAME_SIZE];
    private short[] scratch = new short[FRAME_SIZE];
    private final short[] half   = new short[RNNOISE_FRAME];
    private final byte[]  apmIn  = new byte[HALF_BYTES];
    private final byte[]  apmOut = new byte[HALF_BYTES];

    private volatile boolean enabled       = true;
    private volatile boolean rnnoiseFailed = false;

    /** Human-readable status shown in settings UI. */
    public volatile String backendStatus = "Initializing…";

    public NoiseSuppressor(boolean enabled) {
        this.enabled = enabled;
        initFallbackApm();
        tryLoadRNNoise();
    }

    // ── Initialization ────────────────────────────────────────────────────────

    private void initFallbackApm() {
        try {
            AudioProcessingConfig cfg = new AudioProcessingConfig();
            cfg.noiseSuppression.enabled = true;
            cfg.noiseSuppression.level   = AudioProcessingConfig.NoiseSuppression.Level.HIGH;
            // See AgcProcessor for why this legacy AGC1 struct is explicitly disabled.
            cfg.gainController.enabled = false;
            fallbackApm = new AudioProcessing();
            fallbackApm.applyConfig(cfg);
            log.info("[NS] WebRTC NS fallback initialized");
        } catch (Exception e) {
            log.error("[NS] Failed to initialize WebRTC NS fallback: {}", e.getMessage(), e);
        }
    }

    private void tryLoadRNNoise() {
        try {
            denoiser = new Denoiser();
            rnnoiseLoaded = true;
            backendStatus = "RNNoise (native, 48 kHz)";
            log.info("[NS] RNNoise loaded — frame size {} samples", denoiser.getFrameSize());
        } catch (Exception e) {
            log.warn("[NS] RNNoise unavailable ({}), using WebRTC NS fallback", e.getMessage());
            backendStatus = "WebRTC NS (RNNoise unavailable)";
            rnnoiseFailed = true;
        }
    }

    // ── Public API ────────────────────────────────────────────────────────────

    /**
     * Noise-suppresses a 960-sample (20 ms @ 48 kHz) frame. {@code output} receives the
     * denoised previous frame (see class comment). Pipeline thread only.
     */
    public void processFrame(short[] input, short[] output) {
        if (!enabled) {
            System.arraycopy(input, 0, output, 0, input.length);
            return;
        }
        System.arraycopy(delayed, 0, output, 0, FRAME_SIZE);
        denoise(input, scratch);
        short[] t = delayed;
        delayed = scratch;
        scratch = t;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
        if (fallbackApm != null) {
            try {
                AudioProcessingConfig cfg = new AudioProcessingConfig();
                cfg.noiseSuppression.enabled = enabled;
                cfg.noiseSuppression.level   = AudioProcessingConfig.NoiseSuppression.Level.HIGH;
                cfg.gainController.enabled = false;
                fallbackApm.applyConfig(cfg);
            } catch (Exception e) {
                log.warn("[NS] Failed to apply fallback config: {}", e.getMessage());
            }
        }
    }

    public boolean isEnabled()       { return enabled; }
    public boolean isRNNoiseActive() { return rnnoiseLoaded && !rnnoiseFailed; }

    // ── Denoising ─────────────────────────────────────────────────────────────

    private void denoise(short[] in, short[] out) {
        try {
            if (isRNNoiseActive()) {
                for (int off = 0; off < FRAME_SIZE; off += RNNOISE_FRAME) {
                    System.arraycopy(in, off, half, 0, RNNOISE_FRAME);
                    denoiser.denoiseInPlace(half);
                    System.arraycopy(half, 0, out, off, RNNOISE_FRAME);
                }
            } else if (fallbackApm != null) {
                for (int off = 0; off < FRAME_SIZE; off += RNNOISE_FRAME) {
                    AudioConverter.shortToBytes(in, off, RNNOISE_FRAME, apmIn);
                    fallbackApm.processStream(apmIn, streamCfg, streamCfg, apmOut);
                    AudioConverter.bytesToShort(apmOut, out, off);
                }
            } else {
                System.arraycopy(in, 0, out, 0, FRAME_SIZE);
            }
        } catch (Exception e) {
            log.error("[NS] Denoise error: {}", e.getMessage(), e);
            System.arraycopy(in, 0, out, 0, FRAME_SIZE);
        }
    }

    // ── Cleanup ───────────────────────────────────────────────────────────────

    /** Call only after the pipeline thread has stopped (UserAudioPipeline.close does). */
    @Override
    public void close() {
        if (denoiser != null) {
            try { denoiser.close(); } catch (Exception ignored) {}
        }
        if (fallbackApm != null) {
            try { fallbackApm.dispose(); } catch (Exception ignored) {}
        }
    }
}
