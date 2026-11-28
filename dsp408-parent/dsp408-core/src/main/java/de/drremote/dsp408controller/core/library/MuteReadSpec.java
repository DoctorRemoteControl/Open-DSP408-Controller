package de.drremote.dsp408controller.core.library;

public record MuteReadSpec(
        int blockIndex,
        int inputDataOffset,
        int outputDataOffset,
        boolean confirmedFromDevice,
        String allChannelsVerifiedFirmware,
        int maskByteWidth
) {
    public MuteReadSpec(int blockIndex, int inputDataOffset, int outputDataOffset, boolean confirmedFromDevice) {
        this(blockIndex, inputDataOffset, outputDataOffset, confirmedFromDevice, null);
    }

    public MuteReadSpec(int blockIndex, int inputDataOffset, int outputDataOffset, boolean confirmedFromDevice,
                        String allChannelsVerifiedFirmware) {
        this(blockIndex, inputDataOffset, outputDataOffset, confirmedFromDevice, allChannelsVerifiedFirmware, 1);
    }
}
