package komm.service;

import com.google.gson.reflect.TypeToken;
import komm.api.HttpClientWrapper;
import komm.api.HttpStatusException;
import komm.api.auth.TokenManager;
import komm.model.dto.response.AttachmentUploadResponse;
import komm.model.dto.response.MessageSearchResponse;
import komm.model.dto.response.MessageWindowResponse;
import komm.websocket.messages.payloads.MessageReceivedPayload;

import java.io.File;
import java.lang.reflect.Type;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

public class MessageService {

    private final HttpClientWrapper httpClient;
    private final TokenManager tokenManager;

    public MessageService(HttpClientWrapper httpClient, TokenManager tokenManager) {
        this.httpClient = httpClient;
        this.tokenManager = tokenManager;
    }

    /**
     * Fetches up to {@code limit} messages before {@code cursor}.
     * Pass {@code null} for cursor to get the latest messages.
     * Results are ordered newest-first — reverse before rendering.
     */
    public List<MessageReceivedPayload> getMessages(UUID channelId,
                                                    LocalDateTime cursor,
                                                    int limit) throws Exception {
        if (channelId == null) throw new IllegalArgumentException("channelId cannot be null");

        return tokenManager.executeWithRetry(() -> {
            StringBuilder endpoint = new StringBuilder("/api/messages/")
                    .append(channelId)
                    .append("?limit=").append(limit);
            if (cursor != null) {
                endpoint.append("&before=").append(cursor);
            }
            Type listType = new TypeToken<List<MessageReceivedPayload>>() {}.getType();
            return httpClient.getWithType(endpoint.toString(),
                    tokenManager.getAccessToken(), listType);
        });
    }

    /** Which slice of a channel's history {@link #getWindow} fetches. */
    public enum WindowMode {
        /** The newest page. */
        LATEST,
        /** The page just before the anchor (exclusive). */
        BEFORE,
        /** The page just after the anchor (exclusive). */
        AFTER,
        /** A page centred on the anchor, which is included. */
        AROUND
    }

    /** Thrown when the installation's komm-server predates the message-window endpoint. */
    public static class WindowUnsupportedException extends Exception {
        public WindowUnsupportedException() {
            super("This server is too old to jump through message history");
        }
    }

    /**
     * {@code null} = not known yet; {@code false} once the installation answered the window
     * endpoint with a framework 404 (komm-server without {@code GET /api/channels/{id}/messages}).
     * This service belongs to one installation connection, so the flag does too.
     */
    private volatile Boolean windowApiSupported;

    /**
     * Fetches a slice of a channel's history, oldest → newest. {@code anchorId} is required for
     * every mode but {@link WindowMode#LATEST}; {@code anchorSentAt} is only used by the legacy
     * fallback of {@link WindowMode#BEFORE}.
     *
     * <p>Against an older komm-server, {@code LATEST} / {@code BEFORE} fall back to the legacy
     * timestamp-cursor endpoint; {@code AFTER} / {@code AROUND} throw {@link WindowUnsupportedException}.
     */
    public MessageWindowResponse getWindow(UUID channelId, WindowMode mode, UUID anchorId,
                                           LocalDateTime anchorSentAt, int limit) throws Exception {
        if (channelId == null) throw new IllegalArgumentException("channelId cannot be null");
        if (mode != WindowMode.LATEST && anchorId == null) throw new IllegalArgumentException("anchorId required for " + mode);

        if (!Boolean.FALSE.equals(windowApiSupported)) {
            try {
                MessageWindowResponse window = tokenManager.executeWithRetry(() -> {
                    StringBuilder endpoint = new StringBuilder("/api/channels/")
                            .append(channelId).append("/messages?images=fetch&limit=").append(limit);
                    switch (mode) {
                        case BEFORE -> endpoint.append("&before=").append(anchorId);
                        case AFTER -> endpoint.append("&after=").append(anchorId);
                        case AROUND -> endpoint.append("&around=").append(anchorId);
                        case LATEST -> { }
                    }
                    return httpClient.getWithType(endpoint.toString(),
                            tokenManager.getAccessToken(), MessageWindowResponse.class);
                });
                windowApiSupported = true;
                if (window.getMessages() == null) window.setMessages(new ArrayList<>());
                return window;
            } catch (HttpStatusException e) {
                if (windowApiSupported != null || !isMissingEndpoint(e)) throw e;
                windowApiSupported = false;
            }
        }

        if (mode == WindowMode.AFTER || mode == WindowMode.AROUND) throw new WindowUnsupportedException();
        List<MessageReceivedPayload> page = getMessages(channelId,
                mode == WindowMode.BEFORE ? anchorSentAt : null, limit);
        List<MessageReceivedPayload> ordered = page == null ? new ArrayList<>() : new ArrayList<>(page);
        Collections.reverse(ordered);
        return new MessageWindowResponse(ordered, ordered.size() >= limit, mode == WindowMode.BEFORE);
    }

