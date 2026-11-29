package de.drremote.dsp408controller.core.state;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.IntFunction;

import de.drremote.dsp408controller.core.codec.DspCodecRegistry.FilterCodecs;
import de.drremote.dsp408controller.core.library.CompactDynamics;
import de.drremote.dsp408controller.core.library.CompactDynamics.Control;
import de.drremote.dsp408controller.core.library.CompactDynamics.Field;
import de.drremote.dsp408controller.core.library.CompactMatrix;
import de.drremote.dsp408controller.core.library.CompactPeq;
import de.drremote.dsp408controller.core.protocol.CrossoverSlope;
import de.drremote.dsp408controller.core.protocol.DspChannel;
import de.drremote.dsp408controller.core.protocol.PeqFilterType;

public final class DspState {
    private final Map<DspChannel, CompactDynamics.Snapshot> compactDynamics = new EnumMap<>(DspChannel.class);
    private final Map<DspChannel, CompactPeq.Snapshot> compactPeqs = new EnumMap<>(DspChannel.class);
    private final Map<DspChannel, ChannelState> channels = new EnumMap<>(DspChannel.class);
    private final Map<DspChannel, InputPeqState> inputPeqs = new EnumMap<>(DspChannel.class);
    private final Map<DspChannel, InputGateState> inputGates = new EnumMap<>(DspChannel.class);
    private final Map<DspChannel, InputGeqState> inputGeqs = new EnumMap<>(DspChannel.class);

    private final Map<DspChannel, MatrixOutputState> matrixOutputs = new EnumMap<>(DspChannel.class);
    private final Map<DspChannel, OutputPeqState> outputPeqs = new EnumMap<>(DspChannel.class);
    private final Map<DspChannel, CrossoverState> crossovers = new EnumMap<>(DspChannel.class);

    private final Map<DspChannel, CompressorState> compressors = new EnumMap<>(DspChannel.class);
    private final Map<DspChannel, LimiterState> limiters = new EnumMap<>(DspChannel.class);
    private final MeterState meterState = new MeterState();
    private final TestToneState testToneState = new TestToneState();

    private final Map<Integer, byte[]> lastBlocks = new ConcurrentHashMap<>();
    private final Map<Integer, ReceivedBlock> lastReceivedBlocks = new ConcurrentHashMap<>();
    private final Map<Integer, Long> blockRevisions = new ConcurrentHashMap<>();
    private final Map<Integer, String> presetNames = new ConcurrentHashMap<>();
    private final Map<Integer, Long> presetNameRevisions = new ConcurrentHashMap<>();
    private long nextBlockRevision;
    private long nextPresetNameRevision;

    public DspState() {
        reset();
    }

    public synchronized void reset() {
        channels.clear();
        for (DspChannel channel : DspChannel.values()) {
            channels.put(channel, new ChannelState(channel));
        }

        compactDynamics.clear();
        compactPeqs.clear();
        inputPeqs.clear();
        inputGates.clear();
        inputGeqs.clear();
        matrixOutputs.clear();
        outputPeqs.clear();
        crossovers.clear();
        compressors.clear();
        limiters.clear();

        for (DspChannel channel : DspChannel.values()) {
            crossovers.put(channel, new CrossoverState(channel));
            compressors.put(channel, new CompressorState(channel));
            if (channel.index() < 4) {
                inputPeqs.put(channel, new InputPeqState(channel));
                inputGates.put(channel, new InputGateState(channel));
                inputGeqs.put(channel, new InputGeqState(channel));
            } else {
                matrixOutputs.put(channel, new MatrixOutputState(channel));
                outputPeqs.put(channel, new OutputPeqState(channel));
                limiters.put(channel, new LimiterState(channel));
            }
        }

        meterState.reset();
        testToneState.reset();
        lastBlocks.clear();
        lastReceivedBlocks.clear();
        blockRevisions.clear();
        presetNames.clear();
        presetNameRevisions.clear();
        nextBlockRevision = 0L;
        nextPresetNameRevision = 0L;
    }

    public synchronized ChannelState channel(DspChannel channel) {
        return channels.get(channel);
    }

