package komm.api.auth;

import komm.api.HttpClientWrapper;
import komm.api.HttpStatusException;
import komm.model.dto.request.DeviceLoginRequest;
import komm.model.dto.request.DeviceSessionRequest;
import komm.model.dto.request.ResendVerificationRequest;
import komm.model.dto.request.VerifyEmailRequest;
import komm.model.dto.response.AuthResponse;
import komm.model.dto.response.ChallengeResponse;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.concurrent.CompletableFuture;

/**
 * Signs in to the hub. The password is used once, to tell the hub this computer's key; from then on every session is
 * opened by signing a challenge with it.
 */
@Slf4j
public class HubAuth {

    private final HttpClientWrapper httpClient;
    private final TokenManager tokenManager;
    private final DeviceStore store;

    private volatile DeviceKey key;
    /** Signed in with a key that was not saved: it is useless after this run. */
    private volatile boolean temporary;

    /** Called when the hub no longer knows this device: it was removed, or the password was reset. */
    @Setter
    private volatile Runnable onSignedOut = () -> {};

    public HubAuth(HttpClientWrapper httpClient, TokenManager tokenManager, DeviceStore store) {
        this.httpClient = httpClient;
        this.tokenManager = tokenManager;
        this.store = store;
    }

    /** The key of the signed-in device, which installations are logged into with too. */
    public DeviceKey deviceKey() {
        DeviceKey current = key;
        if (current == null) throw new IllegalStateException("Not signed in");
        return current;
    }

    /** @param remember keep the key, so the next start needs no password */
    public void login(String username, String password, boolean remember) throws Exception {
        try {
            DeviceKey fresh = DeviceKey.generate();
            // Without a keystore the key dies with the app, so the hub must not list it as a lasting one
            boolean keep = remember && store.usable();
            String nonce = challenge();
            AuthResponse session = httpClient.post("/api/auth/device/login",
                    new DeviceLoginRequest(username, password, fresh.publicKey(), DeviceStore.computerName(),
                            keep, nonce, sign(fresh, nonce)),
                    null, AuthResponse.class);
            key = fresh;
            temporary = !keep;
            tokenManager.setAccessToken(session.getAccessToken());
            tokenManager.setRenewal(this::openSession);
            if (keep) store.save(fresh);
            else store.delete();
            log.info("Login successful for user: {}", username);
        } catch (Exception e) {
            throw new RuntimeException("Login failed: " + e.getMessage(), e);
        }
    }

    /**
     * Signs in with the saved key.
     *
     * @return false when there is none
     */
    public boolean resume() throws Exception {
        DeviceKey saved = store.load().orElse(null);
        if (saved == null) return false;
        key = saved;
        temporary = false;
        tokenManager.setRenewal(this::openSession);
        openSession();
        return true;
    }

    /** A new session for this device. A network failure leaves the device signed in. */
    private void openSession() throws Exception {
        DeviceKey current = deviceKey();
        String nonce = challenge();
        try {
            AuthResponse session = httpClient.post("/api/auth/device/session",
                    new DeviceSessionRequest(current.publicKey(), nonce, sign(current, nonce)),
                    null, AuthResponse.class);
            tokenManager.setAccessToken(session.getAccessToken());
        } catch (HttpStatusException e) {
            if (e.getStatusCode() == 401) {
                key = null;
                store.delete();
                tokenManager.clearTokens();
                onSignedOut.run();
            }
            throw e;
        }
    }

    /**
     * For when the app closes: signs out only if the key dies with it. A saved key stays, also when the hub could not
     * be reached to sign in with it.
     */
    public CompletableFuture<Void> logoutIfTemporary() {
        return temporary ? logout() : CompletableFuture.completedFuture(null);
    }

    /** Signs this device out. The app forgets it at once, the returned future tells the hub. */
    public CompletableFuture<Void> logout() {
        DeviceKey current = key;
        key = null;
        tokenManager.clearTokens();
        if (current == null) return CompletableFuture.completedFuture(null);
        store.delete();
        return CompletableFuture.runAsync(() -> {
            try {
                String nonce = challenge();
                httpClient.post("/api/auth/device/logout",
                        new DeviceSessionRequest(current.publicKey(), nonce, sign(current, nonce)), null, Void.class);
                log.info("Logged out successfully");
            } catch (Exception e) {
                log.warn("Could not tell the hub about the logout: {}", e.getMessage());
            }
        }, task -> Thread.ofVirtual().start(task));
    }

    private String challenge() throws Exception {
        return httpClient.post("/api/auth/device/challenge", null, null, ChallengeResponse.class).getNonce();
    }

    // The hub builds the same text, see its DeviceService.
    private static String sign(DeviceKey key, String nonce) throws GeneralSecurityException {
        return key.sign(String.join("\n", "komm-hub-login-v1", nonce, key.publicKey())
                .getBytes(StandardCharsets.UTF_8));
    }

    public void verifyEmail(String email, String code, String password) throws Exception {
        VerifyEmailRequest request = VerifyEmailRequest.builder()
                .email(email)
                .code(code)
                .password(password)
                .build();
        httpClient.post("/api/auth/verify-email", request, null, Void.class);
        log.info("Email verified for: {}", email);
    }

    public void resendVerification(String email) throws Exception {
        ResendVerificationRequest request = ResendVerificationRequest.builder()
                .email(email)
                .build();
        httpClient.post("/api/auth/resend-verification", request, null, Void.class);
        log.info("Verification resend requested for: {}", email);
    }
}
