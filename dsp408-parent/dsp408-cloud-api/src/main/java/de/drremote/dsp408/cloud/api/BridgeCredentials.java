package de.drremote.dsp408.cloud.api;
import java.util.UUID;
import de.drremote.dsp408.cloud.api.CloudModels.*;
/** Implemented by the DrRemote IAM adapter, never by the device protocol layer. */
public interface BridgeCredentials {
    Credential issue(UUID bridgeId, UUID installId, UUID ownerId, String label);
    void validate(String token, Bridge bridge);
    void revoke(UUID credentialId);
}
