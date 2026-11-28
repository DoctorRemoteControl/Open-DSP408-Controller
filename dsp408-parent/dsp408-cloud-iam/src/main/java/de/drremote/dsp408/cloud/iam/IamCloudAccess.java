package de.drremote.dsp408.cloud.iam;

import de.drremote.dsp408.cloud.api.BridgeCredentials;
import de.drremote.dsp408.cloud.api.CloudAccess;
import de.drremote.dsp408.cloud.api.CloudException;
import de.drremote.dsp408.cloud.api.CloudModels.Bridge;
import de.drremote.dsp408.cloud.api.CloudModels.Credential;
import de.drremote.iam.contracts.api.identity.IamIdentityApi;
import de.drremote.iam.contracts.api.identity.IdentityView;
import de.drremote.iam.device.api.CreateDeviceCredentialCommand;
import de.drremote.iam.device.api.DeviceCredentialService;
import de.drremote.iam.device.api.DeviceCredentialValidation;
import de.drremote.iam.device.api.DeviceCredentialView;
import de.drremote.iam.device.api.IssuedDeviceCredential;
import de.drremote.tokengen.api.TokenStatus;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Adapts the shared IAM services without implementing token verification or persistence. */
@Component(service = {CloudAccess.class, BridgeCredentials.class})
public final class IamCloudAccess implements CloudAccess, BridgeCredentials {
    private static final String REALM = "dsp408-cloud";
    private static final List<String> SCOPES = List.of("dsp408.bridge");

    @Reference
    private IamIdentityApi identities;

    @Reference
    private DeviceCredentialService devices;

    public IamCloudAccess() { }

    public IamCloudAccess(IamIdentityApi identities, DeviceCredentialService devices) {
        this.identities = identities;
        this.devices = devices;
    }

    @Override
    public UUID account(String token) {
        if (missing(token)) throw unauthorized();
        IamIdentityApi service = identities;
        if (service == null) throw unavailable();
        Optional<IdentityView> resolved;
        try {
            resolved = service.resolve(token);
        } catch (RuntimeException failure) {
            // IAM failures may include credentials in their messages and causes.
            throw unavailable();
        }
        if (resolved == null || resolved.isEmpty() || resolved.get().id() == null) throw unauthorized();
        return resolved.get().id();
    }

    @Override
    public Credential issue(UUID bridge, UUID install, UUID owner, String label) {
        DeviceCredentialService service = deviceService();
        IssuedDeviceCredential issued;
        try {
            issued = service.issue(new CreateDeviceCredentialCommand(REALM, bridge.toString(),
                    install.toString(), owner.toString(), label, SCOPES, null, owner.toString()));
        } catch (RuntimeException failure) {
            throw unavailable();
        }
        if (issued == null || missing(issued.token()) || issued.credential() == null
                || issued.credential().id() == null
                || !bound(issued.credential(), bridge, install, owner)) throw unavailable();
        return new Credential(issued.credential().id(), issued.token());
    }

    @Override
    public void validate(String token, Bridge bridge) {
        if (missing(token) || bridge == null || bridge.id() == null || bridge.ownerId() == null
                || bridge.installId() == null || bridge.credentialId() == null) throw unauthorized();
        DeviceCredentialService service = deviceService();
        DeviceCredentialValidation result;
        try {
            result = service.validate(token, REALM, bridge.id().toString(), bridge.installId().toString(), SCOPES);
        } catch (RuntimeException failure) {
            throw unavailable();
        }
        if (result == null || !result.valid() || result.credential() == null
                || !bridge.credentialId().equals(result.credential().id())
                || !bound(result.credential(), bridge.id(), bridge.installId(), bridge.ownerId())) throw unauthorized();
    }

    @Override
    public void revoke(UUID credentialId) {
        DeviceCredentialService service = deviceService();
        try {
            service.revoke(credentialId, "DSP408 cloud bridge removed");
        } catch (RuntimeException failure) {
            throw unavailable();
        }
    }

    private DeviceCredentialService deviceService() {
        DeviceCredentialService service = devices;
        if (service == null) throw unavailable();
        return service;
    }

    private static boolean bound(DeviceCredentialView credential, UUID bridge, UUID install, UUID owner) {
        return REALM.equals(credential.realm()) && bridge.toString().equals(credential.deviceId())
                && install.toString().equals(credential.installId()) && owner.toString().equals(credential.siteId())
                && credential.scopes() != null && credential.scopes().containsAll(SCOPES)
                && credential.status() == TokenStatus.ACTIVE && credential.revokedAt() == null
                && (credential.expiresAt() == null || credential.expiresAt().isAfter(Instant.now()));
    }

    private static boolean missing(String value) {
        return value == null || value.isBlank();
    }

    private static CloudException unauthorized() {
        return new CloudException(401, "UNAUTHORIZED", "Authentication required");
    }

    private static CloudException unavailable() {
        return new CloudException(503, "IAM_UNAVAILABLE", "Authentication service unavailable");
    }
}
