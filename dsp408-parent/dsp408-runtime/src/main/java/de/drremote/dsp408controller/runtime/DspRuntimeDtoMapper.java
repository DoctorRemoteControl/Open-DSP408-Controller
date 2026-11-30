package de.drremote.dsp408controller.runtime;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import de.drremote.dsp408.api.BlockDto;
import de.drremote.dsp408.api.ChannelDto;
import de.drremote.dsp408.api.ChannelLinkDto;
import de.drremote.dsp408.api.CrossoverDto;
import de.drremote.dsp408.api.DeviceInfoDto;
import de.drremote.dsp408.api.InputCompressorDto;
import de.drremote.dsp408.api.InputGateDto;
import de.drremote.dsp408.api.LimiterDto;
import de.drremote.dsp408.api.MatrixCrosspointDto;
import de.drremote.dsp408.api.MatrixOutputDto;
import de.drremote.dsp408.api.MeterDto;
import de.drremote.dsp408.api.MeterStateDto;
import de.drremote.dsp408.api.OutputCompressorDto;
import de.drremote.dsp408.api.OutputDynamicsMeterDto;
import de.drremote.dsp408.api.PeqBandDto;
import de.drremote.dsp408.api.PeqChannelDto;
import de.drremote.dsp408.api.RawTxDto;
import de.drremote.dsp408.api.StateDto;
import de.drremote.dsp408controller.core.codec.DspCodecRegistry;
import de.drremote.dsp408controller.core.library.ClassicMeterOnlyProfile;
import de.drremote.dsp408controller.core.library.CompactCrossoverRecord;
import de.drremote.dsp408controller.core.library.CompactMatrix;
import de.drremote.dsp408controller.core.library.MiniUsbProfile;
import de.drremote.dsp408controller.core.net.DspClient.StoredChannelLink;
import de.drremote.dsp408controller.core.net.DspFrameCodec;
import de.drremote.dsp408controller.core.protocol.CrossoverSlope;
import de.drremote.dsp408controller.core.protocol.DspChannel;
import de.drremote.dsp408controller.core.service.DspController;
import de.drremote.dsp408controller.core.state.ChannelState;
import de.drremote.dsp408controller.core.state.CompressorState;
import de.drremote.dsp408controller.core.state.CrossoverFilterState;
import de.drremote.dsp408controller.core.state.DspState;
import de.drremote.dsp408controller.core.state.InputGateState;
import de.drremote.dsp408controller.core.state.LimiterState;
import de.drremote.dsp408controller.core.state.MatrixOutputState;
import de.drremote.dsp408controller.core.state.MeterChannelState;
import de.drremote.dsp408controller.core.state.MeterLevelDecoder;
import de.drremote.dsp408controller.core.state.MeterState;
import de.drremote.dsp408controller.core.state.OutputDynamicsFlags;
import de.drremote.dsp408controller.core.state.PeqBandState;
import de.drremote.dsp408controller.util.Hex;

/**
 * Maps the controller's domain state to the stable public API DTOs.
 *
 * <p>Meter projections hold the state monitor while reading values that belong
 * to the same reply. Mapping uses cached state only.</p>
 */
final class DspRuntimeDtoMapper {
    private static final List<DspChannel> INPUTS = List.of(
            DspChannel.IN_A, DspChannel.IN_B, DspChannel.IN_C, DspChannel.IN_D
    );
    private static final List<DspChannel> OUTPUTS = List.of(
            DspChannel.OUT_1, DspChannel.OUT_2, DspChannel.OUT_3, DspChannel.OUT_4,
            DspChannel.OUT_5, DspChannel.OUT_6, DspChannel.OUT_7, DspChannel.OUT_8
    );
    private static final List<DspChannel> CHANNELS = List.of(
            DspChannel.IN_A, DspChannel.IN_B, DspChannel.IN_C, DspChannel.IN_D,
            DspChannel.OUT_1, DspChannel.OUT_2, DspChannel.OUT_3, DspChannel.OUT_4,
            DspChannel.OUT_5, DspChannel.OUT_6, DspChannel.OUT_7, DspChannel.OUT_8
    );

    private final DspController controller;

    DspRuntimeDtoMapper(DspController controller) {
        this.controller = controller;
    }

