package komm.ui.screenshare;

import dev.onvoid.webrtc.media.FourCC;
import dev.onvoid.webrtc.media.video.VideoBufferConverter;
import dev.onvoid.webrtc.media.video.VideoFrame;
import dev.onvoid.webrtc.media.video.VideoFrameBuffer;
import dev.onvoid.webrtc.media.video.VideoTrackSink;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.image.ImageView;
import javafx.scene.image.PixelBuffer;
import javafx.scene.image.PixelFormat;
import javafx.scene.image.WritableImage;
import javafx.scene.layout.StackPane;
import javafx.stage.Window;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A JavaFX pane that renders incoming WebRTC video frames with minimal latency and CPU.
 *
 * <h3>One conversion per displayed frame, at the displayed size</h3>
 *
 * <ul>
 *   <li>The decoder thread only parks the newest frame in {@link #latest} (releasing one the
 *       FX thread never got to) and schedules a render. Frames that arrive faster than the
 *       screen shows them are dropped before any work is done on them.</li>
 *   <li>The FX thread takes that frame, scales it natively (libyuv, through
 *       {@link VideoFrameBuffer#cropAndScale}) to the size it actually occupies on screen,
 *       and converts it I420→ARGB straight into the {@link PixelBuffer}'s memory inside
 *       {@link PixelBuffer#updateBuffer}. A 1080p share shown in a 640x360 tile is converted
 *       and uploaded at ~720x405 instead of 1920x1080: about 7x less to convert, copy and
 *       upload, every frame.</li>
 * </ul>
 *
 * <p>The previous version converted every frame at full source resolution on the decoder
 * thread into a direct buffer, copied that whole buffer again on the FX thread, and uploaded
 * it at full resolution for the GPU to shrink: ~24 MB of memory traffic per 1080p frame,
 * 1.4 GB/s at 60 fps, whatever the tile size.</p>
 *
 * <p>{@link #getVideoWidth()}/{@link #getVideoHeight()} still report the SOURCE resolution
 * (callers use them for the letterbox maths); only the texture is smaller.</p>
 *
 * <h3>Why the first ~10 seconds are choppy (and how to actually fix it)</h3>
 *
 * <p>The warm-up choppiness is <b>not</b> a rendering problem — it is WebRTC's
 * built-in bandwidth estimator (BWE/REMB/TWCC) starting the sender at a very
 * low bitrate (~150-300 kbps) and probing upward over 5–15 seconds.
 * The fix is on the <b>sender side</b>: set {@code minBitrate} on the
 * {@code RTCRtpSender} so the stack never starts below a usable floor.
 * See {@code ScreenShareBitrateHelper} for the required call.</p>
 *
 * <h3>Why quality degrades during motion</h3>
 *
 * <p>Same root cause: if {@code maxBitrate} is unset or too low, the VP8/VP9
 * encoder drops quality during scenes with high temporal complexity. Setting a
 * generous {@code maxBitrate} (3–6 Mbps for 1080p screen share) fixes this.
 * Again, this must be applied on the sender, not here.</p>
 */
public class VideoSinkView extends StackPane implements VideoTrackSink {

    /** Below this source→screen ratio the frame is scaled natively before conversion. */
    private static final double SCALE_THRESHOLD = 0.95;
    /** Scale factors are rounded up to 1/16 steps so a live window resize doesn't reallocate every frame. */
    private static final double SCALE_STEP = 16.0;

    // ── Decoder thread → FX thread hand-off ───────────────────────────────────

    /** Newest undisplayed frame (we own one reference to it). */
    private final AtomicReference<VideoFrame> latest = new AtomicReference<>(null);

    /** Guards against flooding the FX event queue. */
    private final AtomicBoolean renderQueued = new AtomicBoolean(false);

    // ── FX-thread state ───────────────────────────────────────────────────────

    /** Direct ByteBuffer that backs the JavaFX PixelBuffer. FX-thread only. */
    private ByteBuffer fxArgbBuffer;
    private PixelBuffer<IntBuffer> pixelBuffer;
    private WritableImage writableImage;
    /** Size of the texture (the possibly scaled frame). */
    private int texWidth = -1;
    private int texHeight = -1;
    /** Size of the source frames. */
    private int currentWidth = -1;
    private int currentHeight = -1;

    // ── Misc ──────────────────────────────────────────────────────────────────

    private final ImageView imageView = new ImageView();
    private volatile boolean disposed = false;
    private boolean firstFrameShown = false;
    private Runnable onFirstFrameReceived;
    private Runnable onDimensionsChanged;

    // ── Constructor ───────────────────────────────────────────────────────────

    /** Standard constructor — 16 px side padding, 12 px rounded corners. */
    public VideoSinkView() {
        this(16, 12);
    }

    /**
     * @param horizontalPad px of padding on each side (0 = fills container)
     * @param cornerArc     arc radius for the rounded clip (0 = sharp)
     */
    public VideoSinkView(int horizontalPad, int cornerArc) {
        setAlignment(Pos.CENTER);
        setStyle("-fx-background-color: -color-bg-void;");
        setPadding(new Insets(0, horizontalPad, 0, horizontalPad));
        setMinSize(0, 0);
        setMaxSize(Double.MAX_VALUE, Double.MAX_VALUE);

        imageView.setPreserveRatio(true);
        imageView.setSmooth(true);
        imageView.fitWidthProperty().bind(widthProperty().subtract(horizontalPad * 2));
        imageView.fitHeightProperty().bind(heightProperty());

        javafx.scene.shape.Rectangle clip = new javafx.scene.shape.Rectangle();
        clip.setArcWidth(cornerArc);
        clip.setArcHeight(cornerArc);
        imageView.layoutBoundsProperty().addListener((obs, oldBounds, newBounds) -> {
            clip.setWidth(newBounds.getWidth());
            clip.setHeight(newBounds.getHeight());
            clip.setX(newBounds.getMinX());
            clip.setY(newBounds.getMinY());
        });
        imageView.setClip(clip);

        getChildren().add(imageView);
    }

    // ── Public API ────────────────────────────────────────────────────────────

    public void setOnFirstFrameReceived(Runnable callback) {
        this.onFirstFrameReceived = callback;
    }

    public void setOnDimensionsChanged(Runnable callback) { this.onDimensionsChanged = callback; }
    /** Width of the incoming video (not of the possibly smaller texture it is drawn from). */
    public int getVideoWidth()  { return currentWidth;  }
    /** Height of the incoming video (not of the possibly smaller texture it is drawn from). */
    public int getVideoHeight() { return currentHeight; }

    // ── VideoTrackSink (decoder thread) ───────────────────────────────────────

    @Override
    public void onVideoFrame(VideoFrame frame) {
        if (disposed) {
            frame.release();
            return;
        }
        // webrtc-java hands each sink its own reference; keep it until the FX thread draws it.
        VideoFrame dropped = latest.getAndSet(frame);
        if (dropped != null) dropped.release();
        if (disposed) {            // raced with dispose(): make sure nothing stays parked
            releaseLatest();
            return;
        }
        if (renderQueued.compareAndSet(false, true)) {
            Platform.runLater(this::commitFrame);
        }
    }

    // ── FX-thread rendering ───────────────────────────────────────────────────

    private void commitFrame() {
        renderQueued.set(false);
        VideoFrame frame = latest.getAndSet(null);
        if (frame == null) return;
        VideoFrameBuffer scaled = null;
        try {
            if (disposed) return;
            VideoFrameBuffer source = frame.buffer;
            int w = source.getWidth();
            int h = source.getHeight();

            int tw = w, th = h;
            double s = targetScale(w, h);
            if (s < SCALE_THRESHOLD) {
                s = Math.ceil(s * SCALE_STEP) / SCALE_STEP;
                tw = Math.max(2, (int) Math.round(w * s) & ~1);
                th = Math.max(2, (int) Math.round(h * s) & ~1);
                scaled = source.cropAndScale(0, 0, w, h, tw, th);
            }
            VideoFrameBuffer toDraw = scaled != null ? scaled : source;

            // Recreate PixelBuffer / WritableImage only when the texture size changes.
            if (tw != texWidth || th != texHeight) {
                // Native byte order is required: convertFromI420 writes little-endian
                // ARGB words, and the sw pipeline reads pixels through this IntBuffer
                // view honoring its declared order (the es2 pipeline uploads raw
                // memory and never consults it). Default big-endian swaps channels.
                fxArgbBuffer = ByteBuffer.allocateDirect(tw * th * 4).order(ByteOrder.nativeOrder());
                pixelBuffer = new PixelBuffer<>(tw, th, fxArgbBuffer.asIntBuffer(),
                        PixelFormat.getIntArgbPreInstance());
                writableImage = new WritableImage(pixelBuffer);
                imageView.setImage(writableImage);
                texWidth = tw;
                texHeight = th;
            }

            // The buffer is only written inside updateBuffer, as PixelBuffer requires.
            ByteBuffer dst = fxArgbBuffer;
            pixelBuffer.updateBuffer(pb -> {
                dst.rewind();
                try {
                    VideoBufferConverter.convertFromI420(toDraw, dst, FourCC.ARGB);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
                dst.rewind();
                return null;
            });

            // Rotation metadata — no pixel manipulation needed.
            imageView.setRotate(frame.rotation);

            if (w != currentWidth || h != currentHeight) {
                currentWidth = w;
                currentHeight = h;
                Runnable dcb = onDimensionsChanged;
                if (dcb != null) dcb.run();
            }

            if (!firstFrameShown) {
                firstFrameShown = true;
                Runnable cb = onFirstFrameReceived;
                if (cb != null) cb.run();
            }
        } catch (Exception e) {
            // Conversion failure is non-fatal; skip this frame.
        } finally {
            if (scaled != null) scaled.release();
            frame.release();
        }
    }

    /**
     * Ratio between the size the video occupies on screen (in physical pixels) and the source
     * size, at most 1. 1 when the view has not been laid out yet.
     */
    private double targetScale(int w, int h) {
        double boxW = imageView.getFitWidth();
        double boxH = imageView.getFitHeight();
        if (boxW <= 0 || boxH <= 0 || w <= 0 || h <= 0) return 1.0;
        double sx = 1.0, sy = 1.0;
        if (getScene() != null) {
            Window win = getScene().getWindow();
            if (win != null) {
                sx = win.getOutputScaleX();
                sy = win.getOutputScaleY();
            }
        }
        return Math.min(1.0, Math.min(boxW * sx / w, boxH * sy / h));
    }

    private void releaseLatest() {
        VideoFrame f = latest.getAndSet(null);
        if (f != null) f.release();
    }

    // ── Cleanup ───────────────────────────────────────────────────────────────

    public void dispose() {
        disposed = true;
        releaseLatest();
        Platform.runLater(() -> {
            releaseLatest();
            imageView.setImage(null);
            imageView.setRotate(0);
            pixelBuffer = null;
            writableImage = null;
            fxArgbBuffer = null;
            texWidth = -1;
            texHeight = -1;
        });
    }
}
