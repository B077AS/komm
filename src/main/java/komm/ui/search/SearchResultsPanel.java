package komm.ui.search;

import io.github.b077as.emojifx.util.TextUtils;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Cursor;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.MenuButton;
import javafx.scene.control.MenuItem;
import javafx.scene.control.ScrollPane;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.input.MouseButton;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.shape.Circle;
import javafx.scene.text.Text;
import javafx.scene.text.TextFlow;
import komm.App;
import komm.model.dto.response.MessageSearchResponse;
import komm.ui.avatar.AvatarColor;
import komm.ui.mention.Mentions;
import komm.ui.utils.IconColorUtil;
import komm.websocket.messages.payloads.MessageReceivedPayload;
import komm.websocket.messages.payloads.MessageReceivedPayload.MessageType;
import lombok.Setter;
import org.kordamp.ikonli.Ikon;
import org.kordamp.ikonli.feather.Feather;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * The right-hand panel that lists a channel search's results: one chat-style card per message,
 * grouped under day headers, the matched words highlighted, a numbered pager at the bottom.
 * Purely a view: the owner runs the searches and calls {@code show*}.
 */
public class SearchResultsPanel extends VBox {

    public static final double WIDTH = 380;
    private static final double AVATAR = 32;
    /** Max characters of a text message shown around its first match. */
    private static final int SNIPPET_CHARS = 320;
    private static final int CODE_LINES = 4;
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("EEE d MMM uuuu", Locale.ENGLISH);
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm");
    private static final String MONO = "'JetBrains Mono', 'Consolas', 'Menlo', 'DejaVu Sans Mono', monospace";
    /** komm-server stops paging at 10 000 results. */
    private static final int MAX_RESULTS = 10_000;

    @Setter
    private Consumer<UUID> onJump;
    @Setter
    private Consumer<Integer> onPage;
    @Setter
    private Consumer<Boolean> onSortOldestFirst;
    @Setter
    private Consumer<SearchQuery.Filter> onRemoveFilter;
    @Setter
    private Runnable onClose;

    private final Label title = new Label();
    private final MenuButton sort = new MenuButton("Newest");
    private final StackPane body = new StackPane();
    private final VBox list = new VBox(8);
    private final ScrollPane scroll = new ScrollPane(list);
    private final HBox pager = new HBox(4);

    public SearchResultsPanel() {
        setMinWidth(0);
        setPrefWidth(WIDTH);
        setStyle("""
                -fx-background-color: -color-bg-subtle;
                -fx-border-color: transparent transparent transparent -color-border-subtle;
                -fx-border-width: 0 0 0 1;
                """);

        // ── Header ────────────────────────────────────────────────────────────
        title.setStyle("-fx-font-size: 14px; -fx-font-weight: bold; -fx-text-fill: -color-fg-default;");
        MenuItem newest = new MenuItem("Newest");
        newest.setOnAction(e -> setSort(false, true));
        MenuItem oldest = new MenuItem("Oldest");
        oldest.setOnAction(e -> setSort(true, true));
        sort.getItems().addAll(newest, oldest);
        sort.setFocusTraversable(false);
        sort.setStyle("-fx-background-color: transparent; -fx-font-size: 12px; -fx-text-fill: -color-fg-muted;");
        Button close = new Button(null, IconColorUtil.colored(Feather.X, "-color-fg-muted", 16));
        close.setFocusTraversable(false);
        close.getStyleClass().addAll("button-icon", "flat");
        close.setOnAction(e -> {
            if (onClose != null) onClose.run();
        });
        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        HBox header = new HBox(8, title, spacer, sort, close);
        header.setAlignment(Pos.CENTER_LEFT);
        header.setPadding(new Insets(0, 8, 0, 16));
        header.setMinHeight(48);
        header.setMaxHeight(48);
        header.setStyle("-fx-border-color: transparent transparent -color-border-muted transparent; -fx-border-width: 0 0 1 0;");

        // ── Body ──────────────────────────────────────────────────────────────
        list.setPadding(new Insets(12));
        list.setFillWidth(true);
        scroll.setFitToWidth(true);
        scroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        scroll.setStyle("-fx-background-color: transparent; -fx-background: transparent; -fx-padding: 0;");
        VBox.setVgrow(body, Priority.ALWAYS);

        // ── Pager ─────────────────────────────────────────────────────────────
        pager.setAlignment(Pos.CENTER);
        pager.setPadding(new Insets(10));
        pager.setStyle("-fx-border-color: -color-border-subtle transparent transparent transparent; -fx-border-width: 1 0 0 0;");

        getChildren().addAll(header, body, pager);
    }

