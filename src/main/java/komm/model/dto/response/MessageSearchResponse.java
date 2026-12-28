package komm.model.dto.response;

import komm.websocket.messages.payloads.chat.MessageReceivedPayload;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * One page of a channel message search (komm-server {@code GET /api/channels/{id}/messages/search}).
 * {@code results} come in the requested order; image attachments carry no inline bytes.
 */
@Data
@NoArgsConstructor
public class MessageSearchResponse {
    /** Matching messages in the whole channel, not just this page. */
    private long total;
    /** 0-based. */
    private int page;
    private int pageSize;
    private List<MessageReceivedPayload> results;
}
