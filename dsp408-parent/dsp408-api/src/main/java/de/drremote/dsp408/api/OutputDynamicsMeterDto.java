package de.drremote.dsp408.api;

/** The V0104 compressor bit and the v1.05 editor's derived display states. */
public record OutputDynamicsMeterDto(
        boolean compressorActive,
        Boolean compressorIndicatorActive,
        Boolean limiterIndicatorActive,
        Boolean overviewIndicatorActive
) {
}
