package de.drremote.dsp408.cloud.fixture;

import de.drremote.dsp408.cloud.api.BridgeCredentials;
import de.drremote.dsp408.cloud.api.CloudAccess;
import de.drremote.dsp408.cloud.api.CloudException;
import de.drremote.dsp408.cloud.api.CloudModels.Bridge;
import de.drremote.dsp408.cloud.api.CloudModels.Credential;
import org.osgi.framework.BundleActivator;
import org.osgi.framework.BundleContext;
import org.osgi.framework.ServiceRegistration;
import org.osgi.framework.ServiceReference;
import org.osgi.service.component.runtime.ServiceComponentRuntime;
import org.osgi.service.component.runtime.dto.ComponentConfigurationDTO;

import java.util.Hashtable;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** TEST FIXTURE ONLY: ephemeral credentials for the disposable loopback Karaf smoke. */
public final class FixtureCredentials implements BundleActivator, CloudAccess, BridgeCredentials {
    private static final UUID OWNER = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private final Map<UUID, Binding> bindings = new ConcurrentHashMap<>();
    private ServiceRegistration<?> registration;
    private ServiceReference<ServiceComponentRuntime> runtimeReference;
    private ServiceComponentRuntime runtime;

    @Override
    public void start(BundleContext context) {
        runtimeReference = context.getServiceReference(ServiceComponentRuntime.class);
        runtime = runtimeReference == null ? null : context.getService(runtimeReference);
        if (runtime == null) throw new IllegalStateException("The smoke requires a component runtime");
        Hashtable<String, Object> properties = new Hashtable<>();
        properties.put("fixture.only", "true");
        registration = context.registerService(new String[]{CloudAccess.class.getName(),
                BridgeCredentials.class.getName()}, this, properties);
    }

    @Override
    public void stop(BundleContext context) {
        if (registration != null) registration.unregister();
        if (runtimeReference != null) context.ungetService(runtimeReference);
        bindings.clear();
    }

    @Override
    public UUID account(String token) {
        if (!"fixture-owner-token".equals(token)) throw rejected();
        return OWNER;
    }

    @Override
    public Credential issue(UUID bridgeId, UUID installId, UUID ownerId, String label) {
        if (!OWNER.equals(ownerId)) throw rejected();
        UUID credentialId = UUID.randomUUID();
        String token = "fixture-machine-" + UUID.randomUUID();
        bindings.put(credentialId, new Binding(bridgeId, installId, ownerId, token));
        return new Credential(credentialId, token);
    }

    @Override
    public void validate(String token, Bridge bridge) {
        Binding binding = bridge == null ? null : bindings.get(bridge.credentialId());
        if (binding == null || !binding.token.equals(token) || !binding.bridgeId.equals(bridge.id())
                || !binding.installId.equals(bridge.installId()) || !binding.ownerId.equals(bridge.ownerId()))
            throw rejected();
        // Publish actual SCR state, avoiding shell formatters that hide DTO state in batch mode.
        Hashtable<String, Object> properties = new Hashtable<>();
        properties.put("fixture.only", "true");
        for (var description : runtime.getComponentDescriptionDTOs()) {
            if (!description.name.startsWith("de.drremote.dsp408.cloud.")) continue;
            for (ComponentConfigurationDTO configuration : runtime.getComponentConfigurationDTOs(description))
                properties.put("fixture.ds." + description.name, configuration.state);
        }
        registration.setProperties(properties);
    }

    @Override
    public void revoke(UUID credentialId) {
        bindings.remove(credentialId);
    }

    private static CloudException rejected() {
        return new CloudException(401, "fixture_unauthorized", "Fixture authentication required");
    }

    private record Binding(UUID bridgeId, UUID installId, UUID ownerId, String token) {
        @Override public String toString() { return "FixtureBinding[credential=<redacted>]"; }
    }
}
