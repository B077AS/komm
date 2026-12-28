package komm.webrtc.e2ee;

import komm.api.auth.DeviceKey;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * {@link VoiceIdentity} from Ed25519 device keys: a call key is signed together with the installation, server, channel
 * and user it is for, and checked against the device keys the hub has for that user. One per call.
 */
public final class DeviceVoiceIdentity implements VoiceIdentity {

    /** The device keys the hub has for a member of the call's server, empty for anybody else. */
    @FunctionalInterface
    public interface Directory {
        Set<String> deviceKeys(UUID userId) throws Exception;
    }

    private final DeviceKey device;
    private final UUID installationId;
    private final UUID serverId;
    private final UUID channelId;
    private final UUID selfId;
    private final Directory directory;
    private final Predicate<UUID> listed;
    private final Consumer<UUID> onRejected;
    private final Map<UUID, Set<String>> known = new ConcurrentHashMap<>();

    public DeviceVoiceIdentity(DeviceKey device, UUID installationId, UUID serverId, UUID channelId, UUID selfId,
                               Directory directory, Predicate<UUID> listed, Consumer<UUID> onRejected) {
        this.device = device;
        this.installationId = installationId;
        this.serverId = serverId;
        this.channelId = channelId;
        this.selfId = selfId;
        this.directory = directory;
        this.listed = listed;
        this.onRejected = onRejected;
    }

    @Override
    public Proof sign(String callKey) {
        try {
            return new Proof(device.publicKey(), device.sign(statement(selfId, callKey)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Could not sign the call key", e);
        }
    }

    @Override
    public boolean verify(UUID userId, String callKey, Proof proof) throws Exception {
        if (proof.deviceKey() == null || proof.signature() == null) return false;
        Set<String> keys = known.get(userId);
        if (keys == null || !keys.contains(proof.deviceKey())) {
            // Also when they signed in on another computer since we last asked
            keys = directory.deviceKeys(userId);
            known.put(userId, keys);
        }
        return keys.contains(proof.deviceKey()) && signed(userId, callKey, proof);
    }

    @Override
    public boolean isListed(UUID userId) {
        return listed.test(userId);
    }

    @Override
    public void rejected(UUID userId) {
        onRejected.accept(userId);
    }

    private boolean signed(UUID userId, String callKey, Proof proof) {
        try {
            Base64.Decoder base64 = Base64.getDecoder();
            Signature verifier = Signature.getInstance("Ed25519");
            verifier.initVerify(KeyFactory.getInstance("Ed25519")
                    .generatePublic(new X509EncodedKeySpec(base64.decode(proof.deviceKey()))));
            verifier.update(statement(userId, callKey));
            return verifier.verify(base64.decode(proof.signature()));
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            return false;
        }
    }

    private byte[] statement(UUID userId, String callKey) {
        return String.join("\n", "komm-e2ee-identity-v1", installationId.toString(), serverId.toString(),
                channelId.toString(), userId.toString(), callKey).getBytes(StandardCharsets.UTF_8);
    }
}
