package komm.model.dto.response;

import komm.websocket.messages.payloads.chat.MessageReceivedPayload;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * A contiguous slice of a channel's history (komm-server {@code GET /api/channels/{id}/messages}).
 * {@code messages} is oldest → newest; the flags say whether the channel has more beyond either end.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class MessageWindowResponse {
    private List<MessageReceivedPayload> messages;
    private boolean hasOlder;
    private boolean hasNewer;
}
