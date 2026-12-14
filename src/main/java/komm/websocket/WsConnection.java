package komm.websocket;

import lombok.extern.slf4j.Slf4j;

import javax.net.ssl.SSLContext;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A client WebSocket connection on the JDK's own {@link java.net.http.WebSocket}.
 *
 * <p>Replaces the Tyrus (Jakarta WebSocket) client and the Grizzly transport under it: ~570
 * classes and a dozen pooled threads ({@code tyrus-*}, {@code Grizzly(*)}, selector runners)
 * that stayed loaded for the whole session, for three connections that only exchange JSON and
 * protobuf messages. The JDK client is already in the runtime (the REST calls use it).</p>
 *
 * <p>Semantics kept from the Tyrus client the app was written against:</p>
 * <ul>
 *   <li>{@link #connect} blocks until the handshake completes (or throws).</li>
 *   <li>Fragmented messages are reassembled; the listener only sees whole messages.</li>
 *   <li>{@link Listener#onClose} is called exactly once, also after an error or a local
 *       {@link #close()} (Tyrus called it after onError too; the JDK client does not).</li>
 *   <li>Sends may come from any thread at any time: they are queued one after another
 *       (the JDK client rejects a send while the previous one is still pending).</li>
 * </ul>
 * Callbacks run on the HTTP client's executor, one at a time per connection, never on the FX thread.
 */
@Slf4j
public final class WsConnection {

    /** Callbacks for one connection. Exceptions they throw are logged and swallowed. */
    public interface Listener {
        default void onOpen(WsConnection connection) {}
        default void onText(WsConnection connection, String text) {}
        default void onBinary(WsConnection connection, ByteBuffer data) {}
        default void onClose(WsConnection connection, int statusCode, String reason) {}
        default void onError(WsConnection connection, Throwable error) {}
    }

    private static final Duration HANDSHAKE_TIMEOUT = Duration.ofSeconds(30);
    private static final long SEND_TIMEOUT_S = 30;

    /** One HTTP client (one selector thread) per trust configuration, shared by all its connections. */
    private static final Map<Object, HttpClient> CLIENTS = new ConcurrentHashMap<>();
    private static final Object DEFAULT_TRUST = new Object();

    private static HttpClient client(SSLContext ssl) {
        return CLIENTS.computeIfAbsent(ssl != null ? ssl : DEFAULT_TRUST, k -> {
            HttpClient.Builder b = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15));
            if (ssl != null) b.sslContext(ssl);
            return b.build();
        });
    }

    private final String id = UUID.randomUUID().toString();
    private final Listener listener;
    private volatile WebSocket ws;
    private final AtomicBoolean closeNotified = new AtomicBoolean(false);
    private final Object sendLock = new Object();
    private CompletableFuture<?> lastSend = CompletableFuture.completedFuture(null); // guarded by sendLock

    private WsConnection(Listener listener) {
        this.listener = listener;
    }

    /**
     * Opens a connection and waits for the handshake.
     *
     * @param ssl     trust for wss (e.g. the hub-CA context for installations); null = platform default
     * @param headers extra handshake headers (e.g. Authorization); may be empty
     */
    public static WsConnection connect(URI uri, SSLContext ssl, Map<String, String> headers, Listener listener)
            throws Exception {
        WsConnection c = new WsConnection(listener);
        WebSocket.Builder b = client(ssl).newWebSocketBuilder().connectTimeout(HANDSHAKE_TIMEOUT);
        headers.forEach(b::header);
        try {
            c.ws = b.buildAsync(uri, c.new Adapter()).get(HANDSHAKE_TIMEOUT.toSeconds() + 5, TimeUnit.SECONDS);
        } catch (java.util.concurrent.ExecutionException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            throw cause instanceof Exception ex ? ex : new Exception(cause);
        }
        return c;
    }

    public String getId() { return id; }

    public boolean isOpen() {
        WebSocket w = ws;
        return w != null && !w.isOutputClosed() && !w.isInputClosed() && !closeNotified.get();
    }

    // ── Sending ───────────────────────────────────────────────────────────────

    /** Queues a text message; completes when it has been written. */
    public CompletableFuture<?> sendTextAsync(String text) {
        return enqueue(w -> w.sendText(text, true));
    }

    /** Queues a binary message; completes when it has been written. */
    public CompletableFuture<?> sendBinaryAsync(ByteBuffer data) {
        return enqueue(w -> w.sendBinary(data, true));
    }

    /** Sends a text message and waits until it has been written. */
    public void sendText(String text) throws Exception {
        sendTextAsync(text).get(SEND_TIMEOUT_S, TimeUnit.SECONDS);
    }

    /** Sends a binary message and waits until it has been written. */
    public void sendBinary(ByteBuffer data) throws Exception {
        sendBinaryAsync(data).get(SEND_TIMEOUT_S, TimeUnit.SECONDS);
    }

    private CompletableFuture<?> enqueue(java.util.function.Function<WebSocket, CompletableFuture<WebSocket>> send) {
        WebSocket w = ws;
        if (w == null || w.isOutputClosed()) {
            return CompletableFuture.failedFuture(new IllegalStateException("WebSocket is not open"));
        }
        synchronized (sendLock) {
            CompletableFuture<?> next = lastSend.handle((r, e) -> null).thenCompose(v -> send.apply(w));
            lastSend = next;
            return next;
        }
    }

    // ── Closing ───────────────────────────────────────────────────────────────

    /** Normal closure (1000). */
    public void close() {
        close(WebSocket.NORMAL_CLOSURE, "");
    }

    /**
     * Sends a Close frame (after any queued message) and returns without waiting for the peer;
     * the connection is torn down after a short grace period if the peer never answers.
     */
    public void close(int statusCode, String reason) {
        WebSocket w = ws;
        if (w == null) return;
        if (!w.isOutputClosed()) {
            synchronized (sendLock) {
                lastSend = lastSend.handle((r, e) -> null)
                        .thenCompose(v -> w.sendClose(statusCode, reason == null ? "" : reason));
                lastSend.orTimeout(5, TimeUnit.SECONDS).whenComplete((r, e) -> {
                    if (e != null) w.abort();
                    notifyClose(statusCode, reason);
                });
            }
        } else {
            w.abort();
            notifyClose(statusCode, reason);
        }
    }

    private void notifyClose(int code, String reason) {
        if (!closeNotified.compareAndSet(false, true)) return;
        try {
            listener.onClose(this, code, reason == null ? "" : reason);
        } catch (Throwable t) {
            log.warn("[WS] onClose handler failed", t);
        }
    }

    // ── JDK listener adapter ──────────────────────────────────────────────────

    private final class Adapter implements WebSocket.Listener {
        private final StringBuilder text = new StringBuilder();
        private ByteBuffer binary; // accumulates a fragmented binary message

        @Override
        public void onOpen(WebSocket webSocket) {
            ws = webSocket;
            try {
                listener.onOpen(WsConnection.this);
            } catch (Throwable t) {
                log.warn("[WS] onOpen handler failed", t);
            }
            webSocket.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            text.append(data);
            if (last) {
                String msg = text.toString();
                text.setLength(0);
                try {
                    listener.onText(WsConnection.this, msg);
                } catch (Throwable t) {
                    log.warn("[WS] text handler failed", t);
                }
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data, boolean last) {
            ByteBuffer whole;
            if (binary == null && last) {
                whole = data; // single-frame message: hand it over as is
            } else {
                ByteBuffer acc = binary == null ? ByteBuffer.allocate(Math.max(1024, data.remaining() * 2)) : binary;
                if (acc.remaining() < data.remaining()) {
                    ByteBuffer bigger = ByteBuffer.allocate(Math.max(acc.capacity() * 2, acc.position() + data.remaining()));
                    acc.flip();
                    bigger.put(acc);
                    acc = bigger;
                }
                acc.put(data);
                binary = acc;
                if (!last) {
                    webSocket.request(1);
                    return null;
                }
                whole = acc.flip();
                binary = null;
            }
            try {
                listener.onBinary(WsConnection.this, whole);
            } catch (Throwable t) {
                log.warn("[WS] binary handler failed", t);
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            notifyClose(statusCode, reason);
            return null; // the JDK client then answers with its own Close frame
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            try {
                listener.onError(WsConnection.this, error);
            } catch (Throwable t) {
                log.warn("[WS] onError handler failed", t);
            }
            notifyClose(1006, error.getMessage() != null ? error.getMessage() : error.toString());
        }
    }
}
