package de.drremote.dsp408.api;

import java.io.IOException;
import java.util.List;

/** Read-only device state and transport diagnostics. */
public interface DspStateApi extends DspConnectionApi {
    default TestToneDto getTestTone() throws IOException {
        throw new UnsupportedOperationException("Test-tone readback is unavailable");
    }

    List<ChannelDto> getChannels();

    ChannelDto getChannel(String channelId);

    /** Returns fresh link groups for the physical input and output banks. */
    default List<ChannelLinkDto> getChannelLinks() throws IOException {
        throw new UnsupportedOperationException("Channel link readback is unavailable");
    }

    /** Returns fresh high-pass and low-pass settings for a supported channel. */
    default CrossoverDto getCrossover(String channelId) throws IOException {
        throw new UnsupportedOperationException("Crossover readback is unavailable");
    }

    default List<MatrixOutputDto> getMatrixOutputs() {
        return List.of();
    }

    /** Returns the matrix values already present in the state cache. */
    default List<MatrixOutputDto> getCachedMatrixOutputs() {
        return getMatrixOutputs();
    }

    default MatrixOutputDto getMatrixOutput(String outputId) {
        String requested = outputId == null ? "" : outputId.trim();
        return getMatrixOutputs().stream()
                .filter(output -> output.id().equalsIgnoreCase(requested))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown matrix output: " + outputId));
    }

    default List<PeqChannelDto> getPeqChannels() {
        return List.of();
    }

    default InputGeqDto getInputGeq(String channelId) {
        throw new UnsupportedOperationException("Input GEQ readback is unavailable");
    }

    default PeqChannelDto getPeqChannel(String channelId) {
        String requested = channelId == null ? "" : channelId.trim();
        return getPeqChannels().stream()
                .filter(channel -> channel.id().equalsIgnoreCase(requested))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown PEQ channel: " + channelId));
    }

    default List<InputGateDto> getInputGates() {
        return List.of();
    }

    default InputGateDto getInputGate(String channelId) {
        return getInputGates().stream()
                .filter(gate -> gate.id().equalsIgnoreCase(channelId))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown input channel: " + channelId));
    }

    default List<InputCompressorDto> getInputCompressors() {
        return List.of();
    }

    default InputCompressorDto getInputCompressor(String channelId) {
        String requested = channelId == null ? "" : channelId.trim();
        return getInputCompressors().stream()
                .filter(compressor -> compressor.id().equalsIgnoreCase(requested))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown input compressor channel: " + channelId));
    }

    default List<OutputCompressorDto> getOutputCompressors() {
        return List.of();
    }

    default CompressorDto getCompressor(String channelId) {
        return getInputCompressor(channelId);
    }

    default List<LimiterDto> getLimiters() {
        return List.of();
    }

    default LimiterDto getLimiter(String channelId) {
        String requested = channelId == null ? "" : channelId.trim();
        return getLimiters().stream()
                .filter(limiter -> limiter.id().equalsIgnoreCase(requested))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown limiter output channel: " + channelId));
    }

    default MeterStateDto getMeters() {
        return new MeterStateDto(List.of(), null, false, null);
    }

    default MeterDto getMeter(String channelId) {
        String requested = channelId == null ? "" : channelId.trim();
        return getMeters().channels().stream()
                .filter(meter -> meter.id().equalsIgnoreCase(requested))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown meter channel: " + channelId));
    }

    default TrafficStatusDto getTrafficStatus() {
        return new TrafficStatusDto(
                isConnected(),
                0, 0, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L,
                null, null, false, null, null
        );
    }

    default SettingsCacheDto getSettingsCacheStatus() {
        return SettingsCacheDto.empty();
    }

    List<String> getCachedBlockIndices();

    BlockDto getCachedBlock(String blockIndexHex);
}
