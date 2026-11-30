package de.drremote.dsp408controller.runtime;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;

import de.drremote.dsp408.api.ChannelDto;
import de.drremote.dsp408.api.ChannelLinkDto;
import de.drremote.dsp408.api.CompressorDto;
import de.drremote.dsp408.api.CrossoverDto;
import de.drremote.dsp408.api.DeviceInfoDto;
import de.drremote.dsp408.api.InputCompressorDto;
import de.drremote.dsp408.api.InputGateDto;
import de.drremote.dsp408.api.InputGeqDto;
import de.drremote.dsp408.api.LimiterDto;
import de.drremote.dsp408.api.MatrixOutputDto;
import de.drremote.dsp408.api.MeterDto;
import de.drremote.dsp408.api.MeterStateDto;
import de.drremote.dsp408.api.OutputCompressorDto;
import de.drremote.dsp408.api.PeqChannelDto;
import de.drremote.dsp408.api.StateDto;
import de.drremote.dsp408.api.TrafficStatusDto;
import de.drremote.dsp408controller.core.net.DspTrafficSnapshot;
import de.drremote.dsp408controller.core.protocol.DspChannel;
import de.drremote.dsp408controller.core.service.DspController;
import de.drremote.dsp408controller.core.service.UnsupportedDspOperationException;

/** Owns read-only state projections and channel-kind validation. */
final class DspStateQueries {
    private final DspController controller;
    private final DspRuntimeDtoMapper dtoMapper;

    DspStateQueries(DspController controller, DspRuntimeDtoMapper dtoMapper) {
        this.controller = controller;
        this.dtoMapper = dtoMapper;
    }

    DeviceInfoDto deviceInfo() {
        return dtoMapper.deviceInfo();
    }

    List<ChannelDto> channels() {
        return dtoMapper.channels();
    }

    ChannelDto channel(String channelId) {
        var state = controller.state();
        synchronized (state) {
            return dtoMapper.channel(state.channel(physicalChannel(channelId)));
        }
    }

    List<ChannelLinkDto> channelLinks() throws IOException {
        return controller.readDsp408ChannelLinks().stream().map(DspRuntimeDtoMapper::channelLink).toList();
    }

    CrossoverDto crossover(String channelId) throws IOException {
        DspChannel channel = physicalChannel(channelId);
        if (controller.isMiniUsb()) {
            if (channel.index() < DspChannel.OUT_1.index()) {
                throw new UnsupportedDspOperationException("Mini USB crossover readback is available on outputs.");
            }
            synchronized (controller.state()) {
                var crossover = dtoMapper.storedCrossover(channel, false);
                return crossover == null ? new CrossoverDto(null, null) : crossover;
            }
        }
        return dtoMapper.crossover(controller.readDsp408Crossover(channel));
    }

    List<MatrixOutputDto> matrixOutputs() {
        if (controller.supportsCompactMatrixLan(DspChannel.OUT_1)) {
            try {
                controller.refreshCompactMatrices();
            } catch (IOException error) {
                throw new UncheckedIOException("Compact matrix rows could not be read", error);
            }
        }
        return cachedMatrixOutputs();
    }

    List<MatrixOutputDto> cachedMatrixOutputs() {
        return dtoMapper.matrixOutputs();
    }

    MatrixOutputDto matrixOutput(String outputId) {
        DspChannel output = physicalChannel(requireOutput(outputId));
        if (controller.supportsCompactMatrixLan(output)) {
            try {
                controller.refreshCompactMatrix(output);
            } catch (IOException error) {
                throw new UncheckedIOException("Compact matrix row could not be read", error);
            }
        }
        return dtoMapper.matrixOutput(controller.state().matrixOutput(output));
    }

    List<PeqChannelDto> peqChannels() {
        if (controller.supportsCompactPeqLan(DspChannel.IN_A)) {
            try {
                controller.refreshCompactPeqs();
            } catch (IOException error) {
                throw new UncheckedIOException("Compact PEQ settings could not be read", error);
            }
        }
        return dtoMapper.peqChannels();
    }

    PeqChannelDto peqChannel(String channelId) {
        var channel = physicalChannel(channelId);
        if (controller.supportsCompactPeqLan(channel)) {
            try {
                controller.refreshCompactPeq(channel);
            } catch (IOException error) {
                throw new UncheckedIOException("Compact PEQ settings could not be read", error);
            }
        }
        return dtoMapper.peqChannel(channel);
    }

    List<InputGateDto> inputGates() {
        return dtoMapper.inputGates();
    }