    private void setSort(boolean oldestFirst, boolean notify) {
        sort.setText(oldestFirst ? "Oldest" : "Newest");
        if (notify && onSortOldestFirst != null) onSortOldestFirst.accept(oldestFirst);
    }

    // ── States ────────────────────────────────────────────────────────────────

    public void showLoading(SearchQuery query) {
        setSort(query.oldestFirst(), false);
        title.setText("Searching…");
        VBox skeletons = new VBox(8);
        skeletons.setPadding(new Insets(12));
        double[][] widths = {{0.9, 0.55}, {0.75, 0.35}, {0.95, 0.6}, {0.8, 0.45}, {0.7, 0.3}};
        for (double[] w : widths) skeletons.getChildren().add(skeletonCard(w[0], w[1]));
        body.getChildren().setAll(skeletons);
        setPagerVisible(false);
    }

    public void showResults(SearchQuery query, MessageSearchResponse response) {
        setSort(query.oldestFirst(), false);
        long total = response.getTotal();
        if (total == 0) {
            showNoResults(query);
            return;
        }
        title.setText(total == 1 ? "1 result" : total + " results");
        List<String> terms = query.terms();
        list.getChildren().clear();
        LocalDate lastDay = null;
        for (MessageReceivedPayload m : response.getResults()) {
            LocalDate day = m.getSentAt() != null ? m.getSentAt().toLocalDate() : null;
            if (day != null && !day.equals(lastDay)) {
                list.getChildren().add(dayHeader(day, lastDay == null));
                lastDay = day;
            }
            list.getChildren().add(card(m, terms));
        }
        scroll.setVvalue(0);
        body.getChildren().setAll(scroll);
        buildPager(response.getPage(), total, Math.max(1, response.getPageSize()));
    }

    private void showNoResults(SearchQuery query) {
        title.setText("0 results");
        VBox box = centered(Feather.SEARCH, "-color-fg-subtle", "No messages match",
                query.filters().isEmpty() ? "Try other words" : "Try fewer words, or remove a filter");
        if (!query.filters().isEmpty()) {
            javafx.scene.layout.FlowPane chips = new javafx.scene.layout.FlowPane(6, 6);
            chips.setAlignment(Pos.CENTER);
            chips.setPadding(new Insets(6, 0, 0, 0));
            for (SearchQuery.Filter f : query.filters()) {
                Button chip = new Button(f.chipText(), IconColorUtil.colored(Feather.X, "-color-fg-default", 11));
                chip.setContentDisplay(javafx.scene.control.ContentDisplay.RIGHT);
                chip.setFocusTraversable(false);
                chip.setStyle("""
                        -fx-background-color: -color-accent-muted;
                        -fx-background-radius: 3px;
                        -fx-text-fill: -color-fg-default;
                        -fx-font-size: 12px;
                        -fx-padding: 3 6 3 8;
                        -fx-cursor: hand;
                        """);
                chip.setOnAction(e -> {
                    if (onRemoveFilter != null) onRemoveFilter.accept(f);
                });
                chips.getChildren().add(chip);
            }
            box.getChildren().add(chips);
        }
        body.getChildren().setAll(box);
        setPagerVisible(false);
    }

