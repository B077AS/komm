package komm.websocket.messages.payloads.channel;

import lombok.Data;

import java.util.UUID;

@Data
public class ChannelDeletedPayload {
    private UUID channelId;
    private UUID serverId;
}
