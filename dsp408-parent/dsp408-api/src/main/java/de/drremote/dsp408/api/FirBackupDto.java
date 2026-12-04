package de.drremote.dsp408.api;

/** Readback of one complete coefficient range and its stored filename. */
public record FirBackupDto(String channel, String firmware, String name, float[] coefficients) { }