    public synchronized Collection<ChannelState> allChannels() {
        return new ArrayList<>(channels.values());
    }

    public synchronized MatrixOutputState matrixOutput(DspChannel output) {
        return matrixOutputs.get(output);
    }

    public synchronized InputPeqState inputPeq(DspChannel input) {
        return inputPeqs.get(input);
    }

    public synchronized InputGateState inputGate(DspChannel input) {
        return inputGates.get(input);
    }

    public synchronized Collection<MatrixOutputState> allMatrixOutputs() {
        return new ArrayList<>(matrixOutputs.values());
    }

    public synchronized InputGeqState inputGeq(DspChannel input) {
        return inputGeqs.get(input);
    }

    public synchronized OutputPeqState outputPeq(DspChannel output) {
        return outputPeqs.get(output);
    }

    public synchronized CrossoverState crossover(DspChannel channel) {
        return crossovers.get(channel);
    }

    public synchronized CompressorState compressor(DspChannel channel) {
        return compressors.get(channel);
    }

    public synchronized LimiterState limiter(DspChannel output) {
        return limiters.get(output);
    }

    public synchronized MeterState meterState() {
        return meterState;
    }

    public synchronized TestToneState testToneState() {
        return testToneState;
    }

    public synchronized boolean hasAnyValues() {
        for (ChannelState state : channels.values()) {
            if (state.gainDb() != null
                    || state.muted() != null
                    || state.phaseInverted() != null
                    || state.delayMs() != null) {
                return true;
            }
        }

        for (MatrixOutputState state : matrixOutputs.values()) {
            if (!state.routedInputsSnapshot().isEmpty()) {
                return true;
            }
            for (Double value : state.crosspointGainsSnapshot().values()) {
                if (value != null) {
                    return true;
                }
            }
        }

        for (OutputPeqState state : outputPeqs.values()) {
            if (state.hasAnyValues()) {
                return true;
            }
        }
        for (InputPeqState state : inputPeqs.values()) {
            if (state.hasAnyValues()) {
                return true;
            }
        }
        for (InputGateState state : inputGates.values()) {
            if (state.hasAnyValues()) {
                return true;
            }
        }
        for (InputGeqState state : inputGeqs.values()) {
            if (state.hasAnyValues()) {
                return true;
            }
        }
        for (CrossoverState state : crossovers.values()) {
            if (state.hasAnyValues()) {
                return true;
            }
        }
        for (CompressorState state : compressors.values()) {
            if (state.hasAnyValues()) {
                return true;
            }
        }
        for (LimiterState state : limiters.values()) {
            if (state.hasAnyValues()) {
                return true;
            }
        }

        return meterState.hasAnyValues() || testToneState.hasAnyValues();
    }

    public synchronized void markGain(DspChannel channel, double db, String source) {
        ChannelState state = channels.get(channel);
        if (state != null) {
            state.updateGain(db, source, false);
        }
    }

    public synchronized void markGainFromDevice(DspChannel channel, double db, String source) {
        ChannelState state = channels.get(channel);
        if (state != null) {
            state.updateGain(db, source, true);
        }
    }

    public synchronized void markMuted(DspChannel channel, boolean muted, String source) {
        ChannelState state = channels.get(channel);
        if (state != null) {
            state.updateMuted(muted, source, false);
        }
    }

    public synchronized void markMutedFromDevice(DspChannel channel, boolean muted, String source) {
        ChannelState state = channels.get(channel);
        if (state != null) {
            state.updateMuted(muted, source, true);
        }
    }

    public synchronized void markPhase(DspChannel channel, boolean inverted, String source) {
        ChannelState state = channels.get(channel);
        if (state != null) {
            state.updatePhase(inverted, source, false);
        }
    }

    public synchronized void markPhaseFromDevice(DspChannel channel, boolean inverted, String source) {
        ChannelState state = channels.get(channel);
        if (state != null) {
            state.updatePhase(inverted, source, true);
        }
    }

    public synchronized void markDelay(DspChannel channel, double delayMs, String source) {
        ChannelState state = channels.get(channel);
        if (state != null) {
            state.updateDelay(delayMs, source, false);
        }
    }

