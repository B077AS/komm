package komm.ui.chat;

import komm.websocket.messages.payloads.chat.ChannelMessageReactionAdd;
import komm.websocket.messages.payloads.chat.ChannelTypingPayload;
import komm.websocket.messages.payloads.chat.MessageDeletePayload;
import komm.websocket.messages.payloads.chat.MessageReceivedPayload;
import komm.websocket.messages.payloads.chat.MessageSentPayload;
import komm.websocket.messages.payloads.chat.PollSummary;
import komm.websocket.messages.payloads.chat.PollUpdatedPayload;
import io.github.b077as.emojifx.EmojiData;
import io.github.b077as.emojifx.util.TextUtils;
import javafx.concurrent.Service;
import javafx.concurrent.Task;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.application.Platform;
import javafx.scene.Node;
import javafx.scene.control.*;
import javafx.scene.input.*;
import javafx.scene.layout.*;
import javafx.scene.shape.Rectangle;
import javafx.util.Duration;
import javafx.animation.*;
import komm.App;
import komm.model.dto.response.MessageWindowResponse;
import komm.model.dto.summary.ChannelSummary;
import komm.service.MessageService;
import komm.model.dto.summary.GifResult;
import komm.ui.attachments.AttachmentDisplayBuilder;
import komm.ui.attachments.AttachmentBarSlot;
import komm.ui.chat.virtual.VirtualMessageList;
import komm.ui.code.CodeDetector;
import komm.ui.code.CodeLanguage;
import komm.ui.utils.IconColorUtil;
import komm.ui.notifications.CustomNotification;
import komm.ui.modals.chat.CodeMessageModal;
import komm.ui.modals.chat.PollComposerModal;
import komm.model.permissions.Permission;
import komm.model.dto.summary.ServerSummary;
import komm.ui.emojis.EmojiMessageContent;
import komm.ui.emojis.EmojiMessageItem;
import komm.ui.emojis.EmojiReactionBar;
import komm.ui.mention.Mentions;
import komm.ui.search.SearchPalette;
import komm.ui.search.SearchQuery;
import komm.ui.search.SearchResultsPanel;
import komm.model.dto.response.MessageSearchResponse;
import komm.websocket.messages.payloads.chat.ChannelMessageEditedPayload;
import komm.websocket.messages.payloads.chat.MessageEditPayload;
import komm.ui.sections.ServerMembersSection;
import komm.ui.screenshare.MultiStreamView;
import komm.websocket.messages.WsMessageType;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.kordamp.ikonli.feather.Feather;
import org.kordamp.ikonli.javafx.FontIcon;
import atlantafx.base.theme.Styles;
import javafx.scene.control.Button;
import org.kordamp.ikonli.materialdesign2.MaterialDesignC;

import java.text.BreakIterator;
import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@Slf4j
public class ChatSection extends VBox {

    // ── Constants ─────────────────────────────────────────────────────────────

    private static final int PAGE_SIZE = 50;
    private static final double FRIENDS_SECTION_WIDTH = 240;
    private static final double REPLY_BAR_HEIGHT = 53.0;
    private static final double REPLY_ANIM_MS = 180.0;
    private static final double INPUT_H_PAD = 16.0;

    /**
     * When the stream drawer is open, StreamSection occupies this fraction of
     * the total rootStack height; chatView fills the remaining bottom portion.
     */
    private static final double STREAM_OPEN_RATIO = 0.50;
    private static final double DRAWER_ANIM_MS = 280.0;

    // ── Reply bar ─────────────────────────────────────────────────────────────

    private VBox replyBarSlot;
    private Rectangle replyBarClip;
    private Timeline replyTimeline;
    private MessageReceivedPayload currentReplyTarget;

    // ── Attachment bar ────────────────────────────────────────────────────────

    private AttachmentBarSlot attachmentBarSlot;

    // ── Children ──────────────────────────────────────────────────────────────

    private StreamSection streamSection;

    /**
     * The root layout: a StackPane that holds chatView (bottom layer) and
     * streamSection (top layer). When the drawer is open, streamSection shrinks
     * to the top half, revealing chatView in the bottom half.
     */
    private StackPane rootStack;

    /**
     * Single shared header — switches between CHAT and STREAM mode.
     */
    private ChatHeader chatHeader;

    private VBox chatView;
    private VirtualMessageList virtualList;
    private StackPane scrollPaneWrapper;
    private Button scrollToBottomBtn;
    private MessageInputBox messageInputBox;
    private HBox typingRow;
    private VBox welcomeView;

    // ── Drag overlay ──────────────────────────────────────────────────────────

    private StackPane dragOverlay;
    private boolean dragOverlayVisible = false;
    private javafx.animation.PauseTransition dragHideDelay;

    // ── Stream drawer state ───────────────────────────────────────────────────

    /**
     * Whether the chat drawer is currently slid into view while streaming.
     */
    private boolean drawerOpen = false;
    private Timeline drawerTimeline;
    private javafx.beans.value.ChangeListener<Number> drawerBottomPin;

    // ── Members sidebar ───────────────────────────────────────────────────────

    private StackPane sidebarSlot;
    private boolean friendsSectionVisible = true;
    private ServerMembersSection membersSection;
    private Timeline sidebarTimeline;

    // ── Message search ────────────────────────────────────────────────────────

    private SearchPalette searchPalette;
    /** Replaces the members list in {@link #sidebarSlot} while a search is shown. */
    private SearchResultsPanel searchPanel;
    /** The search the results panel shows; null = no search. */
    private SearchQuery activeSearch;
    /** Bumped per search request and on close: a late response for an older one is dropped. */
    private long searchEpoch = 0;
    private String activeChannelName;

    // ── State ─────────────────────────────────────────────────────────────────

    @Getter
    private boolean isAtBottom = true;

    @Getter
    private UUID activeTextChannelId;

    // ── @mention candidates ───────────────────────────────────────────────────
    private static final long MENTION_VIEWERS_TTL_MS = 60_000;
    /** Who can view the active channel (from komm-server), names resolved into the AvatarCache. */
    private volatile List<UUID> mentionViewers = List.of();
    private volatile UUID mentionViewersChannelId;
    private volatile long mentionViewersFetchedAt;
    private volatile boolean mentionViewersLoading;
    /** sender → sequence number of their latest message in the active channel (higher = more recent). */
    private final Map<UUID, Long> lastSpokeSeq = new HashMap<>();
    private long speakSeq = 0;
    // ── History window (see VirtualMessageList "Window model") ────────────────
    // All of this is touched on the FX thread only.

    /** The channel has messages older than the first loaded row. */
    private boolean hasOlderHistory = true;
    private boolean loadingOlder = false;
    private boolean loadingNewer = false;
    /** A whole-slice load (channel open, jump to a message, jump to present) is in flight. */
    private boolean loadingWindow = false;
    /**
     * Bumped whenever the loaded slice is about to be replaced (channel switch, jump): results
     * of loads started before are dropped, so a late page never lands in the wrong slice.
     */
    private long windowEpoch = 0;
    /**
     * Live messages that arrived while the list was detached from the present or while a slice
     * load was in flight. Merged in when a loaded slice reaches the newest message: they may
     * have been saved after the server answered, and would otherwise be missing.
     */
    private final LinkedHashMap<UUID, MessageReceivedPayload> liveBuffer = new LinkedHashMap<>();
    private static final int LIVE_BUFFER_MAX = 200;

    private String pendingReactionMessageId;
    private String pendingReactionEmoji;
    private boolean pendingReactionIsAdd;

    private final Service<Void> reactionService = new Service<>() {
        @Override
        protected Task<Void> createTask() {
            final UUID mid   = UUID.fromString(pendingReactionMessageId);
            final String emoji = pendingReactionEmoji;
            final boolean isAdd = pendingReactionIsAdd;
            return new Task<>() {
                @Override
                protected Void call() throws Exception {
                    if (isAdd) App.getServices().installation().getMessageService().addReaction(mid, emoji);
                    else       App.getServices().installation().getMessageService().removeReaction(mid, emoji);
                    return null;
                }
            };
        }
    };

    // ── Message item map (currently-realized cells only) ─────────────────────

    private final Map<UUID, EmojiMessageItem> messageItemMap = new LinkedHashMap<>();

    // ── Active edits (guard against opening multiple edit areas per message) ──

    private final Set<UUID> activeEditItems = new HashSet<>();

    // ── Constructor ───────────────────────────────────────────────────────────

    public ChatSection() {
        this(null);
    }

