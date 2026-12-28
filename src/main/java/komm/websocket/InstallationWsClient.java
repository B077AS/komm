package komm.websocket;

import komm.websocket.handlers.bot.BotsUpdatedHandler;
import komm.websocket.handlers.channel.ChannelCreatedHandler;
import komm.websocket.handlers.channel.ChannelDeletedHandler;
import komm.websocket.handlers.channel.ChannelUpdatedHandler;
import komm.websocket.handlers.channel.ChannelsReorderedHandler;
import komm.websocket.handlers.chat.ChannelMessageDeleted;
import komm.websocket.handlers.chat.ChannelMessageEditedHandler;
import komm.websocket.handlers.chat.ChannelMessageReactionAddHandler;
import komm.websocket.handlers.chat.ChannelMessageReactionRemoveHandler;
import komm.websocket.handlers.chat.ChannelMessageReceivedHandler;
import komm.websocket.handlers.chat.ChannelPollUpdatedHandler;
import komm.websocket.handlers.chat.ChannelTypingHandler;
import komm.websocket.handlers.moderation.ForceDisconnectHandler;
import komm.websocket.handlers.permission.ChannelPermissionsUpdatedHandler;
import komm.websocket.handlers.permission.ChannelUserPermissionsUpdatedHandler;
import komm.websocket.handlers.permission.CustomRoleCreatedHandler;
import komm.websocket.handlers.permission.CustomRoleDeletedHandler;
import komm.websocket.handlers.permission.CustomRoleMemberAssignedHandler;
import komm.websocket.handlers.permission.CustomRoleMemberRemovedHandler;
import komm.websocket.handlers.permission.CustomRoleUpdatedHandler;
import komm.websocket.handlers.permission.ServerPermissionsUpdatedHandler;
import komm.websocket.handlers.ping.PongHandler;
import komm.websocket.handlers.ping.UserPingUpdateHandler;
import komm.websocket.handlers.server.MemberLeftHandler;
import komm.websocket.handlers.server.MemberRoleUpdatedHandler;
import komm.websocket.handlers.user.PokeReceivedHandler;
import komm.websocket.handlers.voice.ChannelJoinDeniedHandler;
import komm.websocket.handlers.voice.ForcedChannelJoinHandler;
import komm.websocket.handlers.voice.ForcedVoiceDisconnectHandler;
import komm.websocket.handlers.voice.SoundboardPlayingHandler;
import komm.websocket.handlers.voice.SoundboardStoppedHandler;
import komm.websocket.handlers.voice.SoundboardUpdatedHandler;
import komm.websocket.handlers.voice.StreamEndedHandler;
import komm.websocket.handlers.voice.StreamViewerCountHandler;
import komm.websocket.handlers.voice.UserDeafenedHandler;
import komm.websocket.handlers.voice.UserJoinedChannelHandler;
import komm.websocket.handlers.voice.UserLeftChannelHandler;
import komm.websocket.handlers.voice.UserMutedHandler;
import komm.websocket.handlers.voice.UserScreenShareHandler;
import komm.websocket.handlers.voice.UserServerDeafenedHandler;
import komm.websocket.handlers.voice.UserServerMutedHandler;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import komm.api.json.GsonProvider;
import komm.websocket.interfaces.WsInboundMessageHandler;
import komm.websocket.messages.WsMessage;
import komm.websocket.messages.WsMessageType;
import lombok.extern.slf4j.Slf4j;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/** An installation's app WebSocket, on the JDK WebSocket client via {@link WsConnection}. */
@Slf4j
public class InstallationWsClient implements WsConnection.Listener {

    private final String baseUrl;
    private final javax.net.ssl.SSLContext sslContext;
    private final Gson gson = GsonProvider.get();

    private volatile WsConnection session;
    private final PingService pingService = new PingService();

    private final Map<WsMessageType, WsInboundMessageHandler> handlers = new ConcurrentHashMap<>();

    public InstallationWsClient(String baseUrl) {
        this(baseUrl, null);
    }

