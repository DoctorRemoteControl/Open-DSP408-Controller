package de.drremote.dsp408controller.core.decode;

import java.util.Locale;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import de.drremote.dsp408controller.core.library.DspLibrary;
import de.drremote.dsp408controller.core.library.TestToneReadSpec;
import de.drremote.dsp408controller.core.protocol.DspProtocol;
import de.drremote.dsp408controller.core.state.DspState;

public final class TestToneBlockDecoder implements BlockDecoder {
    private final DspState state;
    private final Consumer<String> log;
    private final TestToneReadSpec spec;
    private final BooleanSupplier firmwareMatches;

    public TestToneBlockDecoder(DspState state, Consumer<String> log, DspLibrary library) {
        this(state, log, library, () -> true);
    }

    TestToneBlockDecoder(DspState state, Consumer<String> log, DspLibrary library, BooleanSupplier firmwareMatches) {
        this.state = state;
        this.log = log;
        this.spec = library.testToneReadSpec();
        this.firmwareMatches = firmwareMatches;
    }

    @Override
    public void decode(int blockIndex, byte[] data) {
        if (spec == null || data == null || data.length != 48
                || blockIndex != spec.blockIndex() || !firmwareMatches.getAsBoolean()) {
            return;
        }

        Integer sourceRaw = readUInt16LE(data, spec.sourceDataOffset());
        Integer sineFrequencyRaw = readUInt16LE(data, spec.sineFrequencyDataOffset());
        if (sourceRaw == null || sineFrequencyRaw == null) {
            return;
        }

        String sourceLabel = DspProtocol.testToneSourceLabel(sourceRaw);
        Double sineFrequencyHz = DspProtocol.isTestToneSineSelector(sineFrequencyRaw)
                ? DspProtocol.testToneSineFrequencyHz(sineFrequencyRaw) : null;

        synchronized (state) {
            state.markTestToneSourceFromDevice(sourceRaw, sourceLabel,
                    String.format(Locale.ROOT, "block:%02X@%02X raw=%d", blockIndex, spec.sourceDataOffset(), sourceRaw));
            state.markTestToneSineSelectorFromDevice(sineFrequencyRaw, sineFrequencyHz,
                    String.format(Locale.ROOT, "block:%02X@%02X raw=%d", blockIndex, spec.sineFrequencyDataOffset(), sineFrequencyRaw));
        }

        if (log != null) {
            log.accept(String.format(
                    Locale.ROOT,
                    "TONE RX source=%s(0x%02X) sineRaw=%d sineHz=%s",
                    sourceLabel,
                    sourceRaw,
                    sineFrequencyRaw,
                    sineFrequencyHz == null ? "unknown" : sineFrequencyHz
            ));
        }
    }

    private static Integer readUInt16LE(byte[] data, int offset) {
        if (offset < 0 || data.length - 1 <= offset) {
            return null;
        }
        return Byte.toUnsignedInt(data[offset]) | (Byte.toUnsignedInt(data[offset + 1]) << 8);
    }
}
