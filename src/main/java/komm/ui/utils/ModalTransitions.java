package komm.ui.utils;

import atlantafx.base.controls.ModalPane;
import javafx.animation.Animation;
import javafx.animation.AnimationTimer;
import javafx.animation.FadeTransition;
import javafx.animation.Interpolator;
import javafx.animation.ParallelTransition;
import javafx.animation.ScaleTransition;
import javafx.scene.CacheHint;
import javafx.scene.Node;
import javafx.util.Duration;

/**
 * Entrance and exit animations of the app's modals.
 * <p>
 * Animations are clock driven, while the first frames of a freshly built modal are slow (CSS, layout, glyph
 * and texture uploads). Started right away, the entrance loses most of its frames to that work and visibly
 * jumps. So the entrance is held while the modal is rendered, practically invisible, for a few frames, and
 * only then played. While it moves, the modal is also cached as a bitmap, so that scaling it doesn't redraw
 * every text and shape on each frame.
 */
public final class ModalTransitions {

    private static final String ENTRANCE_KEY = "komm.modal.entrance";
    private static final Duration IN = Duration.millis(150);
    private static final Duration OUT = Duration.millis(80);
    private static final double START_SCALE = 0.92;
    /** Not zero: fully transparent nodes are skipped by the renderer, which would leave nothing warmed up. */
    private static final double WARM_UP_OPACITY = 0.01;
    /** Pulses to wait before playing; the timer fires ahead of rendering, so this covers two rendered frames. */
    private static final int WARM_UP_PULSES = 3;

    private ModalTransitions() {
    }

    public static void install(ModalPane pane) {
        pane.setInTransitionFactory(node -> {
            ScaleTransition scale = new ScaleTransition(IN, node);
            scale.setFromX(START_SCALE);
            scale.setFromY(START_SCALE);
            scale.setToX(1.0);
            scale.setToY(1.0);
            scale.setInterpolator(Interpolator.EASE_OUT);

            FadeTransition fade = new FadeTransition(IN, node);
            fade.setFromValue(0.0);
            fade.setToValue(1.0);
            fade.setInterpolator(Interpolator.EASE_OUT);

            ParallelTransition entrance = new ParallelTransition(scale, fade);
            boolean wasCached = node.isCache();
            CacheHint previousHint = node.getCacheHint();
            // Back to live rendering once it stops moving, so text is crisp and updates cost nothing extra.
            entrance.statusProperty().addListener((obs, was, now) -> {
                if (now == Animation.Status.STOPPED) {
                    node.setCache(wasCached);
                    node.setCacheHint(previousHint);
                }
            });
            node.getProperties().put(ENTRANCE_KEY, entrance);
            return entrance;
        });

        pane.setOutTransitionFactory(node -> {
            // Closed before the entrance was over: it must not resume on top of the exit.
            if (node.getProperties().remove(ENTRANCE_KEY) instanceof Animation entrance) entrance.stop();

            FadeTransition fade = new FadeTransition(OUT, node);
            fade.setFromValue(1.0);
            fade.setToValue(0.0);
            fade.setInterpolator(Interpolator.EASE_IN);
            return fade;
        });
    }

    /** Displays {@code pane}, whose content is {@code modal}, and plays the entrance once the modal is ready. */
    public static void show(ModalPane pane, Node modal) {
        pane.setDisplay(true);
        if (!(modal.getProperties().get(ENTRANCE_KEY) instanceof Animation entrance)) return;

        entrance.pause();
        // Warmed up at full size, so the cached bitmap is taken at the final resolution.
        modal.setScaleX(1.0);
        modal.setScaleY(1.0);
        modal.setOpacity(WARM_UP_OPACITY);
        modal.setCache(true);
        modal.setCacheHint(CacheHint.SPEED);

        new AnimationTimer() {
            private int pulses;

            @Override
            public void handle(long now) {
                if (++pulses < WARM_UP_PULSES) return;
                stop();
                if (pane.getContent() == modal && entrance.getStatus() == Animation.Status.PAUSED) {
                    entrance.play();
                }
            }
        }.start();
    }
}