    /** Thrown when the installation's komm-server predates message search. */
    public static class SearchUnsupportedException extends Exception {
        public SearchUnsupportedException() {
            super("This server needs an update before its messages can be searched");
        }
    }

    /** Search results per page the UI asks for. */
    public static final int SEARCH_PAGE_SIZE = 25;

    /**
     * Searches one channel ({@code query.toParams()} holds the filters), one 0-based page at a time.
     *
     * @throws SearchUnsupportedException the installation's komm-server has no search endpoint
     */
    public MessageSearchResponse search(UUID channelId, komm.ui.search.SearchQuery query, int page)
            throws Exception {
        if (channelId == null) throw new IllegalArgumentException("channelId cannot be null");
        StringBuilder endpoint = new StringBuilder("/api/channels/").append(channelId)
                .append("/messages/search?limit=").append(SEARCH_PAGE_SIZE)
                .append("&page=").append(page);
        query.toParams().forEach((key, values) -> {
            for (String v : values) {
                endpoint.append('&').append(key).append('=')
                        .append(java.net.URLEncoder.encode(v, java.nio.charset.StandardCharsets.UTF_8));
            }
        });
        try {
            MessageSearchResponse response = tokenManager.executeWithRetry(() ->
                    httpClient.getWithType(endpoint.toString(), tokenManager.getAccessToken(),
                            MessageSearchResponse.class));
            if (response.getResults() == null) response.setResults(new ArrayList<>());
            return response;
        } catch (HttpStatusException e) {
            if (isMissingEndpoint(e)) throw new SearchUnsupportedException();
            throw e;
        }
    }

    /**
     * A 404/405 from Spring itself (no such route) rather than from the endpoint: komm-server's
     * own errors carry a {@code message}, the framework's default error body doesn't.
     */
    private static boolean isMissingEndpoint(HttpStatusException e) {
        int s = e.getStatusCode();
        if (s != 404 && s != 405) return false;
        String body = e.getResponseBody();
        return body == null || !body.contains("\"message\"");
    }

    /**
     * Adds a reaction emoji to the given message.
     * Corresponds to PUT /api/messages/{messageId}/reactions/{emoji}
     */
    public void addReaction(UUID messageId, String emoji) throws Exception {
        if (messageId == null) throw new IllegalArgumentException("messageId cannot be null");
        if (emoji == null || emoji.isBlank()) throw new IllegalArgumentException("emoji cannot be blank");

        tokenManager.executeWithRetry(() -> {
            String endpoint = "/api/messages/" + messageId + "/reactions/" + emoji;
            httpClient.put(endpoint, null, tokenManager.getAccessToken(), null);
            return null;
        });
    }

    /**
     * Removes the current user's reaction emoji from the given message.
     * Corresponds to DELETE /api/messages/{messageId}/reactions/{emoji}
     */
    public void removeReaction(UUID messageId, String emoji) throws Exception {
        if (messageId == null) throw new IllegalArgumentException("messageId cannot be null");
        if (emoji == null || emoji.isBlank()) throw new IllegalArgumentException("emoji cannot be blank");

        tokenManager.executeWithRetry(() -> {
            String endpoint = "/api/messages/" + messageId + "/reactions/" + emoji;
            httpClient.delete(endpoint, tokenManager.getAccessToken());
            return null;
        });
    }

    public AttachmentUploadResponse uploadAttachment(UUID channelId, File file, String mimeType) throws Exception {
        return tokenManager.executeWithRetry(() ->
                httpClient.postMultipart(
                        "/api/messages/channels/" + channelId + "/attachments",
                        "file", file, mimeType,
                        tokenManager.getAccessToken(),
                        AttachmentUploadResponse.class, 201));
    }

    /**
     * Downloads the attachment for the given message as raw bytes.
     * Corresponds to GET /api/messages/{messageId}/attachment
     */
    public byte[] downloadAttachmentWithProgress(UUID messageId,
                                                 java.util.function.Consumer<Double> onProgress) throws Exception {
        if (messageId == null) throw new IllegalArgumentException("messageId cannot be null");

        return tokenManager.executeWithRetry(() -> {
            String endpoint = "/api/messages/" + messageId + "/attachment";
            return httpClient.downloadBinary(endpoint, tokenManager.getAccessToken(), onProgress);
        });
    }
}