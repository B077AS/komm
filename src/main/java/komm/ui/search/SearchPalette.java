package komm.ui.search;

import javafx.animation.FadeTransition;
import javafx.animation.Interpolator;
import javafx.animation.ParallelTransition;
import javafx.animation.TranslateTransition;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Cursor;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.TextField;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.input.MouseButton;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.shape.Circle;
import javafx.util.Duration;
import komm.App;
import komm.ui.avatar.AvatarColor;
import komm.ui.utils.IconColorUtil;
import lombok.Setter;
import org.kordamp.ikonli.feather.Feather;

import java.time.LocalDate;
import java.time.MonthDay;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.function.ToIntFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The message-search palette: opens over the (dimmed) chat column from the header's search
 * button or Ctrl+F. Filters are chips inside the field; typing {@code from:}, {@code mentions:},
 * {@code has:}, {@code before:} or {@code after:} opens a suggestion list for that filter
 * (↑ ↓ Enter/Tab picks, Esc hides it). Enter with no list open runs the search and closes.
 *
 * <p>The owner adds this node on top of the chat column (it fills its parent) and removes it
 * from {@link #setOnClosed onClosed}.
 */
public class SearchPalette extends StackPane {

    private static final double WIDTH = 520;
    private static final double SUGGEST_AVATAR = 20;
    private static final int MAX_SUGGESTIONS = 6;

    /** One row of the suggestion list; {@code filter == null} = an unselectable hint. */
    private record Suggestion(String title, String hint, UUID userId, SearchQuery.Filter filter) {
    }

    private record UserMatch(UUID id, String name, int matchAt, int recency) {
    }

    private final Supplier<Collection<UUID>> candidates;
    private final ToIntFunction<UUID> recency;

    private final Region dim = new Region();
    private final VBox card = new VBox();
    private final HBox chipBox = new HBox(4);
    private final TextField field = new TextField();
    private final VBox suggestBox = new VBox(1);
    private final Label suggestHeader = new Label();
    private final VBox suggestRows = new VBox(1);

    private final List<SearchQuery.Filter> chips = new ArrayList<>();
    private boolean oldestFirst;
    private List<Suggestion> suggestions = List.of();
    private int selected = -1;
    /** Token the user hid the list for with Esc; it stays hidden until the token changes. */
    private String dismissedToken;
    private boolean open;

    /** Runs the search; called with a non-empty query, after which the palette closes itself. */
    @Setter
    private Consumer<SearchQuery> onSearch;
    /** Called once the close animation finished: remove the node. */
    @Setter
    private Runnable onClosed;

    /**
     * @param candidates who can be picked for from:/mentions: (people who can see the channel)
     * @param recency    smaller = spoke more recently in the channel; ranks the suggestions
     */
    public SearchPalette(Supplier<Collection<UUID>> candidates, ToIntFunction<UUID> recency) {
        this.candidates = candidates;
        this.recency = recency;

        dim.setStyle("-fx-background-color: -color-modal-overlay;");
        dim.setOnMouseClicked(e -> close());

        card.setMaxWidth(WIDTH);
        card.setPrefWidth(WIDTH);
        card.setMaxHeight(Region.USE_PREF_SIZE);
        card.setStyle("""
                -fx-background-color: -color-bg-elevated;
                -fx-border-color: -color-modal-border;
                -fx-border-width: 1px;
                -fx-background-radius: 6px;
                -fx-border-radius: 6px;
                -fx-effect: dropshadow(gaussian, -color-card-shadow, 28, 0.2, 0, 10);
                """);
        card.setOnMouseClicked(e -> e.consume());
        StackPane.setAlignment(card, Pos.TOP_CENTER);
        StackPane.setMargin(card, new Insets(18, 16, 0, 16));

        // ── Field row: icon, chips, text, Esc ─────────────────────────────────
        chipBox.setAlignment(Pos.CENTER_LEFT);
        chipBox.setMinWidth(Region.USE_PREF_SIZE);
        // HBoxes stretch children to the row's height (46px) by default: keep chips their own height
        chipBox.setFillHeight(false);
        chipBox.setMaxHeight(Region.USE_PREF_SIZE);
        field.setStyle("""
                -fx-background-color: transparent;
                -fx-background-insets: 0;
                -fx-border-width: 0;
                -fx-padding: 0;
                -fx-font-size: 15px;
                -fx-text-fill: -color-fg-default;
                -fx-prompt-text-fill: -color-fg-subtle;
                """);
        HBox.setHgrow(field, Priority.ALWAYS);
        Label esc = new Label("Esc");
        esc.setStyle("""
                -fx-font-size: 10px;
                -fx-text-fill: -color-fg-muted;
                -fx-border-color: -color-border-muted;
                -fx-border-radius: 3px;
                -fx-padding: 0 4 0 4;
                """);
        HBox fieldRow = new HBox(8, IconColorUtil.colored(Feather.SEARCH, "-color-fg-muted", 16), chipBox, field, esc);
        fieldRow.setAlignment(Pos.CENTER_LEFT);
        fieldRow.setPadding(new Insets(0, 12, 0, 12));
        fieldRow.setMinHeight(46);
        fieldRow.setStyle("-fx-border-color: transparent transparent -color-border-subtle transparent; -fx-border-width: 0 0 1 0;");
        fieldRow.setOnMouseClicked(e -> field.requestFocus());

        // ── Suggestion list (shown while a filter is being typed) ─────────────
        suggestHeader.setStyle("-fx-font-size: 11px; -fx-font-weight: bold; -fx-text-fill: -color-fg-muted; -fx-padding: 4 8 4 8;");
        suggestBox.getChildren().addAll(suggestHeader, suggestRows);
        suggestBox.setPadding(new Insets(6, 6, 6, 6));
        suggestBox.setStyle("-fx-border-color: transparent transparent -color-border-subtle transparent; -fx-border-width: 0 0 1 0;");
        showSuggestBox(false);

        // ── Quick filters + footer ────────────────────────────────────────────
        FlowPane quick = new FlowPane(6, 6);
        quick.setPadding(new Insets(10, 12, 6, 12));
        quick.getChildren().addAll(
                quickChip("from:", () -> startFilter(SearchQuery.Kind.FROM)),
                quickChip("mentions:", () -> startFilter(SearchQuery.Kind.MENTIONS)),
                quickChip("has: image", () -> addChip(SearchQuery.has(SearchQuery.Has.IMAGE))),
                quickChip("has: link", () -> addChip(SearchQuery.has(SearchQuery.Has.LINK))),
                quickChip("has: file", () -> addChip(SearchQuery.has(SearchQuery.Has.FILE))),
                quickChip("before:", () -> startFilter(SearchQuery.Kind.BEFORE)),
                quickChip("after:", () -> startFilter(SearchQuery.Kind.AFTER)));
        Label footer = new Label("Enter searches  |  results open in the right panel");
        footer.setStyle("-fx-font-size: 12px; -fx-text-fill: -color-fg-muted;");
        footer.setPadding(new Insets(0, 12, 10, 12));

        card.getChildren().addAll(fieldRow, suggestBox, quick, footer);
        getChildren().addAll(dim, card);

        field.textProperty().addListener((o, a, b) -> updateSuggestions());
        field.caretPositionProperty().addListener((o, a, b) -> updateSuggestions());
        field.addEventFilter(KeyEvent.KEY_PRESSED, this::onKey);
        addEventFilter(KeyEvent.KEY_PRESSED, e -> {
            if (e.getCode() == KeyCode.ESCAPE && !field.isFocused()) {
                close();
                e.consume();
            }
        });
    }

    // ── Open / close ──────────────────────────────────────────────────────────

    /** Shows the palette pre-filled with {@code current} (the last search, or empty). */
    public void open(SearchQuery current, String channelName) {
        open = true;
        chips.clear();
        chips.addAll(current.filters());
        oldestFirst = current.oldestFirst();
        rebuildChips();
        field.setText(current.text());
        field.setPromptText(channelName != null ? "Search #" + channelName : "Search messages");
        dismissedToken = null;
        updateSuggestions();

        dim.setOpacity(0);
        card.setOpacity(0);
        card.setTranslateY(-8);
        FadeTransition dimIn = new FadeTransition(Duration.millis(140), dim);
        dimIn.setToValue(1);
        FadeTransition cardIn = new FadeTransition(Duration.millis(140), card);
        cardIn.setToValue(1);
        TranslateTransition slide = new TranslateTransition(Duration.millis(160), card);
        slide.setToY(0);
        slide.setInterpolator(Interpolator.SPLINE(0.2, 0, 0, 1));
        new ParallelTransition(dimIn, cardIn, slide).play();
        Platform.runLater(() -> {
            field.requestFocus();
            field.positionCaret(field.getText().length());
        });
    }

    public boolean isOpen() {
        return open;
    }

    /** Closes without searching. */
    public void close() {
        if (!open) return;
        open = false;
        FadeTransition dimOut = new FadeTransition(Duration.millis(110), dim);
        dimOut.setToValue(0);
        FadeTransition cardOut = new FadeTransition(Duration.millis(110), card);
        cardOut.setToValue(0);
        ParallelTransition out = new ParallelTransition(dimOut, cardOut);
        out.setOnFinished(e -> {
            if (onClosed != null) onClosed.run();
        });
        out.play();
    }

    // ── Keys ──────────────────────────────────────────────────────────────────

    private void onKey(KeyEvent e) {
        boolean listOpen = suggestBox.isVisible();
        switch (e.getCode()) {
            case DOWN, UP -> {
                if (listOpen) {
                    moveSelection(e.getCode() == KeyCode.DOWN ? 1 : -1);
                    e.consume();
                }
            }
            case ENTER, TAB -> {
                if (listOpen && selected >= 0) {
                    pick(suggestions.get(selected));
                    e.consume();
                } else if (e.getCode() == KeyCode.ENTER) {
                    submit();
                    e.consume();
                }
            }
            case ESCAPE -> {
                if (listOpen) {
                    dismissedToken = currentToken();
                    showSuggestBox(false);
                } else {
                    close();
                }
                e.consume();
            }
            case BACK_SPACE -> {
                if (field.getCaretPosition() == 0 && field.getSelection().getLength() == 0 && !chips.isEmpty()) {
                    chips.removeLast();
                    rebuildChips();
                    e.consume();
                }
            }
            default -> { }
        }
    }

    private void moveSelection(int delta) {
        if (suggestions.isEmpty()) return;
        int n = suggestions.size();
        int i = selected;
        for (int step = 0; step < n; step++) {
            i = ((i + delta) % n + n) % n;
            if (suggestions.get(i).filter() != null) {
                selected = i;
                renderSuggestions();
                return;
            }
        }
    }

    // ── Suggestions ───────────────────────────────────────────────────────────

    /** Start of the whitespace-delimited token that ends at the caret. */
    private int tokenStart() {
        String text = field.getText();
        int caret = Math.min(field.getCaretPosition(), text.length());
        int i = caret;
        while (i > 0 && !Character.isWhitespace(text.charAt(i - 1))) i--;
        return i;
    }

    private String currentToken() {
        String text = field.getText();
        int caret = Math.min(field.getCaretPosition(), text.length());
        return text.substring(tokenStart(), caret);
    }

    private void updateSuggestions() {
        String token = currentToken();
        SearchQuery.Kind kind = SearchQuery.Kind.ofToken(token);
        if (kind == null || token.equals(dismissedToken)) {
            if (kind == null) dismissedToken = null;
            showSuggestBox(false);
            return;
        }
        String q = token.substring(kind.prefix.length());
        suggestHeader.setText(kind.prefix.substring(0, kind.prefix.length() - 1).toUpperCase(Locale.ROOT));
        suggestions = switch (kind) {
            case FROM, MENTIONS -> userSuggestions(kind, q);
            case HAS -> hasSuggestions(q);
            case BEFORE, AFTER -> dateSuggestions(kind, q);
        };
        selected = -1;
        for (int i = 0; i < suggestions.size(); i++) {
            if (suggestions.get(i).filter() != null) {
                selected = i;
                break;
            }
        }
        renderSuggestions();
        showSuggestBox(true);
    }

    private List<Suggestion> userSuggestions(SearchQuery.Kind kind, String q) {
        String needle = q.toLowerCase(Locale.ROOT);
        List<UserMatch> found = new ArrayList<>();
        for (UUID id : candidates.get()) {
            String name = App.getAvatarCache().getUsername(id);
            if (name == null) continue;
            int at = needle.isEmpty() ? 0 : name.toLowerCase(Locale.ROOT).indexOf(needle);
            if (at < 0) continue;
            found.add(new UserMatch(id, name, at, recency.applyAsInt(id)));
        }
        found.sort(Comparator.comparingInt((UserMatch m) -> m.matchAt() == 0 ? 0 : 1)
                .thenComparingInt(UserMatch::recency)
                .thenComparing(m -> m.name().toLowerCase(Locale.ROOT)));
        List<Suggestion> out = new ArrayList<>();
        for (UserMatch m : found.subList(0, Math.min(MAX_SUGGESTIONS, found.size()))) {
            out.add(new Suggestion(m.name(), null, m.id(), SearchQuery.user(kind, m.id(), m.name())));
        }
        if (out.isEmpty()) out.add(new Suggestion("No one by that name can see this channel", null, null, null));
        return out;
    }

    private static List<Suggestion> hasSuggestions(String q) {
        String needle = q.toLowerCase(Locale.ROOT);
        List<Suggestion> out = new ArrayList<>();
        for (SearchQuery.Has h : SearchQuery.Has.values()) {
            if (h.word.startsWith(needle)) out.add(new Suggestion(h.word, h.hint, null, SearchQuery.has(h)));
        }
        if (out.isEmpty()) out.add(new Suggestion("image, file, video, audio, link, code, poll or gif", null, null, null));
        return out;
    }

    private static List<Suggestion> dateSuggestions(SearchQuery.Kind kind, String q) {
        List<Suggestion> out = new ArrayList<>();
        LocalDate typed = parseDate(q);
        if (typed != null) out.add(dateSuggestion(kind, typed, null));
        String needle = q.toLowerCase(Locale.ROOT);
        LocalDate today = LocalDate.now();
        if (!needle.isEmpty() || typed == null) {
            if ("today".startsWith(needle)) out.add(dateSuggestion(kind, today, "today"));
            if ("yesterday".startsWith(needle)) out.add(dateSuggestion(kind, today.minusDays(1), "yesterday"));
        }
        if (out.isEmpty()) out.add(new Suggestion("Type a date, e.g. " + SearchQuery.DATE_LABEL.format(today), null, null, null));
        return out;
    }

    private static Suggestion dateSuggestion(SearchQuery.Kind kind, LocalDate day, String hint) {
        SearchQuery.Filter f = SearchQuery.date(kind, day);
        return new Suggestion(f.label(), hint, null, f);
    }

    private static final DateTimeFormatter[] DATE_INPUTS = {
            DateTimeFormatter.ofPattern("d/M/uuuu"),
            DateTimeFormatter.ofPattern("d.M.uuuu"),
            DateTimeFormatter.ofPattern("d-M-uuuu"),
            DateTimeFormatter.ISO_LOCAL_DATE
    };

    /** dd/mm/yyyy (also . or - separated), yyyy-mm-dd, dd/mm (this year), today, yesterday; else null. */
    static LocalDate parseDate(String raw) {
        String s = raw.strip().toLowerCase(Locale.ROOT);
        if (s.isEmpty()) return null;
        if (s.equals("today")) return LocalDate.now();
        if (s.equals("yesterday")) return LocalDate.now().minusDays(1);
        for (DateTimeFormatter f : DATE_INPUTS) {
            try {
                return LocalDate.parse(s, f);
            } catch (DateTimeParseException ignored) {
            }
        }
        try {
            return MonthDay.parse(s, DateTimeFormatter.ofPattern("d/M")).atYear(LocalDate.now().getYear());
        } catch (DateTimeParseException ignored) {
        }
        return null;
    }

    private void renderSuggestions() {
        suggestRows.getChildren().clear();
        for (int i = 0; i < suggestions.size(); i++) {
            Suggestion s = suggestions.get(i);
            HBox row = new HBox(8);
            row.setAlignment(Pos.CENTER_LEFT);
            row.setPadding(new Insets(6, 8, 6, 8));
            if (s.filter() == null) {
                Label l = new Label(s.title());
                l.setStyle("-fx-font-size: 12px; -fx-text-fill: -color-fg-muted;");
                row.getChildren().add(l);
            } else {
                if (s.userId() != null) row.getChildren().add(avatar(s.userId(), s.title()));
                Label title = new Label(s.title());
                title.setStyle("-fx-font-size: 13px; -fx-text-fill: -color-fg-default;");
                Region spacer = new Region();
                HBox.setHgrow(spacer, Priority.ALWAYS);
                row.getChildren().addAll(title, spacer);
                if (s.hint() != null) {
                    Label hint = new Label(s.hint());
                    hint.setStyle("-fx-font-size: 11px; -fx-text-fill: -color-fg-muted;");
                    row.getChildren().add(hint);
                }
                row.setCursor(Cursor.HAND);
                boolean sel = i == selected;
                row.setStyle("-fx-background-radius: 3px; -fx-background-color: "
                        + (sel ? "-color-overlay-4;" : "transparent;"));
                final int index = i;
                row.setOnMouseEntered(e -> {
                    // re-rendering puts a new row under the pointer, which is "entered" again
                    if (selected == index) return;
                    selected = index;
                    renderSuggestions();
                });
                row.setOnMouseClicked(e -> {
                    if (e.getButton() == MouseButton.PRIMARY) pick(s);
                });
            }
            suggestRows.getChildren().add(row);
        }
    }

    private void showSuggestBox(boolean show) {
        suggestBox.setVisible(show);
        suggestBox.setManaged(show);
    }

    /** Replaces the filter being typed with the picked chip. */
    private void pick(Suggestion s) {
        if (s.filter() == null) return;
        String text = field.getText();
        int start = tokenStart();
        int caret = Math.min(field.getCaretPosition(), text.length());
        String rest = (text.substring(0, start) + text.substring(caret)).replaceAll("\\s{2,}", " ");
        field.setText(rest);
        field.positionCaret(Math.min(start, rest.length()));
        addChip(s.filter());
    }

    /** Puts {@code kind}'s prefix at the end of the text and opens its list (quick chips). */
    private void startFilter(SearchQuery.Kind kind) {
        String text = field.getText().stripTrailing();
        field.setText(text.isEmpty() ? kind.prefix : text + " " + kind.prefix);
        field.requestFocus();
        field.positionCaret(field.getText().length());
    }

    private void addChip(SearchQuery.Filter f) {
        if (!chips.contains(f)) chips.add(f);
        rebuildChips();
        dismissedToken = null;
        field.requestFocus();
        updateSuggestions();
    }

    private void rebuildChips() {
        chipBox.getChildren().clear();
        for (SearchQuery.Filter f : chips) {
            Label key = new Label(f.kind().prefix);
            key.setStyle("-fx-font-size: 12px; -fx-text-fill: -color-fg-default;");
            Label value = new Label(f.label());
            value.setStyle("-fx-font-size: 12px; -fx-font-weight: bold; -fx-text-fill: -color-fg-default;");
            Button remove = new Button(null, IconColorUtil.colored(Feather.X, "-color-fg-muted", 11));
            remove.setFocusTraversable(false);
            remove.setStyle("-fx-background-color: transparent; -fx-padding: 0 0 0 2; -fx-cursor: hand;");
            remove.setOnAction(e -> {
                chips.remove(f);
                rebuildChips();
                field.requestFocus();
            });
            HBox chip = new HBox(3, key, value, remove);
            chip.setAlignment(Pos.CENTER_LEFT);
            chip.setMaxHeight(Region.USE_PREF_SIZE);
            chip.setPadding(new Insets(1, 4, 1, 6));
            chip.setStyle("-fx-background-color: -color-accent-muted; -fx-background-radius: 3px;");
            chipBox.getChildren().add(chip);
        }
    }

    private Button quickChip(String text, Runnable action) {
        Button b = new Button(text);
        b.setFocusTraversable(false);
        b.setStyle("""
                -fx-background-color: -color-bg-middle;
                -fx-border-color: -color-border-muted;
                -fx-background-radius: 12px;
                -fx-border-radius: 12px;
                -fx-font-size: 12px;
                -fx-text-fill: -color-fg-default;
                -fx-padding: 3 10 3 10;
                -fx-cursor: hand;
                """);
        b.setOnAction(e -> action.run());
        return b;
    }

    private static Node avatar(UUID id, String name) {
        StackPane pane = new StackPane();
        pane.setMinSize(SUGGEST_AVATAR, SUGGEST_AVATAR);
        pane.setMaxSize(SUGGEST_AVATAR, SUGGEST_AVATAR);
        Image img = App.getAvatarCache().getAvatarImage(id, SUGGEST_AVATAR);
        if (img != null) {
            ImageView iv = new ImageView(img);
            iv.setFitWidth(SUGGEST_AVATAR);
            iv.setFitHeight(SUGGEST_AVATAR);
            pane.getChildren().add(iv);
        } else {
            Label initial = new Label(name.isEmpty() ? "?" : name.substring(0, 1).toUpperCase(Locale.ROOT));
            initial.setStyle("-fx-text-fill: white; -fx-font-size: 9px; -fx-font-weight: bold;");
            pane.getChildren().addAll(new Circle(SUGGEST_AVATAR / 2.0, AvatarColor.forNameJfx(name)), initial);
        }
        pane.setClip(new Circle(SUGGEST_AVATAR / 2.0, SUGGEST_AVATAR / 2.0, SUGGEST_AVATAR / 2.0));
        return pane;
    }

    // ── Submit ────────────────────────────────────────────────────────────────

    private static final Pattern WORD = Pattern.compile("\\S+");

    /**
     * Turns any fully typed filter left in the text (e.g. {@code has:image}, {@code from:Marta},
     * {@code before:1/12/2026}) into a chip, then searches. A filter that names nothing known
     * stays in the text and is searched as words.
     */
    private void submit() {
        String text = field.getText();
        StringBuilder rest = new StringBuilder();
        Matcher m = WORD.matcher(text);
        int last = 0;
        while (m.find()) {
            SearchQuery.Filter f = resolveTyped(m.group());
            rest.append(text, last, m.start());
            if (f != null) {
                if (!chips.contains(f)) chips.add(f);
            } else {
                rest.append(m.group());
            }
            last = m.end();
        }
        rest.append(text.substring(last));
        SearchQuery query = new SearchQuery(rest.toString().replaceAll("\\s{2,}", " "), chips, oldestFirst);
        if (query.isEmpty()) return;
        if (onSearch != null) onSearch.accept(query);
        close();
    }

    private SearchQuery.Filter resolveTyped(String token) {
        SearchQuery.Kind kind = SearchQuery.Kind.ofToken(token);
        if (kind == null) return null;
        String v = token.substring(kind.prefix.length());
        if (v.isEmpty()) return null;
        return switch (kind) {
            case HAS -> {
                for (SearchQuery.Has h : SearchQuery.Has.values()) {
                    if (h.word.equalsIgnoreCase(v)) yield SearchQuery.has(h);
                }
                yield null;
            }
            case FROM, MENTIONS -> {
                for (UUID id : candidates.get()) {
                    String name = App.getAvatarCache().getUsername(id);
                    if (name != null && name.equalsIgnoreCase(v)) yield SearchQuery.user(kind, id, name);
                }
                yield null;
            }
            case BEFORE, AFTER -> {
                LocalDate d = parseDate(v);
                yield d == null ? null : SearchQuery.date(kind, d);
            }
        };
    }
}