    /**
     * @param sslContext custom trust for wss connections (hub-CA trust); null for plain ws.
     */
    public InstallationWsClient(String baseUrl, javax.net.ssl.SSLContext sslContext) {
        this.baseUrl = baseUrl;
        this.sslContext = sslContext;
        List.of(
                new UserJoinedChannelHandler(),
                new UserLeftChannelHandler(),
                new UserMutedHandler(),
                new UserDeafenedHandler(),
                new UserServerMutedHandler(),
                new UserServerDeafenedHandler(),
                new UserScreenShareHandler(),
                new ChannelMessageReceivedHandler(),
                new ChannelMessageDeleted(),
                new ChannelMessageReactionAddHandler(),
                new ChannelMessageReactionRemoveHandler(),
                new ChannelTypingHandler(),
                new ChannelMessageEditedHandler(),
                new ChannelPollUpdatedHandler(),
                new PongHandler(),
                new ChannelCreatedHandler(),
                new ChannelUpdatedHandler(),
                new ChannelDeletedHandler(),
                new ChannelsReorderedHandler(),
                new ChannelPermissionsUpdatedHandler(),
                new ServerPermissionsUpdatedHandler(),
                new CustomRoleCreatedHandler(),
                new CustomRoleUpdatedHandler(),
                new CustomRoleDeletedHandler(),
                new CustomRoleMemberAssignedHandler(),
                new CustomRoleMemberRemovedHandler(),
                new ChannelUserPermissionsUpdatedHandler(),
                new SoundboardUpdatedHandler(),
                new SoundboardPlayingHandler(),
                new SoundboardStoppedHandler(),
                new MemberRoleUpdatedHandler(),
                new ChannelJoinDeniedHandler(),
                new UserPingUpdateHandler(),
                new ForcedChannelJoinHandler(),
                new ForceDisconnectHandler(),
                new ForcedVoiceDisconnectHandler(),
                new MemberLeftHandler(),
                new PokeReceivedHandler(),
                new StreamViewerCountHandler(),
                new StreamEndedHandler(),
                new BotsUpdatedHandler()
        ).forEach(h -> handlers.put(h.getType(), h));
    }

    public void connect(String accessToken) {
        try {
            // Host verification: installations sit on bare IPs; the hub-CA trust manager in
            // sslContext checks the hub-signed identity instead (same as the REST client).
            WsConnection.connect(URI.create(baseUrl + "/ws"), sslContext,
                    Map.of("Authorization", "Bearer " + accessToken,
                            // Pictures are downloaded when shown, instead of arriving inside the messages.
                            "X-Komm-Images", "fetch"), this);
        } catch (Exception e) {
            throw new RuntimeException("Failed to connect to installation WS: " + e.getMessage(), e);
        }
    }

    public void disconnect() {
        pingService.stop();
        handlers.clear();
        closeQuietly();
    }

    public boolean isConnected() {
        return session != null && session.isOpen();
    }

    // ── Sending ───────────────────────────────────────────────────────────────

    public void send(WsMessageType type, Object payload) {
        WsMessage msg = WsMessage.builder()
                .type(type)
                .payload(JsonParser.parseString(gson.toJson(payload)).getAsJsonObject())
                .build();
        sendRaw(gson.toJson(msg));
    }

    public void unregister(WsMessageType type) {
        handlers.remove(type);
    }

    // Convenience overload for simple lambda-based handlers
    public void register(WsMessageType type, Consumer<JsonObject> handler) {
        handlers.put(type, new WsInboundMessageHandler() {
            @Override public WsMessageType getType() { return type; }
            @Override public void handle(JsonObject payload) { handler.accept(payload); }
        });
    }

    // ── Endpoint callbacks ────────────────────────────────────────────────────

    @Override
    public void onOpen(WsConnection session) {
        this.session = session;
        pingService.start(this);
        log.info("Installation WS connected to {}", baseUrl);
    }

    @Override
    public void onText(WsConnection session, String text) {
        handleMessage(text);
    }

    @Override
    public void onClose(WsConnection session, int statusCode, String reason) {
        pingService.stop();
        if (this.session == session) this.session = null;
        log.info("Installation WS closed: {} {}", statusCode, reason);
    }

    @Override
    public void onError(WsConnection session, Throwable error) {
        log.error("Installation WS error: {}", error.getMessage());
    }

    // ── Dispatch ──────────────────────────────────────────────────────────────

    private void handleMessage(String raw) {
        try {
            JsonObject envelope = JsonParser.parseString(raw).getAsJsonObject();
            WsMessageType type = WsMessageType.valueOf(envelope.get("type").getAsString());
            JsonObject payload = envelope.has("payload") && !envelope.get("payload").isJsonNull()
                    ? envelope.getAsJsonObject("payload")
                    : new JsonObject();

            WsInboundMessageHandler handler = handlers.get(type);
            if (handler != null) handler.handle(payload);
            else log.debug("No handler registered for message type: {}", type);

        } catch (IllegalArgumentException e) {
            log.warn("Unknown message type received: {}", raw);
        } catch (Throwable t) {
            // Catch Throwable (not just Exception) so that native errors from the
            // audio device module or WebRTC JNI layer cannot escape to Grizzly's
            // onError callback and appear as cryptic WS-level errors.
            log.error("Failed to handle incoming message", t);
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private void sendRaw(String text) {
        WsConnection s = session;
        if (s == null || !s.isOpen()) {
            log.warn("Cannot send — not connected");
            return;
        }
        s.sendTextAsync(text).whenComplete((r, e) -> {
            if (e != null) log.warn("Async send failed: {}", e.getMessage());
        });
    }

    private void closeQuietly() {
        WsConnection s = session;
        session = null;
        if (s != null && s.isOpen()) s.close();
    }
}