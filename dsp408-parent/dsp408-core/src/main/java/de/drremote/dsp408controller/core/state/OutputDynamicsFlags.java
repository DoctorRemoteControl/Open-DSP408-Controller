package de.drremote.dsp408controller.core.state;

/** The two raw output status bits from a single ordinary meter reply. */
public record OutputDynamicsFlags(boolean compressorActive, boolean limiterActive) {
}
