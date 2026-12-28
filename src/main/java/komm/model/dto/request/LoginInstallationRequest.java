package komm.model.dto.request;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.UUID;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class LoginInstallationRequest {
    private UUID userId;
    private UUID serverId;
    private String publicKey;
    private String nonce;
    private String signature;
}