    public synchronized void markDelayFromDevice(DspChannel channel, double delayMs, String source) {
        ChannelState state = channels.get(channel);
        if (state != null) {
            state.updateDelay(delayMs, source, true);
        }
    }

    public synchronized void markCompactMatrix(DspChannel output, CompactMatrix row) {
        matrixOutputs.get(output).setCompactRow(row);
    }

    public synchronized void clearCompactMatrix(DspChannel output) {
        matrixOutputs.put(output, new MatrixOutputState(output));
    }

    public synchronized void markMatrixRoute(DspChannel output, DspChannel input) {
        markMatrixRoutes(output, java.util.List.of(input));
    }

    public synchronized void markMatrixRoutes(DspChannel output, java.util.Collection<DspChannel> inputs) {
        MatrixOutputState state = matrixOutputs.get(output);
        if (state != null) {
            state.setRoutedInputs(inputs);
        }
    }

    public synchronized void markMatrixCrosspointGain(DspChannel output, DspChannel input, double db) {
        MatrixOutputState state = matrixOutputs.get(output);
        if (state != null) {
            state.setCrosspointGain(input, db, "tx", false);
        }
    }

    public synchronized void markMatrixCrosspointGainFromDevice(DspChannel output,
                                                                 DspChannel input,
                                                                 double db,
                                                                 String source) {
        MatrixOutputState state = matrixOutputs.get(output);
        if (state != null) {
            state.setCrosspointGain(input, db, source, true);
        }
    }

    public synchronized void markMatrixCrosspointGainUnknown(DspChannel output, DspChannel input, String source) {
        MatrixOutputState state = matrixOutputs.get(output);
        if (state != null) {
            state.clearCrosspointGain(input, source);
        }
    }

    public synchronized CompactDynamics.Snapshot compactDynamics(DspChannel channel) {
        return compactDynamics.get(channel);
    }

    public synchronized void clearCompactDynamics(DspChannel channel) {
        compactDynamics.remove(channel);
        if (CompactPeq.isInput(channel)) {
            inputGates.put(channel, new InputGateState(channel));
        } else {
            compressors.put(channel, new CompressorState(channel));
            var limiter = limiters.get(channel);
            limiter.updateAttack(null, null, false);
            limiter.updateRelease(null, null, false);
            limiter.updateKnee(null, null, false);
            limiter.updateThreshold(null, null, false);
        }
    }

    public void markCompactDynamics(DspChannel channel, CompactDynamics.Snapshot snapshot,
                                    IntFunction<String> ratioName) {
        markStoredDynamics(channel, snapshot, ratioName, "compact-dynamics-readback");
    }

    public synchronized void markStoredDynamics(DspChannel channel, CompactDynamics.Snapshot snapshot,
                                                IntFunction<String> ratioName, String source) {
        if (snapshot.input()) {
            var gate = inputGates.get(channel);
            var control = Control.GATE;
            var threshold = snapshot.known(control, Field.THRESHOLD);
            var attack = snapshot.known(control, Field.ATTACK);
            var release = snapshot.known(control, Field.RELEASE);
            var hold = snapshot.known(control, Field.HOLD);
            gate.updateThreshold(dynamicsDb(threshold), source, threshold != null);
            gate.updateAttack(dynamicsMs(attack), source, attack != null);
            gate.updateRelease(dynamicsMs(release), source, release != null);
            gate.updateHold(dynamicsMs(hold), source, hold != null);
        } else {
            var compressor = compressors.get(channel);
            var ratio = snapshot.known(Control.COMPRESSOR, Field.RATIO);
            var attack = snapshot.known(Control.COMPRESSOR, Field.ATTACK);
            var release = snapshot.known(Control.COMPRESSOR, Field.RELEASE);
            var knee = snapshot.known(Control.COMPRESSOR, Field.KNEE);
            var threshold = snapshot.known(Control.COMPRESSOR, Field.THRESHOLD);
            compressor.updateRatio(ratio, ratio == null ? null : ratioName.apply(ratio), source, ratio != null);
            compressor.updateAttack(dynamicsMs(attack), source, attack != null);
            compressor.updateRelease(dynamicsMs(release), source, release != null);
            compressor.updateKnee(knee == null ? null : knee.doubleValue(), source, knee != null);
            compressor.updateThreshold(dynamicsDb(threshold), source, threshold != null);

            var limiter = limiters.get(channel);
            attack = snapshot.known(Control.LIMITER, Field.ATTACK);
            release = snapshot.known(Control.LIMITER, Field.RELEASE);
            knee = snapshot.known(Control.LIMITER, Field.KNEE);
            threshold = snapshot.known(Control.LIMITER, Field.THRESHOLD);
            limiter.updateAttack(dynamicsMs(attack), source, attack != null);
            limiter.updateRelease(dynamicsMs(release), source, release != null);
            limiter.updateKnee(knee == null ? null : knee.doubleValue(), source, knee != null);
            limiter.updateThreshold(dynamicsDb(threshold), source, threshold != null);
        }
        compactDynamics.put(channel, snapshot);
    }

