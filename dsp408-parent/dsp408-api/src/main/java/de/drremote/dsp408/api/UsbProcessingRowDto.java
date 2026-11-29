package de.drremote.dsp408.api;

import java.util.Map;

/** Exact row revision, link-aware write capability, and settings read from USB. Band is zero for dynamics. */
public record UsbProcessingRowDto(int band, String revision, boolean writable, Map<String, Double> values) {}
