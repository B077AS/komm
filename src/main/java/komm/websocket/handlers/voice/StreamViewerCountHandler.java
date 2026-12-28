package komm.websocket.handlers.voice;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import javafx.application.Platform;
import komm.App;
import komm.api.json.GsonProvider;
import komm.ui.pages.ServerPage;
import komm.audio.NotificationSounds;
import komm.audio.NotificationSounds.Sound;
import komm.websocket.interfaces.WsInboundMessageHandler;
import komm.websocket.messages.WsMessageType;
import komm.websocket.messages.payloads.voice.StreamViewerCountPayload;

public class StreamViewerCountHandler implements WsInboundMessageHandler {

    private final Gson gson = GsonProvider.get();

    /** Last known viewer count for MY OWN stream; used to detect a watcher joining
     *  (count going up) vs. leaving (count going down). */
    private int lastOwnViewerCount = 0;

    @Override
    public WsMessageType getType() {
        return WsMessageType.STREAM_VIEWER_COUNT;
    }

    @Override
    public void handle(JsonObject payload) {
        StreamViewerCountPayload p = gson.fromJson(payload, StreamViewerCountPayload.class);
        if (p.getStreamerUserId() == null) return;
        String streamerUserId = p.getStreamerUserId().toString();
        int count = p.getCount();

        boolean isOwnStream = App.getUser() != null
                && App.getUser().getUserId().toString().equals(streamerUserId);
        boolean newWatcher = isOwnStream && count > lastOwnViewerCount;
        boolean watcherLeft = isOwnStream && count < lastOwnViewerCount;
        if (isOwnStream) lastOwnViewerCount = count;

        Platform.runLater(() -> {
            if (newWatcher) NotificationSounds.playRoomEvent(Sound.VIEWER_JOIN);
            // The count also drops to 0 when we end the share ourselves; that has its own sound.
            else if (watcherLeft && App.getWebrtcRoomClient() != null && App.getWebrtcRoomClient().isScreenSharing()) {
                NotificationSounds.playRoomEvent(Sound.VIEWER_LEAVE);
            }

            ServerPage page = App.getCachedServerPage();
            if (page != null) {
                page.getChatSection().updateStreamViewerCount(streamerUserId, count);
            }
        });
    }
}
