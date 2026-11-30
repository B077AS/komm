package komm.ui.modals;

import atlantafx.base.theme.Styles;
import javafx.css.PseudoClass;
import javafx.geometry.Insets;
import javafx.geometry.Orientation;
import javafx.geometry.Pos;
import javafx.scene.control.*;
import javafx.scene.layout.*;
import javafx.scene.paint.Color;
import javafx.scene.paint.CycleMethod;
import javafx.scene.paint.LinearGradient;
import javafx.scene.paint.Stop;
import javafx.scene.shape.Circle;
import komm.App;
import komm.ui.avatar.AvatarArt;
import komm.ui.avatar.AvatarDesign;
import komm.ui.avatar.AvatarSymbol;
import org.kordamp.ikonli.javafx.FontIcon;
import org.kordamp.ikonli.materialdesign2.MaterialDesignA;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;

/**
 * Preset avatar picker: a symbol plus colour, backdrop and symbol tone, previewed at the sizes the app
 * really uses. Stacks on top of the modal that opened it; nothing is uploaded until that modal saves.
 */
public class AvatarPickerModal extends HBox {

    private static final PseudoClass SELECTED = PseudoClass.getPseudoClass("selected");
    private static final int GRID_COLUMNS = 11;

    private final boolean userAvatar;
    private final String name;
    private final String realName;

    private AvatarDesign design;

    private final StackPane largePreview = new StackPane();
    private final StackPane chatPreview = new StackPane();
    private final HBox smallPreviews = new HBox(10);
    private final Label designName = new Label();
    private final GridPane symbolGrid = new GridPane();
    private final List<Runnable> refreshers = new ArrayList<>();

    /**
     * @param userAvatar true for a person's avatar, false for a server's
     * @param name       user or server name, for the monogram and the sample
     * @param initial    design selected on opening
     * @param onUse      receives the design when the user confirms it
     */
    public AvatarPickerModal(boolean userAvatar, String name, AvatarDesign initial, Consumer<AvatarDesign> onUse) {
        this.userAvatar = userAvatar;
        this.realName = name == null ? "" : name.trim();
        this.name = name == null || name.isBlank() ? (userAvatar ? "You" : "Your server") : name.trim();
        this.design = initial;

        getStyleClass().add("custom-modal");
        setMaxSize(1000, 660);
        setMinSize(1000, 660);
        setPrefSize(1000, 660);

        Separator divider = new Separator(Orientation.VERTICAL);
        divider.setPadding(Insets.EMPTY);

        VBox content = createContent(onUse);
        HBox.setHgrow(content, Priority.ALWAYS);

        getChildren().addAll(createPreviewColumn(), divider, content);
        refresh();
    }

    // ── Left column: previews ─────────────────────────────────────────────────

    private VBox createPreviewColumn() {
        Label title = new Label(userAvatar ? "Avatar" : "Server Avatar");
        title.setStyle("-fx-font-size: 11px; -fx-font-weight: bold; -fx-text-fill: -color-fg-muted;");

        largePreview.setMaxSize(Region.USE_PREF_SIZE, Region.USE_PREF_SIZE);
        largePreview.setPadding(new Insets(4));
        largePreview.setStyle("-fx-border-color: -color-accent-7; -fx-border-width: 2.5px; -fx-border-radius: 100px;");

        designName.setStyle("-fx-font-size: 12px; -fx-text-fill: -color-fg-muted;");
        designName.setMaxWidth(Double.MAX_VALUE);
        designName.setAlignment(Pos.CENTER);

        Label sizesLabel = new Label("AT REAL SIZE");
        sizesLabel.setStyle("-fx-font-size: 10px; -fx-font-weight: bold; -fx-text-fill: -color-fg-subtle;");
        sizesLabel.setMaxWidth(Double.MAX_VALUE);

        Label sampleName = new Label(name);
        sampleName.setStyle("-fx-font-size: 13px; -fx-font-weight: bold;");
        Label sampleText = new Label(userAvatar ? "See you in the lounge" : "6 online");
        sampleText.setStyle("-fx-font-size: 12px; -fx-text-fill: -color-fg-muted;");
        VBox sampleLines = new VBox(2, sampleName, sampleText);
        sampleLines.setMinWidth(0);
        HBox sample = new HBox(10, chatPreview, sampleLines);
        sample.setPadding(new Insets(10));
        sample.setStyle("-fx-background-color: -color-bg-default; -fx-background-radius: 3px;"
                + "-fx-border-color: -color-border-subtle; -fx-border-radius: 3px;");

        smallPreviews.setAlignment(Pos.CENTER_LEFT);
        smallPreviews.setPadding(new Insets(0, 11, 0, 11));

        VBox column = new VBox(12, title, largePreview, designName,
                new Separator(Orientation.HORIZONTAL), sizesLabel, sample, smallPreviews);
        column.setAlignment(Pos.TOP_CENTER);
        column.setPadding(new Insets(22, 20, 22, 20));
        column.setPrefWidth(240);
        column.setMinWidth(240);
        column.setMaxWidth(240);
        column.setStyle("-fx-background-color: -color-overlay-1; -fx-background-radius: 4px 0 0 4px;");
        return column;
    }

