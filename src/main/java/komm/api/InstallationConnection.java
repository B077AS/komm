package komm.api;

import java.util.UUID;
import java.util.function.Supplier;
import komm.api.auth.InstallationAuth;
import komm.api.auth.DeviceKey;
import komm.api.auth.TokenManager;
import komm.model.dto.summary.ServerSummary;
import komm.service.BotService;
import komm.service.ChannelPermissionService;
import komm.service.ChannelService;
import komm.service.InstallationPermissionService;
import komm.service.MemberService;
import komm.service.MessageService;
import komm.service.ServerOverviewService;
import komm.service.SoundboardService;
import komm.websocket.InstallationWsClient;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Getter
public class InstallationConnection {

    private final HttpClientWrapper httpClient;
    private final TokenManager tokenManager;
    private final InstallationAuth auth;
    private final InstallationWsClient wsClient;
    private final ChannelService channelService;
    private final MessageService messageService;
    private final ChannelPermissionService channelPermissionService;
    private final InstallationPermissionService installationPermissionService;
    private final SoundboardService soundboardService;
    private final MemberService memberService;
    private final BotService botService;
    private final ServerOverviewService serverOverviewService;
    /** Hub-CA trust for this installation's https/wss endpoints. */
    private final javax.net.ssl.SSLContext sslContext;
    /**
     * LiveKit signaling, proxied by the installation on its API port.
     * The SFU's own signal port is loopback-only on the installation.
     */
    private final String liveKitSignalUrl;

    public InstallationConnection(ServerSummary server, UUID userId, Supplier<DeviceKey> deviceKey)
            throws Exception {
        // Always TLS, validated against the hub CA. There is no plaintext fallback: whoever could talk the
        // client into one could read and change everything sent over it.
        javax.net.ssl.SSLContext sslContext = komm.api.tls.HubCaTrust.contextFor(server.getInstallationId());

        String hostPort = server.getIpAddress() + ":" + server.getPort();
        String baseUrl = "https://" + hostPort;
        log.debug("Connecting to installation at {}", baseUrl);

        this.httpClient = new HttpClientWrapper(baseUrl, sslContext);
        this.tokenManager = new TokenManager();
        this.auth = new InstallationAuth(httpClient, tokenManager, deviceKey,
                server.getInstallationId(), server.getServerId(), userId);

        auth.login();

        String wsBase = "wss://" + hostPort;
        this.sslContext = sslContext;
        this.liveKitSignalUrl = wsBase + "/rtc";
        this.wsClient = new InstallationWsClient(wsBase, sslContext);
        this.wsClient.connect(tokenManager.getAccessToken());

        this.channelService = new ChannelService(httpClient, tokenManager);
        this.messageService = new MessageService(httpClient, tokenManager);
        this.channelPermissionService = new ChannelPermissionService(httpClient, tokenManager);
        this.installationPermissionService = new InstallationPermissionService(httpClient, tokenManager);
        this.soundboardService = new SoundboardService(httpClient, tokenManager);
        this.memberService = new MemberService(httpClient, tokenManager);
        this.botService = new BotService(httpClient, tokenManager);
        this.serverOverviewService = new ServerOverviewService(httpClient, tokenManager, channelService,
                channelPermissionService, installationPermissionService, botService);
    }

    public void close() {
        wsClient.disconnect();
        tokenManager.clearTokens();
        log.debug("Installation connection closed");
    }
}