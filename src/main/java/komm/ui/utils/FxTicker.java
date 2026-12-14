package komm.ui.utils;

import javafx.application.Platform;

import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Periodic UI work that does NOT keep the JavaFX pulse running.
 *
 * <p>While any {@code Animation} (Timeline, PauseTransition, SequentialTransition…) is playing,
 * JavaFX runs a full pulse every frame — about 60 a second — however far apart its key frames
 * are. A once-a-second clock, a 30 s countdown or a 500 ms caret blink only needs the scene
 * touched once per tick, so the ticks are timed here on one shared daemon thread and handed to
 * the FX thread with {@link Platform#runLater}: between ticks the scene is idle and JavaFX does
 * no work at all.</p>
 *
 * <p>All methods of {@link Ticker} must be called on the FX thread, and its action runs there.</p>
 */
public final class FxTicker {

    private static final ScheduledExecutorService EXEC = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "fx-ticker");
        t.setDaemon(true);
        return t;
    });

    private FxTicker() {}

    /** Runs {@code onFx} every {@code period}, the first time one period after {@link Ticker#play()}. */
    public static Ticker every(Duration period, Runnable onFx) {
        return new Ticker(period.toMillis(), false, onFx);
    }

    /**
     * Runs {@code onFx} just after every wall-clock multiple of {@code period} (a clock that
     * changes on the second ticks on the second, not up to a second late).
     */
    public static Ticker everyAligned(Duration period, Runnable onFx) {
        return new Ticker(period.toMillis(), true, onFx);
    }

    /** Runs {@code onFx} on the FX thread once, after {@code delayMs}. */
    static ScheduledFuture<?> later(long delayMs, Runnable onFx) {
        return EXEC.schedule(() -> Platform.runLater(onFx), delayMs, TimeUnit.MILLISECONDS);
    }

    public static final class Ticker {
        private final long periodMs;
        private final boolean aligned;
        private final Runnable action;
        private ScheduledFuture<?> pending;
        /** Bumped on every play/stop so a tick already queued on the FX thread can tell it is stale. */
        private long generation;
        private boolean running;

        private Ticker(long periodMs, boolean aligned, Runnable action) {
            if (periodMs <= 0) throw new IllegalArgumentException("period must be > 0");
            this.periodMs = periodMs;
            this.aligned = aligned;
            this.action = action;
        }

        public void play() {
            if (running) return;
            running = true;
            scheduleNext(++generation);
        }

        public void stop() {
            running = false;
            generation++;
            if (pending != null) {
                pending.cancel(false);
                pending = null;
            }
        }

        public boolean isRunning() { return running; }

        private void scheduleNext(long gen) {
            long delay = aligned
                    ? periodMs - Math.floorMod(System.currentTimeMillis(), periodMs) + 2
                    : periodMs;
            pending = later(delay, () -> {
                if (gen != generation) return; // stopped or restarted meanwhile
                try {
                    action.run();
                } finally {
                    if (running && gen == generation) scheduleNext(gen);
                }
            });
        }
    }
}
