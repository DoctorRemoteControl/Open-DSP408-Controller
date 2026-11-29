package de.drremote.dsp408controller.core.service;

/** A decoded value and the revision and time of the parameter block that supplied it. */
public record DspParameterReading(Object value, int blockIndex, long receiveRevision, long observedAtEpochMs) { }
