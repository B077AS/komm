package komm.websocket.messages.payloads.moderation;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@AllArgsConstructor
@NoArgsConstructor
public class ForceDisconnectPayload {
    private String reason; // "KICKED" | "BANNED"
}