    /** {@code unsupported}: the server has no search endpoint (warning look) rather than a failed request. */
    public void showError(String text, boolean unsupported) {
        title.setText("Search");
        body.getChildren().setAll(unsupported
                ? centered(Feather.ALERT_TRIANGLE, "-color-warning-fg", "Search isn't available here", text)
                : centered(Feather.ALERT_CIRCLE, "-color-danger-icon", "Search failed", text));
        setPagerVisible(false);
    }

    private VBox centered(Ikon icon, String iconColor, String heading, String sub) {
        Label h = new Label(heading);
        h.setStyle("-fx-font-size: 15px; -fx-font-weight: bold; -fx-text-fill: -color-fg-default;");
        Label s = new Label(sub);
        s.setWrapText(true);
        s.setStyle("-fx-font-size: 13px; -fx-text-fill: -color-fg-muted; -fx-text-alignment: center;");
        VBox box = new VBox(10, IconColorUtil.colored(icon, iconColor, 36), h, s);
        box.setAlignment(Pos.CENTER);
        box.setPadding(new Insets(24));
        return box;
    }

    private static Node skeletonCard(double w1, double w2) {
        Circle avatar = new Circle(AVATAR / 2.0);
        avatar.setStyle("-fx-fill: -color-overlay-4;");
        VBox lines = new VBox(7, bar(0.4, "-color-overlay-4"), bar(w1, "-color-overlay-3"), bar(w2, "-color-overlay-3"));
        lines.setPadding(new Insets(3, 0, 0, 0));
        HBox.setHgrow(lines, Priority.ALWAYS);
        HBox card = new HBox(10, avatar, lines);
        card.setPadding(new Insets(10));
        card.setStyle(cardStyle(false));
        return card;
    }

    private static Region bar(double fraction, String color) {
        Region r = new Region();
        r.setMinHeight(9);
        r.setMaxHeight(9);
        r.setStyle("-fx-background-color: " + color + "; -fx-background-radius: 2px;");
        // a fraction of the card's text column
        r.parentProperty().addListener((o, a, p) -> {
            if (p instanceof Region parent) r.maxWidthProperty().bind(parent.widthProperty().multiply(fraction));
        });
        return r;
    }

    // ── Cards ─────────────────────────────────────────────────────────────────

    private static String cardStyle(boolean hover) {
        return "-fx-background-color: -color-bg-default; -fx-background-radius: 4px; -fx-border-radius: 4px;"
                + " -fx-border-color: " + (hover ? "-color-border-default;" : "-color-border-subtle;");
    }

    private static Label dayHeader(LocalDate day, boolean first) {
        LocalDate today = LocalDate.now();
        String text = day.equals(today) ? "TODAY"
                : day.equals(today.minusDays(1)) ? "YESTERDAY"
                : DAY.format(day).toUpperCase(Locale.ENGLISH);
        Label l = new Label(text);
        l.setStyle("-fx-font-size: 11px; -fx-font-weight: bold; -fx-text-fill: -color-fg-muted;");
        l.setPadding(new Insets(first ? 0 : 6, 4, 0, 4));
        return l;
    }

