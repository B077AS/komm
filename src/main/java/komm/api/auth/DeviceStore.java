package komm.api.auth;

import io.github.b077as.jolt.credentials.CredentialStore;
import io.github.b077as.jolt.credentials.CredentialStoreException;
import lombok.extern.slf4j.Slf4j;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.security.GeneralSecurityException;
import java.util.Optional;

/**
 * Keeps the device key in the operating system's keystore (Windows Credential Manager, Linux Secret Service). Where
 * there is none, nothing is saved and the password is asked at every start. LinkageError is caught too: without
 * libsecret, jolt-credentials 0.5.3 fails while initialising a class instead of throwing its own exception. Calls can block, keep them off the UI thread.
 */
@Slf4j
public class DeviceStore {

    private static final String SERVICE = "com.kommvoice.komm";

    private final String service;
    /** One key per hub. */
    private final String account;

    public DeviceStore(String hubUrl) {
        this(SERVICE, hubUrl);
    }

    DeviceStore(String service, String hubUrl) {
        this.service = service;
        String authority = URI.create(hubUrl).getAuthority();
        this.account = authority != null ? authority : "hub";
    }

    /** Whether a key saved now would still be there at the next start. */
    public boolean usable() {
        try {
            CredentialStore.open(service).get(account);
            return true;
        } catch (CredentialStoreException | LinkageError e) {
            return false;
        }
    }

    public Optional<DeviceKey> load() {
        try {
            Optional<String> saved = CredentialStore.open(service).get(account);
            return saved.isPresent() ? Optional.of(DeviceKey.fromStored(saved.get())) : Optional.empty();
        } catch (CredentialStoreException | LinkageError e) {
            log.warn("Could not read the keystore: {}", e.getMessage());
            return Optional.empty();
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            log.warn("The saved device key is unreadable, forgetting it: {}", e.getMessage());
            delete();
            return Optional.empty();
        }
    }

    public void save(DeviceKey key) {
        try {
            CredentialStore.open(service).put(account, key.stored());
        } catch (CredentialStoreException | LinkageError e) {
            log.warn("Could not save to the keystore, the password will be asked again: {}", e.getMessage());
        }
    }

    public void delete() {
        try {
            CredentialStore.open(service).delete(account);
        } catch (CredentialStoreException | LinkageError e) {
            log.warn("Could not remove the device key from the keystore: {}", e.getMessage());
        }
    }

    /** What the account page calls this computer. */
    static String computerName() {
        String name = System.getenv("COMPUTERNAME");
        if (name == null || name.isBlank()) {
            try {
                name = InetAddress.getLocalHost().getHostName();
            } catch (UnknownHostException e) {
                name = "";
            }
        }
        String os = System.getProperty("os.name", "");
        return name.isBlank() ? os : name + " (" + os + ")";
    }
}
