package komm.ui.modals.createchannel;

import javafx.concurrent.Service;
import javafx.concurrent.Task;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Cursor;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.TextField;
import javafx.scene.control.Tooltip;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.ColumnConstraints;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import komm.App;
import komm.model.dto.request.ChannelUpdateRequest;
import komm.model.dto.summary.ChannelSummary.ChannelType;
import komm.ui.notifications.CustomNotification;
import komm.ui.emojis.EmojiFilterTextField;
import org.kordamp.ikonli.Ikon;
import org.kordamp.ikonli.feather.Feather;
import org.kordamp.ikonli.javafx.FontIcon;
import org.kordamp.ikonli.materialdesign2.MaterialDesignC;
import org.kordamp.ikonli.materialdesign2.MaterialDesignM;
import org.kordamp.ikonli.materialdesign2.MaterialDesignP;

import java.util.Objects;

/**
 * "Details" tab: channel icon button + name on one row, then the voice/text type. The icons themselves
 * are in a {@link ChannelIconPicker} popover. Name, type and icon live in the shared
 * {@link ChannelSettingsContext} so the modal's sidebar block can mirror them live.
 */
public class DetailsChannelTab implements ChannelSettingsTab {

    private static final double IDENTITY_HEIGHT = 40;

    private final ChannelSettingsContext ctx;

    private final TextField channelNameField;
    private HBox voiceCard, textCard;

    private boolean dirty = false;
    private final StackPane pane;
    private final ChannelIconPicker iconPicker;
    private ChannelUpdateRequest pendingRequest;

    private final Service<Void> saveService = new Service<>() {
        @Override
        protected Task<Void> createTask() {
            final ChannelUpdateRequest req = pendingRequest;
            return new Task<>() {
                @Override
                protected Void call() throws Exception {
                    App.getServices().installation().getChannelService()
                            .updateChannel(ctx.editChannel().getChannelId(), req);
                    return null;
                }
            };
        }
    };

    public DetailsChannelTab(ChannelSettingsContext ctx) {
        this.ctx = ctx;
        this.channelNameField = EmojiFilterTextField.maxLength(100);
        this.iconPicker = new ChannelIconPicker(ctx);
        this.pane = new StackPane(buildPane(), iconPicker);

        if (ctx.isEditMode()) {
            ctx.draftNameProperty().addListener((o, a, b) -> updateDirtyState());
            ctx.draftIconProperty().addListener((o, a, b) -> updateDirtyState());

            saveService.runningProperty().addListener((obs, was, isRunning) -> {
                ctx.setSaving(isRunning);
                ctx.refreshSaveButton();
            });
            saveService.setOnSucceeded(e -> {
                ctx.setOrigName(pendingRequest.getChannelName());
                ctx.setOrigIcon(pendingRequest.getIcon());
                updateDirtyState();
                new CustomNotification("Channel Updated", "Channel settings have been saved.",
                        new FontIcon(MaterialDesignC.CHECK_CIRCLE_OUTLINE)).showNotification();
            });
            saveService.setOnFailed(e -> ChannelSettingsUi.showSaveError(saveService.getException()));
        }
    }

    // ── ChannelSettingsTab ────────────────────────────────────────────────────────

    @Override public String name() { return "Details"; }
    @Override public String description() { return "Name, type and icon"; }
    @Override public FontIcon icon() { return new FontIcon(Feather.SLIDERS); }
    @Override public Node getPane() { return pane; }
    @Override public boolean participatesInSave() { return ctx.isEditMode(); }
    @Override public boolean isDirty() { return dirty; }
    @Override public boolean isBusy() { return saveService.isRunning(); }
    @Override public String saveButtonText() { return "Save Details"; }
    @Override public void save() { handleSave(); }
    @Override public void onShown() { iconPicker.close(); }

    // ── Create-mode accessors (read by the shell when building the create request) ─

    public String getChannelName() { return channelNameField.getText().trim(); }
    public void focusNameField() { channelNameField.requestFocus(); }

    // ── Pane ─────────────────────────────────────────────────────────────────────

