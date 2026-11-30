package de.drremote.dsp408controller.core.service;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import de.drremote.dsp408.api.DspDbInput;
import de.drremote.dsp408.usb.hid.DspUsbTransport;
import de.drremote.dsp408controller.core.codec.DspCodecRegistry;
import de.drremote.dsp408controller.core.library.ClassicMeterOnlyProfile;
import de.drremote.dsp408controller.core.library.DspFieldLocation;
import de.drremote.dsp408controller.core.library.DspLibrary;
import de.drremote.dsp408controller.core.library.DspMuteReadEvidence;
import de.drremote.dsp408controller.core.library.DspWriteCapabilities.Operation;
import de.drremote.dsp408controller.core.library.MiniUsbProfile;
import de.drremote.dsp408controller.core.net.DspClient;
import de.drremote.dsp408controller.core.protocol.DspChannel;

/** Immutable, RAM-only capabilities for one captured device identity and library. */
public final class DspParameterCatalog {
    private final DspLibrary library;
    private final String deviceVersion;
    private final boolean connected;
    private final boolean recognized;
    private final boolean usb;
    private final boolean miniLinksWritable;
    private final List<DspParameterCapability> parameters;

    DspParameterCatalog(DspLibrary library, String deviceVersion, boolean connected) {
        this(library, deviceVersion, connected, false);
    }

    DspParameterCatalog(DspLibrary library, String deviceVersion, boolean connected, boolean usb) {
        this(library, deviceVersion, connected, usb, usb && DspUsbTransport.supportsOut8GainOnHost());
    }

    DspParameterCatalog(DspLibrary library, String deviceVersion, boolean connected, boolean usb,
                        boolean usbGainWritesSupported) {
        this(library, deviceVersion, connected, usb, usbGainWritesSupported, false);
    }

    DspParameterCatalog(DspLibrary library, String deviceVersion, boolean connected, boolean usb,
                        boolean usbGainWritesSupported, boolean miniLinksWritable) {
        this.miniLinksWritable = miniLinksWritable;
        this.library = Objects.requireNonNull(library);
        this.usb = usb;
        this.deviceVersion = deviceVersion;
        this.connected = connected;
        recognized = miniUsbProfile() || recognizedLibrary(deviceVersion, library);
        List<DspParameterCapability> entries = new ArrayList<>();
        for (DspChannel channel : DspChannel.values()) {
            for (DspParameter parameter : DspParameter.values()) {
                entries.add(describe(channel, parameter, usbGainWritesSupported));
            }
        }
        parameters = List.copyOf(entries);
    }

    static boolean recognizedLibrary(String version, DspLibrary library) {
        return ("DSP408 V0104".equals(version) && "dsp408_field_library".equals(library.libraryType()))
                || ("FIR408 V0113P".equals(version) && "dsp408_fir_field_library".equals(library.libraryType()));
    }

    public String deviceVersion() { return deviceVersion; }
    public String libraryType() { return library.libraryType(); }
    public boolean connected() { return connected; }
    public boolean firmwareRecognized() { return recognized; }
    public boolean requiresWriteVerification() { return usb; }
    public boolean miniUsbProfile() { return usb && MiniUsbProfile.matches(deviceVersion); }

    public boolean channelLinksWritable() {
        if (miniUsbProfile()) return connected && miniLinksWritable;
        return connected && !usb && DspClient.supportsChannelLinkWrite(deviceVersion)
                && DspClient.supportsChannelLinkReadback(deviceVersion, library.hasFirFeatures());
    }

    public boolean compactScalarLanProfile() {
        return !usb && !library.hasFirFeatures() && ClassicMeterOnlyProfile.forScalarVersion(deviceVersion) != null;
    }

    public boolean supportsCompactScalar(DspChannel channel, DspParameter parameter) {
        return compactScalarLanProfile() && parameter != null && parameter != DspParameter.PHASE
                && ClassicMeterOnlyProfile.forScalarVersion(deviceVersion).channels().contains(channel);
    }
    public List<DspParameterCapability> parameters() { return parameters; }

    public DspParameterCapability capability(DspChannel channel, DspParameter parameter) {
        Objects.requireNonNull(channel, "channel");
        Objects.requireNonNull(parameter, "parameter");
        return parameters.get(channel.index() * DspParameter.values().length + parameter.ordinal());
    }

    /** Validates before encoding; normalization follows the existing wire codec exactly. */
    public Object normalize(DspParameter parameter, Object value) {
        if (parameter == null) throw new IllegalArgumentException("Parameter is required");
        if (parameter == DspParameter.MUTE || parameter == DspParameter.PHASE) {
            if (!(value instanceof Boolean)) throw new IllegalArgumentException(parameter.id() + " requires a boolean");
            return value;
        }
        if (!(value instanceof Number number)) throw new IllegalArgumentException(parameter.id() + " requires a number");
        double numeric = parameter == DspParameter.GAIN && number instanceof BigDecimal exact
                ? DspDbInput.CHANNEL.forService(exact) : number.doubleValue();
        double minimum = parameter == DspParameter.GAIN ? -60.0 : 0.0;
        double maximum = parameter == DspParameter.GAIN ? 12.0 : 680.0;
        if (!Double.isFinite(numeric) || numeric < minimum || numeric > maximum) {
            throw new IllegalArgumentException(parameter.id() + " must be finite and within [" + minimum + ", " + maximum + "]");
        }
        var codec = parameter == DspParameter.GAIN ? DspCodecRegistry.gain() : DspCodecRegistry.delayMs();
        int raw = parameter == DspParameter.DELAY && ("DSP408 V0104".equals(deviceVersion) || compactScalarLanProfile())
                ? (int) (numeric * 96.0) : codec.doubleToRaw(numeric);
        return codec.rawToDouble(raw);
    }