    private static Double dynamicsMs(Integer raw) {
        return raw == null ? null : raw + 1.0;
    }

    private static Double dynamicsDb(Integer raw) {
        return raw == null ? null : raw / 2.0 - 90.0;
    }

    public synchronized CompactPeq.Snapshot compactPeq(DspChannel channel) {
        return compactPeqs.get(channel);
    }

    public synchronized void clearCompactPeq(DspChannel channel) {
        compactPeqs.remove(channel);
        if (CompactPeq.isInput(channel)) {
            inputPeqs.put(channel, new InputPeqState(channel));
        } else {
            outputPeqs.put(channel, new OutputPeqState(channel));
        }
    }

    public synchronized void markCompactPeq(DspChannel channel, CompactPeq.Snapshot snapshot, FilterCodecs codecs) {
        String source = "compact-peq-readback";
        for (int i = 0; i < snapshot.bands().size(); i++) {
            var raw = snapshot.bands().get(i);
            var band = CompactPeq.isInput(channel) ? inputPeqs.get(channel).ensureBand(i + 1)
                    : outputPeqs.get(channel).ensureBand(i + 1);
            band.updateGain(raw.validGain() ? (raw.gain() - 120) / 10.0 : null,
                    source, raw.validGain());
            band.updateFrequency(raw.validFrequency() ? codecs.frequency().rawToDouble(raw.frequency()) : null,
                    source, raw.validFrequency());
            band.updateQ(raw.validQ() ? codecs.q().rawToDouble(raw.q()) : null,
                    raw.validQ() ? raw.q() : null, source, raw.validQ());
            band.updateFilterType(raw.validType() ? PeqFilterType.fromRaw(raw.type()) : null, source, raw.validType());
            band.updateBypass(raw.bypass(), source, true);
        }
        compactPeqs.put(channel, snapshot);
    }

    public synchronized void markOutputPeqBand(DspChannel output,
                                               int bandIndex,
                                               double gainDb,
                                               double frequencyHz,
                                               double q,
                                               PeqFilterType filterType,
                                               boolean bypass,
                                               String source) {
        markOutputPeqBand(output, bandIndex, gainDb, frequencyHz, q, null, filterType, bypass, source);
    }

    public synchronized void markOutputPeqBand(DspChannel output, int bandIndex, double gainDb,
                                               double frequencyHz, double q, Integer rawQ,
                                               PeqFilterType filterType, boolean bypass, String source) {
        OutputPeqState state = outputPeqs.get(output);
        if (state == null) {
            return;
        }

        PeqBandState band = state.ensureBand(bandIndex);
        band.updateGain(gainDb, source, false);
        band.updateFrequency(frequencyHz, source, false);
        band.updateQ(q, rawQ, source, false);
        band.updateFilterType(filterType, source, false);
        band.updateBypass(bypass, source, false);
    }

