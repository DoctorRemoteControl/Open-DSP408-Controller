package de.drremote.dsp408.api;

/** Confirmed crossover settings. A null pass indicates that its device record was unavailable or invalid. */
public record CrossoverDto(Filter highPass, Filter lowPass, boolean lanWriteSupported) {
    public CrossoverDto(Filter highPass, Filter lowPass) {
        this(highPass, lowPass, false);
    }

    public record Filter(double frequencyHz, String slope, boolean bypass) {}
}