    ChannelDto channel(ChannelState state) {
        if (state == null) {
            return null;
        }
        DspChannel channel = state.channel();
        return new ChannelDto(
                channelId(channel),
                channel.displayName(),
                channel.index(),
                state.gainDb(),
                state.muted(),
                state.phaseInverted(),
                state.delayMs(),
                state.gainConfirmedFromDevice(),
                state.muteConfirmedFromDevice(),
                state.phaseConfirmedFromDevice(),
                state.delayConfirmedFromDevice(),
                state.gainDirty(),
                state.muteDirty(),
                state.phaseDirty(),
                state.delayDirty(),
                state.lastGainUpdateSource(),
                state.lastMuteUpdateSource(),
                state.lastPhaseUpdateSource(),
                state.lastDelayUpdateSource(),
                compactCrossover(channel),
                controller.supportsCompactPeqLan(channel),
                controller.supportsCompactMatrixLan(channel),
                controller.hasDsp408V0104pReadback() || controller.supportsCompactDynamicsLan(channel),
                controller.cachedChannelName(channel)
        );
    }

    private CrossoverDto compactCrossover(DspChannel channel) {
        if (controller.isMiniUsb() && channel.index() >= DspChannel.OUT_1.index()) {
            return storedCrossover(channel, false);
        }
        if (!controller.supportsCompactCrossoverReads() && !controller.hasDsp408V0104pReadback()) return null;
        return storedCrossover(channel, controller.supportsCompactCrossoverLanWrites());
    }

    CrossoverDto storedCrossover(DspChannel channel, boolean writable) {
        var crossover = controller.state().crossover(channel);
        if (!crossover.hasAnyValues()) return null;
        var highPass = crossoverFilter(crossover.highPass());
        var lowPass = crossoverFilter(crossover.lowPass());
        return new CrossoverDto(highPass, lowPass, highPass != null && lowPass != null && writable);
    }

    static ChannelLinkDto channelLink(StoredChannelLink stored) {
        return new ChannelLinkDto(channelId(stored.channel()), stored.storedMask(),
                stored.owner() == null ? null : channelId(stored.owner()),
                stored.members().stream().map(DspRuntimeDtoMapper::channelId).toList());
    }

    CrossoverDto crossover(CompactCrossoverRecord record) {
        var hp = crossoverFilter(record.highPass());
        var lp = crossoverFilter(record.lowPass());
        var profile = controller.parameterCatalog();
        boolean writable = profile.connected() && !profile.requiresWriteVerification()
                && (profile.compactScalarLanProfile() || profile.firmwareRecognized() && "DSP408 V0104".equals(profile.deviceVersion()));
        return new CrossoverDto(hp, lp, hp != null && lp != null && writable);
    }

    private static CrossoverDto.Filter crossoverFilter(CompactCrossoverRecord.Filter filter) {
        if (!filter.valid()) return null;
        double frequency = DspCodecRegistry.v0104CrossoverFrequency().rawToDouble(filter.frequency());
        boolean bypass = filter.mode() == 0;
        String slope = bypass ? null : CrossoverSlope.fromRaw(filter.mode()).displayName();
        return new CrossoverDto.Filter(frequency, slope, bypass);
    }

    private static CrossoverDto.Filter crossoverFilter(CrossoverFilterState filter) {
        Double frequency = filter.frequencyHz();
        Boolean bypass = filter.bypass();
        if (frequency == null || bypass == null) return null;
        var slope = filter.slope();
        return new CrossoverDto.Filter(frequency, slope == null ? null : slope.displayName(), bypass);
    }

    List<ChannelDto> channels() {
        DspState state = controller.state();
        synchronized (state) {
            return controller.physicalChannels().stream()
                    .map(channel -> channel(state.channel(channel)))
                    .toList();
        }
    }

    DeviceInfoDto deviceInfo() {
        String version = controller.deviceVersion();
        byte[] systemInfo = controller.lastSystemInfoPayload();
        if (version == null && systemInfo == null) {
            return new DeviceInfoDto(null, null, null, null);
        }
        return new DeviceInfoDto(
                version,
                systemInfo == null ? null : Hex.format(systemInfo),
                systemInfo == null ? null : Hex.ascii(systemInfo),
                systemInfo == null ? null : systemInfo.length
        );
    }

    StateDto state() {
        DspState state = controller.state();
        List<LimiterDto> limiterSnapshot;
        MeterStateDto meterSnapshot;
        synchronized (state) {
            limiterSnapshot = limiters();
            meterSnapshot = meters(state.meterState());
        }
        return new StateDto(
                controller.isConnected(),
                deviceInfo(),
                channels(),
                cachedBlockIndices(),
                matrixOutputs(),
                peqChannels(),
                inputGates(),
                inputCompressors(),
                outputCompressors(),
                limiterSnapshot,
                meterSnapshot
        );
    }