    private Node card(MessageReceivedPayload m, List<String> terms) {
        UUID sender = m.getSenderId();
        String name = senderName(sender);

        Label nameLabel = new Label(name);
        nameLabel.setStyle("-fx-font-size: 13px; -fx-font-weight: bold; -fx-text-fill: "
                + (sender != null && App.getUser() != null && sender.equals(App.getUser().getUserId())
                ? "-color-accent-emphasis;" : "-color-fg-default;"));
        Label time = new Label(m.getSentAt() != null ? TIME.format(m.getSentAt()) : "");
        time.setStyle("-fx-font-size: 11px; -fx-text-fill: -color-fg-muted;");
        HBox head = new HBox(8, nameLabel, time);
        head.setAlignment(Pos.BASELINE_LEFT);

        VBox content = new VBox(3, head);
        content.getChildren().addAll(body(m, terms));
        content.setMinWidth(0);
        HBox.setHgrow(content, Priority.ALWAYS);

        HBox row = new HBox(10, avatar(sender, name), content);
        row.setPadding(new Insets(10));

        Button jump = new Button("Jump");
        jump.setFocusTraversable(false);
        jump.setStyle("""
                -fx-background-color: -color-bg-middle;
                -fx-border-color: -color-border-muted;
                -fx-background-radius: 3px;
                -fx-border-radius: 3px;
                -fx-text-fill: -color-fg-default;
                -fx-font-size: 11px;
                -fx-padding: 2 8 2 8;
                -fx-cursor: hand;
                """);
        jump.setOpacity(0);
        jump.setOnAction(e -> jumpTo(m));
        // the card's own click handler would jump a second time
        jump.addEventHandler(javafx.scene.input.MouseEvent.MOUSE_CLICKED, javafx.event.Event::consume);
        StackPane.setAlignment(jump, Pos.TOP_RIGHT);
        StackPane.setMargin(jump, new Insets(8, 8, 0, 0));

        StackPane card = new StackPane(row, jump);
        card.setStyle(cardStyle(false));
        card.setCursor(Cursor.HAND);
        card.setOnMouseEntered(e -> {
            card.setStyle(cardStyle(true));
            jump.setOpacity(1);
        });
        card.setOnMouseExited(e -> {
            card.setStyle(cardStyle(false));
            jump.setOpacity(0);
        });
        card.setOnMouseClicked(e -> {
            if (e.getButton() == MouseButton.PRIMARY) jumpTo(m);
        });
        return card;
    }

    private void jumpTo(MessageReceivedPayload m) {
        if (onJump != null) onJump.accept(m.getMessageId());
    }

    /** The message body for its type, matches highlighted. */
    private List<Node> body(MessageReceivedPayload m, List<String> terms) {
        List<Node> out = new ArrayList<>();
        MessageType type = m.getMessageType() == null ? MessageType.TEXT : m.getMessageType();
        String content = m.getContent() == null ? "" : m.getContent();
        switch (type) {
            case CODE -> {
                TextFlow code = highlighted(codeExcerpt(content, terms), terms, 12, MONO, "-color-syntax-variable");
                VBox box = new VBox(code);
                box.setPadding(new Insets(6, 8, 6, 8));
                box.setStyle("""
                        -fx-background-color: -color-bg-inset;
                        -fx-border-color: -color-border-subtle;
                        -fx-background-radius: 3px;
                        -fx-border-radius: 3px;
                        """);
                out.add(box);
            }
            case POLL -> {
                TextFlow q = highlighted(Mentions.toPlain(content), terms, 13, null, "-color-fg-default");
                HBox line = new HBox(6, IconColorUtil.colored(Feather.BAR_CHART_2, "-color-fg-muted", 14), q);
                line.setAlignment(Pos.TOP_LEFT);
                out.add(line);
                int voters = m.getPoll() != null ? m.getPoll().getTotalVoters() : 0;
                out.add(meta("Poll  |  " + voters + (voters == 1 ? " voter" : " voters")));
            }
            case GIF -> out.add(kindTag(Feather.FILM, "GIF"));
            case URL_IMAGE -> out.add(kindTag(Feather.IMAGE, "Image"));
            default -> {
                if (!content.isBlank()) out.add(highlighted(snippet(Mentions.toPlain(content), terms), terms, 13, null, "-color-fg-default"));
            }
        }
        if (m.isHasAttachments() && m.getFileName() != null) {
            String ft = m.getFileType() == null ? "" : m.getFileType();
            Ikon icon = ft.startsWith("image/") ? Feather.IMAGE
                    : ft.startsWith("video/") ? Feather.FILM
                    : ft.startsWith("audio/") ? Feather.MUSIC : Feather.FILE;
            out.add(kindTag(icon, m.getFileName()));
        }
        return out;
    }

    private static Label meta(String text) {
        Label l = new Label(text);
        l.setStyle("-fx-font-size: 11px; -fx-text-fill: -color-fg-muted;");
        return l;
    }

