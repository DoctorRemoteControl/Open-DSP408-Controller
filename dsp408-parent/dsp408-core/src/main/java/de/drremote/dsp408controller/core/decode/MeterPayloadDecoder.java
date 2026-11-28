package de.drremote.dsp408controller.core.decode;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.function.Supplier;

import de.drremote.dsp408controller.core.library.ClassicMeterOnlyProfile;
import de.drremote.dsp408controller.core.library.DspLibrary;
import de.drremote.dsp408controller.core.library.MeterLayout;
import de.drremote.dsp408controller.core.library.MeterLayout.ClipBracket;
import de.drremote.dsp408controller.core.library.MeterSlotLocation;
import de.drremote.dsp408controller.core.protocol.DspChannel;
import de.drremote.dsp408controller.core.protocol.DspProtocol;
import de.drremote.dsp408controller.core.state.DspState;
import de.drremote.dsp408controller.core.state.MeterLevelDecoder;

public final class MeterPayloadDecoder {
    private static final DspChannel[] OUTPUTS = {
            DspChannel.OUT_1,
            DspChannel.OUT_2,
            DspChannel.OUT_3,
            DspChannel.OUT_4,
            DspChannel.OUT_5,
            DspChannel.OUT_6,
            DspChannel.OUT_7,
            DspChannel.OUT_8
    };

    private final DspState state;
    private final Consumer<String> log;
    private final DspLibrary library;
    private final Supplier<String> deviceVersion;

    public MeterPayloadDecoder(DspState state, Consumer<String> log, DspLibrary library) {
        this(state, log, library, () -> null);
    }

    MeterPayloadDecoder(DspState state, Consumer<String> log, DspLibrary library, Supplier<String> deviceVersion) {
        this.state = state;
        this.log = log;
        this.library = library;
        this.deviceVersion = deviceVersion;
    }

    public void decode(byte[] payload) {
        if (!DspProtocol.isRuntimeMeterResponse(payload)) {
            return;
        }

        MeterLayout layout = library.meterLayout();
        if (layout == null || !layout.hasSlots()) {
            return;
        }

        int expectedLength = layout.responseLengthBytes();
        String firmware = deviceVersion.get();
        ClassicMeterOnlyProfile meterOnly = ClassicMeterOnlyProfile.forVersion(firmware);
        if (payload.length < expectedLength || (!library.hasFirFeatures() && payload.length != expectedLength)
                || (meterOnly != null && (payload[1] != 0 || payload[2] != 0x27))) {
            if (log != null) {
                log.accept("METER RX skipped: invalid payload length for configured meter layout");
            }
            return;
        }

        List<String> messages = log == null ? null : new ArrayList<>(layout.slots().size() + 1);
        // API readers use the same monitor for projections of a complete meter reply.
        synchronized (state) {
            updateMeters(payload, layout, messages, firmware, meterOnly);
        }
        if (messages != null) {
            messages.forEach(log);
        }
    }

    private void updateMeters(byte[] payload, MeterLayout layout, List<String> messages,
                              String firmware, ClassicMeterOnlyProfile meterOnly) {
        boolean firDevice = library.hasFirFeatures();

        for (MeterSlotLocation slot : layout.slots()) {
            if (meterOnly != null && !meterOnly.channels().contains(slot.channel())) {
                continue;
            }
            int offset = slot.payloadOffset();
            if (payload.length < offset + slot.widthBytes() || slot.widthBytes() < 3) {
                continue;
            }

            int rawLow = payload[offset] & 0xFF;
            int rawHigh = payload[offset + 1] & 0xFF;
            int slotByte2 = payload[offset + 2] & 0xFF;
            int rawValue = rawLow | (rawHigh << 8);

            String source = String.format(Locale.ROOT, "cmd40@%02X", offset);
            state.markMeterFromDevice(slot.channel(), rawLow, rawHigh, slotByte2, source);

            ClipBracket bracket = layout.clipBracket(slot.channel(), firmware);
            Double legacyThreshold = layout.legacyClipThresholdRaw(slot.channel(), firmware);
            if (firDevice && !MeterLevelDecoder.isFir408AmplitudeValid(rawValue)) {
                state.markMeterClipFromDevice(slot.channel(), null, null);
            } else if (bracket != null) {
                state.markMeterClipFromDevice(slot.channel(), classifyClip(rawValue, slotByte2, bracket, firDevice), source);
            } else if (legacyThreshold != null) {
                double preciseRawValue = rawValue + (slotByte2 / 256.0);
                boolean silence = firDevice && MeterLevelDecoder.isFir408Silence(rawValue);
                state.markMeterClipFromDevice(
                        slot.channel(),
                        !silence && preciseRawValue >= legacyThreshold,
                        String.format(
                                Locale.ROOT,
                                "cmd40@%02X raw=%.6f threshold=%.6f",
                                offset,
                                preciseRawValue,
                                legacyThreshold
                        )
                );
            } else if (firDevice) {
                state.markMeterClipFromDevice(slot.channel(), null, null);
            }

            if (messages != null) {
                messages.add(String.format(
                        Locale.ROOT,
                        "METER RX %s -> raw=0x%04X aux=0x%02X",
                        slot.channel().displayName(),
                        rawValue,
                        slotByte2
                ));
            }
        }

        if (layout.statusByteOffset() >= 0 && payload.length > layout.statusByteOffset()) {
            int statusByte = payload[layout.statusByteOffset()] & 0xFF;
            state.markMeterStatusByteFromDevice(
                    statusByte,
                    String.format(Locale.ROOT, "cmd40@%02X", layout.statusByteOffset())
            );
        }

        if (layout.limiterMaskOffset() >= 0 && payload.length > layout.limiterMaskOffset()) {
            int limiterMask = payload[layout.limiterMaskOffset()] & 0xFF;
            for (int bit = 0; bit < OUTPUTS.length; bit++) {
                if (meterOnly != null && !meterOnly.channels().contains(OUTPUTS[bit])) {
                    continue;
                }
                boolean active = (limiterMask & (1 << bit)) != 0;
                state.markLimiterRuntimeActive(
                        OUTPUTS[bit],
                        active,
                        String.format(Locale.ROOT, "cmd40@%02X bit%d", layout.limiterMaskOffset(), bit)
                );
            }

            if (messages != null) {
                messages.add(String.format(
                        Locale.ROOT,
                        "METER RX limiterMask=0x%02X",
                        limiterMask
                ));
            }
        }
        state.markMeterRuntimePayloadFromDevice(payload, "cmd40");
    }

    private static Boolean classifyClip(int rawValue, int slotByte2, ClipBracket bracket, boolean firDevice) {
        if (firDevice && MeterLevelDecoder.isFir408Silence(rawValue)) {
            return false;
        }
        int bits = MeterLevelDecoder.packedFloat32Bits(rawValue, slotByte2);
        float amplitude = Float.intBitsToFloat(bits);
        if (!Float.isFinite(amplitude) || amplitude < 0.0f) {
            return null;
        }
        // Nonnegative finite Float32 encodings sort in amplitude order.
        if (bits <= bracket.offUpperBits()) {
            return false;
        }
        if (bits >= bracket.onLowerBits()) {
            return true;
        }
        return null;
    }
}
