package komm.websocket.messages.payloads.voice;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.UUID;

@Data
@Builder
@AllArgsConstructor
@NoArgsConstructor
public class ForcedChannelJoinPayload {
    private UUID channelId;
    private UUID movedByUserId;
}
