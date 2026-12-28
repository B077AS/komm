package komm.api.auth;

import komm.api.HttpStatusException;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;

/**
 * The session token of a hub or installation connection. Sessions aren't refreshed: when one has ended, the next is
 * opened by signing a new challenge.
 */
@Slf4j
public class TokenManager {

    @Getter
    private volatile String accessToken;

    @Setter
    private volatile Renewal renewal;

    @FunctionalInterface
    public interface Renewal {
        void renew() throws Exception;
    }

    public synchronized void refreshAccessToken() throws Exception {
        Renewal current = renewal;
        if (current == null) {
            throw new IllegalStateException("Not signed in");
        }
        current.renew();
    }

    public <T> T executeWithRetry(RequestSupplier<T> requestSupplier) throws Exception {
        String used = accessToken;
        try {
            return requestSupplier.get();
        } catch (HttpStatusException e) {
            if (!e.isExpiredToken()) throw e;
            synchronized (this) {
                // Somebody else may have renewed it meanwhile; another session would end that one
                if (used == null || used.equals(accessToken)) {
                    try {
                        refreshAccessToken();
                    } catch (Exception renewalError) {
                        throw new RuntimeException("Session expired. Please login again.", renewalError);
                    }
                }
            }
            try {
                return requestSupplier.get();
            } catch (Exception retryError) {
                throw new RuntimeException("Request failed after signing in again.", retryError);
            }
        }
    }

    public void setAccessToken(String accessToken) {
        this.accessToken = accessToken;
    }

    public boolean isLoggedIn() {
        return accessToken != null;
    }

    public void clearTokens() {
        this.accessToken = null;
        this.renewal = null;
    }

    @FunctionalInterface
    public interface RequestSupplier<T> {
        T get() throws Exception;
    }
}
