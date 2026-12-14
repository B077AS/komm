package komm.webrtc.pipeline;

import dev.onvoid.webrtc.media.audio.AudioProcessing;
import dev.onvoid.webrtc.media.audio.AudioProcessingConfig;
import dev.onvoid.webrtc.media.audio.AudioProcessingStreamConfig;
import lombok.extern.slf4j.Slf4j;

/**
 * Wraps WebRTC AEC3 via webrtc-java AudioProcessing.
 *
 * Note: no render (speaker) reference is fed to AEC3. Feeding one was tried and made AEC3 remove
 * large parts of the user's own speech, so it was dropped. AEC3 still provides some suppression
 * through its internal model — users with speakers see reduced echo, users with headphones are
 * unaffected.
 *
 * Processes in two 10 ms sub-frames as required by the WebRTC APM (each call to
 * processStream/processReverseStream must be exactly 10 ms of audio).
 *
 * Ported from Java-vad reference project.
 */
@Slf4j
public class AecProcessor implements AutoCloseable {

    private static final int SAMPLE_RATE  = 48_000;
    private static final int NUM_CHANNELS = 1;
    /** 10 ms @ 48 kHz × 1 channel × 2 bytes/sample */
    private static final int HALF_BYTES   = 480 * 2;
    private static final int HALF_SAMPLES = 480;

    // Reused 10 ms buffers for processCapture (pipeline thread only).
    private final byte[] capIn  = new byte[HALF_BYTES];
    private final byte[] capOut = new byte[HALF_BYTES];

    private AudioProcessing apm;
    private final AudioProcessingStreamConfig streamCfg =
            new AudioProcessingStreamConfig(SAMPLE_RATE, NUM_CHANNELS);

    private volatile boolean enabled = true;

    public AecProcessor() {
        initialize();
    }

    private void initialize() {
        try {
            AudioProcessingConfig cfg = new AudioProcessingConfig();
            cfg.echoCanceller.enabled = true;
            // webrtc-java 0.15+ added this legacy AGC1 struct alongside AGC2; explicitly
            // disable it — AdaptiveAnalog mode needs OS-mixer coupling via
            // stream_analog_level() that this app never wires up.
            cfg.gainController.enabled = false;
            apm = new AudioProcessing();
            apm.applyConfig(cfg);
            log.info("[AEC] WebRTC AEC3 initialized");
        } catch (Exception e) {
            log.error("[AEC] Failed to initialize AEC3: {}", e.getMessage(), e);
            apm = null;
        }
    }

    /**
     * Process a 960-sample (20 ms @ 48 kHz) capture frame through AEC3.
     * Internally split into two 10 ms sub-frames as required by the WebRTC APM.
     */
    public void processCapture(short[] input, short[] output) {
        if (!enabled || apm == null) {
            System.arraycopy(input, 0, output, 0, input.length);
            return;
        }
        try {
            // Two 10 ms sub-frames through reused buffers (called only from the pipeline thread).
            AudioConverter.shortToBytes(input, 0, HALF_SAMPLES, capIn);
            apm.processStream(capIn, streamCfg, streamCfg, capOut);
            AudioConverter.bytesToShort(capOut, output, 0);
            AudioConverter.shortToBytes(input, HALF_SAMPLES, HALF_SAMPLES, capIn);
            apm.processStream(capIn, streamCfg, streamCfg, capOut);
            AudioConverter.bytesToShort(capOut, output, HALF_SAMPLES);
        } catch (Exception e) {
            log.warn("[AEC] processCapture error: {}", e.getMessage());
            System.arraycopy(input, 0, output, 0, input.length);
        }
    }

    /**
     * Feed a render (speaker playback) frame to AEC3 as echo reference.
     * Call this with decoded remote audio frames just before they reach the speaker
     * if the render signal can be intercepted at the application level.
     */
    public void processRenderFrame(short[] renderFrame) {
        if (!enabled || apm == null) return;
        try {
            byte[] bytes = AudioConverter.shortToBytes(renderFrame);
            byte[] half0 = new byte[HALF_BYTES], half1 = new byte[HALF_BYTES];
            System.arraycopy(bytes, 0,          half0, 0, HALF_BYTES);
            System.arraycopy(bytes, HALF_BYTES, half1, 0, HALF_BYTES);
            apm.processReverseStream(half0, streamCfg, streamCfg, half0);
            apm.processReverseStream(half1, streamCfg, streamCfg, half1);
        } catch (Exception e) {
            log.warn("[AEC] processRenderFrame error: {}", e.getMessage());
        }
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
        if (apm == null) return;
        try {
            AudioProcessingConfig cfg = new AudioProcessingConfig();
            cfg.echoCanceller.enabled = enabled;
            cfg.gainController.enabled = false;
            apm.applyConfig(cfg);
        } catch (Exception e) {
            log.warn("[AEC] Failed to apply config: {}", e.getMessage());
        }
    }

    public boolean isEnabled() { return enabled; }

    @Override
    public void close() {
        if (apm != null) {
            try { apm.dispose(); } catch (Exception ignored) {}
            apm = null;
        }
    }
}