    private static Node kindTag(Ikon icon, String text) {
        Label l = new Label(text, IconColorUtil.colored(icon, "-color-fg-muted", 14));
        l.setGraphicTextGap(8);
        l.setStyle("""
                -fx-font-size: 12px;
                -fx-text-fill: -color-fg-muted;
                -fx-background-color: -color-bg-middle;
                -fx-background-radius: 3px;
                -fx-padding: 5 8 5 8;
                """);
        l.setMaxWidth(Region.USE_PREF_SIZE);
        VBox.setMargin(l, new Insets(2, 0, 0, 0));
        return l;
    }

    // ── Text with highlights ──────────────────────────────────────────────────

    /** Up to {@link #SNIPPET_CHARS} around the first match, with … where it was cut. */
    static String snippet(String text, List<String> terms) {
        if (text.length() <= SNIPPET_CHARS) return text;
        int at = firstMatch(text, terms);
        int start = at < 0 ? 0 : Math.max(0, at - 60);
        int end = Math.min(text.length(), start + SNIPPET_CHARS);
        return (start > 0 ? "…" : "") + text.substring(start, end).strip() + (end < text.length() ? "…" : "");
    }

    /** The first match's line with up to {@link #CODE_LINES} lines around it. */
    static String codeExcerpt(String code, List<String> terms) {
        String[] lines = code.split("\\R", -1);
        int at = firstMatch(code, terms);
        int matchLine = 0;
        if (at >= 0) {
            int pos = 0;
            for (int i = 0; i < lines.length; i++) {
                if (at <= pos + lines[i].length()) {
                    matchLine = i;
                    break;
                }
                pos += lines[i].length() + 1;
            }
        }
        int from = Math.max(0, matchLine - 1);
        int to = Math.min(lines.length, from + CODE_LINES);
        StringBuilder sb = new StringBuilder();
        if (from > 0) sb.append("…\n");
        for (int i = from; i < to; i++) {
            String line = lines[i].length() > 120 ? lines[i].substring(0, 120) + "…" : lines[i];
            sb.append(line);
            if (i < to - 1) sb.append('\n');
        }
        if (to < lines.length) sb.append("\n…");
        return sb.toString();
    }

    private static int firstMatch(String text, List<String> terms) {
        String lower = text.toLowerCase(Locale.ROOT);
        int best = -1;
        for (String t : terms) {
            int i = lower.indexOf(t.toLowerCase(Locale.ROOT));
            if (i >= 0 && (best < 0 || i < best)) best = i;
        }
        return best;
    }

    /** {@code text} as a TextFlow where every occurrence of a term sits on the accent wash. */
    static TextFlow highlighted(String text, List<String> terms, double size, String family, String fill) {
        TextFlow flow = new TextFlow();
        flow.setLineSpacing(2);
        String lower = text.toLowerCase(Locale.ROOT);
        List<String> needles = terms.stream().map(t -> t.toLowerCase(Locale.ROOT)).filter(t -> !t.isEmpty()).toList();
        int i = 0;
        while (i < text.length()) {
            int next = -1;
            int len = 0;
            for (String n : needles) {
                int at = lower.indexOf(n, i);
                if (at >= 0 && (next < 0 || at < next || (at == next && n.length() > len))) {
                    next = at;
                    len = n.length();
                }
            }
            if (next < 0) {
                addPlain(flow, text.substring(i), size, family, fill);
                break;
            }
            if (next > i) addPlain(flow, text.substring(i, next), size, family, fill);
            Label match = new Label(text.substring(next, next + len));
            match.setStyle(font(size, family) + "-fx-text-fill: -color-fg-default; -fx-background-color: -color-accent-muted;"
                    + " -fx-background-radius: 2px; -fx-padding: 0 1 0 1;");
            flow.getChildren().add(match);
            i = next + len;
        }
        return flow;
    }