    // ── Right column: header, choices, footer ─────────────────────────────────

    private VBox createContent(Consumer<AvatarDesign> onUse) {
        VBox choices = new VBox(14,
                createSymbolGrid(),
                section("Colour", new VBox(6,
                        createPaletteRow(AvatarDesign.Palette.gradients()),
                        createPaletteRow(AvatarDesign.Palette.solids()))),
                section("Backdrop", createBackdropRow()),
                createToneRow());
        choices.setPadding(new Insets(16, 24, 16, 24));
        VBox.setVgrow(choices, Priority.ALWAYS);
        return new VBox(createHeader(), choices, createFooter(onUse));
    }

    private HBox createHeader() {
        Button back = new Button(null, new FontIcon(MaterialDesignA.ARROW_LEFT));
        back.getStyleClass().addAll(Styles.FLAT, Styles.BUTTON_CIRCLE);
        back.setTooltip(new Tooltip("Back"));
        back.setOnAction(e -> App.closeModal());

        Label title = new Label(userAvatar ? "Your avatar" : "Server avatar");
        title.setStyle("-fx-font-size: 16px; -fx-font-weight: bold;");
        Label subtitle = new Label("Pick a symbol, then make it yours");
        subtitle.setStyle("-fx-font-size: 11px; -fx-text-fill: -color-fg-muted;");
        VBox titles = new VBox(2, title, subtitle);
        HBox.setHgrow(titles, Priority.ALWAYS);

        Button letter = chip("Simple letter");
        letter.setOnAction(e -> select(AvatarDesign.letter(realName)));
        Button surprise = chip("Surprise me");
        surprise.setOnAction(e -> surpriseMe());

        HBox header = new HBox(12, back, titles, letter, surprise);
        header.setAlignment(Pos.CENTER_LEFT);
        header.setPadding(new Insets(14, 16, 14, 16));
        header.setStyle("-fx-border-color: transparent transparent -color-border-default transparent; -fx-border-width: 0 0 1 0;");
        return header;
    }

    private GridPane createSymbolGrid() {
        symbolGrid.setHgap(6);
        symbolGrid.setVgap(6);
        AvatarSymbol[] symbols = AvatarSymbol.values();
        for (int i = 0; i < symbols.length; i++) {
            AvatarSymbol symbol = symbols[i];
            Button tile = tile("avatar-tile", symbol.getLabel(), () -> select(design.withSymbol(symbol)));
            tile.setMinSize(58, 60);
            tile.setPrefSize(58, 60);
            tile.setMaxSize(58, 60);
            refreshers.add(() -> {
                tile.setGraphic(AvatarArt.view(design.withSymbol(symbol), name, 46));
                tile.pseudoClassStateChanged(SELECTED, symbol == design.symbol());
            });
            symbolGrid.add(tile, i % GRID_COLUMNS, i / GRID_COLUMNS);
        }
        return symbolGrid;
    }

    private HBox createPaletteRow(List<AvatarDesign.Palette> palettes) {
        HBox row = new HBox(8);
        for (AvatarDesign.Palette palette : palettes) {
            Button swatch = tile("avatar-swatch", palette.getLabel(),
                    () -> select(design.withPalette(palette)));
            swatch.setGraphic(new Circle(12, new LinearGradient(0, 0, 1, 1, true, CycleMethod.NO_CYCLE,
                    new Stop(0, Color.web(palette.getFrom())), new Stop(1, Color.web(palette.getTo())))));
            refreshers.add(() -> swatch.pseudoClassStateChanged(SELECTED, palette == design.palette()));
            row.getChildren().add(swatch);
        }
        return row;
    }