    public ChatSection(ServerSummary server) {
        setStyle("-fx-background-color: -color-bg-default;");
        VBox.setVgrow(this, Priority.ALWAYS);

        // ── Shared header ─────────────────────────────────────────────────────
        chatHeader = new ChatHeader();
        chatHeader.setOnFriendsToggle(this::toggleFriendsPanel);
        chatHeader.setOnChatToggle(this::toggleStreamDrawer);

        // ── Stream section (no header inside) ─────────────────────────────────
        streamSection = new StreamSection(new StreamSection.StreamSectionListener() {
            @Override
            public void onChatToggleRequested() {
                toggleStreamDrawer();
            }

            @Override
            public void onStreamLeft(String userId, int remaining) {
                Platform.runLater(() -> {
                    sendStreamUnwatch(userId);
                    if (remaining == 0) {
                        hideScreenShare();
                    } else {
                        updateStreamHeaderTitle();
                    }
                });
            }
        });

        chatView = createChatView(); // does NOT create a header internally anymore

        /*
         * rootStack: chatView on the BOTTOM layer, streamSection on TOP.
         * The shared chatHeader sits ABOVE rootStack in the outer VBox.
         */
        rootStack = new StackPane();
        StackPane.setAlignment(chatView, Pos.BOTTOM_CENTER);
        StackPane.setAlignment(streamSection, Pos.TOP_CENTER);
        rootStack.getChildren().addAll(chatView, streamSection);

        if (server != null) {
            membersSection = new ServerMembersSection(server);
            sidebarSlot = new StackPane(membersSection);
            // pref = the animated width (members 240, search results 380, hidden 0)
            sidebarSlot.setMaxWidth(Region.USE_PREF_SIZE);
            sidebarSlot.setPrefWidth(FRIENDS_SECTION_WIDTH);
            sidebarSlot.minWidthProperty().bind(sidebarSlot.prefWidthProperty());
            StackPane.setAlignment(membersSection, Pos.TOP_LEFT);
            Rectangle sidebarClip = new Rectangle();
            sidebarClip.widthProperty().bind(sidebarSlot.widthProperty());
            sidebarClip.heightProperty().bind(sidebarSlot.heightProperty());
            sidebarSlot.setClip(sidebarClip);
            rootStack.setMinWidth(0);
            HBox contentRow = new HBox(rootStack, sidebarSlot);
            HBox.setHgrow(rootStack, Priority.ALWAYS);
            VBox.setVgrow(contentRow, Priority.ALWAYS);
            getChildren().addAll(chatHeader, contentRow);

            chatHeader.setOnSearch(() -> {
                // The button toggles; Ctrl+F only opens.
                if (searchPalette != null && searchPalette.isOpen()) searchPalette.close();
                else openSearchPalette();
            });
            addEventFilter(KeyEvent.KEY_PRESSED, e -> {
                if (e.getCode() == KeyCode.F && e.isShortcutDown() && !e.isShiftDown() && !e.isAltDown()) {
                    openSearchPalette();
                    e.consume();
                }
            });
        } else {
            VBox.setVgrow(rootStack, Priority.ALWAYS);
            getChildren().addAll(chatHeader, rootStack);
        }
        installDragDrop();

        reactionService.setOnFailed(e -> log.error(
                pendingReactionIsAdd ? "Failed to add reaction" : "Failed to remove reaction",
                reactionService.getException()));
    }

    // ── Stream drawer (slide animation) ──────────────────────────────────────

    /**
     * Toggles the chat drawer while streaming.
     *
     * <p>Closed → streamSection covers 100% of rootStack (chat hidden).
     * <p>Open   → streamSection covers {@value #STREAM_OPEN_RATIO} of rootStack,
     * chatView is constrained to the remaining bottom portion.
     */
    private void toggleStreamDrawer() {
        if (!streamSection.isVisible()) return;

        drawerOpen = !drawerOpen;
        // Captured before the resize animation starts: shrinking chatView's height
        // mid-animation changes the virtual list's viewport, which can flip the live
        // isAtBottom flag to false partway through even though the user was at the
        // bottom when they opened the drawer.
        boolean wasAtBottom = isAtBottom;

        if (drawerTimeline != null) drawerTimeline.stop();
        if (drawerBottomPin != null) {
            chatView.heightProperty().removeListener(drawerBottomPin);
            drawerBottomPin = null;
        }

        double totalH = rootStack.getHeight();
        double targetStreamH = drawerOpen ? totalH * STREAM_OPEN_RATIO : totalH;

        double currentStreamH = streamSection.getPrefHeight() >= 0
                ? streamSection.getPrefHeight() : totalH;
        double currentChatH = (chatView.getMaxHeight() >= 0
                && chatView.getMaxHeight() != Double.MAX_VALUE)
                ? chatView.getMaxHeight() : totalH;

        // On close, chatView keeps its drawer height instead of growing back to
        // totalH behind the stream: expanding the hidden viewport can bring the
        // list's bottom edge back into view, which re-arms follow-bottom and
        // makes the next open snap to the bottom instead of the saved position.
        double targetChatH = drawerOpen ? totalH * (1.0 - STREAM_OPEN_RATIO) : currentChatH;

        chatView.setMouseTransparent(!drawerOpen);
        streamSection.setChatOpen(drawerOpen);

        drawerTimeline = new Timeline(
                new KeyFrame(Duration.ZERO,
                        new KeyValue(streamSection.prefHeightProperty(), currentStreamH),
                        new KeyValue(streamSection.minHeightProperty(), currentStreamH),
                        new KeyValue(streamSection.maxHeightProperty(), currentStreamH),
                        new KeyValue(chatView.maxHeightProperty(), currentChatH),
                        new KeyValue(chatView.minHeightProperty(), currentChatH),
                        new KeyValue(chatView.prefHeightProperty(), currentChatH)),
                new KeyFrame(Duration.millis(DRAWER_ANIM_MS),
                        new KeyValue(streamSection.prefHeightProperty(), targetStreamH,
                                Interpolator.SPLINE(0.4, 0.0, 0.2, 1.0)),
                        new KeyValue(streamSection.minHeightProperty(), targetStreamH,
                                Interpolator.SPLINE(0.4, 0.0, 0.2, 1.0)),
                        new KeyValue(streamSection.maxHeightProperty(), targetStreamH,
                                Interpolator.SPLINE(0.4, 0.0, 0.2, 1.0)),
                        new KeyValue(chatView.maxHeightProperty(), targetChatH,
                                Interpolator.SPLINE(0.4, 0.0, 0.2, 1.0)),
                        new KeyValue(chatView.minHeightProperty(), targetChatH,
                                Interpolator.SPLINE(0.4, 0.0, 0.2, 1.0)),
                        new KeyValue(chatView.prefHeightProperty(), targetChatH,
                                Interpolator.SPLINE(0.4, 0.0, 0.2, 1.0)))
        );
        if (wasAtBottom) {
            // Re-pin on every layout pulse of the resize instead of correcting once
            // at the end — that made the view visibly hop back to the bottom after
            // the drawer had already settled. Pinning continuously keeps it glued
            // to the bottom the whole time, so there is nothing left to "snap".
            drawerBottomPin = (obs, ov, nv) -> virtualList.pinBottomImmediate();
            chatView.heightProperty().addListener(drawerBottomPin);
            virtualList.pinBottomImmediate();
        }

        final javafx.beans.value.ChangeListener<Number> pinListener = drawerBottomPin;
        drawerTimeline.setOnFinished(e -> {
            drawerTimeline = null;
            if (pinListener != null) {
                chatView.heightProperty().removeListener(pinListener);
                if (drawerBottomPin == pinListener) drawerBottomPin = null;
            }
            // One last settle for any row whose real height only just got measured.
            if (drawerOpen && wasAtBottom)
                virtualList.scrollToBottom();
        });
        drawerTimeline.play();
    }

    /**
     * Resets stream section to full height (closes drawer) without animation.
     * Called when the stream ends so the layout is clean before the node hides.
     */
    private void resetStreamSectionHeight() {
        if (drawerTimeline != null) {
            drawerTimeline.stop();
            drawerTimeline = null;
        }
        drawerOpen = false;
        streamSection.setChatOpen(false);
        streamSection.setPrefHeight(Region.USE_COMPUTED_SIZE);
        streamSection.setMinHeight(Region.USE_COMPUTED_SIZE);
        streamSection.setMaxHeight(Double.MAX_VALUE);
        chatView.setPrefHeight(Region.USE_COMPUTED_SIZE);
        chatView.setMinHeight(Region.USE_COMPUTED_SIZE);
        chatView.setMaxHeight(Double.MAX_VALUE);
        chatView.setMouseTransparent(false);
    }

    // ── Public channel API ────────────────────────────────────────────────────

    public void setActiveChannel(ChannelSummary channel) {
        this.activeTextChannelId = channel.getChannelId();
        markActiveChannelReadNow(activeTextChannelId);
        this.isAtBottom = true;

        Platform.runLater(() -> {
            resetWindowState();
            closeSearch();
            activeChannelName = channel.getChannelName();
            virtualList.clear();
            messageItemMap.clear();
            activeEditItems.clear();
            messageInputBox.clearReply();
            currentReplyTarget = null;
            collapseReplyBarInstant();
            attachmentBarSlot.clear();
            showChat();
            if (scrollToBottomBtn != null) scrollToBottomBtn.setVisible(false);

            chatHeader.setChannel(channel);
            messageInputBox.setPromptText("Message #" + channel.getChannelName());
            messageInputBox.setMentionHeader("MEMBERS IN #" + channel.getChannelName().toUpperCase(Locale.ROOT));
            lastSpokeSeq.clear();
            mentionViewers = List.of();
            loadMentionViewers(channel.getChannelId());

            loadLatestWindow();
        });
    }

    public void clearAndShowWelcome() {
        Platform.runLater(() -> {
            resetWindowState();
            closeSearch();
            virtualList.clear();
            messageItemMap.clear();
            activeTextChannelId = null;
            chatHeader.setChannel(null);
            messageInputBox.clearReply();
            attachmentBarSlot.clear();
            showWelcome();
        });
    }

    // ── Screen share ──────────────────────────────────────────────────────────

    /**
     * Adds a live stream tile for {@code userId}. Switches the header to stream
     * mode on the first tile; updates the title for subsequent additions.
     * No-op if already watching this user or if the 4-stream limit is reached.
     */
    public void showScreenShare(String userId, String username) {
        Platform.runLater(() -> {
            if (streamSection.hasStream(userId)) return;

            boolean firstStream = streamSection.getStreamCount() == 0;
            streamSection.addStream(userId, username);
            sendStreamWatch(userId);

            if (firstStream) {
                chatHeader.setMode(ChatHeader.Mode.STREAM, streamSection.getHeaderTitle());
                resetStreamSectionHeight();
                chatView.setMouseTransparent(true);
            } else {
                updateStreamHeaderTitle();
            }
        });
    }

    public void hideScreenShare() {
        Platform.runLater(() -> {
            resetStreamSectionHeight();
            List<String> activeIds = streamSection.getActiveStreamUserIds();
            streamSection.hideScreenShare();
            // Tile disposal above closes owned pop-outs; this catches any window
            // whose owning tile is already gone so none survives the chat view.
            komm.ui.screenshare.StreamPopOutWindow.closeAll();
            chatHeader.setMode(ChatHeader.Mode.CHAT, null);
            chatView.setMouseTransparent(false);
            activeIds.forEach(this::sendStreamUnwatch);
        });
    }

    public void updateStreamViewerCount(String userId, int count) {
        streamSection.updateViewerCount(userId, count);
    }

