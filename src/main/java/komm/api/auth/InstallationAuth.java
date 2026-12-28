package komm.api.auth;

import komm.api.HttpClientWrapper;
import komm.model.dto.request.LoginInstallationRequest;
import komm.model.dto.response.AuthResponse;
import komm.model.dto.response.ChallengeResponse;
import lombok.extern.slf4j.Slf4j;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Logs into an installation by signing its challenge with {@link DeviceKey}. The session it gives back ends with the connection, and
 * getting the next one is the same login again, which the hub has to agree to every time.
 */
@Slf4j
public class InstallationAuth {

    private final HttpClientWrapper httpClient;
    private final TokenManager tokenManager;
    private final Supplier<DeviceKey> deviceKey;
    private final UUID installationId;
    private final UUID serverId;
    private final UUID userId;

    public InstallationAuth(HttpClientWrapper httpClient, TokenManager tokenManager, Supplier<DeviceKey> deviceKey,
                            UUID installationId, UUID serverId, UUID userId) {
        this.httpClient = httpClient;
        this.tokenManager = tokenManager;
        this.deviceKey = deviceKey;
        this.installationId = installationId;
        this.serverId = serverId;
        this.userId = userId;
        tokenManager.setRenewal(this::login);
    }

    public void login() throws Exception {
        try {
            DeviceKey key = deviceKey.get();
            String nonce = httpClient.post("/api/auth/challenge", null, null, ChallengeResponse.class).getNonce();
            byte[] message = String.join("\n", "komm-login-v1",
                            installationId.toString(), serverId.toString(), userId.toString(), nonce)
                    .getBytes(StandardCharsets.UTF_8);

            AuthResponse session = httpClient.post(
                    "/api/auth/login",
                    new LoginInstallationRequest(userId, serverId, key.publicKey(), nonce, key.sign(message)),
                    null,
                    AuthResponse.class,
                    200
            );
            tokenManager.setAccessToken(session.getAccessToken());
            log.debug("Installation session opened for userId={}", userId);
        } catch (Exception e) {
            throw new RuntimeException("Installation login failed: " + e.getMessage(), e);
        }
    }
}