    private HBox createBackdropRow() {
        HBox row = new HBox(8);
        for (AvatarDesign.Backdrop backdrop : AvatarDesign.Backdrop.values()) {
            Button button = new Button(backdrop.getLabel());
            button.getStyleClass().add("avatar-tile");
            button.setFocusTraversable(false);
            button.setContentDisplay(ContentDisplay.TOP);
            button.setMinWidth(70);
            button.setPrefWidth(70);
            button.setOnAction(e -> select(design.withBackdrop(backdrop)));
            refreshers.add(() -> {
                button.setGraphic(AvatarArt.backdropView(design.palette(), backdrop, 32));
                button.pseudoClassStateChanged(SELECTED, backdrop == design.backdrop());
            });
            row.getChildren().add(button);
        }
        return row;
    }

    private HBox createToneRow() {
        Label label = sectionLabel("Symbol tone");
        HBox row = new HBox(6, label);
        HBox.setMargin(label, new Insets(0, 8, 0, 0));
        row.setAlignment(Pos.CENTER_LEFT);
        for (AvatarDesign.Tone tone : AvatarDesign.Tone.values()) {
            Button button = chip(tone.getLabel());
            button.setOnAction(e -> select(design.withTone(tone)));
            refreshers.add(() -> button.pseudoClassStateChanged(SELECTED, tone == design.tone()));
            row.getChildren().add(button);
        }
        return row;
    }

    private HBox createFooter(Consumer<AvatarDesign> onUse) {
        Button cancel = new Button("Cancel");
        cancel.setFocusTraversable(false);
        cancel.getStyleClass().add(Styles.SMALL);
        cancel.setOnAction(e -> App.closeModal());

        Button use = new Button("Use this avatar");
        use.setFocusTraversable(false);
        use.getStyleClass().addAll(Styles.ACCENT, Styles.SMALL);
        use.setOnAction(e -> {
            onUse.accept(design);
            App.closeModal();
        });

        HBox footer = new HBox(10, cancel, use);
        footer.setAlignment(Pos.CENTER_RIGHT);
        footer.setPadding(new Insets(12, 24, 14, 24));
        footer.setStyle("-fx-border-color: -color-border-default; -fx-border-width: 1px 0 0 0;");
        return footer;
    }

    // ── Selection ─────────────────────────────────────────────────────────────

    private void surpriseMe() {
        List<AvatarSymbol> symbols = Arrays.stream(AvatarSymbol.values())
                .filter(s -> s != AvatarSymbol.MONOGRAM && s != design.symbol())
                .toList();
        select(new AvatarDesign(pick(symbols), pick(AvatarDesign.Palette.gradients()),
                pick(List.of(AvatarDesign.Backdrop.values())), design.tone()));
    }

    private static <T> T pick(List<T> options) {
        return options.get(ThreadLocalRandom.current().nextInt(options.size()));
    }

    private void select(AvatarDesign selected) {
        design = selected;
        refresh();
    }

    private void refresh() {
        largePreview.getChildren().setAll(AvatarArt.view(design, name, 150));
        chatPreview.getChildren().setAll(AvatarArt.view(design, name, 38));
        Label sizes = new Label("32 · 24 · 14 px");
        sizes.setStyle("-fx-font-size: 10px; -fx-text-fill: -color-fg-subtle;");
        smallPreviews.getChildren().setAll(AvatarArt.view(design, name, 32), AvatarArt.view(design, name, 24),
                AvatarArt.view(design, name, 14), sizes);
        designName.setText(design.describe());
        refreshers.forEach(Runnable::run);
    }

    // ── Small builders ────────────────────────────────────────────────────────

    private static Button tile(String styleClass, String tooltip, Runnable action) {
        Button button = new Button();
        button.getStyleClass().add(styleClass);
        button.setFocusTraversable(false);
        button.setContentDisplay(ContentDisplay.GRAPHIC_ONLY);
        button.setTooltip(new Tooltip(tooltip));
        button.setAccessibleText(tooltip);
        button.setOnAction(e -> action.run());
        return button;
    }

    private static Button chip(String text) {
        Button button = new Button(text);
        button.getStyleClass().add("avatar-chip");
        button.setFocusTraversable(false);
        return button;
    }

    private static Label sectionLabel(String text) {
        Label label = new Label(text);
        label.setStyle("-fx-font-size: 12px; -fx-font-weight: bold; -fx-text-fill: -color-fg-muted;");
        return label;
    }

    private static VBox section(String title, Region body) {
        return new VBox(7, sectionLabel(title), body);
    }
}
