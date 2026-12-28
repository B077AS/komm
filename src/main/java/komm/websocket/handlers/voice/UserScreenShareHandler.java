package komm.websocket.handlers.voice;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import javafx.application.Platform;
import komm.App;
import komm.api.json.GsonProvider;
import komm.ui.cards.ChannelCard;
import komm.audio.NotificationSounds;
import komm.audio.NotificationSounds.Sound;
import komm.websocket.interfaces.WsInboundMessageHandler;
import komm.websocket.messages.WsMessageType;
import komm.websocket.messages.payloads.voice.UserScreenSharePayload;
import lombok.extern.slf4j.Slf4j;

import java.util.UUID;

@Slf4j
public class UserScreenShareHandler implements WsInboundMessageHandler {

    private final Gson gson = GsonProvider.get();

    @Override
    public WsMessageType getType() {
        return WsMessageType.USER_SCREEN_SHARE;
    }

    @Override
    public void handle(JsonObject payload) {
        UserScreenSharePayload p = gson.fromJson(payload, UserScreenSharePayload.class);
        UUID userId = p.getUserId();

        Platform.runLater(() -> {
            var channelBoxes = App.getCachedServerPage().getChannelSection().getChannelBoxes();

            // Heard by everyone currently in the same voice channel as the streamer
            // (including the streamer themselves, since they're a connected member
            // of their own channel too) — not the whole server. Only a real change counts:
            // the state is sent again when a running share is re-published.
            UUID myChannelId = App.getWebrtcRoomClient() != null
                    ? App.getWebrtcRoomClient().getCurrentChannelId() : null;
            ChannelCard myChannelCard = myChannelId != null ? channelBoxes.get(myChannelId) : null;
            boolean changed = myChannelCard != null && myChannelCard.isUserConnected(userId)
                    && myChannelCard.isUserScreenSharing(userId) != p.isSharing();

            channelBoxes.values().forEach(box -> box.setUserScreenSharing(userId, p.isSharing()));

            if (changed) NotificationSounds.playRoomEvent(p.isSharing() ? Sound.STREAM_START : Sound.STREAM_STOP);
        });
    }
}
