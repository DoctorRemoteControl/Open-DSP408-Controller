package de.drremote.dsp408.api;

public record InputGateDto(String id,
                           String displayName,
                           int index,
                           Double thresholdDb,
                           Double holdMs,
                           Double attackMs,
                           Double releaseMs,
                           boolean thresholdConfirmedFromDevice,
                           boolean holdConfirmedFromDevice,
                           boolean attackConfirmedFromDevice,
                           boolean releaseConfirmedFromDevice,
                           String lastThresholdUpdateSource,
                           String lastHoldUpdateSource,
                           String lastAttackUpdateSource,
                           String lastReleaseUpdateSource,
                           Boolean compactWritable) {
    public InputGateDto(String id, String displayName, int index, Double thresholdDb, Double holdMs,
            Double attackMs, Double releaseMs, boolean thresholdConfirmedFromDevice,
            boolean holdConfirmedFromDevice, boolean attackConfirmedFromDevice,
            boolean releaseConfirmedFromDevice, String lastThresholdUpdateSource, String lastHoldUpdateSource,
            String lastAttackUpdateSource, String lastReleaseUpdateSource) {
        this(id, displayName, index, thresholdDb, holdMs, attackMs, releaseMs, thresholdConfirmedFromDevice,
            holdConfirmedFromDevice, attackConfirmedFromDevice, releaseConfirmedFromDevice,
            lastThresholdUpdateSource, lastHoldUpdateSource, lastAttackUpdateSource, lastReleaseUpdateSource,
            null);
    }

}
