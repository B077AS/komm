package komm.websocket.handlers;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import javafx.application.Platform;
import komm.App;
import komm.api.json.GsonProvider;
import komm.ui.customnodes.CustomNotification;
import komm.ui.pages.HomePage;
import komm.model.dto.summary.MainUserSummary.UserStatus;
import komm.AppState;
import komm.utils.NotificationSounds;
import komm.utils.NotificationSounds.Sound;
import komm.websocket.interfaces.WsInboundMessageHandler;
import komm.websocket.messages.WsMessageType;
import komm.websocket.messages.payloads.FriendRequestAcceptedPayload;
import org.kordamp.ikonli.feather.Feather;
import org.kordamp.ikonli.javafx.FontIcon;

public class FriendRequestAcceptedHandler implements WsInboundMessageHandler {

    private final Gson gson = GsonProvider.get();

    @Override
    public WsMessageType getType() {
        return WsMessageType.FRIEND_REQUEST_ACCEPT;
    }

    @Override
    public void handle(JsonObject payload) {
        FriendRequestAcceptedPayload p = gson.fromJson(payload, FriendRequestAcceptedPayload.class);

        Platform.runLater(() -> {
            // Show notification
            new CustomNotification(
                    "Friend Request Accepted",
                    p.getAddresseeUsername() + " is now your friend!",
                    new FontIcon(Feather.USER_CHECK)
            ).showNotification();
            if (AppState.userStatusProperty().get() != UserStatus.DO_NOT_DISTURB) {
                NotificationSounds.play(Sound.FRIEND_ACCEPTED);
            }

            // Update friends section
            HomePage home = App.getCachedHomePage();
            if (home == null) return;

            if (home.isFriendsPanelOpen()) {
                home.getFriendsSection().reload();
            } else {
                home.getFriendsSection().markDirty();
            }
        });
    }
}