package komm.websocket.messages.payloads.user;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.UUID;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class PokeReceivedPayload {
    private UUID senderUserId;
    private String senderUsername;
    private String message;
}