    private static void addPlain(TextFlow flow, String s, double size, String family, String fill) {
        String style = font(size, family) + "-fx-fill: " + fill + ";";
        if (family != null) { // code: no emoji images
            Text t = new Text(s);
            t.setStyle(style);
            flow.getChildren().add(t);
            return;
        }
        for (Node n : TextUtils.convertToTextAndImageNodes(s, size)) {
            if (n instanceof Text t) t.setStyle(style);
            flow.getChildren().add(n);
        }
    }

    private static String font(double size, String family) {
        return "-fx-font-size: " + (int) size + "px;" + (family != null ? " -fx-font-family: " + family + ";" : "");
    }

    // ── Avatar / names ────────────────────────────────────────────────────────

    private static String senderName(UUID id) {
        if (id == null) return "Unknown";
        if (App.getBotRoster().isBot(id)) {
            var bot = App.getBotRoster().get(id);
            return bot != null && bot.getName() != null ? bot.getName() : "Bot";
        }
        String n = App.getAvatarCache().getUsername(id);
        return n != null ? n : Mentions.UNKNOWN_NAME;
    }

    private static Node avatar(UUID id, String name) {
        StackPane pane = new StackPane();
        pane.setMinSize(AVATAR, AVATAR);
        pane.setMaxSize(AVATAR, AVATAR);
        Image img = id != null ? App.getAvatarCache().getAvatarImage(id, AVATAR) : null;
        if (img != null) {
            ImageView iv = new ImageView(img);
            iv.setFitWidth(AVATAR);
            iv.setFitHeight(AVATAR);
            pane.getChildren().add(iv);
        } else {
            Label initial = new Label(name.isEmpty() ? "?" : name.substring(0, 1).toUpperCase(Locale.ROOT));
            initial.setStyle("-fx-text-fill: white; -fx-font-size: 13px; -fx-font-weight: bold;");
            pane.getChildren().addAll(new Circle(AVATAR / 2.0, AvatarColor.forNameJfx(name)), initial);
        }
        pane.setClip(new Circle(AVATAR / 2.0, AVATAR / 2.0, AVATAR / 2.0));
        return pane;
    }

    // ── Pager ─────────────────────────────────────────────────────────────────

    private void setPagerVisible(boolean v) {
        pager.setVisible(v);
        pager.setManaged(v);
    }

    /** ‹ 1 … 4 [5] 6 … 12 › — the first, the last, and the pages next to the current one. */
    private void buildPager(int page, long total, int pageSize) {
        int pages = (int) Math.min((total + pageSize - 1) / pageSize, MAX_RESULTS / pageSize);
        pager.getChildren().clear();
        if (pages <= 1) {
            setPagerVisible(false);
            return;
        }
        pager.getChildren().add(pageButton("‹", page - 1, page > 0, false));
        int prev = -1;
        for (int p = 0; p < pages; p++) {
            boolean show = p == 0 || p == pages - 1 || Math.abs(p - page) <= 1;
            if (!show) continue;
            if (prev >= 0 && p - prev > 1) {
                Label gap = new Label("…");
                gap.setStyle("-fx-text-fill: -color-fg-muted; -fx-font-size: 12px;");
                pager.getChildren().add(gap);
            }
            pager.getChildren().add(pageButton(String.valueOf(p + 1), p, true, p == page));
            prev = p;
        }
        pager.getChildren().add(pageButton("›", page + 1, page < pages - 1, false));
        setPagerVisible(true);
    }

    private Button pageButton(String text, int target, boolean enabled, boolean current) {
        Button b = new Button(text);
        b.setFocusTraversable(false);
        b.setMinSize(28, 28);
        b.setStyle("-fx-background-radius: 3px; -fx-font-size: 12px; -fx-padding: 0;"
                + (current
                ? " -fx-background-color: -color-accent-emphasis; -fx-text-fill: -color-fg-emphasis; -fx-font-weight: bold;"
                : " -fx-background-color: transparent; -fx-text-fill: -color-fg-default; -fx-cursor: hand;"));
        b.setDisable(!enabled);
        if (enabled && !current) {
            b.setOnAction(e -> {
                if (onPage != null) onPage.accept(target);
            });
        }
        return b;
    }
}
