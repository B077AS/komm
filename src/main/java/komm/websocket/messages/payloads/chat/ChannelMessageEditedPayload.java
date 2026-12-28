package komm.websocket.messages.payloads.chat;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.UUID;

@Data
@Builder
@AllArgsConstructor
@NoArgsConstructor
public class ChannelMessageEditedPayload {
    private UUID messageId;
    private UUID channelId;
    private UUID serverId;
    private String content;
    private String codeLanguage;
}
