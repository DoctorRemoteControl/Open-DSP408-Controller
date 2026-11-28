package de.drremote.dsp408controller.runtime;

import de.drremote.dsp408.api.RawTxDto;
import de.drremote.dsp408controller.core.protocol.DspProtocol;
import de.drremote.dsp408controller.core.service.DspController;

/** Owns test-tone source and sine-frequency commands. */
final class DspTestToneCommands {
    private final DspController controller;
    private final DspRuntimeDtoMapper dtoMapper;

    DspTestToneCommands(DspController controller, DspRuntimeDtoMapper dtoMapper) {
        this.controller = controller;
        this.dtoMapper = dtoMapper;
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
