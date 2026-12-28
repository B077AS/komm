package komm.ui.chat.virtual;

import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import javafx.application.Platform;
import javafx.beans.InvalidationListener;
import javafx.beans.binding.Bindings;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.scene.control.ScrollPane;
import javafx.scene.input.KeyEvent;
import javafx.scene.input.MouseEvent;
import javafx.scene.input.ScrollEvent;
import javafx.scene.layout.Region;
import javafx.util.Duration;
import komm.websocket.messages.payloads.chat.MessageReceivedPayload;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.fxmisc.flowless.VirtualFlow;
import org.fxmisc.flowless.VirtualizedScrollPane;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * A bottom-anchored, virtualized message list built on Flowless.
 *
 * <p>Only the message subtrees near the viewport are ever in the scene graph — Flowless
 * builds a cell when a row scrolls in and {@link MessageCell#dispose() disposes} it when it
 * scrolls out — so memory no longer grows with the number of messages loaded.
 *
 * <h2>Window model</h2>
 * The rows are one contiguous slice of the conversation, not necessarily its end. Normally
 * the slice ends at the newest message ("live"): new messages are appended and the view
 * follows the bottom. After a jump into history ({@link #replaceWindow} with
 * {@code hasNewer = true}) the slice ends somewhere in the past ("detached"): follow-bottom
 * is off, {@link #isAtBottom()} is false, and scrolling near the end fires
 * {@link #setOnNearBottom onNearBottom} so the owner can {@link #appendNewer append} the next
 * page, until a page reports {@code hasNewer = false} and the list is live again. The
 * scrollbar covers the loaded slice only, as in any web chat.
 *
 * <h2>Threading contract</h2>
 * Flowless (via reactfx {@code MemoizationList}) corrupts its internal state if the
 * backing list is mutated re-entrantly — i.e. from inside a scroll/size property
 * invalidation that Flowless itself fired. So:
 * <ul>
 *   <li>public mutators ({@link #setInitial}, {@link #prepend}, {@link #appendMessage},
 *       …) must only be called from a clean FX callback (an event handler or
 *       {@code Platform.runLater}), never from a listener;</li>
 *   <li>the near-top/near-bottom callbacks and every {@code flow.*} scroll call this class
 *       makes are deferred with {@code Platform.runLater} so they never run inside the
 *       viewport-change notification.</li>
 * </ul>
 *
 * <h2>Known limitations</h2>
 * <ul>
 *   <li>Scrollbar thumb is an estimate — drifts as unmeasured heights get realized.</li>
 *   <li>Prepend anchoring re-pins over the next pulses; a very tall just-loaded
 *       message can hop once before it settles.</li>
 *   <li>A reaction on a scrolled-out message updates the model but shows only when
 *       the cell is rebuilt.</li>
 * </ul>
 */
@Slf4j
public class VirtualMessageList extends Region {

    /** Right-edge allowance for the always-on vertical scrollbar. */
    private static final double GUTTER = 24.0;

    /** Fire "load older/newer" when the first/last visible row is within this many rows of that end. */
    private static final int NEAR_EDGE_ROWS = 4;

    /** How long a jump keeps re-centring its target while images/code above it settle their height. */
    private static final long SETTLE_NANOS = 700_000_000L;
    /** Re-centring passes after a jump, in ms (heights arrive over several layout pulses). */
    private static final double[] SETTLE_PASSES_MS = {40, 120, 250, 420, 650};
    /** Top margin for a jump target taller than the viewport: its start is what matters. */
    private static final double TALL_TARGET_TOP = 24.0;
    /** Total length of the highlight flash on a jump target. */
    private static final Duration HIGHLIGHT_DURATION = Duration.millis(2200);

    private final ObservableList<MessageRow> rows = FXCollections.observableArrayList();
    private final Map<UUID, MessageRow> rowById = new HashMap<>();

    private final VirtualFlow<MessageRow, MessageCell> flow;
    private final VirtualizedScrollPane<VirtualFlow<MessageRow, MessageCell>> vsp;

    @Setter
    private Function<MessageReceivedPayload, Region> messageNodeFactory;
    @Setter
    private Runnable onNearTop;
    /** Fired (deferred) when the view nears the end of a detached slice; see the class doc. */
    @Setter
    private Runnable onNearBottom;
    /** Fired with whether the view is at the conversation's newest message (never while detached). */
    @Setter
    private Consumer<Boolean> onAtBottomChanged;
    /**
     * -- SETTER --
     * Called with (id, node) when a cell is torn down — drop the id from any realized-item map.
     */
    @Setter
    private BiConsumer<UUID, Region> onCellRetired;
    /**
     * Plays the jump-target highlight on a message node, for the given remaining time. Unset =
     * no highlight. Called again if the target's cell is rebuilt while the flash is running.
     */
    @Setter
    private BiConsumer<Region, Duration> highlighter;

    /** Pixels of downward-scroll slack before a scrollY drop is read as a deliberate scroll-up. */
    private static final double SCROLL_UP_SLACK = 12.0;

    private boolean nearTopArmed = true;
    private boolean nearBottomArmed = true;
    private boolean followBottom = true;
    private boolean lastAtBottom = true;
    private double lastScrollY = 0;

    /** The last row is not the conversation's newest message (see "Window model"). */
    private boolean hasNewer = false;

    private boolean inViewportChange = false;
    private boolean programmaticScroll = false;

    // ── jump target ───────────────────────────────────────────────────────────
    /** Row being held in the centre while the view settles after a jump; null = none. */
    private MessageRow settleRow;
    private long settleUntilNanos;
    private MessageRow highlightRow;
    private long highlightUntilNanos;

    // ── page-navigation anchor ────────────────────────────────────────────────
    private MessageRow savedAnchorRow;
    private double savedAnchorOffset;
    private boolean savedWasBottom = true;

    public VirtualMessageList() {
        flow = VirtualFlow.createVertical(rows, this::createCell, VirtualFlow.Gravity.REAR);
        vsp = new VirtualizedScrollPane<>(flow,
                ScrollPane.ScrollBarPolicy.NEVER, ScrollPane.ScrollBarPolicy.ALWAYS);

        setMinSize(0, 0);
        setStyle("-fx-background-color: -color-bg-default;");
        flow.setStyle("-fx-background-color: -color-bg-default;");
        vsp.setStyle("-fx-background-color: -color-bg-default;");
        getChildren().add(vsp);

        InvalidationListener viewport = o -> onViewportChanged();
        flow.estimatedScrollYProperty().addListener(viewport);
        flow.totalHeightEstimateProperty().addListener(viewport);

        // Anything the user does to move the view: wheel/touchpad, scrollbar drag or click,
        // keyboard. Only within USER_SCROLL_WINDOW of one of these may a scrollY drop turn
        // follow-bottom off (see onViewportChanged). It also releases a jump target.
        vsp.addEventFilter(ScrollEvent.ANY, e -> noteUserScroll());
        vsp.addEventFilter(MouseEvent.MOUSE_PRESSED, e -> noteUserScroll());
        vsp.addEventFilter(MouseEvent.MOUSE_DRAGGED, e -> noteUserScroll());
        vsp.addEventFilter(KeyEvent.KEY_PRESSED, e -> noteUserScroll());
    }

    /** How long after user input a scrollY drop still counts as the user scrolling up. */
    private static final long USER_SCROLL_WINDOW_NANOS = 500_000_000L;
    private long lastUserScrollNanos = Long.MIN_VALUE / 2;

    private void noteUserScroll() {
        lastUserScrollNanos = System.nanoTime();
        // The user takes over: stop holding a jump target where it was put.
        if (settleRow != null) {
            settleRow = null;
            Platform.runLater(this::onViewportChanged);
        }
    }

    private boolean userScrolledRecently() {
        return System.nanoTime() - lastUserScrollNanos < USER_SCROLL_WINDOW_NANOS;
    }

    private boolean isSettling() {
        if (settleRow == null) return false;
        if (System.nanoTime() - settleUntilNanos >= 0) {
            settleRow = null;
            return false;
        }
        return true;
    }

    // ── content mutation (call only from a clean FX callback) ──────────────────

    public void clear() {
        rows.clear();
        rowById.clear();
        nearTopArmed = true;
        nearBottomArmed = true;
        followBottom = true;
        lastAtBottom = true;
        lastScrollY = 0;
        hasNewer = false;
        settleRow = null;
        highlightRow = null;
    }

    /** Replace all content with an initial page (oldest→newest) and pin to the bottom. */
    public void setInitial(List<MessageReceivedPayload> msgs) {
        replaceWindow(msgs, false, null);
    }

    /**
     * Replaces all content with one slice of the conversation (oldest→newest).
     *
     * @param hasNewer the slice does not reach the newest message (detached, see the class doc)
     * @param targetId message to centre and highlight; {@code null} = pin to the bottom
     */
    public void replaceWindow(List<MessageReceivedPayload> msgs, boolean hasNewer, UUID targetId) {
        rowById.clear();
        nearTopArmed = true;
        nearBottomArmed = true;
        lastScrollY = 0;
        settleRow = null;
        highlightRow = null;
        this.hasNewer = hasNewer;
        List<MessageRow> fresh = new ArrayList<>(msgs.size());
        for (MessageReceivedPayload p : msgs) {
            if (rowById.containsKey(p.getMessageId())) continue;
            MessageRow r = MessageRow.message(p);
            fresh.add(r);
            rowById.put(p.getMessageId(), r);
        }
        rows.setAll(fresh); // single structural change

        MessageRow target = targetId != null ? rowById.get(targetId) : null;
        if (target != null) {
            centerOn(target);
            updateAtBottomFlag();
        } else {
            // About to be pinned to the bottom: report it now rather than from the old content's
            // stale scroll estimates (which made the scroll-to-bottom button flicker).
            pinBottomSoon();
            if (!hasNewer && !lastAtBottom) {
                lastAtBottom = true;
                if (onAtBottomChanged != null) onAtBottomChanged.accept(true);
            }
        }
    }

    /** Insert an older page (oldest→newest) above the current content, keeping the viewport anchored. */
    public void prepend(List<MessageReceivedPayload> older) {
        if (older == null || older.isEmpty()) return;

        int firstIdx = safeFirstVisible();
        MessageRow anchorRow = (firstIdx >= 0 && firstIdx < rows.size()) ? rows.get(firstIdx) : null;
        double anchorOffset = anchorRow != null ? cellTopOffset(firstIdx) : 0.0;

        List<MessageRow> fresh = new ArrayList<>(older.size());
        for (MessageReceivedPayload p : older) {
            if (rowById.containsKey(p.getMessageId())) continue;
            MessageRow r = MessageRow.message(p);
            fresh.add(r);
            rowById.put(p.getMessageId(), r);
        }
        if (fresh.isEmpty()) return;
        rows.addAll(0, fresh);
        reanchorSoon(anchorRow, anchorOffset);
    }

    /**
     * Appends a newer page (oldest→newest) below a detached slice, keeping the viewport where
     * it is. {@code hasNewer = false} means the slice now reaches the newest message: the list
     * is live again (new messages append, follow-bottom resumes once the user reaches the end).
     */
    public void appendNewer(List<MessageReceivedPayload> newer, boolean hasNewer) {
        int firstIdx = safeFirstVisible();
        MessageRow anchorRow = (firstIdx >= 0 && firstIdx < rows.size()) ? rows.get(firstIdx) : null;
        double anchorOffset = anchorRow != null ? cellTopOffset(firstIdx) : 0.0;

        List<MessageRow> fresh = new ArrayList<>(newer == null ? 0 : newer.size());
        if (newer != null) {
            for (MessageReceivedPayload p : newer) {
                if (rowById.containsKey(p.getMessageId())) continue;
                MessageRow r = MessageRow.message(p);
                fresh.add(r);
                rowById.put(p.getMessageId(), r);
            }
        }
        this.hasNewer = hasNewer;
        nearBottomArmed = true;
        if (!fresh.isEmpty()) {
            rows.addAll(fresh);
            reanchorSoon(anchorRow, anchorOffset);
        }
        updateAtBottomFlag();
    }

    /**
     * Append a newly received message; follows the bottom only if the viewport is already there.
     * Ignored while detached (the owner buffers live messages until the slice reaches the
     * present) and for a message that is already in the list.
     */
    public void appendMessage(MessageReceivedPayload m) {
        if (hasNewer || rowById.containsKey(m.getMessageId())) return;
        boolean wasBottom = followBottom || isAtWindowBottom();
        MessageRow r = MessageRow.message(m);
        rowById.put(m.getMessageId(), r);
        rows.add(r);
        if (wasBottom) pinBottomSoon();
    }

    public void removeById(UUID id) {
        MessageRow r = rowById.remove(id);
        if (r == null) return;
        if (settleRow == r) settleRow = null;
        int i = rows.indexOf(r);
        if (i >= 0) rows.remove(i);
    }

    /**
     * Force the cell for {@code id} to rebuild from its (already-mutated) payload.
     * Used after an edit / reaction so a scrolled-out message picks the change up
     * when next realized, and an on-screen one refreshes now.
     */
    public void refreshId(UUID id) {
        MessageRow r = rowById.get(id);
        if (r == null) return;
        int i = rows.indexOf(r);
        if (i < 0) return;
        MessageRow nr = MessageRow.message(r.payload());
        rowById.put(id, nr);
        if (settleRow == r) settleRow = nr;
        if (highlightRow == r) highlightRow = nr;
        rows.set(i, nr);
    }

    // ── queries ───────────────────────────────────────────────────────────────

    public boolean containsId(UUID id) { return rowById.containsKey(id); }

    public boolean isLastId(UUID id) {
        MessageReceivedPayload last = lastPayload();
        return last != null && last.getMessageId().equals(id);
    }

    public MessageReceivedPayload payload(UUID id) {
        MessageRow r = rowById.get(id);
        return r == null ? null : r.payload();
    }

    public MessageReceivedPayload firstPayload() {
        return rows.isEmpty() ? null : rows.get(0).payload();
    }

    public MessageReceivedPayload lastPayload() {
        return rows.isEmpty() ? null : rows.get(rows.size() - 1).payload();
    }

    /** Whether the slice ends before the newest message (a jump into history is being viewed). */
    public boolean hasNewer() {
        return hasNewer;
    }

    /** Whether the newest message of the conversation is in view: never while detached. */
    public boolean isAtBottom() {
        return !hasNewer && isAtWindowBottom();
    }

    /** Whether the last loaded row is in view (estimate-based, no navigator). */
    private boolean isAtWindowBottom() {
        Double sy = flow.estimatedScrollYProperty().getValue();
        Double th = flow.totalHeightEstimateProperty().getValue();
        double viewport = flow.getHeight();
        if (sy == null || th == null || viewport <= 0) return true;
        if (th <= viewport + 1) return true;      // content fits — always "at bottom"
        return sy >= th - viewport - 4;
    }

    // ── scrolling ─────────────────────────────────────────────────────────────

    public void scrollToBottom() {
        settleRow = null;
        pinBottomSoon();
    }

    /**
     * Centres the loaded message {@code id} in the viewport and flashes it.
     *
     * @return false if the message is not in the loaded slice (the owner must fetch around it)
     */
    public boolean scrollToMessage(UUID id) {
        MessageRow r = rowById.get(id);
        if (r == null) return false;
        centerOn(r);
        return true;
    }

    /**
     * Synchronously re-pins to the bottom right now, with no deferred retries.
     * Meant to be driven from an external per-pulse listener (e.g. a container
     * resize animation) so the view stays glued to the bottom on every frame
     * instead of drifting during the resize and snapping back once at the end.
     */
    public void pinBottomImmediate() {
        if (hasNewer) return; // a detached slice has no "bottom" to stay glued to
        followBottom = true;
        pinBottomNow();
    }

    // ── page navigation (Home ↔ DM) ───────────────────────────────────────────

    public void saveAnchor() {
        savedWasBottom = followBottom || isAtBottom();
        savedAnchorRow = null;
        int f = safeFirstVisible();
        if (f >= 0 && f < rows.size()) {
            savedAnchorRow = rows.get(f);
            savedAnchorOffset = cellTopOffset(f);
        }
    }

    public void restoreAnchor() {
        if ((savedWasBottom && !hasNewer) || savedAnchorRow == null) {
            pinBottomSoon();
            return;
        }
        reanchorSoon(savedAnchorRow, savedAnchorOffset);
    }

    // ── internals ─────────────────────────────────────────────────────────────

    private MessageCell createCell(MessageRow row) {
        Region node = messageNodeFactory.apply(row.payload());
        node.setMinWidth(0);
        node.prefWidthProperty().bind(Bindings.createDoubleBinding(
                () -> Math.max(0, getWidth() - GUTTER), widthProperty()));
        node.setMaxWidth(Region.USE_PREF_SIZE);
        if (row == highlightRow) {
            long left = highlightUntilNanos - System.nanoTime();
            if (left > 0 && highlighter != null) {
                Duration remaining = Duration.millis(left / 1_000_000.0);
                Platform.runLater(() -> highlighter.accept(node, remaining));
            }
        }
        return new MessageCell(row, node, retired -> {
            node.prefWidthProperty().unbind();
            if (onCellRetired != null) onCellRetired.accept(retired.id(), node);
        });
    }

    /**
     * Brings {@code row} to the middle of the viewport (or its top near the top, if it is
     * taller than the viewport), flashes it, and holds it there for {@link #SETTLE_NANOS}
     * while content above it settles — unless the user scrolls first.
     */
    private void centerOn(MessageRow row) {
        followBottom = false;
        settleRow = row;
        settleUntilNanos = System.nanoTime() + SETTLE_NANOS;

        highlightRow = row;
        highlightUntilNanos = System.nanoTime() + (long) (HIGHLIGHT_DURATION.toMillis() * 1_000_000L);
        int i = rows.indexOf(row);
        if (i >= 0 && highlighter != null) {
            flow.getCellIfVisible(i).ifPresent(c -> highlighter.accept(c.getNode(), HIGHLIGHT_DURATION));
        }

        Platform.runLater(() -> centerStep(row));
        for (double ms : SETTLE_PASSES_MS) {
            new Timeline(new KeyFrame(Duration.millis(ms), e -> centerStep(row))).play();
        }
        // Once settled, re-check the edges: near-top/near-bottom loading is held off while settling.
        new Timeline(new KeyFrame(Duration.millis(SETTLE_NANOS / 1_000_000.0 + 30), e -> {
            if (settleRow == row) settleRow = null;
            onViewportChanged();
        })).play();
    }

    private void centerStep(MessageRow row) {
        if (settleRow != row) return;
        int i = rows.indexOf(row);
        if (i < 0) {
            settleRow = null;
            return;
        }
        double vh = flow.getHeight();
        if (vh <= 0) return;
        double h = flow.getCellIfVisible(i).map(c -> c.getNode().getHeight()).orElse(-1.0);
        double offset;
        if (h <= 0) offset = vh / 3;                                   // not laid out yet: first guess
        else if (h >= vh - 2 * TALL_TARGET_TOP) offset = TALL_TARGET_TOP;
        else offset = (vh - h) / 2;
        safe(() -> flow.showAtOffset(i, offset));
    }

    /** Puts {@code anchor}'s top back at {@code offset} over the next two pulses (after a structural change). */
    private void reanchorSoon(MessageRow anchor, double offset) {
        if (anchor == null) return;
        Runnable reanchor = () -> {
            if (settleRow != null) return; // a jump target owns the view
            int i = rows.indexOf(anchor);
            if (i >= 0) safe(() -> flow.showAtOffset(i, offset));
        };
        Platform.runLater(reanchor);
        Platform.runLater(reanchor);
    }

    /**
     * Fired from {@code estimatedScrollY} / {@code totalHeightEstimate} invalidations —
     * i.e. inside Flowless's own notification cascade. MUST NOT mutate {@link #rows}
     * or call {@code flow.*} synchronously; everything that could is deferred.
     */
    private void onViewportChanged() {
        if (inViewportChange) return;
        inViewportChange = true;
        try {
            // While a jump target settles, the view is being moved on purpose: no edge loading
            // (it would re-anchor against the centring) and no follow-bottom bookkeeping.
            boolean settling = isSettling();

            if (!settling) {
                int first = safeFirstVisible();
                if (first >= 0) {
                    if (first <= NEAR_EDGE_ROWS) fireNearTopDeferred();
                    else nearTopArmed = true;
                }
                if (hasNewer) {
                    int last = safeLastVisible();
                    if (last >= 0) {
                        if (last >= rows.size() - 1 - NEAR_EDGE_ROWS) fireNearBottomDeferred();
                        else nearBottomArmed = true;
                    }
                }
            }

            Double syObj = flow.estimatedScrollYProperty().getValue();
            double sy = syObj == null ? 0 : syObj;
            boolean atWindowBottom = isAtWindowBottom();

            // Only a real scroll-up by the user turns off follow-bottom. Content growing
            // underneath (a GIF committing its real height, a code block, an image)
            // pushes the bottom away without moving scrollY, so it must NOT unstick.
            // Nor may a scrollY drop on its own: scrollY is an ESTIMATE (index × average
            // row height), so when rows get measured — images arriving while a channel
            // opens — it can fall by far more than the slack with nobody touching
            // anything. That left a freshly opened channel stuck short of the bottom,
            // only sometimes (depends on how fast the images load).
            // A detached slice never follows the bottom: its end isn't the present.
            if (hasNewer) {
                followBottom = false;
            } else if (!programmaticScroll && !settling) {
                if (sy < lastScrollY - SCROLL_UP_SLACK && userScrolledRecently()) followBottom = false;
                else if (atWindowBottom) followBottom = true;
            }
            lastScrollY = sy;

            boolean atBottom = !hasNewer && atWindowBottom;
            if (atBottom != lastAtBottom) {
                lastAtBottom = atBottom;
                if (onAtBottomChanged != null) onAtBottomChanged.accept(atBottom);
            }
            if (followBottom && !programmaticScroll && !settling && !atWindowBottom) {
                Platform.runLater(this::pinBottomNow);
            }
        } catch (Exception e) {
            log.debug("[vlist] viewport change error: {}", e.toString());
        } finally {
            inViewportChange = false;
        }
    }

    private void fireNearTopDeferred() {
        if (!nearTopArmed || onNearTop == null) return;
        nearTopArmed = false;
        Platform.runLater(() -> {
            if (onNearTop != null) onNearTop.run();
        });
    }

    private void fireNearBottomDeferred() {
        if (!nearBottomArmed || onNearBottom == null) return;
        nearBottomArmed = false;
        Platform.runLater(() -> {
            if (onNearBottom != null) onNearBottom.run();
        });
    }

    /** Push the scroll offset to the end via the estimate — avoids Navigator's "cell N not visible" crash. */
    private void pinBottomNow() {
        Double th = flow.totalHeightEstimateProperty().getValue();
        if (th == null) return;
        programmaticScroll = true;
        try {
            safe(() -> flow.estimatedScrollYProperty().setValue(th));
        } finally {
            programmaticScroll = false;
        }
        updateAtBottomFlag();
    }

    /**
     * Pins to the bottom now and again over the next ~360 ms — the initial page and
     * new messages settle their height across several layout pulses (code blocks,
     * images, emoji). Replaces the old frame-by-frame burst timer.
     */
    private void pinBottomSoon() {
        followBottom = true;
        Platform.runLater(this::pinBottomNow);
        for (double ms : new double[]{60, 180, 360}) {
            Timeline t = new Timeline(new KeyFrame(Duration.millis(ms), e -> {
                if (followBottom && settleRow == null) pinBottomNow();
            }));
            t.play();
        }
    }

    private void updateAtBottomFlag() {
        boolean atBottom = isAtBottom();
        if (atBottom != lastAtBottom) {
            lastAtBottom = atBottom;
            if (onAtBottomChanged != null) onAtBottomChanged.accept(atBottom);
        }
    }

    private int safeFirstVisible() {
        try {
            return flow.getFirstVisibleIndex();
        } catch (Exception e) {
            return -1;
        }
    }

    private int safeLastVisible() {
        try {
            return flow.getLastVisibleIndex();
        } catch (Exception e) {
            return -1;
        }
    }

    /**
     * Top of the cell's layout bounds in viewport coordinates — the same reference
     * point {@code showAtOffset} positions. Do NOT measure via the node's
     * {@code boundsInLocal}: its minY can be negative (content rendering above the
     * layout origin), which skews the measured offset and made every save/restore
     * round trip drift the view down by that amount.
     */
    private double cellTopOffset(int index) {
        try {
            return flow.getCellIfVisible(index)
                    .map(c -> flow.cellToViewport(c, 0, 0).getY())
                    .orElse(0.0);
        } catch (Exception e) {
            return 0.0;
        }
    }

    private static void safe(Runnable r) {
        try {
            r.run();
        } catch (Exception e) {
            log.debug("[vlist] flow op skipped: {}", e.toString());
        }
    }

    @Override
    protected void layoutChildren() {
        vsp.resizeRelocate(0, 0, getWidth(), getHeight());
    }
}