    InputGeqDto inputGeq(String channelId) {
        DspChannel input = physicalChannel(requireInput(channelId));
        var profile = controller.parameterCatalog();
        if (!profile.firmwareRecognized() || !"DSP408 V0104".equals(profile.deviceVersion())) {
            throw new UnsupportedDspOperationException("Input GEQ readback requires DSP408 V0104");
        }
        var state = controller.state();
        synchronized (state) {
            var bands = state.inputGeq(input).bands().stream()
                    .filter(band -> band.frequencyConfirmedFromDevice() && band.gainConfirmedFromDevice())
                    .map(band -> new InputGeqDto.Band(band.bandIndex(), band.frequencyHz(), band.gainDb()))
                    .toList();
            return new InputGeqDto(DspRuntimeDtoMapper.channelId(input), bands);
        }
    }

    InputGateDto inputGate(String channelId) {
        var input = physicalChannel(requireInput(channelId));
        refreshStoredDynamics(input);
        return dtoMapper.inputGate(controller.state().inputGate(input));
    }

    List<InputCompressorDto> inputCompressors() {
        return dtoMapper.inputCompressors();
    }

    InputCompressorDto inputCompressor(String channelId) {
        DspChannel input = requireInput(channelId);
        if (controller.hasCompactDynamics() || controller.hasDsp408V0104pReadback()) {
            throw new IllegalArgumentException("This DSP has no supported input compressor");
        }
        return dtoMapper.inputCompressor(controller.state().compressor(input));
    }

    List<OutputCompressorDto> outputCompressors() {
        return dtoMapper.outputCompressors();
    }

    CompressorDto compressor(String channelId) {
        DspChannel channel = DspChannel.parse(channelId);
        if (channel.index() < DspChannel.OUT_1.index()) {
            return inputCompressor(channelId);
        }
        if (!controller.supportsOutputCompressor(channel)) {
            throw new IllegalArgumentException("Output compressor is unavailable for " + channel.displayName());
        }
        refreshStoredDynamics(channel);
        return dtoMapper.outputCompressor(controller.state().compressor(channel));
    }

    List<LimiterDto> limiters() {
        return dtoMapper.limiters();
    }

    LimiterDto limiter(String channelId) {
        DspChannel output = physicalChannel(requireOutput(channelId));
        refreshStoredDynamics(output);
        return dtoMapper.limiter(controller.state().limiter(output));
    }

    private void refreshStoredDynamics(DspChannel channel) {
        try {
            if (controller.isConnected() && controller.hasDsp408V0104pReadback()) {
                controller.refreshDsp408V0104pDynamics(channel);
            } else if (controller.supportsCompactDynamicsLan(channel)) {
                controller.refreshCompactDynamics(channel);
            }
        } catch (IOException error) {
            throw new UncheckedIOException("Stored dynamics settings could not be read", error);
        }
    }

    MeterStateDto meters() {
        return dtoMapper.meters();
    }

    MeterDto meter(String channelId) {
        return dtoMapper.meter(physicalChannel(channelId));
    }

    private DspChannel physicalChannel(String channelId) {
        return physicalChannel(DspChannel.parse(channelId));
    }

    private DspChannel physicalChannel(DspChannel channel) {
        if (!controller.physicalChannels().contains(channel)) {
            throw new IllegalArgumentException(channel.displayName() + " is not available on this DSP");
        }
        return channel;
    }

    StateDto state() {
        return dtoMapper.state();
    }

    TrafficStatusDto trafficStatus() {
        DspTrafficSnapshot traffic = controller.trafficSnapshot();
        return new TrafficStatusDto(
                controller.isConnected(),
                traffic.pendingCommands(),
                traffic.maxPendingCommands(),
                traffic.submittedCommands(),
                traffic.transmittedCommands(),
                traffic.supersededCommands(),
                traffic.meterTransmissions(),
                traffic.coalescedMeterRequests(),
                traffic.controlTransmissions(),
                traffic.writeRetries(),
                traffic.unacknowledgedWrites(),
                traffic.activePriority(),
                traffic.lastTransmitEpochMs() == 0L ? null : traffic.lastTransmitEpochMs(),
                traffic.centralMeterPolling(),
                traffic.meterPollIntervalMs(),
                controller.state().meterState().lastRuntimePayloadObservedAtEpochMs()
        );
    }

    private static DspChannel requireInput(String channelId) {
        DspChannel channel = DspChannel.parse(channelId);
        if (channel.index() > DspChannel.IN_D.index()) {
            throw new IllegalArgumentException("Input channel required: InA..InD");
        }
        return channel;
    }

    private static DspChannel requireOutput(String channelId) {
        DspChannel channel = DspChannel.parse(channelId);
        if (channel.index() < DspChannel.OUT_1.index()) {
            throw new IllegalArgumentException("Output channel required: Out1..Out8");
        }
        return channel;
    }
}
