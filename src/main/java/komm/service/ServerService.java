package komm.service;

import komm.api.HttpStatusException;
import komm.media.MediaStore;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.Collection;
import lombok.extern.slf4j.Slf4j;
import com.google.gson.reflect.TypeToken;

import komm.api.HttpClientWrapper;
import komm.api.auth.TokenManager;
import komm.model.dto.request.ServerCreateRequest;
import komm.model.dto.request.ServerUpdateRequest;
import komm.model.dto.response.SuccessResponse;
import komm.model.dto.summary.InstallationSummary;
import komm.model.dto.summary.ServerSummary;

import java.lang.reflect.Type;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.HashMap;

@Slf4j
public class ServerService {
    private final HttpClientWrapper httpClient;
    private final TokenManager tokenManager;

    public ServerService(HttpClientWrapper httpClient, TokenManager tokenManager) {
        this.httpClient = httpClient;
        this.tokenManager = tokenManager;
    }

    /**
     * Get all servers the current user is a member of
     */
    public Map<UUID, ServerSummary> getUserServers() throws Exception {
        return tokenManager.executeWithRetry(() -> {
            Type mapType = new TypeToken<Map<UUID, ServerSummary>>(){}.getType();
            Map<UUID, ServerSummary> servers =
                    httpClient.getWithType("/api/servers/list?avatars=fetch", tokenManager.getAccessToken(), mapType);
            loadAvatars(servers.values());
            return servers;
        });
    }

    /**
     * Fills in the pictures: from disk if they have not changed since the last time, otherwise downloaded. A hub that
     * predates this has put them in the answer already.
     */
    private void loadAvatars(Collection<ServerSummary> servers) {
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (ServerSummary server : servers) {
                if (server.getAvatarVersion() != null) executor.execute(() -> loadAvatar(server));
            }
        }
    }

    private void loadAvatar(ServerSummary server) {
        String key = "server-avatar:" + server.getServerId() + ":" + server.getAvatarVersion();
        byte[] bytes = MediaStore.get(key);
        if (bytes == null) {
            try {
                bytes = httpClient.downloadBinary("/api/servers/" + server.getServerId() + "/avatar",
                        tokenManager.getAccessToken(), null);
                MediaStore.put(key, bytes);
            } catch (Exception e) {
                log.warn("Could not load the avatar of server {}: {}", server.getServerId(), e.toString());
                return;
            }
        }
        server.setAvatarBytes(bytes);
    }

    /**
     * Create a new server
     */
    public ServerSummary createServer(ServerCreateRequest serverCreateRequest) throws Exception {
        return tokenManager.executeWithRetry(() -> 
            httpClient.post("/api/servers", serverCreateRequest, tokenManager.getAccessToken(), ServerSummary.class, 201)
        );
    }

    /**
     * Request deletion of a server. The hub authorizes (DELETE_SERVER, proxied to the installation),
     * hides it from members' lists and tells the installation to purge its data in the background.
     */
    public void deleteServer(UUID serverId) throws Exception {
        tokenManager.executeWithRetry(() -> {
            httpClient.delete("/api/servers/" + serverId, tokenManager.getAccessToken());
            return null;
        });
    }

    /**
     * Update the display order for user's servers
     */
    public boolean updateServerOrder(List<UUID> serverIds) throws Exception {
        return tokenManager.executeWithRetry(() -> {
            httpClient.put("/api/servers/reorder", serverIds, tokenManager.getAccessToken(), Void.class);
            return true;
        });
    }

    /**
     * Update an existing server (owner only)
     */
    public SuccessResponse updateServer(ServerUpdateRequest request) throws Exception {
        return tokenManager.executeWithRetry(() ->
                httpClient.put("/api/servers/" + request.getServerId(), request,
                        tokenManager.getAccessToken(), SuccessResponse.class)
        );
    }

    /**
     * Update channel notification settings for the current user on a specific server
     */
    public void updateChannelNotifications(UUID serverId, boolean enabled) throws Exception {
        tokenManager.executeWithRetry(() -> {
            Map<String, Boolean> body = new HashMap<>();
            body.put("channelNotificationsEnabled", enabled);
            httpClient.patch("/api/servers/" + serverId + "/notifications", body,
                    tokenManager.getAccessToken(), Void.class);
            return null;
        });
    }

    public void leaveServer(UUID serverId) throws Exception {
        tokenManager.executeWithRetry(() -> {
            httpClient.delete("/api/servers/" + serverId + "/leave", tokenManager.getAccessToken());
            return null;
        });
    }

    /** The device keys of a member of one of our servers, to check who sent a call key; empty for anybody else. */
    public Set<String> getDeviceKeys(UUID serverId, UUID userId) throws Exception {
        try {
            return tokenManager.executeWithRetry(() ->
                    Set.of(httpClient.get("/api/servers/" + serverId + "/members/" + userId + "/device-keys",
                            tokenManager.getAccessToken(), String[].class)));
        } catch (HttpStatusException e) {
            if (e.getStatusCode() == 404) return Set.of(); // not a member of that server
            throw e;
        }
    }

    public InstallationSummary.InstallationStatus getServerStatus(UUID serverId) throws Exception {
        return tokenManager.executeWithRetry(() -> {
            String raw = httpClient.get("/api/servers/" + serverId + "/status",
                    tokenManager.getAccessToken(), String.class);
            try {
                return InstallationSummary.InstallationStatus.valueOf(raw.trim().toUpperCase());
            } catch (IllegalArgumentException e) {
                return InstallationSummary.InstallationStatus.UNKNOWN;
            }
        });
    }

}