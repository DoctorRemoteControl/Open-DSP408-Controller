package de.drremote.dsp408.api;

public record OutputCompressorDto(String id,
                                  String displayName,
                                  int index,
                                  Integer ratioIndex,
                                  String ratioLabel,
                                  Double attackMs,
                                  Double releaseMs,
                                  Double kneeDb,
                                  Double thresholdDb,
                                  boolean ratioConfirmedFromDevice,
                                  boolean attackConfirmedFromDevice,
                                  boolean releaseConfirmedFromDevice,
                                  boolean kneeConfirmedFromDevice,
                                  boolean thresholdConfirmedFromDevice,
                                  String lastRatioUpdateSource,
                                  String lastAttackUpdateSource,
                                  String lastReleaseUpdateSource,
                                  String lastKneeUpdateSource,
                                  String lastThresholdUpdateSource,
                                  Boolean compactWritable) implements CompressorDto {
    public OutputCompressorDto(String id, String displayName, int index, Integer ratioIndex, String ratioLabel,
            Double attackMs, Double releaseMs, Double kneeDb, Double thresholdDb,
            boolean ratioConfirmedFromDevice, boolean attackConfirmedFromDevice,
            boolean releaseConfirmedFromDevice, boolean kneeConfirmedFromDevice,
            boolean thresholdConfirmedFromDevice, String lastRatioUpdateSource, String lastAttackUpdateSource,
            String lastReleaseUpdateSource, String lastKneeUpdateSource, String lastThresholdUpdateSource) {
        this(id, displayName, index, ratioIndex, ratioLabel, attackMs, releaseMs, kneeDb, thresholdDb,
            ratioConfirmedFromDevice, attackConfirmedFromDevice, releaseConfirmedFromDevice,
            kneeConfirmedFromDevice, thresholdConfirmedFromDevice, lastRatioUpdateSource,
            lastAttackUpdateSource, lastReleaseUpdateSource, lastKneeUpdateSource, lastThresholdUpdateSource,
            null);
    }

}
