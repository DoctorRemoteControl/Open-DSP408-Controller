package de.drremote.dsp408.api;

public record ChannelDto(String id,
                         String displayName,
                         int index,
                         Double gainDb,
                         Boolean muted,
                         Boolean phaseInverted,
                         Double delayMs,
                         boolean gainConfirmedFromDevice,
                         boolean muteConfirmedFromDevice,
                         boolean phaseConfirmedFromDevice,
                         boolean delayConfirmedFromDevice,
                         boolean gainDirty,
                         boolean muteDirty,
                         boolean phaseDirty,
                         boolean delayDirty,
                         String lastGainUpdateSource,
                         String lastMuteUpdateSource,
                         String lastPhaseUpdateSource,
                         String lastDelayUpdateSource,
                         CrossoverDto crossover,
                         boolean compactPeqAvailable,
                         boolean compactMatrixAvailable,
                         boolean compactDynamicsAvailable,
                         String storedName) {
    public ChannelDto(String id,
                         String displayName,
                         int index,
                         Double gainDb,
                         Boolean muted,
                         Boolean phaseInverted,
                         Double delayMs,
                         boolean gainConfirmedFromDevice,
                         boolean muteConfirmedFromDevice,
                         boolean phaseConfirmedFromDevice,
                         boolean delayConfirmedFromDevice,
                         boolean gainDirty,
                         boolean muteDirty,
                         boolean phaseDirty,
                         boolean delayDirty,
                         String lastGainUpdateSource,
                         String lastMuteUpdateSource,
                         String lastPhaseUpdateSource,
                         String lastDelayUpdateSource,
                         CrossoverDto crossover,
                         boolean compactPeqAvailable,
                         boolean compactMatrixAvailable,
                         boolean compactDynamicsAvailable) {
        this(id, displayName, index, gainDb, muted, phaseInverted,
                delayMs, gainConfirmedFromDevice, muteConfirmedFromDevice, phaseConfirmedFromDevice, delayConfirmedFromDevice,
                gainDirty, muteDirty, phaseDirty, delayDirty, lastGainUpdateSource,
                lastMuteUpdateSource, lastPhaseUpdateSource, lastDelayUpdateSource, crossover,
                compactPeqAvailable, compactMatrixAvailable, compactDynamicsAvailable, null);
    }

    public ChannelDto(String id, String displayName, int index, Double gainDb, Boolean muted,
            Boolean phaseInverted, Double delayMs, boolean gainConfirmedFromDevice,
            boolean muteConfirmedFromDevice, boolean phaseConfirmedFromDevice,
            boolean delayConfirmedFromDevice, boolean gainDirty, boolean muteDirty, boolean phaseDirty,
            boolean delayDirty, String lastGainUpdateSource, String lastMuteUpdateSource,
            String lastPhaseUpdateSource, String lastDelayUpdateSource, CrossoverDto crossover,
            boolean compactPeqAvailable, boolean compactMatrixAvailable) {
        this(id, displayName, index, gainDb, muted, phaseInverted, delayMs, gainConfirmedFromDevice,
            muteConfirmedFromDevice, phaseConfirmedFromDevice, delayConfirmedFromDevice, gainDirty, muteDirty,
            phaseDirty, delayDirty, lastGainUpdateSource, lastMuteUpdateSource, lastPhaseUpdateSource,
            lastDelayUpdateSource, crossover, compactPeqAvailable, compactMatrixAvailable, false);
    }

    public ChannelDto(String id, String displayName, int index, Double gainDb, Boolean muted,
                      Boolean phaseInverted, Double delayMs, boolean gainConfirmedFromDevice,
                      boolean muteConfirmedFromDevice, boolean phaseConfirmedFromDevice,
                      boolean delayConfirmedFromDevice, boolean gainDirty, boolean muteDirty,
                      boolean phaseDirty, boolean delayDirty, String lastGainUpdateSource,
                      String lastMuteUpdateSource, String lastPhaseUpdateSource, String lastDelayUpdateSource,
                      CrossoverDto crossover, boolean compactPeqAvailable) {
        this(id, displayName, index, gainDb, muted, phaseInverted, delayMs, gainConfirmedFromDevice,
                muteConfirmedFromDevice, phaseConfirmedFromDevice, delayConfirmedFromDevice,
                gainDirty, muteDirty, phaseDirty, delayDirty, lastGainUpdateSource, lastMuteUpdateSource,
                lastPhaseUpdateSource, lastDelayUpdateSource, crossover, compactPeqAvailable, false);
    }

    public ChannelDto(String id, String displayName, int index, Double gainDb, Boolean muted,
                      Boolean phaseInverted, Double delayMs, boolean gainConfirmedFromDevice,
                      boolean muteConfirmedFromDevice, boolean phaseConfirmedFromDevice,
                      boolean delayConfirmedFromDevice, boolean gainDirty, boolean muteDirty,
                      boolean phaseDirty, boolean delayDirty, String lastGainUpdateSource,
                      String lastMuteUpdateSource, String lastPhaseUpdateSource, String lastDelayUpdateSource,
                      CrossoverDto crossover) {
        this(id, displayName, index, gainDb, muted, phaseInverted, delayMs, gainConfirmedFromDevice,
                muteConfirmedFromDevice, phaseConfirmedFromDevice, delayConfirmedFromDevice,
                gainDirty, muteDirty, phaseDirty, delayDirty, lastGainUpdateSource, lastMuteUpdateSource,
                lastPhaseUpdateSource, lastDelayUpdateSource, crossover, false);
    }

    public ChannelDto(String id, String displayName, int index, Double gainDb, Boolean muted,
                      Boolean phaseInverted, Double delayMs, boolean gainConfirmedFromDevice,
                      boolean muteConfirmedFromDevice, boolean phaseConfirmedFromDevice,
                      boolean delayConfirmedFromDevice, boolean gainDirty, boolean muteDirty,
                      boolean phaseDirty, boolean delayDirty, String lastGainUpdateSource,
                      String lastMuteUpdateSource, String lastPhaseUpdateSource, String lastDelayUpdateSource) {
        this(id, displayName, index, gainDb, muted, phaseInverted, delayMs, gainConfirmedFromDevice,
                muteConfirmedFromDevice, phaseConfirmedFromDevice, delayConfirmedFromDevice,
                gainDirty, muteDirty, phaseDirty, delayDirty, lastGainUpdateSource,
                lastMuteUpdateSource, lastPhaseUpdateSource, lastDelayUpdateSource, null);
    }
}