    public synchronized void markOutputPeqFromDevice(DspChannel output,
                                                     int bandIndex,
                                                     double gainDb,
                                                     double frequencyHz,
                                                     double q,
                                                     PeqFilterType filterType,
                                                     boolean bypass,
                                                     String source) {
        markOutputPeqFromDevice(output, bandIndex, gainDb, frequencyHz, q, null, filterType, bypass, source);
    }

    public synchronized void markOutputPeqFromDevice(DspChannel output, int bandIndex, double gainDb,
                                                     double frequencyHz, double q, Integer rawQ,
                                                     PeqFilterType filterType, boolean bypass, String source) {
        OutputPeqState state = outputPeqs.get(output);
        if (state == null) {
            return;
        }

        PeqBandState band = state.ensureBand(bandIndex);
        band.updateGain(gainDb, source, true);
        band.updateFrequency(frequencyHz, source, true);
        band.updateQ(q, rawQ, source, true);
        band.updateFilterType(filterType, source, true);
        band.updateBypass(bypass, source, true);
    }

    public synchronized void markInputPeqBand(DspChannel input,
                                              int bandIndex,
                                              double gainDb,
                                              double frequencyHz,
                                              double q,
                                              PeqFilterType filterType,
                                              boolean bypass,
                                              String source) {
        markInputPeqBand(input, bandIndex, gainDb, frequencyHz, q, null, filterType, bypass, source);
    }

    public synchronized void markInputPeqBand(DspChannel input, int bandIndex, double gainDb,
                                              double frequencyHz, double q, Integer rawQ,
                                              PeqFilterType filterType, boolean bypass, String source) {
        InputPeqState state = inputPeqs.get(input);
        if (state == null) {
            return;
        }

        PeqBandState band = state.ensureBand(bandIndex);
        band.updateGain(gainDb, source, false);
        band.updateFrequency(frequencyHz, source, false);
        band.updateQ(q, rawQ, source, false);
        band.updateFilterType(filterType, source, false);
        band.updateBypass(bypass, source, false);
    }

    public synchronized void markInputPeqFromDevice(DspChannel input,
                                                    int bandIndex,
                                                    double gainDb,
                                                    double frequencyHz,
                                                    double q,
                                                    PeqFilterType filterType,
                                                    boolean bypass,
                                                    String source) {
        InputPeqState state = inputPeqs.get(input);
        if (state == null) {
            return;
        }

        PeqBandState band = state.ensureBand(bandIndex);
        band.updateGain(gainDb, source, true);
        band.updateFrequency(frequencyHz, source, true);
        band.updateQ(q, source, true);
        band.updateFilterType(filterType, source, true);
        band.updateBypass(bypass, source, true);
    }

    public synchronized void markInputGeqBand(DspChannel input,
                                              int bandIndex,
                                              double gainDb,
                                              double frequencyHz,
                                              String source) {
        InputGeqState state = inputGeqs.get(input);
        if (state == null) {
            return;
        }

        InputGeqBandState band = state.ensureBand(bandIndex);
        band.updateFrequency(frequencyHz, source, false);
        band.updateGain(gainDb, source, false);
    }

    public synchronized void markInputGeqBandFromDevice(DspChannel input,
                                                        int bandIndex,
                                                        double gainDb,
                                                        double frequencyHz,
                                                        String source) {
        InputGeqState state = inputGeqs.get(input);
        if (state == null) {
            return;
        }

        InputGeqBandState band = state.ensureBand(bandIndex);
        band.updateFrequency(frequencyHz, source, true);
        band.updateGain(gainDb, source, true);
    }

    public synchronized void markInputGate(DspChannel input,
                                           double thresholdDb,
                                           double holdMs,
                                           double attackMs,
                                           double releaseMs,
                                           String source) {
        InputGateState state = inputGates.get(input);
        if (state == null) {
            return;
        }
        state.updateThreshold(thresholdDb, source, false);
        state.updateHold(holdMs, source, false);
        state.updateAttack(attackMs, source, false);
        state.updateRelease(releaseMs, source, false);
    }