    List<String> cachedBlockIndices() {
        if (controller.isMiniUsb()) return List.of();
        return controller.state().cachedBlockIndices().stream()
                .map(DspRuntimeDtoMapper::formatIndexHex)
                .toList();
    }

    List<MatrixOutputDto> matrixOutputs() {
        return controller.physicalChannels().stream()
                .filter(channel -> channel.index() >= DspChannel.OUT_1.index())
                .map(channel -> matrixOutput(controller.state().matrixOutput(channel)))
                .toList();
    }

    MatrixOutputDto matrixOutput(MatrixOutputState matrix) {
        // The gain, confirmation and source must describe the same received word.
        synchronized (matrix) {
            DspChannel output = matrix.output();
            List<String> routedInputs = matrix.routedInputsSnapshot().stream()
                    .sorted(Comparator.comparingInt(DspChannel::index))
                    .map(DspRuntimeDtoMapper::channelId)
                    .toList();
            var profile = ClassicMeterOnlyProfile.forVersion(controller.deviceVersion());
            boolean compact = profile != null && profile.supportsCompactMatrix();
            var row = matrix.compactRow();
            var sources = compact ? CompactMatrix.INPUTS : INPUTS;
            List<MatrixCrosspointDto> crosspoints = sources.stream()
                    .map(input -> new MatrixCrosspointDto(
                            channelId(input),
                            input.displayName(),
                            input.index(),
                            matrix.crosspointGain(input),
                            matrix.crosspointGainConfirmedFromDevice(input),
                            matrix.crosspointGainUpdateSource(input)
                    ))
                    .toList();
            return new MatrixOutputDto(
                    channelId(output),
                    output.displayName(),
                    output.index(),
                    routedInputs,
                    crosspoints,
                    matrix.routeMask(),
                    compact ? row != null && row.valid() && controller.supportsCompactMatrixLan(output) : null
            );
        }
    }

    List<PeqChannelDto> peqChannels() {
        return controller.physicalChannels().stream().map(this::peqChannel).toList();
    }

    PeqChannelDto peqChannel(DspChannel channel) {
        boolean input = channel.index() <= DspChannel.IN_D.index();
        int bandCount = input ? 8 : 9;
        List<PeqBandDto> bands = new ArrayList<>(bandCount);
        for (int bandIndex = 1; bandIndex <= bandCount; bandIndex++) {
            PeqBandState band = input
                    ? controller.state().inputPeq(channel).band(bandIndex)
                    : controller.state().outputPeq(channel).band(bandIndex);
            bands.add(peqBand(bandIndex, band));
        }
        var compact = controller.state().compactPeq(channel);
        return new PeqChannelDto(
                channelId(channel),
                channel.displayName(),
                channel.index(),
                input,
                bandCount,
                bands,
                compact == null ? null : compact.globalBypass(channel),
                compact == null ? null : compact.independent() && controller.supportsCompactPeqLan(channel)
        );
    }

    private static PeqBandDto peqBand(int bandIndex, PeqBandState band) {
        if (band == null) {
            return new PeqBandDto(
                    bandIndex, null, null, null, null, null,
                    false, false, false, false, false,
                    null, null, null, null, null
            );
        }
        return new PeqBandDto(
                bandIndex,
                band.gainDb(),
                band.frequencyHz(),
                band.q(),
                band.filterType() == null ? null : band.filterType().displayName(),
                band.bypass(),
                band.gainConfirmedFromDevice(),
                band.frequencyConfirmedFromDevice(),
                band.qConfirmedFromDevice(),
                band.typeConfirmedFromDevice(),
                band.bypassConfirmedFromDevice(),
                band.lastGainUpdateSource(),
                band.lastFrequencyUpdateSource(),
                band.lastQUpdateSource(),
                band.lastTypeUpdateSource(),
                band.lastBypassUpdateSource()
        );
    }

    List<InputGateDto> inputGates() {
        return controller.physicalChannels().stream()
                .filter(channel -> channel.index() < DspChannel.OUT_1.index())
                .map(channel -> inputGate(controller.state().inputGate(channel)))
                .toList();
    }