    DspLibrary library() { return library; }

    DspFieldLocation readLocation(DspChannel channel, DspParameter parameter) {
        for (int block = 0; block <= library.maxParameterBlockIndex(); block++) {
            List<DspFieldLocation> locations = switch (parameter) {
                case GAIN -> library.gainReadLocationsForBlock(block);
                case PHASE -> library.phaseReadLocationsForBlock(block);
                case DELAY -> library.delayReadLocationsForBlock(block);
                case MUTE -> List.of();
            };
            for (DspFieldLocation location : locations) {
                if (location.channel() == channel) return location;
            }
        }
        return null;
    }

    private DspParameterCapability describe(DspChannel channel, DspParameter parameter,
                                            boolean usbGainWritesSupported) {
        if (miniUsbProfile()) {
            boolean readable = MiniUsbProfile.channels().contains(channel)
                    && (parameter != DspParameter.DELAY || channel.index() >= DspChannel.OUT_1.index());
            return new DspParameterCapability(parameter, channel,
                    parameter == DspParameter.GAIN || parameter == DspParameter.DELAY ? "number" : "boolean",
                    parameter == DspParameter.GAIN ? "dB" : parameter == DspParameter.DELAY ? "ms" : null,
                    null, null, List.of(), false, readable, "unavailable", readable ? "observed" : "unavailable",
                    readable ? "Mini USB provides read access" : "This setting is unavailable on the Mini channel");
        }
        boolean meterOnly = ClassicMeterOnlyProfile.forVersion(deviceVersion) != null;
        boolean writeMapped = parameter != DspParameter.PHASE || library.writeCapabilities().supports(Operation.PHASE, channel);
        boolean readMapped = parameter == DspParameter.MUTE
                ? DspMuteReadEvidence.supports(library, channel, deviceVersion) : readLocation(channel, parameter) != null;
        boolean usbWriteVerified = usbGainWritesSupported && DspUsbTransport.OUT8_GAIN_FIRMWARE.equals(deviceVersion)
                && parameter == DspParameter.GAIN;
        boolean compactScalar = supportsCompactScalar(channel, parameter);
        boolean writable = connected && (compactScalar || recognized && writeMapped && (!usb || usbWriteVerified && readMapped));
        boolean inferredRead = (parameter == DspParameter.MUTE && library.hasFirFeatures())
                || (parameter == DspParameter.DELAY && "dsp408_field_library".equals(library.libraryType())
                && (channel == DspChannel.IN_B || channel == DspChannel.IN_C));
        String readEvidence = compactScalar ? "observed" : meterOnly ? "unavailable" : readMapped ? "observed" : inferredRead ? "inferred" : "unavailable";
        String writeEvidence = compactScalar ? "observed" : meterOnly ? "unavailable" : writeEvidence(channel, parameter, usbWriteVerified);
        String reason = !connected ? "DSP is disconnected"
                : compactScalar ? null
                : meterOnly ? "This parameter is unavailable on the restricted session"
                : !recognized ? "Firmware identity and library are not a recognized profile"
                : usb && !usbGainWritesSupported ? "USB writes are unavailable on this host"
                : usb && !usbWriteVerified ? "USB scalar writes are available for FIR408 V0113P gain"
                : !writeMapped ? "Write mapping is not confirmed"
                : !readMapped ? "Readback mapping is not confirmed for this channel" : null;
        return switch (parameter) {
            case GAIN -> new DspParameterCapability(parameter, channel, "number", "dB", -60.0, 12.0,
                    List.of(new DspParameterStep(-60, -20, .5), new DspParameterStep(-20, 12, .1)),
                    writable, compactScalar || recognized && readMapped, writeEvidence, readEvidence, reason);
            case DELAY -> new DspParameterCapability(parameter, channel, "number", "ms", 0.0, 680.0,
                    List.of(new DspParameterStep(0, 680, 1.0 / 96.0)),
                    writable, compactScalar || recognized && readMapped, writeEvidence, readEvidence, reason);
            case MUTE, PHASE -> new DspParameterCapability(parameter, channel, "boolean", null, null, null,
                    List.of(), writable, compactScalar || recognized && readMapped, writeEvidence, readEvidence, reason);
        };
    }

    private String writeEvidence(DspChannel channel, DspParameter parameter, boolean usbWriteVerified) {
        if (usb) {
            if (!usbWriteVerified) return "unavailable";
            return channel == DspChannel.OUT_8 ? "observed" : "observed_layout_with_linear_channel_mapping";
        }
        if (library.hasFirFeatures()) return "observed_layout_with_linear_channel_mapping";
        if (parameter == DspParameter.DELAY) {
            return channel == DspChannel.IN_A || channel == DspChannel.OUT_8 ? "observed" : "inferred_linear_channel_mapping";
        }
        return channel.index() < 4 ? "observed" : "documented_channel_mapping";
    }
}
