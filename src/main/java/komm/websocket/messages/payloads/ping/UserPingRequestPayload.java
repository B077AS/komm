package komm.websocket.messages.payloads.ping;

import lombok.*;

import java.util.UUID;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class UserPingRequestPayload {
    private UUID targetUserId;
}