    public void onStreamerEnded(String userId) {
        Platform.runLater(() -> {
            if (streamSection.hasStream(userId)) {
                streamSection.removeStream(userId);
            }
        });
    }

    private void sendStreamWatch(String streamerUserId) {
        try {
            App.getServices().installation().getWsClient().send(
                    WsMessageType.STREAM_WATCH,
                    new komm.websocket.messages.payloads.voice.StreamWatchPayload(UUID.fromString(streamerUserId)));
        } catch (Exception ignored) {}
    }

    private void sendStreamUnwatch(String streamerUserId) {
        try {
            App.getServices().installation().getWsClient().send(
                    WsMessageType.STREAM_UNWATCH,
                    new komm.websocket.messages.payloads.voice.StreamWatchPayload(UUID.fromString(streamerUserId)));
        } catch (Exception ignored) {}
    }

    private void updateStreamHeaderTitle() {
        chatHeader.setStreamTitle(streamSection.getHeaderTitle());
    }

    public void setSpectatorCount(int count) {
        streamSection.setSpectatorCount(count);
    }

    /** Returns {@code true} if the given userId is currently being watched. */
    public boolean isWatchingStream(String userId) {
        return streamSection.hasStream(userId);
    }

    /** Returns the number of currently active stream tiles. */
    public int getActiveStreamCount() {
        return streamSection.getStreamCount();
    }

    // ── Inbound message events ────────────────────────────────────────────────

    public void addMessage(MessageReceivedPayload payload) {
        Platform.runLater(() -> {
            if (payload.getChannelId() == null
                    || !payload.getChannelId().equals(activeTextChannelId)) return;
            noteSpeaker(payload);
            if (loadingWindow || virtualList.hasNewer()) bufferLiveMessage(payload);
            // While detached the list ignores it; the buffer brings it in once the slice reaches the present.
            virtualList.appendMessage(payload);
        });
    }

    private void bufferLiveMessage(MessageReceivedPayload payload) {
        liveBuffer.put(payload.getMessageId(), payload);
        // Overflowing only drops the oldest: those are already saved, so the page that
        // eventually reaches the present contains them anyway.
        while (liveBuffer.size() > LIVE_BUFFER_MAX) {
            liveBuffer.remove(liveBuffer.keySet().iterator().next());
        }
    }

    /** The payload of a loaded or buffered message, for live edits/reactions/poll updates. */
    private MessageReceivedPayload payloadOf(UUID messageId) {
        MessageReceivedPayload p = virtualList.payload(messageId);
        return p != null ? p : liveBuffer.get(messageId);
    }

    // ── @mentions ─────────────────────────────────────────────────────────────

    /** Fetches who can view the channel, then resolves their names (off the FX thread). */
    private void loadMentionViewers(UUID channelId) {
        if (channelId == null || mentionViewersLoading) return;
        mentionViewersLoading = true;
        Thread.ofVirtual().start(() -> {
            try {
                List<UUID> ids = App.getServices().installation().getChannelService().getChannelViewers(channelId);
                if (ids == null) ids = List.of();
                App.getAvatarCache().resolveAll(ids).join();
                if (channelId.equals(activeTextChannelId)) {
                    mentionViewers = List.copyOf(ids);
                    mentionViewersChannelId = channelId;
                    mentionViewersFetchedAt = System.currentTimeMillis();
                }
            } catch (Exception e) {
                log.warn("Failed to load mention candidates for channel {}: {}", channelId, e.getMessage());
            } finally {
                mentionViewersLoading = false;
            }
        });
    }

    /** Candidate supplier for the suggestion popup; refetches in the background when stale. */
    private Collection<UUID> mentionCandidates() {
        UUID channelId = activeTextChannelId;
        if (channelId == null) return List.of();
        boolean stale = !channelId.equals(mentionViewersChannelId)
                || System.currentTimeMillis() - mentionViewersFetchedAt > MENTION_VIEWERS_TTL_MS;
        if (stale) loadMentionViewers(channelId);
        return channelId.equals(mentionViewersChannelId) ? mentionViewers : List.of();
    }

    private void noteSpeaker(MessageReceivedPayload p) {
        if (p.getSenderId() != null) lastSpokeSeq.put(p.getSenderId(), ++speakSeq);
    }

    /** Smaller = spoke more recently in the active channel; MAX_VALUE = not in the loaded history. */
    private int mentionRecency(UUID userId) {
        Long seq = lastSpokeSeq.get(userId);
        return seq == null ? Integer.MAX_VALUE : (int) Math.min(Integer.MAX_VALUE - 1, speakSeq - seq);
    }

    public void removeMessage(UUID messageId) {
        Platform.runLater(() -> {
            liveBuffer.remove(messageId);
            if (!virtualList.containsId(messageId)) return;
            virtualList.removeById(messageId);
            messageItemMap.remove(messageId);

            if (currentReplyTarget != null
                    && currentReplyTarget.getMessageId().equals(messageId)) {
                currentReplyTarget = null;
                collapseReplyBar();
            }
        });
    }

    public void addReaction(UUID messageId, String emojiChar, boolean isSelf) {
        Platform.runLater(() -> {
            applyReactionToModel(payloadOf(messageId), emojiChar, isSelf, true);
            EmojiMessageItem live = messageItemMap.get(messageId);
            if (live != null) live.getBubble().getReactionBar().incrementReaction(emojiChar, isSelf);
        });
    }

    public void removeReaction(UUID messageId, String emojiChar, boolean isSelf) {
        Platform.runLater(() -> {
            applyReactionToModel(payloadOf(messageId), emojiChar, isSelf, false);
            EmojiMessageItem live = messageItemMap.get(messageId);
            if (live != null) live.getBubble().getReactionBar().decrementReaction(emojiChar, isSelf);
        });
    }

    /**
     * Keeps a message payload's reaction list in step with a reaction event so a
     * virtualized cell that is currently off-screen shows the right reactions when
     * it is next rebuilt. Mirrors the grouping logic in {@link #buildMessageItem}.
     */
    private void applyReactionToModel(MessageReceivedPayload p, String emojiChar, boolean isSelf, boolean add) {
        if (p == null) return;
        List<ChannelMessageReactionAdd> list = p.getReactions();
        if (list == null) {
            list = new ArrayList<>();
            p.setReactions(list);
        }
        UUID myId = App.getUser() != null ? App.getUser().getUserId() : null;
        if (add) {
            list.add(ChannelMessageReactionAdd.builder()
                    .messageId(p.getMessageId())
                    .userId(isSelf ? myId : null)
                    .emoji(emojiChar)
                    .build());
            return;
        }
        for (int i = list.size() - 1; i >= 0; i--) {
            ChannelMessageReactionAdd r = list.get(i);
            boolean rSelf = myId != null && myId.equals(r.getUserId());
            if (emojiChar.equals(r.getEmoji()) && rSelf == isSelf) {
                list.remove(i);
                return;
            }
        }
        for (int i = list.size() - 1; i >= 0; i--) {
            if (emojiChar.equals(list.get(i).getEmoji())) {
                list.remove(i);
                return;
            }
        }
    }

    // ── Typing ────────────────────────────────────────────────────────────────

    public void onUserTyping(ChannelTypingPayload payload) {
        if (payload.getChannelId() == null
                || !payload.getChannelId().equals(activeTextChannelId)) return;
        UUID userId = payload.getUserId();
        var cached = App.getAvatarCache().getIfPresent(userId);
        if (cached != null) {
            messageInputBox.registerTyping(userId, cached.username());
        } else {
            App.getAvatarCache().resolve(userId).thenAcceptAsync(user ->
                    Platform.runLater(() ->
                            messageInputBox.registerTyping(userId,
                                    user != null ? user.username() : "Someone")));
        }
    }

    // ── Visibility ────────────────────────────────────────────────────────────

    private void showWelcome() {
        welcomeView.setVisible(true);
        welcomeView.setManaged(true);
        scrollPaneWrapper.setVisible(false);
        scrollPaneWrapper.setManaged(false);
        typingRow.setManaged(false);
        replyBarSlot.setVisible(false);
        replyBarSlot.setManaged(false);
        attachmentBarSlot.setVisible(false);
        attachmentBarSlot.setManaged(false);
        messageInputBox.setVisible(false);
        messageInputBox.setManaged(false);
    }

    private void showChat() {
        welcomeView.setVisible(false);
        welcomeView.setManaged(false);
        scrollPaneWrapper.setVisible(true);
        scrollPaneWrapper.setManaged(true);
        typingRow.setManaged(true);
        replyBarSlot.setVisible(true);
        replyBarSlot.setManaged(true);
        messageInputBox.setVisible(true);
        messageInputBox.setManaged(true);
    }

    // ── History fetch ─────────────────────────────────────────────────────────

    /** Forgets the loaded slice's paging state; in-flight loads for it will be dropped. */
    private void resetWindowState() {
        windowEpoch++;
        hasOlderHistory = true;
        loadingOlder = false;
        loadingNewer = false;
        loadingWindow = false;
        liveBuffer.clear();
    }

    /** Starts a whole-slice load: everything still in flight for the current slice is dropped. */
    private void beginWindowLoad() {
        windowEpoch++;
        loadingOlder = false;
        loadingNewer = false;
        loadingWindow = true;
    }

    /**
     * Fetches one slice off the FX thread, prepares it for display (names, avatars, inline
     * images to disk), then hands it to {@code onLoaded} on the FX thread — unless the channel
     * changed or the slice was replaced meanwhile, in which case nothing runs.
     */
    private void loadWindow(MessageService.WindowMode mode, UUID anchorId, LocalDateTime anchorSentAt,
                            java.util.function.Consumer<MessageWindowResponse> onLoaded,
                            java.util.function.Consumer<Throwable> onFailed) {
        final UUID cid = activeTextChannelId;
        final long epoch = windowEpoch;
        if (cid == null) return;
        Thread.ofVirtual().start(() -> {
            try {
                MessageWindowResponse window = App.getServices().installation().getMessageService()
                        .getWindow(cid, mode, anchorId, anchorSentAt, PAGE_SIZE);
                prepareForDisplay(window.getMessages());
                Platform.runLater(() -> {
                    if (epoch == windowEpoch && cid.equals(activeTextChannelId)) onLoaded.accept(window);
                });
            } catch (Throwable t) {
                Platform.runLater(() -> {
                    if (epoch == windowEpoch && cid.equals(activeTextChannelId)) onFailed.accept(t);
                });
            }
        });
    }

