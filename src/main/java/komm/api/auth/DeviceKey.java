package komm.api.auth;

import java.security.*;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;

/**
 * The key this computer signs in with. The hub knows the public half; the private half signs the hub's and the
 * installations' challenges and is never sent anywhere.
 */
public final class DeviceKey {

    private final KeyPair keys;

    private DeviceKey(KeyPair keys) {
        this.keys = keys;
    }

    public static DeviceKey generate() {
        try {
            return new DeviceKey(KeyPairGenerator.getInstance("Ed25519").generateKeyPair());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Ed25519 is not available", e);
        }
    }

    /** From the text {@link #stored()} gave. */
    static DeviceKey fromStored(String text) throws GeneralSecurityException {
        String[] parts = text.split("\\.", 2);
        if (parts.length != 2) throw new GeneralSecurityException("Not a device key");
        KeyFactory factory = KeyFactory.getInstance("Ed25519");
        Base64.Decoder base64 = Base64.getDecoder();
        return new DeviceKey(new KeyPair(
                factory.generatePublic(new X509EncodedKeySpec(base64.decode(parts[1]))),
                factory.generatePrivate(new PKCS8EncodedKeySpec(base64.decode(parts[0])))));
    }

    /** Both halves, for the OS keystore only. */
    String stored() {
        return Base64.getEncoder().encodeToString(keys.getPrivate().getEncoded()) + "." + publicKey();
    }

    /** Base64 of the X.509-encoded public key. */
    public String publicKey() {
        return Base64.getEncoder().encodeToString(keys.getPublic().getEncoded());
    }

    public String sign(byte[] message) throws GeneralSecurityException {
        Signature signature = Signature.getInstance("Ed25519");
        signature.initSign(keys.getPrivate());
        signature.update(message);
        return Base64.getEncoder().encodeToString(signature.sign());
    }
}