    public synchronized void markInputGateFromDevice(DspChannel input,
                                                     double thresholdDb,
                                                     double holdMs,
                                                     double attackMs,
                                                     double releaseMs,
                                                     String source) {
        InputGateState state = inputGates.get(input);
        if (state == null) {
            return;
        }
        state.updateThreshold(thresholdDb, source, true);
        state.updateHold(holdMs, source, true);
        state.updateAttack(attackMs, source, true);
        state.updateRelease(releaseMs, source, true);
    }

    public synchronized void markCrossoverHighPass(DspChannel channel,
                                                   double frequencyHz,
                                                   CrossoverSlope slope,
                                                   boolean bypass,
                                                   String source) {
        CrossoverState state = crossovers.get(channel);
        if (state == null) {
            return;
        }
        state.highPass().updateFrequency(frequencyHz, source, false);
        state.highPass().updateSlope(slope, source, false);
        state.highPass().updateBypass(bypass, source, false);
    }

    public synchronized void markCrossoverHighPassFromDevice(DspChannel channel,
                                                             double frequencyHz,
                                                             CrossoverSlope slope,
                                                             boolean bypass,
                                                             String source) {
        CrossoverState state = crossovers.get(channel);
        if (state == null) {
            return;
        }
        state.highPass().updateFrequency(frequencyHz, source, true);
        state.highPass().updateSlope(slope, source, true);
        state.highPass().updateBypass(bypass, source, true);
    }

    public synchronized void markCrossoverLowPass(DspChannel channel,
                                                  double frequencyHz,
                                                  CrossoverSlope slope,
                                                  boolean bypass,
                                                  String source) {
        CrossoverState state = crossovers.get(channel);
        if (state == null) {
            return;
        }
        state.lowPass().updateFrequency(frequencyHz, source, false);
        state.lowPass().updateSlope(slope, source, false);
        state.lowPass().updateBypass(bypass, source, false);
    }

    public synchronized void markCrossoverLowPassFromDevice(DspChannel channel,
                                                            double frequencyHz,
                                                            CrossoverSlope slope,
                                                            boolean bypass,
                                                            String source) {
        CrossoverState state = crossovers.get(channel);
        if (state == null) {
            return;
        }
        state.lowPass().updateFrequency(frequencyHz, source, true);
        state.lowPass().updateSlope(slope, source, true);
        state.lowPass().updateBypass(bypass, source, true);
    }

    public synchronized void markCompressorFromDevice(DspChannel output,
                                                      int ratioIndex,
                                                      String ratioLabel,
                                                      double attackMs,
                                                       double releaseMs,
                                                       double kneeDb,
                                                       double thresholdDb,
                                                       double frequencyHz,
                                                       int typeContextRaw,
                                                       int typeRaw,
                                                       String typeLabel,
                                                       String source) {
        CompressorState state = compressors.get(output);
        if (state == null) {
            return;
        }

        applyCompressorControls(state, ratioIndex, ratioLabel, attackMs, releaseMs, kneeDb, thresholdDb, source, true);
        state.updateFrequency(frequencyHz, source, true);
        state.updateTypeContext(typeContextRaw, source, true);
        state.updateType(typeRaw, typeLabel, source, true);
    }

    public synchronized void markCompressor(DspChannel output,
                                            int ratioIndex,
                                            String ratioLabel,
                                            double attackMs,
                                            double releaseMs,
                                            double kneeDb,
                                            double thresholdDb,
                                            double frequencyHz,
                                            int typeContextRaw,
                                            int typeRaw,
                                            String typeLabel,
                                            String source) {
        CompressorState state = compressors.get(output);
        if (state == null) {
            return;
        }

        applyCompressorControls(state, ratioIndex, ratioLabel, attackMs, releaseMs, kneeDb, thresholdDb, source, false);
        state.updateFrequency(frequencyHz, source, false);
        state.updateTypeContext(typeContextRaw, source, false);
        state.updateType(typeRaw, typeLabel, source, false);
    }

    public synchronized void markOutputCompressor(DspChannel output, int ratioIndex, String ratioLabel,
                                                  double attackMs, double releaseMs, double kneeDb, double thresholdDb,
                                                  String source, boolean confirmed) {
        CompressorState state = compressors.get(output);
        if (state != null) {
            applyCompressorControls(state, ratioIndex, ratioLabel, attackMs, releaseMs, kneeDb,
                    thresholdDb, source, confirmed);
        }
    }

