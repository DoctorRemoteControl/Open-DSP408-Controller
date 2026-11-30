package de.drremote.dsp408controller.core.decode;

import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Supplier;

import de.drremote.dsp408controller.core.library.ClassicMeterOnlyProfile;
import de.drremote.dsp408controller.core.library.DspLibrary;
import de.drremote.dsp408controller.core.protocol.DspProtocol;
import de.drremote.dsp408controller.core.state.DspState;
import de.drremote.dsp408controller.util.Hex;

public final class DspPayloadRouter {
    private final DspState state;
    private final Consumer<String> log;
    private final Consumer<String> deviceVersionConsumer;
    private final Consumer<byte[]> systemInfoConsumer;
    private final Supplier<String> deviceVersion;

    private final List<BlockDecoder> blockDecoders;
    private final MeterPayloadDecoder meterPayloadDecoder;

    public DspPayloadRouter(DspState state,
                            Consumer<String> log,
                            Consumer<String> deviceVersionConsumer,
                            Consumer<byte[]> systemInfoConsumer,
                            DspLibrary library) {
        this(state, log, deviceVersionConsumer, systemInfoConsumer, library, () -> null);
    }

    public DspPayloadRouter(DspState state,
                            Consumer<String> log,
                            Consumer<String> deviceVersionConsumer,
                            Consumer<byte[]> systemInfoConsumer,
                            DspLibrary library,
                            Supplier<String> deviceVersion) {
        this.state = state;
        this.log = log;
        this.deviceVersionConsumer = deviceVersionConsumer;
        this.systemInfoConsumer = systemInfoConsumer;
        this.deviceVersion = deviceVersion;

        this.blockDecoders = List.of(
                new GainBlockDecoder(state, log, library),
                new MuteBlockDecoder(state, log, library, deviceVersion),
                new PhaseBlockDecoder(state, log, library),
                new DelayBlockDecoder(state, log, library),
                new CrossoverBlockDecoder(state, log, library, deviceVersion),
                new InputGateBlockDecoder(state, log, library),
                new InputPeqBlockDecoder(state, log, library, deviceVersion),
                new InputGeqBlockDecoder(state, log, library),
                new OutputPeqBlockDecoder(state, log, library, deviceVersion),
                new MatrixRoutingBlockDecoder(state, log, library),
                new MatrixCrosspointGainBlockDecoder(state, log, library),
                new CompressorBlockDecoder(state, log, library, () -> "DSP408 V0104".equals(deviceVersion.get()), deviceVersion),
                new LimiterBlockDecoder(state, log, library),
                new TestToneBlockDecoder(state, log, library, () -> "DSP408 V0104".equals(deviceVersion.get()))
        );

        this.meterPayloadDecoder = new MeterPayloadDecoder(state, log, library, deviceVersion);
    }

    public void onPayload(byte[] payload) {
        if (DspProtocol.isAck(payload) || DspProtocol.isLoginPayload(payload)) {
            return;
        }

        if (DspProtocol.isHandshakeInitReply(payload)) {
            if (log != null) {
                log.accept("Handshake init confirmed by DSP");
            }
            return;
        }

        if (DspProtocol.isHandshakeAckReply(payload)) {
            String deviceVersion = DspProtocol.handshakeDeviceVersion(payload);
            if (ClassicMeterOnlyProfile.forVersion(deviceVersion) != null
                    && (payload[0] != 1 || payload[1] != 0 || Byte.toUnsignedInt(payload[2]) != payload.length - 3)) {
                return;
            }
            if (deviceVersion != null) {
                if (deviceVersionConsumer != null) {
                    deviceVersionConsumer.accept(deviceVersion);
                }
                if (log != null) {
                    log.accept("Device version detected: " + deviceVersion);
                }
            }
            return;
        }

        if (DspProtocol.isSystemInfoReply(payload)) {
            byte[] copy = Arrays.copyOf(payload, payload.length);
            if (systemInfoConsumer != null) {
                systemInfoConsumer.accept(copy);
            }
            if (log != null) {
                log.accept("System info received: " + Hex.format(payload));
            }
            return;
        }

        if (DspProtocol.isRuntimeMeterResponse(payload)) {
            meterPayloadDecoder.decode(payload);
            return;
        }

        // The meter-only startup consumes the LIMIT settings as matched replies.
        if (ClassicMeterOnlyProfile.forVersion(deviceVersion.get()) != null) {
            return;
        }

        if (DspProtocol.isPresetNameResponse(payload)) {
            int presetIndex = DspProtocol.presetNameResponseIndex(payload);
            String presetName = DspProtocol.presetNameResponseName(payload);
            state.storePresetName(presetIndex, presetName);
            if (log != null) {
                log.accept("PRESET NAME RX index=" + presetIndex + " name=" + presetName);
            }
            return;
        }

        if (DspProtocol.isBlockResponse(payload)) {
            int blockIndex = DspProtocol.blockResponseIndex(payload);
            byte[] data = DspProtocol.blockResponseData(payload);

            state.storeBlock(blockIndex, data);

            for (BlockDecoder decoder : blockDecoders) {
                try {
                    decoder.decode(blockIndex, data);
                } catch (Exception e) {
                    if (log != null) {
                        log.accept("Decoder error in " + decoder.getClass().getSimpleName() + ": " + e.getMessage());
                    }
                }
            }

            if (log != null) {
                log.accept("BLOCK RX index=" + Hex.byteToHex(blockIndex)
                        + " len=" + data.length
                        + " data=" + Hex.format(data));
            }
            return;
        }

        if (log != null) {
            log.accept("UNKNOWN RX PAYLOAD: " + Hex.format(payload));
        }
    }
}
