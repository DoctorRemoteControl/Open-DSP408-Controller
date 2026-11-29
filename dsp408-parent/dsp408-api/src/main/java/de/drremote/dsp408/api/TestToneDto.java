package de.drremote.dsp408.api;

import java.util.List;

/** Stored generator words and supported sine frequencies indexed by selector. */
public record TestToneDto(int sourceRaw, int sineSelectorRaw, List<Double> sineFrequenciesHz) {
    public TestToneDto {
        sineFrequenciesHz = List.copyOf(sineFrequenciesHz);
    }
}
