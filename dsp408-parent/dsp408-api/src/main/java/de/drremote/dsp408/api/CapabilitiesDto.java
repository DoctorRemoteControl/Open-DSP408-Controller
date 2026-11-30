package de.drremote.dsp408.api;

import java.util.List;

/** RAM-only snapshot; a known historical identity does not imply a live connection. */
public record CapabilitiesDto(String dspId, boolean connected, boolean firmwareRecognized,
        String deviceVersion, String libraryType, List<String> parameterNames,
        List<ChannelCapabilitiesDto> channels, String unavailableReason,
        boolean presetExportSupported, boolean nativePresetWritable, boolean channelNameWritable,
        boolean channelLinksWritable, boolean usbProcessingWritable, boolean nativePresetDirectoryReadable) {
    public CapabilitiesDto(String dspId, boolean connected, boolean firmwareRecognized, String deviceVersion,
            String libraryType, List<String> parameterNames, List<ChannelCapabilitiesDto> channels, String unavailableReason,
            boolean presetExportSupported, boolean nativePresetWritable, boolean channelNameWritable, boolean channelLinksWritable,
            boolean usbProcessingWritable) {
        this(dspId, connected, firmwareRecognized, deviceVersion, libraryType, parameterNames, channels, unavailableReason,
                presetExportSupported, nativePresetWritable, channelNameWritable, channelLinksWritable, usbProcessingWritable, false);
    }
    public CapabilitiesDto(String dspId, boolean connected, boolean firmwareRecognized, String deviceVersion,
            String libraryType, List<String> parameterNames, List<ChannelCapabilitiesDto> channels, String unavailableReason,
            boolean presetExportSupported, boolean nativePresetWritable, boolean channelNameWritable, boolean channelLinksWritable) {
        this(dspId, connected, firmwareRecognized, deviceVersion, libraryType, parameterNames, channels, unavailableReason,
                presetExportSupported, nativePresetWritable, channelNameWritable, channelLinksWritable, false);
    }

    public CapabilitiesDto(String dspId, boolean connected, boolean firmwareRecognized, String deviceVersion,
            String libraryType, List<String> parameterNames, List<ChannelCapabilitiesDto> channels, String unavailableReason,
            boolean presetExportSupported, boolean nativePresetWritable, boolean channelNameWritable) {
        this(dspId, connected, firmwareRecognized, deviceVersion, libraryType, parameterNames, channels, unavailableReason,
                presetExportSupported, nativePresetWritable, channelNameWritable, false);
    }

    public CapabilitiesDto(String dspId, boolean connected, boolean firmwareRecognized, String deviceVersion,
            String libraryType, List<String> parameterNames, List<ChannelCapabilitiesDto> channels, String unavailableReason) {
        this(dspId, connected, firmwareRecognized, deviceVersion, libraryType, parameterNames, channels, unavailableReason,
                false, false, false);
    }
    public CapabilitiesDto {
        parameterNames = parameterNames == null ? List.of() : List.copyOf(parameterNames);
        channels = channels == null ? List.of() : List.copyOf(channels);
    }
}
