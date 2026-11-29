package de.drremote.dsp408.api;

/** Output compressor activity and the editor indicators supported by the active profile. */
public record OutputDynamicsMeterDto(
        boolean compressorActive,
        Boolean compressorIndicatorActive,
        Boolean limiterIndicatorActive,
        Boolean overviewIndicatorActive
) {
}
