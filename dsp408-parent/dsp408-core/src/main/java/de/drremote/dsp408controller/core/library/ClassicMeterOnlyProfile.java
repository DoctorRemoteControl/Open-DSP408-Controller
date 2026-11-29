package de.drremote.dsp408controller.core.library;

import java.util.Arrays;
import java.util.List;
import java.util.stream.IntStream;

import de.drremote.dsp408controller.core.protocol.DspChannel;

/** Classic firmware profiles with restricted settings and meter access. */
public enum ClassicMeterOnlyProfile {
    DSP204(2, 4, 0x172, 100),
    DSP206(2, 6, 0x172, 100),
    DSP408_V0104P(4, 8, 0x28E, 104);

    public static final int BLOCK_DATA_SIZE = 50;
    public static final int LIMITER_THRESHOLD_OFFSET = 16;
    private static final List<DspChannel> ALL_CHANNELS = List.of(DspChannel.values());
    private final List<DspChannel> channels;
    private final List<Integer> dynamicsBlocks;
    private final List<Integer> crossoverBlocks;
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
        crossoverBlocks = inputs == 2 ? channels.stream().map(channel -> crossoverAddress(channel) / BLOCK_DATA_SIZE).toList()
                : List.of();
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

    public static ClassicMeterOnlyProfile forScalarVersion(String version) {
        if (version == null) return null;
        return switch (version) {
            case "DSP204 V0104", "DSP204 V0104P" -> DSP204;
            case "DSP206 V0104", "DSP206 V0104P" -> DSP206;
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

    public List<Integer> crossoverBlocks() {
        return crossoverBlocks;
    }

    public int crossoverAddress(DspChannel channel) {
        int output = outputIndex(channel);
        return output < 0 ? 142 + 140 * channel.index() : 310 + 100 * output;
    }

    public boolean allowsBlockRead(int block) {
        // Block 3 carries the InA link word for compact crossover transactions.
        return dynamicsBlocks.contains(block) || crossoverBlocks.contains(block)
                || this == DSP408_V0104P && (Dsp408V0104pSettings.blocks().contains(block)
                        || block == Dsp408V0104pSettings.TEST_TONE.blockIndex())
                || !crossoverBlocks.isEmpty() && block == 3;
    }

    public boolean supportsCompactDynamics() {
        return this == DSP204 || this == DSP206;
    }

    public boolean supportsCompactMatrix() {
        return this == DSP204 || this == DSP206;
    }

    public boolean supportsCompactPeq() {
        return this == DSP204 || this == DSP206;
    }

    public int peqTailBlock() {
        return this == DSP204 ? 14 : 18;
    }

    public int peqTailSize() {
        return this == DSP204 ? 24 : 28;
    }

    public boolean allowsPeqBlockRead(int index) {
        return supportsCompactPeq() && (index == 1 || index == 4 || index == peqTailBlock());
    }

    public int peqAddress(DspChannel channel) {
        int output = outputIndex(channel);
        return output < 0 ? 94 + 140 * channel.index() : 316 + 100 * output;
    }

    public int peqBypassAddress(DspChannel channel) {
        return peqTailBlock() * BLOCK_DATA_SIZE + 2 * channelSelector(channel);
    }

    public int peqGlobalBypassAddress() {
        return this == DSP204 ? 718 : 922;
    }

    public int channelSelector(DspChannel channel) {
        int output = outputIndex(channel);
        return output < 0 ? channel.index() : output + 2;
    }

    public int linkAddress(DspChannel channel) {
        return crossoverAddress(channel) + (outputIndex(channel) >= 0 ? 84 : 12);
    }

    public int gainAddress(DspChannel channel) {
        return linkAddress(channel) - 6;
    }

    public int muteAddress(DspChannel channel) {
        return (this == DSP204 ? 696 : 896) + (outputIndex(channel) >= 0 ? 2 : 0);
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
