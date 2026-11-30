package de.drremote.dsp408controller.runtime;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import de.drremote.dsp408.api.RawTxDto;
import de.drremote.dsp408controller.core.codec.DspCodecRegistry;
import de.drremote.dsp408controller.core.protocol.DspChannel;
import de.drremote.dsp408controller.core.protocol.DspProtocol;
import de.drremote.dsp408controller.core.service.DspController;
import de.drremote.dsp408controller.core.state.CompressorState;
import de.drremote.dsp408controller.core.state.InputGateState;
import de.drremote.dsp408controller.core.state.LimiterState;

/** Owns input gates, compressors and output limiter writes. */
final class DspDynamicsCommands {
    private final DspController controller;
    private final DspRuntimeDtoMapper dtoMapper;
    private final DspTransactionCoordinator transactions;
    private final Map<DspChannel, RememberedLimiterKnee> confirmedLimiterKnees = new ConcurrentHashMap<>();

    private record RememberedLimiterKnee(LimiterState state, int raw) {
    }

    DspDynamicsCommands(
            DspController controller,
            DspRuntimeDtoMapper dtoMapper,
            DspTransactionCoordinator transactions
    ) {
        this.controller = controller;
        this.dtoMapper = dtoMapper;
        this.transactions = transactions;
    }


    RawTxDto setInputGate(String channelId, double thresholdDb, double holdMs, double attackMs,
                                              double releaseMs) throws Exception {
        DspChannel channel = DspChannel.parse(channelId);
        controller.setInputGate(channel, thresholdDb, holdMs, attackMs, releaseMs);
        return buildRawTxDto(DspProtocol.buildInputGate(inputNumber(channel), thresholdDb, holdMs, attackMs, releaseMs));
    }

    RawTxDto setInputGateThreshold(String channelId, double thresholdDb) throws Exception {
        DspChannel channel = DspChannel.parse(channelId);
        InputGateState gate = controller.state().inputGate(channel);
        controller.setInputGateThreshold(channel, thresholdDb);
        return buildRawTxDto(DspProtocol.buildInputGate(inputNumber(channel), thresholdDb, gate.holdMs(), gate.attackMs(), gate.releaseMs()));
    }

    RawTxDto setInputGateHold(String channelId, double holdMs) throws Exception {
        DspChannel channel = DspChannel.parse(channelId);
        InputGateState gate = controller.state().inputGate(channel);
        controller.setInputGateHold(channel, holdMs);
        return buildRawTxDto(DspProtocol.buildInputGate(inputNumber(channel), gate.thresholdDb(), holdMs, gate.attackMs(), gate.releaseMs()));
    }

    RawTxDto setInputGateAttack(String channelId, double attackMs) throws Exception {
        DspChannel channel = DspChannel.parse(channelId);
        InputGateState gate = controller.state().inputGate(channel);
        controller.setInputGateAttack(channel, attackMs);
        return buildRawTxDto(DspProtocol.buildInputGate(inputNumber(channel), gate.thresholdDb(), gate.holdMs(), attackMs, gate.releaseMs()));
    }

    RawTxDto setInputGateRelease(String channelId, double releaseMs) throws Exception {
        DspChannel channel = DspChannel.parse(channelId);
        InputGateState gate = controller.state().inputGate(channel);
        controller.setInputGateRelease(channel, releaseMs);
        return buildRawTxDto(DspProtocol.buildInputGate(inputNumber(channel), gate.thresholdDb(), gate.holdMs(), gate.attackMs(), releaseMs));
    }

    RawTxDto setCompressor(String channelId, double thresholdDb, String ratioLabel, double attackMs,
                           double releaseMs, double kneeDb) throws Exception {
        DspChannel channel = DspChannel.parse(channelId);
        if (channel.index() >= DspChannel.OUT_1.index()) {
            byte[] payload = transactions.withMetersPaused(() -> controller.hasCompactDynamics()
                    ? controller.writeCompactOutputCompressor(channel, thresholdDb, ratioLabel, attackMs, releaseMs, kneeDb)
                    : controller.openParameterSession()
                            .writeOutputCompressor(channel, thresholdDb, ratioLabel, attackMs, releaseMs, kneeDb));
            return buildRawTxDto(payload);
        }
        controller.setCompressor(channel, thresholdDb, ratioLabel, attackMs, releaseMs, kneeDb);
        CompressorState state = controller.state().compressor(channel);
        return buildRawTxDto(DspProtocol.buildInputCompressor(
                channel,
                state.ratioIndex(),
                DspCodecRegistry.dynamicsTimeMsToRaw(state.attackMs(), 1.0, 999.0),
                DspCodecRegistry.dynamicsTimeMsToRaw(state.releaseMs(), 10.0, 3000.0),
                (int) Math.round(state.kneeDb()),
                DspCodecRegistry.dynamicsThresholdDbToRaw(state.thresholdDb(), -90.0, 20.0),
                controller.filterCodecs().frequency().doubleToRaw(state.frequencyHz()),
                state.typeContextRaw(),
                state.typeRaw()
        ));
    }