    private static void applyCompressorControls(CompressorState state, int ratioIndex, String ratioLabel,
                                                double attackMs, double releaseMs, double kneeDb, double thresholdDb,
                                                String source, boolean confirmed) {
        state.updateRatio(ratioIndex, ratioLabel, source, confirmed);
        state.updateAttack(attackMs, source, confirmed);
        state.updateRelease(releaseMs, source, confirmed);
        state.updateKnee(kneeDb, source, confirmed);
        state.updateThreshold(thresholdDb, source, confirmed);
    }

    public synchronized void markLimiterFromDevice(DspChannel output,
                                                   double attackMs,
                                                   double releaseMs,
                                                   double kneeDb,
                                                   double thresholdDb,
                                                   String source) {
        LimiterState state = limiters.get(output);
        if (state == null) {
            return;
        }

        state.updateAttack(attackMs, source, true);
        state.updateRelease(releaseMs, source, true);
        state.updateKnee(kneeDb, source, true);
        state.updateThreshold(thresholdDb, source, true);
    }

    public synchronized void markLimiter(DspChannel output,
                                         double attackMs,
                                         double releaseMs,
                                         double kneeDb,
                                         double thresholdDb,
                                         String source) {
        LimiterState state = limiters.get(output);
        if (state == null) {
            return;
        }

        state.updateAttack(attackMs, source, false);
        state.updateRelease(releaseMs, source, false);
        state.updateKnee(kneeDb, source, false);
        state.updateThreshold(thresholdDb, source, false);
    }

    public synchronized void markLimiterRuntimeActive(DspChannel output,
                                                      boolean active,
                                                      String source) {
        LimiterState state = limiters.get(output);
        if (state == null) {
            return;
        }
        state.updateRuntimeActive(active, source, true);
    }

    public synchronized void markMeterFromDevice(DspChannel channel,
                                                 int rawLowByte,
                                                 int rawHighByte,
                                                 int slotByte2,
                                                 String source) {
        MeterChannelState meter = meterState.channel(channel);
        if (meter != null) {
            meter.update(rawLowByte, rawHighByte, slotByte2, source, true);
        }
    }

    public synchronized void markMeterStatusByteFromDevice(int statusByteRaw, String source) {
        meterState.updateStatusByte(statusByteRaw, source, true);
    }

    public synchronized void markMeterRuntimePayloadFromDevice(byte[] payload, String source) {
        meterState.updateRuntimePayload(payload, source, true);
    }

    public synchronized void markMeterClipFromDevice(DspChannel channel,
                                                     boolean active,
                                                     String source) {
        markMeterClipFromDevice(channel, Boolean.valueOf(active), source);
    }

    public synchronized void markMeterClipFromDevice(DspChannel channel,
                                                     Boolean active,
                                                     String source) {
        MeterChannelState meter = meterState.channel(channel);
        if (meter != null) {
            meter.updateClipFromMeter(active, source, active != null);
        }
    }

    public synchronized void markTestToneSource(int sourceIndex, String sourceLabel, String source) {
        testToneState.updateSource(sourceIndex, sourceLabel, source, false);
    }

    public synchronized void markTestToneSourceFromDevice(int sourceIndex, String sourceLabel, String source) {
        testToneState.updateSource(sourceIndex, sourceLabel, source, true);
    }

    public synchronized void markTestToneSineFrequency(int sineFrequencyRaw,
                                                       double sineFrequencyHz,
                                                       String source) {
        testToneState.updateSineFrequency(sineFrequencyRaw, sineFrequencyHz, source, false);
    }

    public synchronized void markTestToneSineFrequencyFromDevice(int sineFrequencyRaw,
                                                                 double sineFrequencyHz,
                                                                 String source) {
        testToneState.updateSineFrequency(sineFrequencyRaw, sineFrequencyHz, source, true);
    }

    public synchronized void markTestToneSineSelectorFromDevice(int sineFrequencyRaw, Double sineFrequencyHz, String source) {
        testToneState.updateSineSelector(sineFrequencyRaw, sineFrequencyHz, source, true);
    }

