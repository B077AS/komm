package komm.service;

import komm.api.HttpClientWrapper;
import komm.api.HttpStatusException;
import komm.api.auth.TokenManager;
import komm.model.dto.response.ServerOverviewResponse;
import komm.model.dto.summary.BotSummary;
import komm.model.dto.summary.ChannelPermissionsSummary;
import komm.model.dto.summary.ChannelSummary;
import komm.model.dto.summary.ChannelSummary.ChannelType;
import komm.model.dto.summary.ServerPermissionsSummary;
import komm.websocket.messages.UserSessionEntry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Loads what a server page needs. One request; the time to open a server is almost entirely round trips, so don't add
 * requests per channel here. An older komm-server has no overview, there it takes the separate requests, in parallel.
 */
@Slf4j
@RequiredArgsConstructor
public class ServerOverviewService {

    /** Each one is a TLS connection of its own (HTTP/1.1), so not one per channel. */
    private static final int LEGACY_PARALLEL_REQUESTS = 6;

    private final HttpClientWrapper httpClient;
    private final TokenManager tokenManager;
    private final ChannelService channelService;
    private final ChannelPermissionService channelPermissionService;
    private final InstallationPermissionService installationPermissionService;
    private final BotService botService;

    /** Set once this installation turned out to predate the overview. */
    private volatile boolean unsupported;

    public ServerOverviewResponse getOverview() throws Exception {
        ServerOverviewResponse overview = requestOverview();
        return overview != null ? overview : getOverviewFromParts();
    }

    /**
     * For a page that is already loaded and only lost its permissions: an older server is not asked for the rest.
     *
     * @param shownChannels the text and voice channels on screen, only needed for an older server
     */
    public ServerOverviewResponse getPermissions(Collection<UUID> shownChannels) throws Exception {
        ServerOverviewResponse overview = requestOverview();
        if (overview != null) return overview;
        try (ExecutorService executor = legacyExecutor()) {
            Future<ServerPermissionsSummary> permissions =
                    executor.submit(installationPermissionService::getServerPermissions);
            var overrides = requestOverrides(executor, shownChannels);
            return new ServerOverviewResponse(orNull(permissions), null, awaitOverrides(overrides), null, null);
        }
    }

    /** @return null if this server has no overview */
    private ServerOverviewResponse requestOverview() throws Exception {
        if (!unsupported) {
            try {
                return tokenManager.executeWithRetry(() -> httpClient.get("/api/server/overview",
                        tokenManager.getAccessToken(), ServerOverviewResponse.class));
            } catch (HttpStatusException e) {
                if (!e.isMissingEndpoint()) throw e;
                unsupported = true;
                log.info("This server has no overview endpoint yet, loading its parts one by one");
            }
        }
        return null;
    }

    private ServerOverviewResponse getOverviewFromParts() throws Exception {
        try (ExecutorService executor = legacyExecutor()) {
            Future<ServerPermissionsSummary> permissions =
                    executor.submit(installationPermissionService::getServerPermissions);
            Future<List<BotSummary>> bots = executor.submit(botService::getBots);
            Map<UUID, ChannelSummary> channels = await(executor.submit(channelService::getChannels));
            if (channels == null) channels = new HashMap<>();

            List<UUID> permissionChannels = new ArrayList<>();
            Map<UUID, Future<List<UserSessionEntry>>> users = new HashMap<>();
            for (ChannelSummary channel : channels.values()) {
                ChannelType type = channel.getChannelType();
                if (type == ChannelType.TEXT || type == ChannelType.VOICE) permissionChannels.add(channel.getChannelId());
                if (type == ChannelType.VOICE) {
                    users.put(channel.getChannelId(),
                            executor.submit(() -> channelService.getConnectedUsers(channel.getChannelId())));
                }
            }
            var overrides = requestOverrides(executor, permissionChannels);

            Map<UUID, List<UserSessionEntry>> voiceUsers = new HashMap<>();
            for (var entry : users.entrySet()) {
                List<UserSessionEntry> inChannel = await(entry.getValue());
                if (inChannel != null) voiceUsers.put(entry.getKey(), inChannel);
            }
            return new ServerOverviewResponse(orNull(permissions), channels, awaitOverrides(overrides), voiceUsers,
                    orNull(bots));
        }
    }

    private static ExecutorService legacyExecutor() {
        return Executors.newFixedThreadPool(LEGACY_PARALLEL_REQUESTS, Thread.ofVirtual().factory());
    }

    private List<Future<ChannelPermissionsSummary>> requestOverrides(ExecutorService executor, Collection<UUID> channels) {
        List<Future<ChannelPermissionsSummary>> overrides = new ArrayList<>();
        for (UUID id : channels) {
            overrides.add(executor.submit(() -> channelPermissionService.getChannelPermissions(id)));
        }
        return overrides;
    }

    private static List<ChannelPermissionsSummary> awaitOverrides(List<Future<ChannelPermissionsSummary>> overrides)
            throws InterruptedException {
        List<ChannelPermissionsSummary> summaries = new ArrayList<>();
        for (var override : overrides) {
            ChannelPermissionsSummary summary = orNull(override);
            if (summary != null) summaries.add(summary);
        }
        return summaries;
    }

    private static <T> T await(Future<T> future) throws Exception {
        try {
            return future.get();
        } catch (ExecutionException e) {
            throw e.getCause() instanceof Exception cause ? cause : e;
        }
    }

    /** For the parts a server can be shown without. */
    private static <T> T orNull(Future<T> future) throws InterruptedException {
        try {
            return future.get();
        } catch (ExecutionException e) {
            log.warn("Could not load a part of the server: {}", e.getCause().toString());
            return null;
        }
    }
}
