package komm.webrtc.e2ee;

import java.util.UUID;

/**
 * Who is who in a call. The installation relays the key exchange, so nothing it says about the sender of a key is
 * taken on trust: the sender proves it with their device key, which the hub knows.
 */
public interface VoiceIdentity {

    /** Our proof that a call key is ours. */
    record Proof(String deviceKey, String signature) {}

    Proof sign(String callKey);

    /**
     * Whether {@code proof} shows that {@code callKey} comes from {@code userId}, a member of this server.
     *
     * @throws Exception if that cannot be checked right now
     */
    boolean verify(UUID userId, String callKey, Proof proof) throws Exception;

    /** Whether the user is shown in the channel: nobody who isn't gets our key. */
    boolean isListed(UUID userId);

    /** {@code userId} could not be confirmed and is left out of the call. */
    void rejected(UUID userId);
}