    public synchronized void storeBlock(int blockIndex, byte[] data) {
        if (data == null) {
            return;
        }
        int normalizedIndex = blockIndex & 0xFF;
        lastBlocks.put(normalizedIndex, Arrays.copyOf(data, data.length));
        long revision = ++nextBlockRevision;
        blockRevisions.put(normalizedIndex, revision);
        lastReceivedBlocks.put(normalizedIndex, new ReceivedBlock(data, revision, System.currentTimeMillis()));
    }

    public synchronized byte[] getBlock(int blockIndex) {
        byte[] data = lastBlocks.get(blockIndex & 0xFF);
        return data == null ? null : Arrays.copyOf(data, data.length);
    }

    /** Authoritative receive data, unaffected by optimistic server-originated cache patches. */
    public synchronized ReceivedBlock receivedBlock(int blockIndex) {
        return lastReceivedBlocks.get(blockIndex & 0xFF);
    }

    public record ReceivedBlock(byte[] data, long receiveRevision, long observedAtEpochMs) {
        public ReceivedBlock {
            data = Arrays.copyOf(data, data.length);
        }

        @Override
        public byte[] data() {
            return Arrays.copyOf(data, data.length);
        }
    }

    /**
     * Mirrors a server-originated u16 write into an already cached block.
     * The receive revision deliberately remains unchanged: it represents
     * physical DSP replies and is used to detect fresh refresh responses.
     */
    public synchronized boolean patchCachedBlockUInt16LE(int blockIndex, int dataOffset, int value) {
        byte[] data = lastBlocks.get(blockIndex & 0xFF);
        if (data == null || dataOffset < 0 || dataOffset + 1 >= data.length) {
            return false;
        }
        int normalized = value & 0xFFFF;
        data[dataOffset] = (byte) (normalized & 0xFF);
        data[dataOffset + 1] = (byte) ((normalized >>> 8) & 0xFF);
        return true;
    }

    /**
     * Mirrors one bit of a server-originated write into an already cached block.
     * The receive revision stays unchanged because no physical readback occurred.
     */
    public synchronized boolean patchCachedBlockBit(
            int blockIndex,
            int dataOffset,
            int mask,
            boolean enabled
    ) {
        byte[] data = lastBlocks.get(blockIndex & 0xFF);
        if (data == null || dataOffset < 0 || dataOffset >= data.length) {
            return false;
        }
        int normalizedMask = mask & 0xFF;
        int current = data[dataOffset] & 0xFF;
        data[dataOffset] = (byte) (enabled
                ? current | normalizedMask
                : current & ~normalizedMask);
        return true;
    }

    /**
     * Monotonically increasing receive revision for a parameter block.
     * A caller can record the value before requesting a block and wait until it
     * changes instead of mistaking an old cache entry for a fresh DSP reply.
     */
    public synchronized long blockRevision(int blockIndex) {
        return blockRevisions.getOrDefault(blockIndex & 0xFF, 0L);
    }

    public synchronized void storePresetName(int presetIndex, String name) {
        int normalizedIndex = presetIndex & 0xFF;
        presetNames.put(normalizedIndex, name == null ? "" : name);
        presetNameRevisions.put(normalizedIndex, ++nextPresetNameRevision);
    }

    public synchronized String presetName(int presetIndex) {
        return presetNames.get(presetIndex & 0xFF);
    }

    public synchronized long presetNameRevision(int presetIndex) {
        return presetNameRevisions.getOrDefault(presetIndex & 0xFF, 0L);
    }

    public synchronized boolean hasCachedBlocks() {
        return !lastBlocks.isEmpty();
    }

    public synchronized void clearCachedBlocks() {
        lastBlocks.clear();
        lastReceivedBlocks.clear();
        blockRevisions.clear();
    }

    public synchronized List<Integer> cachedBlockIndices() {
        List<Integer> indices = new ArrayList<>(lastBlocks.keySet());
        indices.sort(Integer::compareTo);
        return indices;
    }
}
