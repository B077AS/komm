package komm.ui.utils;

import javafx.scene.Node;

import java.util.concurrent.ScheduledFuture;

/**
 * Hard on/off caret blink for the custom-drawn carets of the emoji text inputs.
 *
 * <p>Replaces an indefinite {@code SequentialTransition} of two {@code PauseTransition}s, which
 * kept JavaFX pulsing ~60 times a second for as long as an input had focus (that is, almost
 * always in a chat). This toggles the caret's visibility twice a second and leaves the scene
 * idle in between. FX thread only.</p>
 */
public final class CaretBlinker {

    private final Node caret;
    private final long visibleMs;
    private final long hiddenMs;
    private ScheduledFuture<?> pending;
    private long generation;

    /**
     * @param caret     the node whose visibility blinks
     * @param visibleMs how long it stays visible after a (re)start and in each cycle
     * @param hiddenMs  how long it stays hidden in each cycle
     */
    public CaretBlinker(Node caret, long visibleMs, long hiddenMs) {
        this.caret = caret;
        this.visibleMs = visibleMs;
        this.hiddenMs = hiddenMs;
    }

    /** Restarts the cycle: the caret is hidden {@code visibleMs} from now, shown again {@code hiddenMs} later. */
    public void playFromStart() {
        stop();
        schedule(++generation, false, visibleMs);
    }

    /** Stops blinking; the caret keeps whatever visibility the caller gives it. */
    public void stop() {
        generation++;
        if (pending != null) {
            pending.cancel(false);
            pending = null;
        }
    }

    private void schedule(long gen, boolean show, long delayMs) {
        pending = FxTicker.later(delayMs, () -> {
            if (gen != generation) return;
            caret.setVisible(show);
            schedule(gen, !show, show ? visibleMs : hiddenMs);
        });
    }
}
