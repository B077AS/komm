package komm.ui.modals.createchannel;

import atlantafx.base.theme.Styles;
import javafx.animation.PauseTransition;
import javafx.css.PseudoClass;
import javafx.geometry.Bounds;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.TextField;
import javafx.scene.control.Tooltip;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.TilePane;
import javafx.scene.layout.VBox;
import javafx.util.Duration;
import komm.ui.utils.IkonSearcher;
import org.kordamp.ikonli.Ikon;
import org.kordamp.ikonli.javafx.FontIcon;

/**
 * Popover for choosing a channel's icon. It is a layer over the Details tab rather than a popup window,
 * so it follows the theme; a click beside it or Esc closes it.
 */
final class ChannelIconPicker extends StackPane {

    private static final PseudoClass SELECTED = PseudoClass.getPseudoClass("selected");
    private static final double WIDTH = 396;
    private static final double GRID_HEIGHT = 220;
    private static final int ICON_BTN_SIZE = 40;
    private static final int GRID_SAMPLE_SIZE = 64;
    private static final int MAX_ICONS = 144;

    private final ChannelSettingsContext ctx;
    private final TextField searchField = new TextField();
    private final TilePane grid = new TilePane(5, 5);
    private final ScrollPane scroll = new ScrollPane(grid);
    private final VBox card;
    private boolean populated;

    ChannelIconPicker(ChannelSettingsContext ctx) {
        this.ctx = ctx;

        searchField.setPromptText("Search 2000+ icons…");
        PauseTransition debounce = new PauseTransition(Duration.millis(280));
        debounce.setOnFinished(e -> populate(searchField.getText()));
        searchField.textProperty().addListener((o, a, b) -> debounce.playFromStart());

        grid.setPrefTileWidth(ICON_BTN_SIZE);
        grid.setPrefTileHeight(ICON_BTN_SIZE);
        scroll.setFitToWidth(true);
        scroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        scroll.setStyle("-fx-background: transparent; -fx-background-color: transparent; -fx-padding: 0;");
        scroll.setMinHeight(GRID_HEIGHT);
        scroll.setPrefHeight(GRID_HEIGHT);
        scroll.setMaxHeight(GRID_HEIGHT);

        Button useDefault = footerButton("Use default icon");
        useDefault.setOnAction(e -> ctx.setDraftIcon(null));
        useDefault.disableProperty().bind(ctx.draftIconProperty().isNull());
        Button done = footerButton("Done");
        done.getStyleClass().add(Styles.ACCENT);
        done.setOnAction(e -> close());
        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        HBox footer = new HBox(10, useDefault, spacer, done);

        card = new VBox(10, searchField, scroll, footer);
        card.getStyleClass().add("icon-popover");
        card.setMinWidth(WIDTH);
        card.setPrefWidth(WIDTH);
        card.setMaxSize(WIDTH, Region.USE_PREF_SIZE);

        setAlignment(Pos.TOP_LEFT);
        getChildren().add(card);
        setOnMousePressed(e -> {
            if (e.getTarget() == this) close();
        });
        addEventFilter(KeyEvent.KEY_PRESSED, e -> {
            if (e.getCode() == KeyCode.ESCAPE) {
                close();
                e.consume();   // only the popover closes, not the modal behind it
            }
        });
        ctx.draftIconProperty().addListener((o, a, b) -> highlightSelected());
        close();
    }

    /** Shows the popover just under {@code anchor}. */
    void open(Node anchor) {
        if (!populated) populate("");
        setVisible(true);
        setManaged(true);
        applyCss();
        Bounds b = sceneToLocal(anchor.localToScene(anchor.getBoundsInLocal()));
        StackPane.setMargin(card, new Insets(b.getMaxY() + 6, 0, 0, b.getMinX()));
        searchField.requestFocus();
    }

    void close() {
        setVisible(false);
        setManaged(false);
    }

    private static Button footerButton(String text) {
        Button button = new Button(text);
        button.setFocusTraversable(false);
        button.getStyleClass().add(Styles.SMALL);
        return button;
    }

    private void populate(String query) {
        populated = true;
        int limit = query == null || query.isBlank() ? GRID_SAMPLE_SIZE : MAX_ICONS;
        grid.getChildren().setAll(IkonSearcher.search(query, limit).stream().map(this::iconButton).toList());
        scroll.setVvalue(0);
        highlightSelected();
    }

    private Button iconButton(Ikon ikon) {
        Button button = new Button(null, new FontIcon(ikon));
        button.getStyleClass().add("icon-choice");
        button.setMinSize(ICON_BTN_SIZE, ICON_BTN_SIZE);
        button.setPrefSize(ICON_BTN_SIZE, ICON_BTN_SIZE);
        button.setMaxSize(ICON_BTN_SIZE, ICON_BTN_SIZE);
        button.setFocusTraversable(false);
        button.setUserData(ikon);
        button.setTooltip(new Tooltip(IkonSearcher.label(ikon)));
        // Clicking the selected icon again goes back to the type's default glyph.
        button.setOnAction(e -> ctx.setDraftIcon(ikon.equals(ctx.getDraftIcon()) ? null : ikon));
        return button;
    }

    private void highlightSelected() {
        Ikon selected = ctx.getDraftIcon();
        for (Node n : grid.getChildren()) {
            n.pseudoClassStateChanged(SELECTED, selected != null && selected.equals(n.getUserData()));
        }
    }
}
