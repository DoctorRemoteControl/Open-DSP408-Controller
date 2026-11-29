package de.drremote.dsp408.api;

public record LimiterDto(String id,
                         String displayName,
                         int index,
                         Double attackMs,
                         Double releaseMs,
                         Double thresholdDb,
                         Double kneeDb,
                         Boolean runtimeActive,
                         boolean attackConfirmedFromDevice,
                         boolean releaseConfirmedFromDevice,
                         boolean thresholdConfirmedFromDevice,
                         boolean kneeConfirmedFromDevice,
                         boolean runtimeConfirmedFromDevice,
                         String lastAttackUpdateSource,
                         String lastReleaseUpdateSource,
                         String lastThresholdUpdateSource,
                         String lastKneeUpdateSource,
                         String lastRuntimeUpdateSource,
                         Boolean compactWritable) {
    public LimiterDto(String id, String displayName, int index, Double attackMs, Double releaseMs,
            Double thresholdDb, Double kneeDb, Boolean runtimeActive, boolean attackConfirmedFromDevice,
            boolean releaseConfirmedFromDevice, boolean thresholdConfirmedFromDevice,
            boolean kneeConfirmedFromDevice, boolean runtimeConfirmedFromDevice, String lastAttackUpdateSource,
            String lastReleaseUpdateSource, String lastThresholdUpdateSource, String lastKneeUpdateSource,
            String lastRuntimeUpdateSource) {
        this(id, displayName, index, attackMs, releaseMs, thresholdDb, kneeDb, runtimeActive,
            attackConfirmedFromDevice, releaseConfirmedFromDevice, thresholdConfirmedFromDevice,
            kneeConfirmedFromDevice, runtimeConfirmedFromDevice, lastAttackUpdateSource,
            lastReleaseUpdateSource, lastThresholdUpdateSource, lastKneeUpdateSource, lastRuntimeUpdateSource,
            null);
    }

}