    InputGateDto inputGate(InputGateState gate) {
        DspChannel channel = gate.input();
        return new InputGateDto(
                channelId(channel),
                channel.displayName(),
                channel.index(),
                gate.thresholdDb(),
                gate.holdMs(),
                gate.attackMs(),
                gate.releaseMs(),
                gate.thresholdConfirmedFromDevice(),
                gate.holdConfirmedFromDevice(),
                gate.attackConfirmedFromDevice(),
                gate.releaseConfirmedFromDevice(),
                gate.lastThresholdUpdateSource(),
                gate.lastHoldUpdateSource(),
                gate.lastAttackUpdateSource(),
                gate.lastReleaseUpdateSource(),
                compactDynamicsWritable(channel)
        );
    }

    List<InputCompressorDto> inputCompressors() {
        if (controller.hasCompactDynamics() || controller.hasDsp408V0104pReadback()) return List.of();
        return INPUTS.stream()
                .map(channel -> inputCompressor(controller.state().compressor(channel)))
                .toList();
    }

    InputCompressorDto inputCompressor(CompressorState compressor) {
        DspChannel channel = compressor.channel();
        return new InputCompressorDto(
                channelId(channel),
                channel.displayName(),
                channel.index(),
                compressor.ratioIndex(),
                compressor.ratioLabel(),
                compressor.attackMs(),
                compressor.releaseMs(),
                compressor.kneeDb(),
                compressor.thresholdDb(),
                compressor.frequencyHz(),
                compressor.typeContextRaw(),
                compressor.typeRaw(),
                compressor.typeLabel(),
                compressor.ratioConfirmedFromDevice(),
                compressor.attackConfirmedFromDevice(),
                compressor.releaseConfirmedFromDevice(),
                compressor.kneeConfirmedFromDevice(),
                compressor.thresholdConfirmedFromDevice(),
                compressor.frequencyConfirmedFromDevice(),
                compressor.typeContextConfirmedFromDevice(),
                compressor.typeConfirmedFromDevice(),
                compressor.lastRatioUpdateSource(),
                compressor.lastAttackUpdateSource(),
                compressor.lastReleaseUpdateSource(),
                compressor.lastKneeUpdateSource(),
                compressor.lastThresholdUpdateSource(),
                compressor.lastFrequencyUpdateSource(),
                compressor.lastTypeContextUpdateSource(),
                compressor.lastTypeUpdateSource()
        );
    }

    List<OutputCompressorDto> outputCompressors() {
        return OUTPUTS.stream()
                .filter(controller::supportsOutputCompressor)
                .map(channel -> outputCompressor(controller.state().compressor(channel)))
                .toList();
    }

    OutputCompressorDto outputCompressor(CompressorState compressor) {
        DspChannel channel = compressor.channel();
        return new OutputCompressorDto(
                channelId(channel), channel.displayName(), channel.index(),
                compressor.ratioIndex(), compressor.ratioLabel(), compressor.attackMs(),
                compressor.releaseMs(), compressor.kneeDb(), compressor.thresholdDb(),
                compressor.ratioConfirmedFromDevice(), compressor.attackConfirmedFromDevice(),
                compressor.releaseConfirmedFromDevice(), compressor.kneeConfirmedFromDevice(),
                compressor.thresholdConfirmedFromDevice(), compressor.lastRatioUpdateSource(),
                compressor.lastAttackUpdateSource(), compressor.lastReleaseUpdateSource(),
                compressor.lastKneeUpdateSource(), compressor.lastThresholdUpdateSource(),
                compactDynamicsWritable(channel)
        );
    }

    List<LimiterDto> limiters() {
        DspState state = controller.state();
        synchronized (state) {
            return controller.physicalChannels().stream()
                    .filter(channel -> channel.index() >= DspChannel.OUT_1.index())
                    .map(channel -> limiter(state.limiter(channel))).toList();
        }
    }

    LimiterDto limiter(LimiterState limiter) {
        DspChannel channel = limiter.output();
        return new LimiterDto(
                channelId(channel),
                channel.displayName(),
                channel.index(),
                limiter.attackMs(),
                limiter.releaseMs(),
                limiter.thresholdDb(),
                limiter.kneeDb(),
                limiterActivity(limiter),
                limiter.attackConfirmedFromDevice(),
                limiter.releaseConfirmedFromDevice(),
                limiter.thresholdConfirmedFromDevice(),
                limiter.kneeConfirmedFromDevice(),
                limiter.runtimeConfirmedFromDevice(),
                limiter.lastAttackUpdateSource(),
                limiter.lastReleaseUpdateSource(),
                limiter.lastThresholdUpdateSource(),
                limiter.lastKneeUpdateSource(),
                limiter.lastRuntimeUpdateSource(),
                compactDynamicsWritable(channel)
        );
    }

