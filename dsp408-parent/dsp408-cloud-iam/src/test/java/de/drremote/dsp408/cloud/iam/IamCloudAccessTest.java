package de.drremote.dsp408.cloud.iam;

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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.*;

class IamCloudAccessTest {
    private static final UUID OWNER = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final UUID BRIDGE_ID = UUID.fromString("00000000-0000-0000-0000-000000000002");
    private static final UUID INSTALL = UUID.fromString("00000000-0000-0000-0000-000000000003");
    private static final UUID CREDENTIAL = UUID.fromString("00000000-0000-0000-0000-000000000004");
    private static final UUID OTHER = UUID.fromString("00000000-0000-0000-0000-000000000099");
    private static final String USER_TOKEN = "private-user-bearer-value";
    private static final String MACHINE_TOKEN = "private-machine-bearer-value";
    private static final Bridge BRIDGE = new Bridge(BRIDGE_ID, OWNER, INSTALL, "Studio", CREDENTIAL);

    @Test
    void resolvesOnlyTheVerifiedAccountId() {
        IamCloudAccess adapter = new IamCloudAccess(token -> {
            assertEquals(USER_TOKEN, token);
            return Optional.of(new IdentityView(OWNER, "operator@example.invalid",
                    Map.of("accountId", OTHER.toString()), Set.of("operator"), Set.of()));
        }, new DeviceService());
        assertEquals(OWNER, adapter.account(USER_TOKEN));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "\t\n"})
    void missingAccountTokenIsRejectedBeforeIam(String token) {
        assertRejected(() -> new IamCloudAccess(unexpectedIdentity(), new DeviceService()).account(token));
    }

    @Test
    void absentIdentityAndMissingAccountAreRejected() {
        assertRejected(() -> new IamCloudAccess(token -> Optional.empty(), new DeviceService()).account(USER_TOKEN));
        assertRejected(() -> new IamCloudAccess(token -> null, new DeviceService()).account(USER_TOKEN));
        assertRejected(() -> new IamCloudAccess(token -> Optional.of(
                new IdentityView(null, "operator@example.invalid", Map.of(), Set.of(), Set.of())),
                new DeviceService()).account(USER_TOKEN));
    }

    @Test
    void unavailableIdentityFailsClosedWithoutExposingTheToken() {
        assertUnavailable(() -> new IamCloudAccess(token -> {
            throw new IllegalStateException("backend failed with " + token);
        }, new DeviceService()).account(USER_TOKEN));
        assertUnavailable(() -> new IamCloudAccess(null, new DeviceService()).account(USER_TOKEN));
    }

    @Test
    void issuesCredentialBoundToOwnerBridgeInstallationAndExactScope() {
        DeviceService service = new DeviceService();
        Credential issued = adapter(service).issue(BRIDGE_ID, INSTALL, OWNER, "Studio");
        assertNotNull(issued);
        assertEquals(CREDENTIAL, issued.id());
        assertEquals(MACHINE_TOKEN, issued.token());
        assertFalse(issued.toString().contains(MACHINE_TOKEN));
        assertEquals(1, service.issues);
    }

    @Test
    void validatesWithTheRealmDeviceInstallationAndRequiredScope() {
        DeviceService service = new DeviceService();
        assertDoesNotThrow(() -> adapter(service).validate(MACHINE_TOKEN, BRIDGE));
        assertEquals(1, service.validations);
    }

    @ParameterizedTest
    @ValueSource(strings = {"id", "realm", "device", "install", "site", "scope", "null-scopes"})
    void rejectsWrongRegisteredCredentialOrReturnedMetadata(String field) {
        DeviceService service = new DeviceService();
        service.transform = value -> new DeviceCredentialView(
                field.equals("id") ? OTHER : value.id(),
                field.equals("realm") ? "other-cloud" : value.realm(),
                field.equals("device") ? OTHER.toString() : value.deviceId(),
                field.equals("install") ? OTHER.toString() : value.installId(),
                field.equals("site") ? OTHER.toString() : value.siteId(), value.label(),
                field.equals("scope") ? List.of("*") : field.equals("null-scopes") ? null : value.scopes(),
                value.tokenHint(), value.status(), value.issuedAt(), value.expiresAt(), value.usedAt(), value.revokedAt());
        assertRejected(() -> adapter(service).validate(MACHINE_TOKEN, BRIDGE));
    }

    @ParameterizedTest
    @ValueSource(strings = {"REVOKED", "EXPIRED", "WRONG_REALM", "WRONG_DEVICE", "WRONG_INSTALL", "MISSING_SCOPE", "INVALID"})
    void rejectsEveryNegativeIamValidation(String failureCode) {
        DeviceService service = new DeviceService();
        service.failureCode = failureCode;
        assertRejected(() -> adapter(service).validate(MACHINE_TOKEN, BRIDGE));
    }

    @Test
    void missingOrMalformedValidationCannotAuthorize() {
        DeviceService nullResult = new DeviceService();
        nullResult.nullValidation = true;
        assertRejected(() -> adapter(nullResult).validate(MACHINE_TOKEN, BRIDGE));
        DeviceService nullCredential = new DeviceService();
        nullCredential.transform = value -> null;
        assertRejected(() -> adapter(nullCredential).validate(MACHINE_TOKEN, BRIDGE));
    }

    @ParameterizedTest
    @ValueSource(strings = {"REVOKED", "EXPIRED", "USED", "missing-status", "past-expiry", "revoked-at"})
    void validFlagCannotOverrideInactiveOrExpiredReturnedCredential(String state) {
        DeviceService service = new DeviceService();
        service.transform = value -> new DeviceCredentialView(value.id(), value.realm(), value.deviceId(),
                value.installId(), value.siteId(), value.label(), value.scopes(), value.tokenHint(),
                switch (state) {
                    case "REVOKED" -> TokenStatus.REVOKED;
                    case "EXPIRED" -> TokenStatus.EXPIRED;
                    case "USED" -> TokenStatus.USED;
                    case "missing-status" -> null;
                    default -> TokenStatus.ACTIVE;
                }, value.issuedAt(), state.equals("past-expiry") ? Instant.EPOCH : value.expiresAt(),
                value.usedAt(), state.equals("revoked-at") ? Instant.EPOCH : null);
        assertRejected(() -> adapter(service).validate(MACHINE_TOKEN, BRIDGE));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "\t\n"})
    void missingMachineTokenNeverReachesIam(String token) {
        DeviceService service = new DeviceService();
        assertRejected(() -> adapter(service).validate(token, BRIDGE));
        assertEquals(0, service.validations);
    }

    @Test
    void incompleteRegisteredBridgeCannotAuthorize() {
        DeviceService service = new DeviceService();
        for (Bridge bridge : new Bridge[]{null,
                new Bridge(null, OWNER, INSTALL, "Studio", CREDENTIAL),
                new Bridge(BRIDGE_ID, null, INSTALL, "Studio", CREDENTIAL),
                new Bridge(BRIDGE_ID, OWNER, null, "Studio", CREDENTIAL),
                new Bridge(BRIDGE_ID, OWNER, INSTALL, "Studio", null)}) {
            assertRejected(() -> adapter(service).validate(MACHINE_TOKEN, bridge));
        }
        assertEquals(0, service.validations);
    }

    @Test
    void revocationUsesIamAndMakesFollowingValidationFail() {
        DeviceService service = new DeviceService();
        IamCloudAccess adapter = adapter(service);
        adapter.revoke(CREDENTIAL);
        assertRejected(() -> adapter.validate(MACHINE_TOKEN, BRIDGE));
        assertEquals(1, service.revocations);
    }

    @Test
    void unavailableDeviceServiceFailsClosedForEveryOperation() {
        DeviceService service = new DeviceService();
        service.failure = new IllegalStateException("backend failed with " + MACHINE_TOKEN);
        IamCloudAccess adapter = adapter(service);
        assertUnavailable(() -> adapter.issue(BRIDGE_ID, INSTALL, OWNER, "Studio"));
        assertUnavailable(() -> adapter.validate(MACHINE_TOKEN, BRIDGE));
        assertUnavailable(() -> adapter.revoke(CREDENTIAL));
        IamCloudAccess absent = adapter(null);
        assertUnavailable(() -> absent.issue(BRIDGE_ID, INSTALL, OWNER, "Studio"));
        assertUnavailable(() -> absent.validate(MACHINE_TOKEN, BRIDGE));
        assertUnavailable(() -> absent.revoke(CREDENTIAL));
    }

    @Test
    void malformedIssuedCredentialIsNeverReturned() {
        DeviceService noResult = new DeviceService();
        noResult.nullIssue = true;
        assertUnavailable(() -> adapter(noResult).issue(BRIDGE_ID, INSTALL, OWNER, "Studio"));
        DeviceService noToken = new DeviceService();
        noToken.issueToken = " ";
        assertUnavailable(() -> adapter(noToken).issue(BRIDGE_ID, INSTALL, OWNER, "Studio"));
        DeviceService wrongOwner = new DeviceService();
        wrongOwner.transform = value -> new DeviceCredentialView(value.id(), value.realm(), value.deviceId(),
                value.installId(), OTHER.toString(), value.label(), value.scopes(), value.tokenHint(),
                value.status(), value.issuedAt(), value.expiresAt(), value.usedAt(), value.revokedAt());
        assertUnavailable(() -> adapter(wrongOwner).issue(BRIDGE_ID, INSTALL, OWNER, "Studio"));
    }

    @Test
    void rejectedIamDiagnosticsAreNeverExposed() {
        DeviceService service = new DeviceService();
        service.failureCode = "rejected " + MACHINE_TOKEN;
        assertRejected(() -> adapter(service).validate(MACHINE_TOKEN, BRIDGE));
    }

    private static IamCloudAccess adapter(DeviceService service) {
        return new IamCloudAccess(unexpectedIdentity(), service);
    }

    private static IamIdentityApi unexpectedIdentity() {
        return token -> { throw new AssertionError("Identity service was unexpectedly called"); };
    }

    private static void assertRejected(org.junit.jupiter.api.function.Executable call) {
        assertFailure(401, call);
    }

    private static void assertUnavailable(org.junit.jupiter.api.function.Executable call) {
        assertFailure(503, call);
    }

    private static void assertFailure(int status, org.junit.jupiter.api.function.Executable call) {
        CloudException error = assertThrows(CloudException.class, call);
        assertEquals(status, error.status());
        StringWriter diagnostic = new StringWriter();
        error.printStackTrace(new PrintWriter(diagnostic));
        assertFalse((diagnostic + error.code()).contains(USER_TOKEN));
        assertFalse((diagnostic + error.code()).contains(MACHINE_TOKEN));
        assertNull(error.getCause());
    }

    /** Strict external boundary: unexpected operations or weakened binding fail immediately. */
    private static final class DeviceService implements DeviceCredentialService {
        int issues;
        int validations;
        int revocations;
        String failureCode;
        RuntimeException failure;
        boolean nullValidation;
        boolean nullIssue;
        boolean revoked;
        String issueToken = MACHINE_TOKEN;
        UnaryOperator<DeviceCredentialView> transform = UnaryOperator.identity();

        @Override
        public IssuedDeviceCredential issue(CreateDeviceCredentialCommand command) {
            issues++;
            if (failure != null) throw failure;
            assertEquals("dsp408-cloud", command.realm());
            assertEquals(BRIDGE_ID.toString(), command.deviceId());
            assertEquals(INSTALL.toString(), command.installId());
            assertEquals(OWNER.toString(), command.siteId());
            assertEquals("Studio", command.label());
            assertEquals(List.of("dsp408.bridge"), command.scopes());
            assertEquals(OWNER.toString(), command.createdBy());
            return nullIssue ? null : new IssuedDeviceCredential(transform.apply(credential()), issueToken);
        }

        @Override
        public DeviceCredentialValidation validate(String token, String realm, String device,
                                                    String install, Collection<String> scopes) {
            validations++;
            if (failure != null) throw failure;
            assertEquals(MACHINE_TOKEN, token);
            assertEquals("dsp408-cloud", realm);
            assertEquals(BRIDGE_ID.toString(), device);
            assertEquals(INSTALL.toString(), install);
            assertEquals(List.of("dsp408.bridge"), List.copyOf(scopes));
            if (nullValidation) return null;
            if (revoked) return DeviceCredentialValidation.fail("REVOKED");
            return failureCode == null ? DeviceCredentialValidation.ok(transform.apply(credential()))
                    : DeviceCredentialValidation.fail(failureCode);
        }

        @Override
        public DeviceCredentialView revoke(UUID credentialId, String reason) {
            revocations++;
            if (failure != null) throw failure;
            assertEquals(CREDENTIAL, credentialId);
            assertNotNull(reason);
            assertFalse(reason.isBlank());
            revoked = true;
            return credential();
        }

        @Override
        public Optional<DeviceCredentialView> find(UUID id) { throw new AssertionError("find must not authorize"); }

        @Override
        public List<DeviceCredentialView> list(String realm, TokenStatus status, int limit, int offset) {
            throw new AssertionError("list must not authorize");
        }

        private DeviceCredentialView credential() {
            return new DeviceCredentialView(CREDENTIAL, "dsp408-cloud", BRIDGE_ID.toString(),
                    INSTALL.toString(), OWNER.toString(), "Studio", List.of("dsp408.bridge"), "safe-hint",
                    revoked ? TokenStatus.REVOKED : TokenStatus.ACTIVE, Instant.EPOCH,
                    Instant.parse("2099-01-01T00:00:00Z"), null, revoked ? Instant.EPOCH : null);
        }
    }
}
