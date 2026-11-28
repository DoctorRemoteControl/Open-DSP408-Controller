package de.drremote.dsp408controller.core.library;

import java.util.Arrays;
import java.util.List;
import java.util.stream.IntStream;

import de.drremote.dsp408controller.core.protocol.DspChannel;

/** Classic firmware profiles whose Controller sessions only read meters and their LIMIT settings. */
public enum ClassicMeterOnlyProfile {
    DSP204(2, 4, 0x172, 100),
    DSP206(2, 6, 0x172, 100),
    DSP408_V0104P(4, 8, 0x28E, 104);

    public static final int BLOCK_DATA_SIZE = 50;
    public static final int LIMITER_THRESHOLD_OFFSET = 16;
    private static final List<DspChannel> ALL_CHANNELS = List.of(DspChannel.values());
    private final List<DspChannel> channels;
    private final List<Integer> dynamicsBlocks;
    private final int firstRatioAddress;
    private final int outputStride;

    ClassicMeterOnlyProfile(int inputs, int outputs, int firstRatioAddress, int outputStride) {
        this.firstRatioAddress = firstRatioAddress;
        this.outputStride = outputStride;
        channels = Arrays.stream(DspChannel.values())
                .filter(channel -> channel.index() < inputs
                        || outputIndex(channel) >= 0 && outputIndex(channel) < outputs)
                .toList();
        dynamicsBlocks = IntStream.range(0, outputs)
                .map(output -> ratioAddress(output) / BLOCK_DATA_SIZE)
                .boxed().toList();
    }

    public static ClassicMeterOnlyProfile forVersion(String version) {
        if (version == null) return null;
        return switch (version) {
            case "DSP204 V0104", "DSP204 V0104P" -> DSP204;
            case "DSP206 V0104", "DSP206 V0104P" -> DSP206;
            case "DSP408 V0104P" -> DSP408_V0104P;
            default -> null;
        };
    }

    public List<DspChannel> channels() {
        return channels;
    }

    public static List<DspChannel> channelsForVersion(String version) {
        var profile = forVersion(version);
        return profile == null ? ALL_CHANNELS : profile.channels();
    }

    public List<Integer> dynamicsBlocks() {
        return dynamicsBlocks;
    }

    public int ratioAddress(DspChannel channel) {
        return ratioAddress(outputIndex(channel));
    }

    private static int outputIndex(DspChannel channel) {
        return channel.index() - DspChannel.OUT_1.index();
    }

    private int ratioAddress(int output) {
        return firstRatioAddress + outputStride * output;
    }
}