    /** Off the FX thread: resolves names/avatars in one batch and moves inline pictures to the disk cache. */
    private static void prepareForDisplay(List<MessageReceivedPayload> page) {
        if (page == null || page.isEmpty()) return;
        Set<UUID> senderIds = page.stream()
                .flatMap(m -> Stream.of(m.getSenderId(), m.getReplyToSenderId()))
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        Set<UUID> toResolve = new HashSet<>(senderIds);
        // mentioned users too, so pills render with their names in one batch
        for (MessageReceivedPayload m : page) {
            toResolve.addAll(Mentions.ids(m.getContent()));
            toResolve.addAll(Mentions.ids(m.getReplyToContent()));
        }
        App.getAvatarCache().resolveAll(toResolve).join();
        App.getAvatarCache().preloadImages(senderIds);
        // inline pictures go to the disk cache now, not onto the heap for the session
        for (MessageReceivedPayload m : page) {
            if (AttachmentDisplayBuilder.offloadInlineImage(
                    m.getMessageId(), m.getFileType(), m.getFile64())) {
                m.setFile64(null);
            }
        }
    }

    /**
     * {@code page} (which reaches the newest message) plus the buffered live messages it misses,
     * i.e. those saved after the server answered. Clears the buffer.
     */
    private List<MessageReceivedPayload> withBufferedLive(List<MessageReceivedPayload> page) {
        if (liveBuffer.isEmpty()) return page;
        MessageReceivedPayload tail = !page.isEmpty() ? page.getLast() : virtualList.lastPayload();
        LocalDateTime floor = tail != null ? tail.getSentAt() : null;
        Set<UUID> inPage = page.stream().map(MessageReceivedPayload::getMessageId).collect(Collectors.toSet());
        List<MessageReceivedPayload> merged = new ArrayList<>(page);
        for (MessageReceivedPayload m : liveBuffer.values()) {
            if (inPage.contains(m.getMessageId())) continue;
            if (floor != null && m.getSentAt() != null && m.getSentAt().isBefore(floor)) continue;
            merged.add(m);
        }
        liveBuffer.clear();
        return merged;
    }

    /** Loads the newest page and pins to the bottom: channel open and "jump to present". */
    private void loadLatestWindow() {
        beginWindowLoad();
        loadWindow(MessageService.WindowMode.LATEST, null, null, window -> {
            loadingWindow = false;
            hasOlderHistory = window.isHasOlder();
            List<MessageReceivedPayload> page = withBufferedLive(window.getMessages());
            // page is oldest → newest here, so later messages get the higher sequence numbers
            for (MessageReceivedPayload m : page) noteSpeaker(m);
            virtualList.replaceWindow(page, false, null);
        }, error -> {
            loadingWindow = false;
            log.error("Failed to fetch messages", error);
        });
    }

    private void fetchOlderMessages() {
        if (activeTextChannelId == null || loadingOlder || loadingWindow || !hasOlderHistory) return;
        MessageReceivedPayload first = virtualList.firstPayload();
        if (first == null) return;
        loadingOlder = true;
        loadWindow(MessageService.WindowMode.BEFORE, first.getMessageId(), first.getSentAt(), window -> {
            loadingOlder = false;
            hasOlderHistory = window.isHasOlder();
            virtualList.prepend(window.getMessages());
        }, error -> {
            loadingOlder = false;
            log.error("Failed to fetch older messages", error);
        });
    }

    /** Scrolling near the end of a detached slice: load the next newer page. */
    private void fetchNewerMessages() {
        if (activeTextChannelId == null || loadingNewer || loadingWindow || !virtualList.hasNewer()) return;
        MessageReceivedPayload last = virtualList.lastPayload();
        if (last == null) return;
        loadingNewer = true;
        loadWindow(MessageService.WindowMode.AFTER, last.getMessageId(), last.getSentAt(), window -> {
            loadingNewer = false;
            boolean reachedPresent = !window.isHasNewer();
            List<MessageReceivedPayload> page = reachedPresent
                    ? withBufferedLive(window.getMessages()) : window.getMessages();
            virtualList.appendNewer(page, !reachedPresent);
        }, error -> {
            loadingNewer = false;
            log.error("Failed to fetch newer messages", error);
        });
    }

    /**
     * Scrolls to {@code messageId} in the active channel and flashes it. A message that isn't
     * loaded is fetched with the messages around it, replacing the loaded slice; scrolling from
     * there loads older/newer pages as usual, and "jump to present" returns to the newest.
     */
    public void jumpToMessage(UUID messageId) {
        if (messageId == null || activeTextChannelId == null) return;
        if (virtualList.scrollToMessage(messageId)) return;
        beginWindowLoad();
        loadWindow(MessageService.WindowMode.AROUND, messageId, null, window -> {
            loadingWindow = false;
            hasOlderHistory = window.isHasOlder();
            List<MessageReceivedPayload> page = window.isHasNewer()
                    ? window.getMessages() : withBufferedLive(window.getMessages());
            virtualList.replaceWindow(page, window.isHasNewer(), messageId);
        }, error -> {
            loadingWindow = false;
            String text;
            if (error instanceof MessageService.WindowUnsupportedException) {
                text = "This server needs an update to jump to older messages.";
            } else if (error instanceof komm.api.HttpStatusException hse && hse.getStatusCode() == 404) {
                text = "That message was deleted.";
            } else {
                log.error("Failed to jump to message {}", messageId, error);
                text = "Couldn't load that message.";
            }
            new CustomNotification("Message unavailable", text,
                    new FontIcon(MaterialDesignC.CANCEL)).showNotification();
        });
    }

    /** The scroll-to-bottom button: back to the newest message, reloading it if a jump left it. */
    private void jumpToPresent() {
        if (virtualList.hasNewer()) {
            loadLatestWindow();
            return;
        }
        if (loadingWindow) {
            // A jump still in flight would yank the view away after this; cancel it.
            windowEpoch++;
            loadingWindow = false;
            liveBuffer.clear();
        }
        isAtBottom = true;
        updateScrollToBottomBtn();
        virtualList.scrollToBottom();
    }

    // ── Scroll-to-bottom button ───────────────────────────────────────────────

    private void updateScrollToBottomBtn() {
        if (isAtBottom) markActiveChannelReadNow(activeTextChannelId);
        if (scrollToBottomBtn == null) return;
        boolean show = !isAtBottom;
        if (show == scrollToBottomBtn.isVisible()) return;
        if (show) {
            scrollToBottomBtn.setVisible(true);
            FadeTransition ft = new FadeTransition(Duration.millis(120), scrollToBottomBtn);
            ft.setFromValue(0);
            ft.setToValue(0.4);
            ft.play();
        } else {
            FadeTransition ft = new FadeTransition(Duration.millis(120), scrollToBottomBtn);
            ft.setFromValue(scrollToBottomBtn.getOpacity());
            ft.setToValue(0);
            ft.setOnFinished(e -> scrollToBottomBtn.setVisible(false));
            ft.play();
        }
    }

    /**
     * Clears the unread dot for {@code channelId} and tells the server it's read. Called
     * immediately on a fresh channel selection, and — for a channel that was already active —
     * once the caller has determined it's actually been seen (no scrollbar, or scrolled to bottom).
     */
    private void markActiveChannelReadNow(UUID channelId) {
        if (channelId == null) return;
        var serverPage = App.getCachedServerPage();
        if (serverPage == null || serverPage.getChatSection() != this || App.getCurrentPage() != serverPage) return;

        var channelCard = serverPage.getChannelSection().getChannelBoxes().get(channelId);
        if (channelCard == null || !channelCard.hasNotificationDot()) return;

        channelCard.clearNotificationDot();
        Thread.ofVirtual().start(() -> {
            try {
                App.getServices().installation().getChannelService().markChannelRead(channelId);
            } catch (Exception e) {
                log.warn("Failed to mark channel {} as read: {}", channelId, e.getMessage());
            }
        });
    }

    // ── Drag-and-drop ─────────────────────────────────────────────────────────

    private void installDragDrop() {
        dragHideDelay = new javafx.animation.PauseTransition(Duration.millis(80));
        dragHideDelay.setOnFinished(e -> hideDragOverlay());

        setOnDragOver(e -> {
            if (e.getDragboard().hasFiles() && activeTextChannelId != null) {
                e.acceptTransferModes(TransferMode.COPY);
                dragHideDelay.stop();
                showDragOverlay();
            }
            e.consume();
        });

        setOnDragExited(e -> {
            dragHideDelay.playFromStart();
            e.consume();
        });

        setOnDragDropped(e -> {
            Dragboard db = e.getDragboard();
            boolean success = false;
            if (db.hasFiles() && activeTextChannelId != null) {
                dragHideDelay.stop();
                hideDragOverlay();
                messageInputBox.addFilesToAttachmentBar(db.getFiles());
                success = true;
            } else {
                dragHideDelay.stop();
                hideDragOverlay();
            }
            e.setDropCompleted(success);
            e.consume();
        });
    }

