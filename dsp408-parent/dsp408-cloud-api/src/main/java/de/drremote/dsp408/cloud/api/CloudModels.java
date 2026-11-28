package de.drremote.dsp408.cloud.api;

import de.drremote.dsp408.api.*;
import java.util.List;
import java.util.UUID;

/** Wire records shared by the optional hosted backend and outgoing bridge. */
public final class CloudModels {
    private CloudModels() { }
    public record Bridge(UUID id, UUID ownerId, UUID installId, String name, UUID credentialId) { }
    public record Enrollment(Bridge bridge, String token) {
        @Override public String toString() { return "Enrollment[bridge=" + bridge + ", token=<redacted>]"; }
    }
    public record Credential(UUID id, String token) {
        @Override public String toString() { return "Credential[id=" + id + ", token=<redacted>]"; }
    }
    public record Session(UUID id, long serverTimeEpochMs) { }
    public record MeterUpdate(String dspId, MeterStateDto meters) { }
    public record Publication(UUID sessionId, long sequence, List<String> deviceIds,
                              List<ControlStateDto> states, List<MeterUpdate> meters) {
        public Publication {
            deviceIds = List.copyOf(deviceIds); states = List.copyOf(states); meters = List.copyOf(meters);
        }
    }
    public record RemoteDevice(UUID bridgeId, ControlStateDto state, MeterStateDto meters,
                               long observedAtEpochMs, boolean online) { }
    public record CommandRequest(UUID id, String dspId, String expectedEtag, ParameterWriteRequestDto request) { }
    public record Command(UUID sessionId, UUID id, String dspId, String expectedEtag,
                          long expiresAtEpochMs, ParameterWriteRequestDto request) { }
    public record Reply(UUID sessionId, UUID commandId, String dspId, ParameterWriteResultDto result,
                        String errorCode, ControlStateDto current) { }
    /** PENDING means delivery may already have happened; it is never permission to resend. */
    public record Outcome(UUID id, String status, ParameterWriteResultDto result,
                          String errorCode, ControlStateDto current) { }
}
