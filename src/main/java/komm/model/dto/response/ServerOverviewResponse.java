package komm.model.dto.response;

import komm.model.dto.summary.BotSummary;
import komm.model.dto.summary.ChannelPermissionsSummary;
import komm.model.dto.summary.ChannelSummary;
import komm.model.dto.summary.ServerPermissionsSummary;
import komm.websocket.messages.UserSessionEntry;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Everything needed to show a server (komm-server {@code GET /api/server/overview}). */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ServerOverviewResponse {
    /** Null if an older server failed to answer: the role's defaults apply then. */
    private ServerPermissionsSummary permissions;
    private Map<UUID, ChannelSummary> channels;
    /** Channels without overrides may be missing. */
    private List<ChannelPermissionsSummary> channelPermissions;
    /** Voice channel → who is in it. Empty channels may be missing. */
    private Map<UUID, List<UserSessionEntry>> voiceUsers;
    private List<BotSummary> bots;
}