    private void showDragOverlay() {
        if (dragOverlayVisible) return;
        dragOverlayVisible = true;

        if (dragOverlay == null) {
            FontIcon icon = IconColorUtil.colored(Feather.UPLOAD, "-color-accent-emphasis", 35);

            Label title = new Label("Drop your files");
            title.setStyle("""
                    -fx-font-size: 22px;
                    -fx-font-weight: bold;
                    -fx-text-fill: -color-fg-default;
                    """);

            Label subtitle = new Label("Files will be added to your message");
            subtitle.setStyle("""
                    -fx-font-size: 13px;
                    -fx-text-fill: -color-fg-muted;
                    """);

            VBox textBlock = new VBox(4, title, subtitle);
            textBlock.setAlignment(Pos.CENTER);

            VBox card = new VBox(20, icon, textBlock);
            card.setAlignment(Pos.CENTER);
            card.setPadding(new Insets(48, 72, 48, 72));
            card.setMaxSize(Region.USE_PREF_SIZE, Region.USE_PREF_SIZE);
            card.setStyle("""
                    -fx-background-color: -color-bg-default;
                    -fx-background-radius: 4;
                    -fx-border-color: -color-accent-emphasis;
                    -fx-border-width: 2;
                    -fx-border-radius: 4;
                    -fx-border-style: dashed;
                    """);

            dragOverlay = new StackPane(card);
            dragOverlay.setAlignment(Pos.CENTER);
            dragOverlay.setStyle("-fx-background-color: rgba(10, 8, 8, 0.75);");
            dragOverlay.setMouseTransparent(true);
        }

        if (!App.getStackPane().getChildren().contains(dragOverlay)) {
            App.getStackPane().getChildren().add(dragOverlay);

            dragOverlay.setOpacity(0);
            FadeTransition fadeIn = new FadeTransition(Duration.millis(120), dragOverlay);
            fadeIn.setFromValue(0);
            fadeIn.setToValue(1);
            fadeIn.play();

            Node card = dragOverlay.getChildren().get(0);
            card.setScaleX(0.93);
            card.setScaleY(0.93);
            ScaleTransition scaleIn = new ScaleTransition(Duration.millis(180), card);
            scaleIn.setToX(1.0);
            scaleIn.setToY(1.0);
            scaleIn.setInterpolator(Interpolator.SPLINE(0.2, 0, 0.2, 1));
            scaleIn.play();
        }
    }

    private void hideDragOverlay() {
        if (!dragOverlayVisible) return;
        dragOverlayVisible = false;

        FadeTransition fadeOut = new FadeTransition(Duration.millis(120), dragOverlay);
        fadeOut.setFromValue(1);
        fadeOut.setToValue(0);
        fadeOut.setOnFinished(e -> App.getStackPane().getChildren().remove(dragOverlay));
        fadeOut.play();
    }

    // ── Node builder (VirtualMessageList cell factory) ───────────────────────

    private EmojiMessageItem buildMessageItem(MessageReceivedPayload msg) {
        boolean isOwn = msg.getSenderId() != null
                && msg.getSenderId().equals(App.getUser().getUserId());
        EmojiMessageItem item = EmojiMessageItem.of(msg, isOwn);

        EmojiReactionBar bar = item.getBubble().detachReactionBar();
        VBox.setMargin(bar, new Insets(0, 0, 0, 0));

        if (msg.isHasAttachments()) {
            Node attachNode = AttachmentDisplayBuilder.buildAttachmentDisplay(msg);
            if (attachNode != null) {
                VBox.setMargin(attachNode, new Insets(4, 0, 0, 0));
                item.getContentCol().getChildren().add(attachNode);
            }
        }

        item.getContentCol().getChildren().add(bar);

        item.getBubble().setOnDelete(() -> sendDeleteMessage(msg.getMessageId()));
        item.getBubble().setOnReply(bubble -> openReplyBar(msg));
        if (msg.getRepliedToId() != null) {
            item.setOnReplyStripClicked(() -> jumpToMessage(msg.getRepliedToId()));
        }
        item.getBubble().setOnAllPopupsClosed(item::onAllPopupsClosed);
        boolean canEdit = isOwn && msg.getMessageType() != MessageReceivedPayload.MessageType.GIF
                && msg.getMessageType() != MessageReceivedPayload.MessageType.URL_IMAGE
                && msg.getMessageType() != MessageReceivedPayload.MessageType.POLL;
        if (canEdit) {
            item.getBubble().setEditVisible(true);
            item.getBubble().setOnEdit(() -> startEditMode(msg, item));
        }
        item.getBubble().setOnAddReaction((bubble, emoji) -> {
            if (emoji == null) {
                messageInputBox.getEmojiPicker().setOnEmojiSelected(picked -> {
                    sendAddReactionMessage(msg.getMessageId(), picked);
                    messageInputBox.getEmojiPicker().hide();
                });
                javafx.geometry.Bounds b = bubble.localToScreen(bubble.getBoundsInLocal());
                if (b != null) {
                    double x = b.getMinX();
                    double y = b.getMinY() - 444 - 4;
                    if (y < 0) y = b.getMaxY() + 4;
                    messageInputBox.getEmojiPicker().show(item.getScene().getWindow(), x, y);
                }
            } else {
                sendAddReactionMessage(msg.getMessageId(), emoji);
            }
        });

        if (msg.getReactions() != null && !msg.getReactions().isEmpty()) {
            Map<String, long[]> grouped = new LinkedHashMap<>();
            for (ChannelMessageReactionAdd r : msg.getReactions()) {
                grouped.compute(r.getEmoji(), (k, v) -> {
                    if (v == null) v = new long[]{0, 0};
                    v[0]++;
                    if (App.getUser().getUserId().equals(r.getUserId())) v[1] = 1;
                    return v;
                });
            }
            grouped.forEach((emojiUnicode, data) ->
                    EmojiData.emojiFromCodepoints(emojiUnicode).ifPresent(emoji ->
                            bar.setReaction(emoji.character(), (int) data[0], data[1] == 1)));
            bar.rebuildWithoutAnimation();
        }

        bar.setOnReactionAdded(emojiChar ->
                EmojiData.emojiFromUnicodeString(emojiChar).ifPresent(emoji ->
                        sendAddReactionMessage(msg.getMessageId(), emoji)));
        bar.setOnReactionRemoved(emojiChar ->
                EmojiData.emojiFromUnicodeString(emojiChar).ifPresent(emoji ->
                        sendRemoveReactionMessage(msg.getMessageId(), emoji)));
        bar.setOnPickerRequested(coords -> {
            messageInputBox.getEmojiPicker().setOnEmojiSelected(emoji -> {
                sendAddReactionMessage(msg.getMessageId(), emoji);
                messageInputBox.getEmojiPicker().hide();
            });
            messageInputBox.getEmojiPicker().show(
                    item.getScene().getWindow(), coords[0], coords[1]);
        });

        messageItemMap.put(msg.getMessageId(), item);
        return item;
    }

    // ── Reply bar ─────────────────────────────────────────────────────────────

    private void openReplyBar(MessageReceivedPayload target) {
        if (replyTimeline != null) {
            replyTimeline.stop();
            replyTimeline = null;
        }
        currentReplyTarget = target;
        messageInputBox.setReplyTarget(target);
        syncAttachmentBarCorners();

        replyBarSlot.getChildren().setAll(buildReplyBarWidget(target));
        HBox bar = (HBox) replyBarSlot.getChildren().get(0);
        bar.setOpacity(0);

        double fromH = replyBarSlot.getPrefHeight();
        replyTimeline = new Timeline(
                new KeyFrame(Duration.ZERO,
                        new KeyValue(replyBarSlot.prefHeightProperty(), fromH),
                        new KeyValue(replyBarSlot.maxHeightProperty(), fromH),
                        new KeyValue(replyBarSlot.minHeightProperty(), fromH),
                        new KeyValue(bar.opacityProperty(), 0.0)),
                new KeyFrame(Duration.millis(REPLY_ANIM_MS),
                        new KeyValue(replyBarSlot.prefHeightProperty(), REPLY_BAR_HEIGHT,
                                Interpolator.SPLINE(0.4, 0, 0.2, 1)),
                        new KeyValue(replyBarSlot.maxHeightProperty(), REPLY_BAR_HEIGHT,
                                Interpolator.SPLINE(0.4, 0, 0.2, 1)),
                        new KeyValue(replyBarSlot.minHeightProperty(), REPLY_BAR_HEIGHT,
                                Interpolator.SPLINE(0.4, 0, 0.2, 1)),
                        new KeyValue(bar.opacityProperty(), 1.0, Interpolator.EASE_OUT)));
        replyTimeline.setOnFinished(e -> {
            replyTimeline = null;
            syncAttachmentBarCorners();
        });
        replyTimeline.play();
        messageInputBox.refreshInputRowRadius();
    }

    private void collapseReplyBar() {
        if (replyTimeline != null) {
            replyTimeline.stop();
            replyTimeline = null;
        }
        messageInputBox.clearReply();
        if (replyBarSlot.getPrefHeight() <= 0) {
            replyBarSlot.getChildren().clear();
            return;
        }

        double fromH = replyBarSlot.getPrefHeight();
        List<KeyValue> s = new ArrayList<>(List.of(
                new KeyValue(replyBarSlot.prefHeightProperty(), fromH),
                new KeyValue(replyBarSlot.maxHeightProperty(), fromH),
                new KeyValue(replyBarSlot.minHeightProperty(), fromH)));
        List<KeyValue> e = new ArrayList<>(List.of(
                new KeyValue(replyBarSlot.prefHeightProperty(), 0.0,
                        Interpolator.SPLINE(0.4, 0, 0.2, 1)),
                new KeyValue(replyBarSlot.maxHeightProperty(), 0.0,
                        Interpolator.SPLINE(0.4, 0, 0.2, 1)),
                new KeyValue(replyBarSlot.minHeightProperty(), 0.0,
                        Interpolator.SPLINE(0.4, 0, 0.2, 1))));
        if (!replyBarSlot.getChildren().isEmpty()) {
            HBox bar = (HBox) replyBarSlot.getChildren().get(0);
            s.add(new KeyValue(bar.opacityProperty(), bar.getOpacity()));
            e.add(new KeyValue(bar.opacityProperty(), 0.0, Interpolator.EASE_IN));
        }
        replyTimeline = new Timeline(
                new KeyFrame(Duration.ZERO, s.toArray(new KeyValue[0])),
                new KeyFrame(Duration.millis(REPLY_ANIM_MS), e.toArray(new KeyValue[0])));
        replyTimeline.setOnFinished(ev -> {
            replyBarSlot.getChildren().clear();
            replyTimeline = null;
            messageInputBox.refreshInputRowRadius();
            syncAttachmentBarCorners();
        });
        replyTimeline.play();
    }

