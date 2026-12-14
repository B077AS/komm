package komm.webrtc.pipeline;

import dev.onvoid.webrtc.media.audio.AudioProcessing;
import dev.onvoid.webrtc.media.audio.AudioProcessingConfig;
import dev.onvoid.webrtc.media.audio.AudioProcessingStreamConfig;
import lombok.extern.slf4j.Slf4j;

/**
 * Wraps WebRTC AGC2 (Adaptive Gain Control) via webrtc-java AudioProcessing.
 *
 * Uses adaptiveDigital mode which works well with high-end microphones that already
 * have flat frequency response and good SNR — it normalizes levels without the
 * analog-style gain pumping of older AGC implementations.
 *
 * Splits 20 ms frames into two 10 ms halves as required by the WebRTC APM.
 *
 * Ported from Java-vad reference project.
 */
@Slf4j
public class AgcProcessor implements AutoCloseable {

    private static final int SAMPLE_RATE  = 48_000;
    private static final int NUM_CHANNELS = 1;
    /** 10 ms @ 48 kHz × 1 channel × 2 bytes/sample */
    private static final int HALF_BYTES   = 480 * 2;
    private static final int HALF_SAMPLES = 480;

    // Reused 10 ms buffers for processFrame.
    private final byte[] in10  = new byte[HALF_BYTES];
    private final byte[] out10 = new byte[HALF_BYTES];

    private AudioProcessing apm;
    private final AudioProcessingStreamConfig streamCfg =
            new AudioProcessingStreamConfig(SAMPLE_RATE, NUM_CHANNELS);

    private volatile boolean enabled = true;

    public AgcProcessor(boolean enabled) {
        this.enabled = enabled;
        initialize();
    }

    private void initialize() {
        try {
            AudioProcessingConfig cfg = new AudioProcessingConfig();
            cfg.gainControllerDigital.enabled = true;
            cfg.gainControllerDigital.adaptiveDigital.enabled = true;
            // webrtc-java 0.15+ added this legacy AGC1 struct alongside AGC2; explicitly
            // disable it — AdaptiveAnalog mode needs OS-mixer coupling via
            // stream_analog_level() that this app never wires up, so leaving it at just
            // its Java-side default risks the native APM running an unwired analog gain
            // stage on top of AGC2, which is audible as static/pumping.
            cfg.gainController.enabled = false;
            apm = new AudioProcessing();
            apm.applyConfig(cfg);
            log.info("[AGC] WebRTC AGC initialized (adaptiveDigital enabled)");
        } catch (Exception e) {
            log.error("[AGC] Failed to initialize AGC: {}", e.getMessage(), e);
            apm = null;
        }
    }

    /**
     * Process a 960-sample (20 ms @ 48 kHz) capture frame through AGC.
     * Internally split into two 10 ms sub-frames as required by the WebRTC APM.
     */
    public void processFrame(short[] input, short[] output) {
        if (!enabled || apm == null) {
            System.arraycopy(input, 0, output, 0, input.length);
            return;
        }
        try {
            // Two 10 ms sub-frames through reused buffers (each instance is driven by one thread).
            AudioConverter.shortToBytes(input, 0, HALF_SAMPLES, in10);
            apm.processStream(in10, streamCfg, streamCfg, out10);
            AudioConverter.bytesToShort(out10, output, 0);
            AudioConverter.shortToBytes(input, HALF_SAMPLES, HALF_SAMPLES, in10);
            apm.processStream(in10, streamCfg, streamCfg, out10);
            AudioConverter.bytesToShort(out10, output, HALF_SAMPLES);
        } catch (Exception e) {
            log.warn("[AGC] processFrame error: {}", e.getMessage());
            System.arraycopy(input, 0, output, 0, input.length);
        }
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
        if (apm == null) return;
        try {
            AudioProcessingConfig cfg = new AudioProcessingConfig();
            cfg.gainControllerDigital.enabled = enabled;
            cfg.gainControllerDigital.adaptiveDigital.enabled = enabled;
            cfg.gainController.enabled = false;
            apm.applyConfig(cfg);
        } catch (Exception e) {
            log.warn("[AGC] Failed to apply config: {}", e.getMessage());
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
