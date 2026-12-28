package komm.model.dto.request;

import lombok.AllArgsConstructor;
import lombok.Data;

@Data
@AllArgsConstructor
public class DeviceSessionRequest {
    private String publicKey;
    private String nonce;
    private String signature;
}