    private void collapseReplyBarInstant() {
        if (replyTimeline != null) {
            replyTimeline.stop();
            replyTimeline = null;
        }
        messageInputBox.clearReply();
        replyBarSlot.getChildren().clear();
        replyBarSlot.setPrefHeight(0);
        replyBarSlot.setMaxHeight(0);
        replyBarSlot.setMinHeight(0);
        syncAttachmentBarCorners();
    }

    private HBox buildReplyBarWidget(MessageReceivedPayload target) {
        HBox bar = new HBox(10);
        bar.setAlignment(Pos.CENTER_LEFT);
        bar.setMaxWidth(Double.MAX_VALUE);
        bar.setPrefHeight(REPLY_BAR_HEIGHT);
        bar.setMinHeight(REPLY_BAR_HEIGHT);
        bar.setMaxHeight(REPLY_BAR_HEIGHT);
        bar.setPadding(new Insets(8, 12, 8, 12));
        bar.setStyle("-fx-background-color: -color-bg-subtle;" +
                "-fx-background-radius: 3px 3px 0 0;" +
                "-fx-border-color: transparent transparent -color-border-muted transparent;" +
                "-fx-border-width: 0 0 1px 0;");

        javafx.scene.shape.Rectangle accent = new javafx.scene.shape.Rectangle(3, 30);
        accent.setArcWidth(3);
        accent.setArcHeight(3);
        accent.setStyle("-fx-fill: -color-accent-8;");

        VBox content = new VBox(1);
        content.setAlignment(Pos.CENTER_LEFT);
        HBox.setHgrow(content, Priority.ALWAYS);

        String senderName = target.getSenderId() != null
                && target.getSenderId().equals(App.getUser().getUserId())
                ? "yourself" : "…";
        Label replyingTo = new Label("Replying to " + senderName);
        replyingTo.setStyle("""
                -fx-font-size: 12px;
                -fx-font-weight: bold;
                -fx-text-fill: -color-accent-emphasis;
                """);

        boolean isUrlMedia = target.getMessageType() == MessageReceivedPayload.MessageType.GIF
                || target.getMessageType() == MessageReceivedPayload.MessageType.URL_IMAGE;

        String preview;
        if (target.getMessageType() == MessageReceivedPayload.MessageType.GIF) {
            preview = "GIF";
        } else if (target.getMessageType() == MessageReceivedPayload.MessageType.URL_IMAGE) {
            preview = "Image";
        } else if (target.getMessageType() == MessageReceivedPayload.MessageType.CODE) {
            preview = "Code snippet";
        } else if (target.getMessageType() == MessageReceivedPayload.MessageType.POLL) {
            preview = truncate("Poll: " + (target.getContent() == null ? "" : target.getContent())
                    .replaceAll("\\R", " ").strip(), 100);
        } else {
            preview = Mentions.toPlain(target.getContent());
            if ((preview == null || preview.isBlank()) && target.isHasAttachments())
                preview = target.getFileName() != null ? target.getFileName() : "Attachment";
            if (preview == null || preview.isBlank()) preview = "Message deleted";
            preview = truncate(preview.replaceAll("\\R", " ").strip(), 100);
        }

        HBox textBox = new HBox();
        textBox.setAlignment(Pos.CENTER_LEFT);
        if (isUrlMedia) {
            Label gifLabel = new Label(preview);
            gifLabel.setStyle("-fx-font-size: 12px; -fx-text-fill: -color-fg-muted;");
            textBox.getChildren().add(gifLabel);
        } else {
            textBox.getChildren().addAll(TextUtils.convertToTextAndImageNodes(preview, 12));
        }
        content.getChildren().addAll(replyingTo, textBox);

        Button dismiss = new Button(null, new FontIcon(Feather.X));
        dismiss.getStyleClass().addAll(Styles.FLAT, Styles.BUTTON_CIRCLE);
        dismiss.setFocusTraversable(false);
        dismiss.setOnAction(ev -> {
            currentReplyTarget = null;
            collapseReplyBar();
        });

        bar.getChildren().addAll(accent, content, dismiss);

        if (target.getSenderId() != null) {
            var cached = App.getAvatarCache().getIfPresent(target.getSenderId());
            if (cached != null && cached.username() != null) {
                replyingTo.setText("Replying to " + cached.username());
            } else {
                App.getAvatarCache().resolve(target.getSenderId()).thenAcceptAsync(user ->
                        Platform.runLater(() -> {
                            if (user != null && user.username() != null
                                    && currentReplyTarget == target)
                                replyingTo.setText("Replying to " + user.username());
                        }));
            }
        }
        return bar;
    }

    // ── Outbound ──────────────────────────────────────────────────────────────

    private void handleSubmit(String text, MessageReceivedPayload replyTarget) {
        List<AttachmentBarSlot.PendingAttachment> attachments =
                new ArrayList<>(attachmentBarSlot.getAttachments());

        if (attachments.isEmpty()) {
            sendMessage(text, replyTarget);
        } else {
            sendAttachments(text, replyTarget, attachments);
            attachmentBarSlot.clear();
            messageInputBox.refreshInputRowRadius();
        }
    }

    private void sendMessage(String text, MessageReceivedPayload replyTarget) {
        String message = text == null ? "" : text.trim();
        if (message.isEmpty() || message.length() > 2000 || activeTextChannelId == null) return;
        MessageSentPayload.MessageSentPayloadBuilder builder =
                MessageSentPayload.builder()
                        .channelId(activeTextChannelId)
                        .content(message)
                        .messageType(MessageReceivedPayload.MessageType.TEXT);
        if (replyTarget != null) builder.repliedToId(replyTarget.getMessageId());
        App.getServices().installation().getWsClient()
                .send(WsMessageType.CHANNEL_MESSAGE_SENT, builder.build());
    }

    private void sendAttachments(String text,
                                 MessageReceivedPayload replyTarget,
                                 List<AttachmentBarSlot.PendingAttachment> attachments) {
        if (activeTextChannelId == null) return;
        UUID channelId = activeTextChannelId;
        Thread.ofVirtual().start(() -> {
            boolean first = true;
            for (AttachmentBarSlot.PendingAttachment att : attachments) {
                try {
                    var uploaded = App.getServices().installation().getMessageService()
                            .uploadAttachment(channelId, att.file(), att.mimeType());
                    String content = first && text != null && !text.isBlank() ? text.trim() : "";
                    MessageSentPayload.MessageSentPayloadBuilder builder =
                            MessageSentPayload.builder()
                                    .channelId(channelId)
                                    .content(content)
                                    .hasAttachments(true)
                                    .attachmentId(uploaded.getAttachmentId());
                    if (first && replyTarget != null)
                        builder.repliedToId(replyTarget.getMessageId());
                    App.getServices().installation().getWsClient()
                            .send(WsMessageType.CHANNEL_MESSAGE_SENT, builder.build());
                    first = false;
                } catch (Exception e) {
                    log.error("Failed to upload attachment '{}': {}", att.fileName(), e.getMessage(), e);
                }
            }
        });
    }

    // ── Polls ───────────────────────────────────────────────────────────────

    private boolean canCreatePoll() {
        return activeTextChannelId != null
                && App.getPermissionManager().hasInChannel(activeTextChannelId, Permission.SEND_MESSAGES);
    }

    /** Opens the poll composer; the poll goes to the channel that was active when it opened. */
    private void openPollComposer() {
        if (!canCreatePoll()) return;
        UUID channelId = activeTextChannelId;
        MessageReceivedPayload reply = currentReplyTarget;
        App.showModal(new PollComposerModal((question, spec) -> {
            MessageSentPayload.MessageSentPayloadBuilder builder = MessageSentPayload.builder()
                    .channelId(channelId)
                    .content(question)
                    .messageType(MessageReceivedPayload.MessageType.POLL)
                    .poll(spec);
            if (reply != null) builder.repliedToId(reply.getMessageId());
            App.getServices().installation().getWsClient()
                    .send(WsMessageType.CHANNEL_MESSAGE_SENT, builder.build());
            if (currentReplyTarget != null) {
                currentReplyTarget = null;
                collapseReplyBar();
            }
        }));
    }

    /**
     * Applies a {@code CHANNEL_POLL_UPDATED}: stores the new state in the message payload (so a
     * cell built later is current) and updates the on-screen card, if any. A broadcast carries no
     * {@code myOptionIds}, so the user's own choices are kept from the previous state.
     */
    public void updatePoll(PollUpdatedPayload p) {
        Platform.runLater(() -> {
            MessageReceivedPayload target = payloadOf(p.getMessageId());
            if (target == null || target.getMessageType() != MessageReceivedPayload.MessageType.POLL) return;
            PollSummary next = p.getPoll();
            if (next.getMyOptionIds() == null && target.getPoll() != null) {
                next.setMyOptionIds(target.getPoll().getMyOptionIds());
            }
            target.setPoll(next);
            EmojiMessageItem live = messageItemMap.get(p.getMessageId());
            if (live != null && live.getBubble().getPollView() != null) {
                live.getBubble().getPollView().update(next);
            }
        });
    }

    // ── Code messages ───────────────────────────────────────────────────────

    /** Opens the code editor to compose a new code message. */
    private void openCodeComposer(String prefill) {
        if (activeTextChannelId == null) return;
        CodeLanguage guessed = prefill != null
                ? CodeDetector.guessLanguage(prefill) : CodeLanguage.PLAIN_TEXT;
        MessageReceivedPayload reply = currentReplyTarget;
        App.showModal(new CodeMessageModal(prefill, guessed, false, (code, language) -> {
            sendCode(code, language, reply);
            if (currentReplyTarget != null) {
                currentReplyTarget = null;
                collapseReplyBar();
            }
        }));
    }

    /** Opens the code editor pre-filled to edit an existing code message. */
    private void openCodeEditor(MessageReceivedPayload msg) {
        App.showModal(new CodeMessageModal(msg.getContent(),
                CodeLanguage.fromString(msg.getCodeLanguage()), true,
                (code, language) -> sendEditCode(msg.getMessageId(), code, language)));
    }

