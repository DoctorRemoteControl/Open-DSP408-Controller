package de.drremote.dsp408.cloud.bridge;

import de.drremote.dsp408.api.DspService;
import java.net.URI;
import java.util.UUID;
import org.osgi.service.component.annotations.*;
import org.osgi.service.metatype.annotations.*;

/** A required ConfigAdmin entry and enabled=true opt in to outgoing cloud traffic. */
@Component(service = {}, immediate = true, configurationPolicy = ConfigurationPolicy.REQUIRE,
        configurationPid = "de.drremote.dsp408.cloud.bridge")
@Designate(ocd = CloudBridgeComponent.Configuration.class)
public final class CloudBridgeComponent implements AutoCloseable {
    @ObjectClassDefinition(name = "DSP408 outgoing cloud bridge")
    public @interface Configuration {
        boolean enabled() default false;
        String endpoint() default "";
        String bridgeId() default "";
        String installId() default "";
        @AttributeDefinition(type = AttributeType.PASSWORD, description = "Machine credential; never a user account token.")
        String token() default "";
    }
    private final OutgoingBridge bridge;

    @Activate
    public CloudBridgeComponent(@Reference DspService dsp, Configuration configuration) {
        if (!configuration.enabled()) { bridge = null; return; }
        try {
            bridge = new OutgoingBridge(dsp, URI.create(configuration.endpoint()),
                    UUID.fromString(configuration.bridgeId()), UUID.fromString(configuration.installId()), configuration.token());
        } catch (RuntimeException failure) {
            // Parsing errors may otherwise include the original endpoint or credential.
            throw new IllegalArgumentException("Invalid outgoing cloud bridge configuration.");
        }
        bridge.start();
    }

    @Deactivate
    @Override public void close() { if (bridge != null) bridge.close(); }
}