    RawTxDto setLimiter(String outputId, double thresholdDb, double attackMs, double releaseMs)
            throws Exception {
        DspChannel output = DspChannel.parse(outputId);
        if (controller.hasCompactDynamics()) {
            return buildRawTxDto(transactions.withMetersPaused(() ->
                    controller.writeCompactOutputLimiter(output, thresholdDb, attackMs, releaseMs, null)));
        }
        rememberConfirmedLimiterKnees();
        byte[] payload = transactions.withMetersPaused(() -> writeLimiterAndUpdateCache(
                output,
                thresholdDb,
                attackMs,
                releaseMs,
                "api limiter tx repeated"
        ));
        return buildRawTxDto(payload);
    }


    RawTxDto setLimiter(String outputId, double thresholdDb, double attackMs, double releaseMs, double kneeDb)
            throws Exception {
        DspChannel output = DspChannel.parse(outputId);
        return buildRawTxDto(transactions.withMetersPaused(() ->
                controller.writeCompactOutputLimiter(output, thresholdDb, attackMs, releaseMs, kneeDb)));
    }

    byte[] writeLimiterAndUpdateCache(
            DspChannel output,
            double thresholdDb,
            double attackMs,
            double releaseMs,
            String source
    ) throws Exception {
        int attackRaw = DspCodecRegistry.dynamicsTimeMsToRaw(attackMs, 1.0, 999.0);
        int releaseRaw = DspCodecRegistry.dynamicsTimeMsToRaw(releaseMs, 10.0, 3000.0);
        int thresholdRaw = DspCodecRegistry.dynamicsThresholdDbToRaw(
                thresholdDb, -90.0, 20.0
        );
        var session = controller.openParameterSession();
        if (controller.hasFirFeatures()) {
            return session.writeFirLimiterKeepingKnee(output, attackRaw, releaseRaw, thresholdRaw, source);
        }
        LimiterState state = controller.state().limiter(output);
        int kneeRaw = resolveCachedLimiterKnee(output, state);
        byte[] payload = session.writeLimiter(output, attackRaw, releaseRaw, kneeRaw, thresholdRaw, source);
        if (session.isCurrent()) {
            confirmedLimiterKnees.put(output, new RememberedLimiterKnee(state, kneeRaw));
        }
        return payload;
    }

    private static boolean usableLimiterKnee(Double knee) {
        return knee != null && knee >= 0 && knee <= 0xFFFF;
    }

    void rememberConfirmedLimiterKnees() {
        if (controller.hasFirFeatures()) {
            return;
        }
        for (DspChannel channel : DspChannel.values()) {
            if (channel.index() < DspChannel.OUT_1.index()) {
                continue;
            }
            LimiterState state = controller.state().limiter(channel);
            if (state != null && state.kneeConfirmedFromDevice()) {
                Double knee = state.kneeDb();
                if (usableLimiterKnee(knee)) {
                    confirmedLimiterKnees.put(channel, new RememberedLimiterKnee(state, (int) Math.round(knee)));
                }
            }
        }
    }

    private int resolveCachedLimiterKnee(DspChannel output, LimiterState state) {
        Double knee = state == null ? null : state.kneeDb();
        if (usableLimiterKnee(knee)) {
            return (int) Math.round(knee);
        }
        RememberedLimiterKnee remembered = confirmedLimiterKnees.get(output);
        if (remembered != null && remembered.state() == state) {
            return remembered.raw();
        }
        throw new IllegalStateException(
                "Limiter-Knee für " + output.displayName()
                        + " fehlt im Server-Cache. Zuerst /refresh ausführen."
        );
    }

    private RawTxDto buildRawTxDto(byte[] payload) {
        return dtoMapper.rawTx(payload);
    }

    private static int inputNumber(DspChannel channel) {
        return channel.index();
    }
}