    private void sendCode(String code, CodeLanguage language, MessageReceivedPayload replyTarget) {
        if (code == null || code.isBlank()
                || code.length() > CodeMessageModal.MAX_LENGTH || activeTextChannelId == null) return;
        MessageSentPayload.MessageSentPayloadBuilder builder = MessageSentPayload.builder()
                .channelId(activeTextChannelId)
                .content(code)
                .messageType(MessageReceivedPayload.MessageType.CODE)
                .codeLanguage(language.name());
        if (replyTarget != null) builder.repliedToId(replyTarget.getMessageId());
        App.getServices().installation().getWsClient()
                .send(WsMessageType.CHANNEL_MESSAGE_SENT, builder.build());
    }

    private void sendEditCode(UUID messageId, String content, CodeLanguage language) {
        if (content == null || content.isBlank() || content.length() > CodeMessageModal.MAX_LENGTH) return;
        App.getServices().installation().getWsClient()
                .send(WsMessageType.CHANNEL_MESSAGE_EDIT,
                        MessageEditPayload.builder()
                                .messageId(messageId)
                                .content(content)
                                .codeLanguage(language.name())
                                .build());
    }

    private void sendGif(GifResult gif) {
        if (activeTextChannelId == null) return;
        String url = gif.getFullUrl() != null && !gif.getFullUrl().isBlank()
                ? gif.getFullUrl() : gif.getFullMp4Url();
        App.getServices().installation().getWsClient().send(
                WsMessageType.CHANNEL_MESSAGE_SENT,
                MessageSentPayload.builder()
                        .channelId(activeTextChannelId)
                        .content(url)
                        .messageType(MessageReceivedPayload.MessageType.GIF)
                        .build());
    }

    private void sendTypingEvent() {
        if (activeTextChannelId == null) return;
        App.getServices().installation().getWsClient()
                .send(WsMessageType.CHANNEL_TYPING_INDICATOR,
                        ChannelTypingPayload.builder()
                                .channelId(activeTextChannelId).build());
    }

    private void sendDeleteMessage(UUID messageId) {
        App.getServices().installation().getWsClient()
                .send(WsMessageType.CHANNEL_MESSAGE_DELETE,
                        MessageDeletePayload.builder().messageId(messageId).build());
    }

    private void sendEditMessage(UUID messageId, String newContent) {
        App.getServices().installation().getWsClient()
                .send(WsMessageType.CHANNEL_MESSAGE_EDIT,
                        MessageEditPayload.builder()
                                .messageId(messageId)
                                .content(newContent)
                                .build());
    }

    private void startEditMode(MessageReceivedPayload msg, EmojiMessageItem item) {
        if (msg.getMessageType() == MessageReceivedPayload.MessageType.GIF) return;
        if (msg.getMessageType() == MessageReceivedPayload.MessageType.URL_IMAGE) return;
        if (msg.getMessageType() == MessageReceivedPayload.MessageType.POLL) return;
        if (msg.getMessageType() == MessageReceivedPayload.MessageType.CODE) {
            openCodeEditor(msg);
            return;
        }
        if (activeEditItems.contains(msg.getMessageId())) return;

        VBox contentCol = item.getContentCol();
        EmojiMessageContent oldBubble = item.getBubble();
        int bubbleIdx = contentCol.getChildren().indexOf(oldBubble);
        if (bubbleIdx < 0) return;

        activeEditItems.add(msg.getMessageId());

        MessageEditBox editBox = new MessageEditBox(
                msg.getContent() != null ? msg.getContent() : "", msg.isHasAttachments());
        editBox.setOnSave(trimmed -> {
            if (!trimmed.equals(msg.getContent())) sendEditMessage(msg.getMessageId(), trimmed);
        });
        editBox.enableMentions(this::mentionCandidates, this::mentionRecency);
        editBox.setOnDismiss(() -> {
            activeEditItems.remove(msg.getMessageId());
            contentCol.getChildren().remove(editBox);
            oldBubble.setVisible(true);
            oldBubble.setManaged(true);
        });
        oldBubble.setVisible(false);
        oldBubble.setManaged(false);
        contentCol.getChildren().add(bubbleIdx, editBox);
        editBox.activate();
        // Flowless re-lays-out on the height change; no scroll math needed.
    }

    public void updateMessage(ChannelMessageEditedPayload p) {
        Platform.runLater(() -> {
            MessageReceivedPayload target = payloadOf(p.getMessageId());
            if (target == null) return;
            if (target.getMessageType() == MessageReceivedPayload.MessageType.GIF
                    || target.getMessageType() == MessageReceivedPayload.MessageType.URL_IMAGE
                    || target.getMessageType() == MessageReceivedPayload.MessageType.POLL) return;

            target.setContent(p.getContent());
            target.setEdited(true);
            if (target.getMessageType() == MessageReceivedPayload.MessageType.CODE
                    && p.getCodeLanguage() != null) {
                target.setCodeLanguage(p.getCodeLanguage());
            }
            virtualList.refreshId(p.getMessageId());
        });
    }

    private void sendAddReactionMessage(UUID messageId,
                                        io.github.b077as.emojifx.Emoji emoji) {
        pendingReactionMessageId = messageId.toString();
        pendingReactionEmoji = emoji.getUnified();
        pendingReactionIsAdd = true;
        reactionService.restart();
    }

    private void sendRemoveReactionMessage(UUID messageId,
                                           io.github.b077as.emojifx.Emoji emoji) {
        pendingReactionMessageId = messageId.toString();
        pendingReactionEmoji = emoji.getUnified();
        pendingReactionIsAdd = false;
        reactionService.restart();
    }

    // ── Misc helpers ──────────────────────────────────────────────────────────

    public static String truncate(String text, int maxChars) {
        if (text.length() <= maxChars) return text;
        BreakIterator bi = BreakIterator.getCharacterInstance();
        bi.setText(text);
        int lastBoundary = 0, count = 0;
        while (count < maxChars - 3) {
            int next = bi.next();
            if (next == BreakIterator.DONE) return text;
            lastBoundary = next;
            count++;
        }
        return text.substring(0, lastBoundary) + "...";
    }

    // ── View construction ─────────────────────────────────────────────────────

    /**
     * Builds the chat content area (virtualized message list + input row).
     * No header is created here — the header lives at the ChatSection level.
     */
    private VBox createChatView() {
        VBox container = new VBox();
        VBox.setVgrow(container, Priority.ALWAYS);

        virtualList = new VirtualMessageList();
        virtualList.setMessageNodeFactory(this::buildMessageItem);
        virtualList.setOnNearTop(this::fetchOlderMessages);
        virtualList.setOnNearBottom(this::fetchNewerMessages);
        virtualList.setHighlighter((node, remaining) -> {
            if (node instanceof EmojiMessageItem item) item.flashHighlight(remaining);
        });
        virtualList.setOnCellRetired((id, node) -> messageItemMap.remove(id, node));
        virtualList.setOnAtBottomChanged(atBottom -> {
            isAtBottom = atBottom;
            updateScrollToBottomBtn();
        });

        scrollToBottomBtn = new Button();
        FontIcon chevronIcon = new FontIcon(Feather.CHEVRON_DOWN);
        chevronIcon.setIconSize(14);
        scrollToBottomBtn.setGraphic(chevronIcon);
        scrollToBottomBtn.getStyleClass().addAll(Styles.BUTTON_CIRCLE, Styles.ACCENT);
        scrollToBottomBtn.setOpacity(0.4);
        scrollToBottomBtn.setVisible(false);
        scrollToBottomBtn.setOnAction(e -> jumpToPresent());

        scrollPaneWrapper = new StackPane(virtualList, scrollToBottomBtn);
        StackPane.setAlignment(scrollToBottomBtn, Pos.BOTTOM_RIGHT);
        StackPane.setMargin(scrollToBottomBtn, new Insets(0, 24, 14, 0));
        VBox.setVgrow(scrollPaneWrapper, Priority.ALWAYS);

        // ── Reply bar slot ────────────────────────────────────────────────────
        replyBarSlot = new VBox();
        replyBarSlot.setMinHeight(0);
        replyBarSlot.setPrefHeight(0);
        replyBarSlot.setMaxHeight(0);
        replyBarSlot.setPadding(new Insets(0, INPUT_H_PAD, 0, INPUT_H_PAD));
        replyBarClip = new Rectangle(0, 0);
        replyBarSlot.setClip(replyBarClip);
        replyBarSlot.widthProperty().addListener(
                (o, ov, w) -> replyBarClip.setWidth(w.doubleValue()));
        replyBarSlot.prefHeightProperty().addListener(
                (o, ov, h) -> replyBarClip.setHeight(h.doubleValue()));

        // ── Attachment bar slot ───────────────────────────────────────────────
        attachmentBarSlot = new AttachmentBarSlot(errorMsg -> {
            log.warn("Attachment error: {}", errorMsg);
            Platform.runLater(() -> {
                CustomNotification notification = new CustomNotification(
                        "Attachment Error",
                        errorMsg,
                        new FontIcon(MaterialDesignC.CANCEL));
                notification.showNotification();
            });
        });
        attachmentBarSlot.setOnChanged(() ->
                Platform.runLater(messageInputBox::refreshInputRowRadius));

        welcomeView = createWelcomeView();

        // ── Message input ─────────────────────────────────────────────────────
        messageInputBox = new MessageInputBox(new MessageInputBox.MessageInputListener() {
            @Override
            public void onMessageSubmit(String text, MessageReceivedPayload replyTarget) {
                handleSubmit(text, replyTarget);
                if (currentReplyTarget != null) {
                    currentReplyTarget = null;
                    collapseReplyBar();
                }
            }

            @Override
            public void onTyping() {
                sendTypingEvent();
            }

            @Override
            public void onCodeRequested(String prefill) {
                openCodeComposer(prefill);
            }

            @Override
            public void onPollRequested() {
                openPollComposer();
            }

            @Override
            public boolean supportsPolls() {
                return canCreatePoll();
            }
        });
        messageInputBox.setAttachmentBarSlot(attachmentBarSlot);
        messageInputBox.getGifPicker().setOnGifSelected(this::sendGif);
        messageInputBox.enableMentions(this::mentionCandidates, this::mentionRecency);

        typingRow = messageInputBox.getTypingIndicatorRow();
        VBox.setMargin(typingRow, new Insets(0, INPUT_H_PAD, 4, INPUT_H_PAD));

        scrollPaneWrapper.maxHeightProperty().bind(
                container.heightProperty()
                        .subtract(typingRow.heightProperty())
                        .subtract(replyBarSlot.prefHeightProperty())
                        .subtract(attachmentBarSlot.prefHeightProperty())
                        .subtract(messageInputBox.heightProperty()));

        // Initially hidden
        scrollPaneWrapper.setVisible(false);
        scrollPaneWrapper.setManaged(false);
        typingRow.setVisible(false);
        typingRow.setManaged(false);
        replyBarSlot.setVisible(false);
        replyBarSlot.setManaged(false);
        messageInputBox.setVisible(false);
        messageInputBox.setManaged(false);

        container.getChildren().addAll(
                welcomeView,
                scrollPaneWrapper,
                typingRow,
                replyBarSlot,
                attachmentBarSlot,
                messageInputBox);
        return container;
    }

