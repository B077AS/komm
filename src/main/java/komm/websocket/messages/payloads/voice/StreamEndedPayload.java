package komm.websocket.messages.payloads.voice;

import lombok.*;
import java.util.UUID;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class StreamEndedPayload {
    private UUID streamerUserId;
}