    private Boolean compactDynamicsWritable(DspChannel channel) {
        if (controller.hasDsp408V0104pReadback()) return false;
        if (!controller.hasCompactDynamics()) return null;
        var settings = controller.state().compactDynamics(channel);
        return settings != null && settings.writable() && controller.supportsCompactDynamicsLan(channel);
    }

    MeterStateDto meters() {
        DspState state = controller.state();
        synchronized (state) {
            return meters(state.meterState());
        }
    }

    private MeterStateDto meters(MeterState meterState) {
        byte[] rawPayload = meterState.lastRuntimePayload();
        boolean mini = controller.isMiniUsb();
        List<Integer> tailBytes = new ArrayList<>();
        if (rawPayload != null) {
            for (int offset = mini ? MiniUsbProfile.METER_STATUS_OFFSET : 40; offset < rawPayload.length; offset++) {
                tailBytes.add(rawPayload[offset] & 0xFF);
            }
        }
        return new MeterStateDto(
                controller.physicalChannels().stream()
                        .map(channel -> meter(meterState.channel(channel), rawPayload)).toList(),
                meterState.statusByteRaw(),
                meterState.statusConfirmedFromDevice(),
                meterState.lastStatusUpdateSource(),
                rawPayload == null ? null : Hex.format(rawPayload),
                tailBytes,
                meterState.lastRuntimePayloadObservedAtEpochMs(),
                meterState.runtimePayloadConfirmedFromDevice(),
                meterState.lastRuntimePayloadUpdateSource(),
                mini ? MiniUsbProfile.inputSignal(rawPayload) : null,
                mini ? MiniUsbProfile.inputClip(rawPayload) : null
        );
    }

    MeterDto meter(DspChannel channel) {
        DspState state = controller.state();
        synchronized (state) {
            MeterState meterState = state.meterState();
            return meter(meterState.channel(channel), meterState.lastRuntimePayload());
        }
    }

    private MeterDto meter(MeterChannelState meter, byte[] rawPayload) {
        if (meter == null) {
            return null;
        }
        DspChannel channel = meter.channel();
        if (controller.isMiniUsb()) {
            return miniMeter(meter, rawPayload);
        }
        LimiterState limiter = channel.index() >= DspChannel.OUT_1.index()
                ? controller.state().limiter(channel)
                : null;
        OutputDynamicsFlags flags = controller.outputDynamicsFlags(channel, rawPayload);
        Boolean limiterActive = limiter == null ? null : limiterActivity(limiter);
        if (flags != null) {
            limiterActive = flags.limiterActive();
        }
        Integer rawValue = meter.rawValue();
        Double levelDb = null;
        Double editorLevelDb = null;
        if (rawValue != null) {
            String firmware = controller.deviceVersion();
            boolean firDevice = controller.hasFirFeatures();
            boolean v0115pMeters = controller.usesFir408V0115pMeterProfile();
            if (v0115pMeters || (firDevice && "FIR408 V0113P".equals(firmware))) {
                editorLevelDb = MeterLevelDecoder.decodeFir408EditorDb(rawValue, meter.slotByte2());
            }

            if (controller.usesClassicMeterProfile()) {
                editorLevelDb = MeterLevelDecoder.decodeDsp408V0104Db(rawValue, meter.slotByte2());
                levelDb = editorLevelDb;
            } else if (v0115pMeters) {
                levelDb = editorLevelDb;
            } else if (firDevice) {
                double decoded = MeterLevelDecoder.decodeFir408Db(rawValue, meter.slotByte2());
                levelDb = Double.isFinite(decoded) ? decoded : null;
            } else {
                levelDb = MeterLevelDecoder.decodeDb(rawValue, meter.slotByte2());
            }
        }
        return new MeterDto(
                channelId(channel),
                channel.displayName(),
                channel.index(),
                meter.rawLowByte(),
                meter.rawHighByte(),
                rawValue,
                levelDb,
                meter.slotByte2(),
                limiterActive,
                meter.clipActive(),
                levelDb != null && meter.confirmedFromDevice(),
                flags != null || (limiter != null && limiter.runtimeConfirmedFromDevice()),
                meter.clipDerivedFromDeviceMeter(),
                controller.meterClipThresholdConfirmed(channel),
                controller.meterChannelMappingConfirmed(),
                controller.meterLevelCalibrationConfirmed(),
                limiter != null && controller.meterLimiterMappingConfirmed(),
                meter.lastUpdateSource(),
                limiter == null ? null : limiter.lastRuntimeUpdateSource(),
                meter.lastClipUpdateSource(),
                flags == null ? null : outputDynamics(channel, flags),
                editorLevelDb,
                controller.editorMeterChannelMappingConfirmed(channel)
        );
    }