    private VBox createWelcomeView() {
        VBox view = new VBox(12);
        view.setAlignment(Pos.CENTER);
        VBox.setVgrow(view, Priority.ALWAYS);
        view.setStyle("-fx-background-color: -color-bg-default;");
        Label icon = new Label("#");
        icon.setStyle("-fx-font-size: 72px; -fx-font-weight: bold;" +
                "-fx-text-fill: -color-accent-emphasis; -fx-opacity: 0.12;");
        Label title = new Label("Welcome to the server");
        title.setStyle("-fx-font-size: 20px; -fx-font-weight: bold;" +
                "-fx-text-fill: -color-fg-default;");
        Label subtitle = new Label("Select a channel on the left to start chatting.");
        subtitle.setStyle("-fx-font-size: 13px; -fx-text-fill: -color-fg-subtle;");
        view.getChildren().addAll(icon, title, subtitle);
        return view;
    }

    // ── Friends panel toggle ──────────────────────────────────────────────────

    private void toggleFriendsPanel() {
        if (sidebarSlot == null) return;
        if (isSearchPanelShown()) {
            // The members button while results are shown: back to the members list.
            friendsSectionVisible = true;
            closeSearchPanel();
            return;
        }
        friendsSectionVisible = !friendsSectionVisible;
        animateSidebar(friendsSectionVisible ? FRIENDS_SECTION_WIDTH : 0);
    }

    /** Slides the right sidebar from its current width to {@code width}. */
    private void animateSidebar(double width) {
        animateSidebar(width, null, null);
    }

    /**
     * Slides the right sidebar to {@code width}, optionally fading {@code fadeOut} to transparent
     * on the way, then runs {@code onDone}. A newer slide cancels this one, {@code onDone} included.
     */
    private void animateSidebar(double width, Node fadeOut, Runnable onDone) {
        if (sidebarTimeline != null) sidebarTimeline.stop();
        KeyFrame start = fadeOut == null
                ? new KeyFrame(Duration.ZERO, new KeyValue(sidebarSlot.prefWidthProperty(), sidebarSlot.getPrefWidth()))
                : new KeyFrame(Duration.ZERO, new KeyValue(sidebarSlot.prefWidthProperty(), sidebarSlot.getPrefWidth()),
                        new KeyValue(fadeOut.opacityProperty(), fadeOut.getOpacity()));
        KeyFrame end = fadeOut == null
                ? new KeyFrame(Duration.millis(250), new KeyValue(sidebarSlot.prefWidthProperty(), width, Interpolator.EASE_BOTH))
                : new KeyFrame(Duration.millis(250), new KeyValue(sidebarSlot.prefWidthProperty(), width, Interpolator.EASE_BOTH),
                        new KeyValue(fadeOut.opacityProperty(), 0.0, Interpolator.EASE_IN));
        sidebarTimeline = new Timeline(start, end);
        if (onDone != null) sidebarTimeline.setOnFinished(e -> onDone.run());
        sidebarTimeline.play();
    }

    // ── Message search ────────────────────────────────────────────────────────

    /** Header search button / Ctrl+F: the palette over the chat, pre-filled with the current search. */
    private void openSearchPalette() {
        if (sidebarSlot == null || activeTextChannelId == null || streamSection.getStreamCount() > 0) return;
        if (searchPalette == null) {
            searchPalette = new SearchPalette(this::mentionCandidates, this::mentionRecency);
            searchPalette.setOnSearch(query -> runSearch(query, 0));
            searchPalette.setOnClosed(() -> {
                // reopened while the close animation ran: keep it
                if (!searchPalette.isOpen()) rootStack.getChildren().remove(searchPalette);
            });
        }
        if (searchPalette.isOpen()) return;
        if (!rootStack.getChildren().contains(searchPalette)) rootStack.getChildren().add(searchPalette);
        searchPalette.open(activeSearch != null ? activeSearch : SearchQuery.empty(), activeChannelName);
    }

    /** Runs {@code query} (page {@code page}, 0-based) and shows it in the results panel. */
    private void runSearch(SearchQuery query, int page) {
        final UUID cid = activeTextChannelId;
        if (cid == null) return;
        if (query.isEmpty()) {
            closeSearchPanel();
            return;
        }
        activeSearch = query;
        final long epoch = ++searchEpoch;
        showSearchPanel();
        searchPanel.showLoading(query);
        Thread.ofVirtual().start(() -> {
            try {
                MessageSearchResponse response = App.getServices().installation().getMessageService()
                        .search(cid, query, page);
                prepareForDisplay(response.getResults());
                Platform.runLater(() -> {
                    if (epoch == searchEpoch && cid.equals(activeTextChannelId)) searchPanel.showResults(query, response);
                });
            } catch (MessageService.SearchUnsupportedException e) {
                Platform.runLater(() -> {
                    if (epoch == searchEpoch) searchPanel.showError(
                            "This server needs an update before its messages can be searched.", true);
                });
            } catch (Exception e) {
                log.warn("Search in channel {} failed: {}", cid, e.getMessage());
                String text = komm.api.HttpStatusException.extractMessage(e);
                Platform.runLater(() -> {
                    if (epoch == searchEpoch) searchPanel.showError(text, false);
                });
            }
        });
    }

    private boolean isSearchPanelShown() {
        return searchPanel != null && sidebarSlot != null && sidebarSlot.getChildren().contains(searchPanel);
    }

    /** Swaps the members list for the results panel and widens the sidebar for it. */
    private void showSearchPanel() {
        if (searchPanel == null) {
            searchPanel = new SearchResultsPanel();
            searchPanel.setOnJump(this::jumpToMessage);
            searchPanel.setOnPage(page -> {
                if (activeSearch != null) runSearch(activeSearch, page);
            });
            searchPanel.setOnSortOldestFirst(oldest -> {
                if (activeSearch != null) runSearch(activeSearch.withOldestFirst(oldest), 0);
            });
            searchPanel.setOnRemoveFilter(f -> {
                if (activeSearch != null) runSearch(activeSearch.without(f), 0);
            });
            searchPanel.setOnClose(this::closeSearchPanel);
            // Full width even while the sidebar slides narrower: it slides away (clipped) instead
            // of squeezing and re-wrapping its cards on every frame.
            searchPanel.setMinWidth(SearchResultsPanel.WIDTH);
            StackPane.setAlignment(searchPanel, Pos.TOP_LEFT);
        }
        searchPanel.setOpacity(1);
        if (!isSearchPanelShown()) sidebarSlot.getChildren().setAll(searchPanel);
        // also when reopened halfway through the close slide
        if (sidebarSlot.getPrefWidth() != SearchResultsPanel.WIDTH) animateSidebar(SearchResultsPanel.WIDTH);
    }

    /**
     * Drops the search and slides the results away; only once the slide is done do the members
     * come back (fading in), or the sidebar stays closed if it was hidden before.
     */
    private void closeSearchPanel() {
        searchEpoch++;
        activeSearch = null;
        if (!isSearchPanelShown()) return;
        double target = friendsSectionVisible ? FRIENDS_SECTION_WIDTH : 0;
        animateSidebar(target, searchPanel, () -> {
            if (activeSearch != null || !isSearchPanelShown()) return;
            sidebarSlot.getChildren().setAll(membersSection);
            searchPanel.setOpacity(1);
            if (target > 0) {
                membersSection.setOpacity(0);
                FadeTransition in = new FadeTransition(Duration.millis(150), membersSection);
                in.setToValue(1);
                in.play();
            }
        });
    }

    /** Channel switch: palette and results belong to the old channel. */
    private void closeSearch() {
        if (searchPalette != null) searchPalette.close();
        closeSearchPanel();
    }

    // ── Misc ──────────────────────────────────────────────────────────────────

    private void syncAttachmentBarCorners() {
        boolean replyOpen = replyBarSlot.getPrefHeight() > 1.0;
        attachmentBarSlot.setTopCornersRounded(!replyOpen);
    }

    // ── Scroll freeze / save / restore (page navigation) ─────────────────────

    /** No-op: opening a modal doesn't mutate the list, so there is nothing to rebase. */
    public void freezeScroll() { }

    /** No-op: see {@link #freezeScroll()}. */
    public void unfreezeScroll() { }

    public void saveScrollPosition() {
        if (activeTextChannelId != null) virtualList.saveAnchor();
    }

    public void notifyPageResumed() {
        if (activeTextChannelId == null) return;
        virtualList.restoreAnchor();
        // Mark the channel read if the resume lands the viewport on the newest message
        // (VirtualMessageList also fires onAtBottomChanged, which routes here too).
        Platform.runLater(() -> {
            if (virtualList.isAtBottom()) markActiveChannelReadNow(activeTextChannelId);
        });
    }
}