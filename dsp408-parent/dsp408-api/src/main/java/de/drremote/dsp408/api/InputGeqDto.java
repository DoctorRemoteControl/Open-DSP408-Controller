package de.drremote.dsp408.api;

import java.util.List;

/** Stored fixed-frequency bands confirmed by a device read, in band order. */
public record InputGeqDto(String id, List<Band> bands) {
    public InputGeqDto {
        bands = List.copyOf(bands);
    }

    public record Band(int bandIndex, double frequencyHz, double gainDb) {}
}
