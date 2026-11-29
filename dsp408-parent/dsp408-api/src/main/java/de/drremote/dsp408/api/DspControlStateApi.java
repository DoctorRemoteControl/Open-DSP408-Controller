package de.drremote.dsp408.api;

/** Additive cached-state and optimistic-concurrency contract for live clients. */
public interface DspControlStateApi {
    default ControlStateDto getControlState() {
        throw new UnsupportedOperationException("This provider does not support control state snapshots.");
    }

    default java.util.List<UsbProcessingRowDto> readUsbProcessing(String channel, String operation) throws Exception {
        throw new UnsupportedOperationException("USB processing readback unavailable");
    }

    default UsbProcessingRowDto editUsbProcessing(String channel, String operation, int band, String revision,
            String etag, java.util.Map<String, Double> values) throws Exception {
        throw new UnsupportedOperationException("USB processing edits unavailable");
    }

    /** An exact strong tag is checked after bounded admission, immediately before transmission. */
    default ParameterWriteResultDto writeParameterConditional(ParameterWriteRequestDto request,
            String expectedEtag, boolean interactive) throws Exception {
        throw new UnsupportedOperationException("This provider does not support conditional parameter writes.");
    }
}
