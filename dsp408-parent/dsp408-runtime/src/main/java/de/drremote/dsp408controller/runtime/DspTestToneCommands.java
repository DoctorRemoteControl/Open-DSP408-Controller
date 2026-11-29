package de.drremote.dsp408controller.runtime;

import java.io.IOException;
import java.util.List;
import java.util.stream.IntStream;

import de.drremote.dsp408.api.RawTxDto;
import de.drremote.dsp408.api.TestToneDto;
import de.drremote.dsp408controller.core.protocol.DspProtocol;
import de.drremote.dsp408controller.core.service.DspController;

/** Owns test-tone source and sine-frequency commands. */
final class DspTestToneCommands {
    private static final List<Double> SINE_FREQUENCIES = IntStream.iterate(0, DspProtocol::isTestToneSineSelector, i -> i + 1)
            .mapToObj(DspProtocol::testToneSineFrequencyHz).toList();

    private final DspController controller;
    private final DspRuntimeDtoMapper dtoMapper;

    DspTestToneCommands(DspController controller, DspRuntimeDtoMapper dtoMapper) {
        this.controller = controller;
        this.dtoMapper = dtoMapper;
    }

    TestToneDto read() throws IOException {
        var settings = controller.readStoredTestTone();
        return new TestToneDto(settings.sourceRaw(), settings.sineSelectorRaw(), SINE_FREQUENCIES, settings.writable());
    }

    RawTxDto setSource(String source) throws Exception {
        return dtoMapper.rawTx(controller.setTestToneSource(source));
    }

    RawTxDto setSineFrequency(double hz) throws Exception {
        return setSineFrequencyRaw(DspProtocol.findNearestTestToneSineSelector(hz));
    }

    RawTxDto setSineFrequencyRaw(int selectorRaw) throws Exception {
        return dtoMapper.rawTx(controller.setTestToneSineFrequencyRaw(selectorRaw));
    }

    RawTxDto disable() throws Exception {
        return setSource("off");
    }
}