    private VBox buildPane() {
        // Identity row: icon button + name, the same height so their edges line up
        Button iconButton = buildIconButton();

        channelNameField.setPromptText("e.g. general, announcements");
        channelNameField.setMaxWidth(Double.MAX_VALUE);
        channelNameField.setMinHeight(IDENTITY_HEIGHT);
        channelNameField.setPrefHeight(IDENTITY_HEIGHT);
        channelNameField.setText(ctx.getDraftName());
        channelNameField.textProperty().addListener((obs, o, n) -> ctx.setDraftName(n == null ? "" : n));
        HBox.setHgrow(channelNameField, Priority.ALWAYS);

        HBox identityRow = new HBox(8, iconButton, channelNameField);
        identityRow.setAlignment(Pos.CENTER_LEFT);
        VBox identityBox = new VBox(6, ChannelSettingsUi.sectionLabel("ICON AND NAME"), identityRow);

        // Type cards
        voiceCard = buildTypeCard(MaterialDesignM.MICROPHONE, "Voice Channel",
                "Talk, screen share, and send messages");
        textCard = buildTypeCard(Feather.HASH, "Text Channel",
                "Send messages and share files");
        voiceCard.setOnMouseClicked(e -> { if (!ctx.isEditMode()) ctx.setVoice(true); });
        textCard.setOnMouseClicked(e -> { if (!ctx.isEditMode()) ctx.setVoice(false); });

        if (ctx.isEditMode()) {
            ctx.setVoice(ctx.editChannel().getChannelType() == ChannelType.VOICE);
            voiceCard.setDisable(true);
            textCard.setDisable(true);
            voiceCard.setOpacity(0.5);
            textCard.setOpacity(0.5);
        } else {
            ctx.setVoice(true);
        }
        ctx.voiceProperty().addListener((o, a, b) -> refreshTypeCards());
        refreshTypeCards();

        ColumnConstraints col1 = new ColumnConstraints();
        col1.setPercentWidth(50);
        col1.setHgrow(Priority.ALWAYS);
        ColumnConstraints col2 = new ColumnConstraints();
        col2.setPercentWidth(50);
        col2.setHgrow(Priority.ALWAYS);
        GridPane typeRow = new GridPane();
        typeRow.getColumnConstraints().addAll(col1, col2);
        typeRow.setHgap(10);
        typeRow.setMaxWidth(Double.MAX_VALUE);
        voiceCard.setMaxWidth(Double.MAX_VALUE);
        textCard.setMaxWidth(Double.MAX_VALUE);
        GridPane.setHgrow(voiceCard, Priority.ALWAYS);
        GridPane.setHgrow(textCard, Priority.ALWAYS);
        typeRow.add(voiceCard, 0, 0);
        typeRow.add(textCard, 1, 0);

        VBox typeBox = new VBox(8, ChannelSettingsUi.sectionLabel("CHANNEL TYPE"), typeRow);

        VBox pane = new VBox(18, identityBox, typeBox);
        pane.setPadding(new Insets(22, 24, 10, 24));
        pane.setMaxWidth(Double.MAX_VALUE);
        return pane;
    }

    /** Shows the channel's current icon and opens the picker. */
    private Button buildIconButton() {
        FontIcon glyph = new FontIcon(ctx.shownIcon().getValue());
        glyph.getStyleClass().add("tile-glyph");
        ctx.shownIcon().addListener((o, a, b) -> glyph.setIconCode(b));

        Button button = new Button(null, glyph);
        button.getStyleClass().add("icon-picker-tile");
        button.setFocusTraversable(false);
        button.setMinSize(IDENTITY_HEIGHT, IDENTITY_HEIGHT);
        button.setPrefSize(IDENTITY_HEIGHT, IDENTITY_HEIGHT);
        button.setMaxSize(IDENTITY_HEIGHT, IDENTITY_HEIGHT);
        button.setTooltip(new Tooltip("Change icon"));
        button.setOnAction(e -> iconPicker.open(button));
        return button;
    }

    // ── Type cards ────────────────────────────────────────────────────────────

    private HBox buildTypeCard(Ikon iconCode, String title, String description) {
        FontIcon icon = new FontIcon(iconCode);
        icon.setIconSize(20);

        Label titleLbl = new Label(title);
        titleLbl.setStyle("-fx-font-size: 13px; -fx-font-weight: bold;");
        Label descLbl = new Label(description);
        descLbl.setStyle("-fx-font-size: 11px; -fx-text-fill: -color-fg-muted;");
        descLbl.setWrapText(true);

        VBox text = new VBox(2, titleLbl, descLbl);
        text.setAlignment(Pos.CENTER_LEFT);
        HBox.setHgrow(text, Priority.ALWAYS);

        HBox card = new HBox(12, icon, text);
        card.setAlignment(Pos.CENTER_LEFT);
        card.setPadding(new Insets(12, 14, 12, 14));
        card.setMinHeight(66);
        return card;
    }

    private void refreshTypeCards() {
        applyCardStyle(voiceCard, ctx.isVoice());
        applyCardStyle(textCard, !ctx.isVoice());
    }

    private void applyCardStyle(HBox card, boolean selected) {
        card.setStyle(
                (selected
                        ? "-fx-background-color: -color-accent-subtle; -fx-border-color: -color-accent-emphasis;"
                        : "-fx-background-color: transparent; -fx-border-color: -color-border-subtle;") +
                        " -fx-background-radius: 3; -fx-border-radius: 3; -fx-border-width: 1; -fx-cursor: hand;");
    }

    // ── Edit-mode dirty state / save ────────────────────────────────────────────

    private void updateDirtyState() {
        String name = ctx.getDraftName().trim();
        String icon = ctx.getDraftIcon() != null ? ctx.getDraftIcon().getDescription() : null;
        dirty = !name.equals(ctx.getOrigName()) || !Objects.equals(blankToNull(icon), blankToNull(ctx.getOrigIcon()));
        ctx.refreshSaveButton();
    }

    private static String blankToNull(String s) { return s == null || s.isBlank() ? null : s; }

    private void handleSave() {
        String name = channelNameField.getText().trim();
        if (name.isEmpty()) {
            new CustomNotification("Validation Error", "Channel name is required.", new FontIcon(MaterialDesignP.POUND))
                    .showNotification();
            channelNameField.requestFocus();
            return;
        }
        if (name.length() > 100) {
            new CustomNotification("Validation Error", "Channel name must be 100 characters or fewer.", new FontIcon(MaterialDesignP.POUND))
                    .showNotification();
            channelNameField.requestFocus();
            return;
        }
        pendingRequest = ChannelUpdateRequest.builder()
                .channelName(name)
                .icon(ctx.getDraftIcon() != null ? ctx.getDraftIcon().getDescription() : null)
                .build();
        saveService.restart();
    }
}