    private MeterDto miniMeter(MeterChannelState meter, byte[] rawPayload) {
        DspChannel channel = meter.channel();
        Integer rawValue = meter.rawValue();
        Double level = rawValue == null ? null : MiniUsbProfile.decodeMeterDb(rawValue, meter.slotByte2());
        Boolean compressorFlag = MiniUsbProfile.compressorFlag(rawPayload, channel);
        OutputDynamicsMeterDto dynamics = null;
        if (compressorFlag != null) {
            CompressorState compressor = controller.state().compressor(channel);
            Integer ratio = compressor.ratioConfirmedFromDevice() ? compressor.ratioIndex() : null;
            Boolean indicator = MiniUsbProfile.compressorActive(rawPayload, channel, ratio);
            dynamics = new OutputDynamicsMeterDto(compressorFlag, indicator, null, indicator);
        }
        return new MeterDto(channelId(channel), channel.displayName(), channel.index(), meter.rawLowByte(),
                meter.rawHighByte(), rawValue, level, meter.slotByte2(), null, null,
                level != null && meter.confirmedFromDevice(), false, false, false, true, false, false,
                meter.lastUpdateSource(), null, null, dynamics, level);
    }

    private Boolean limiterActivity(LimiterState limiter) {
        Boolean active = limiter.runtimeActive();
        if (!Boolean.TRUE.equals(active) || !controller.hasFirFeatures()) {
            return active;
        }
        // After bypass, FIR408 can retain the raw activity bit while its LIMIT LED is dark.
        if (Double.valueOf(20.0).equals(limiter.thresholdDb())) {
            return false;
        }
        var location = controller.limiterReadLocation(limiter.output());
        var ratio = location == null ? null : location.ratio();
        if (ratio != null) {
            byte[] block = controller.state().getBlock(ratio.blockIndex());
            int offset = ratio.dataOffset();
            if (block != null && offset >= 0 && offset + 1 < block.length
                    && block[offset] == 0 && block[offset + 1] == 0) {
                return false;
            }
        }
        return active;
    }

    private OutputDynamicsMeterDto outputDynamics(DspChannel channel, OutputDynamicsFlags flags) {
        Integer ratio = flags.compressorActive() ? controller.outputCompressorRatioWord(channel) : null;
        Integer threshold = flags.limiterActive() ? controller.outputLimiterThresholdWord(channel) : null;
        Boolean compressorIndicator = editorIndicator(flags.compressorActive(), ratio == null ? null : ratio != 0);
        Boolean limiterIndicator = editorIndicator(flags.limiterActive(), threshold == null ? null : threshold != 220);
        Boolean overview = Boolean.TRUE.equals(compressorIndicator) || Boolean.TRUE.equals(limiterIndicator)
                ? Boolean.TRUE : compressorIndicator == null || limiterIndicator == null ? null : Boolean.FALSE;
        return new OutputDynamicsMeterDto(flags.compressorActive(), compressorIndicator, limiterIndicator, overview);
    }

    private static Boolean editorIndicator(boolean active, Boolean enabled) {
        return active ? enabled : Boolean.FALSE;
    }

    RawTxDto rawTx(byte[] payload) {
        byte[] frame = DspFrameCodec.encode(payload);
        return new RawTxDto(Hex.format(payload), Hex.format(frame), payload.length, frame.length);
    }

    BlockDto block(int index, byte[] data) {
        return new BlockDto(
                formatIndexHex(index),
                index & 0xFF,
                data != null,
                data == null ? null : Hex.format(data),
                data == null ? null : Hex.ascii(data),
                data == null ? null : data.length
        );
    }

    static String formatIndexHex(int index) {
        return Hex.byteToHex(index);
    }

    static String channelId(DspChannel channel) {
        return switch (channel) {
            case IN_A -> "ina";
            case IN_B -> "inb";
            case IN_C -> "inc";
            case IN_D -> "ind";
            case OUT_1 -> "out1";
            case OUT_2 -> "out2";
            case OUT_3 -> "out3";
            case OUT_4 -> "out4";
            case OUT_5 -> "out5";
            case OUT_6 -> "out6";
            case OUT_7 -> "out7";
            case OUT_8 -> "out8";
        };
    }
}
