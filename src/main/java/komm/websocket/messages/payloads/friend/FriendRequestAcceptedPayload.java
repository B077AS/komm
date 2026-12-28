package komm.websocket.messages.payloads.friend;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.UUID;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class FriendRequestAcceptedPayload {

    private UUID addresseeId;
    private String addresseeUsername;
}
