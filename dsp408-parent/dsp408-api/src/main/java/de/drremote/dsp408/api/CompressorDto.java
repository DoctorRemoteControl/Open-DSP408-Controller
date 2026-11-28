package de.drremote.dsp408.api;

/** Settings shared by the two compressor channel types. */
public sealed interface CompressorDto permits InputCompressorDto, OutputCompressorDto {
    String id();
    String displayName();
    int index();
    Integer ratioIndex();
    String ratioLabel();
    Double attackMs();
    Double releaseMs();
    Double kneeDb();
    Double thresholdDb();
}
