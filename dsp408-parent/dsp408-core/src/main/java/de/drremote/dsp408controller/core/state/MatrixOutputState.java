package de.drremote.dsp408controller.core.state;

import java.util.Collection;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

import de.drremote.dsp408controller.core.library.CompactMatrix;
import de.drremote.dsp408controller.core.protocol.DspChannel;

public final class MatrixOutputState {
    private final DspChannel output;
    private CompactMatrix compactRow;
    private Integer routeMask;
    private final Set<DspChannel> routedInputs = EnumSet.noneOf(DspChannel.class);
    private final Map<DspChannel, Double> crosspointGainDb = new EnumMap<>(DspChannel.class);
    private final Set<DspChannel> crosspointGainsConfirmedFromDevice = EnumSet.noneOf(DspChannel.class);
    private final Map<DspChannel, String> crosspointGainUpdateSources = new EnumMap<>(DspChannel.class);

    public MatrixOutputState(DspChannel output) {
        this.output = output;
    }

    synchronized void setCompactRow(CompactMatrix row) {
        compactRow = row;
        routeMask = row.routeMask();
        routedInputs.clear();
        String source = "compact-matrix-readback";
        for (DspChannel input : CompactMatrix.INPUTS) {
            if ((row.routeMask() & (1 << input.index())) != 0) routedInputs.add(input);
            int raw = input == DspChannel.IN_A ? row.gainInA() : row.gainInB();
            if (CompactMatrix.validGain(raw)) {
                setCrosspointGain(input, CompactMatrix.gainDb(raw), source, true);
            } else {
                clearCrosspointGain(input, source);
            }
        }
    }

    public synchronized CompactMatrix compactRow() {
        return compactRow;
    }

    public synchronized DspChannel output() {
        return output;
    }

    public synchronized DspChannel routedInput() {
        return routedInputs.size() == 1 ? routedInputs.iterator().next() : null;
    }

    public synchronized void setRoutedInput(DspChannel input) {
        setRoutedInputs(java.util.List.of(input));
    }

    public synchronized void setRoutedInputs(Collection<DspChannel> inputs) {
        routedInputs.clear();
        routeMask = null;
        if (inputs != null) {
            routedInputs.addAll(inputs);
            int mask = 0;
            for (DspChannel input : routedInputs) mask |= 1 << input.index();
            routeMask = mask;
        }
    }

    public synchronized Integer routeMask() {
        return routeMask;
    }

    public synchronized Set<DspChannel> routedInputsSnapshot() {
        return Set.copyOf(routedInputs);
    }

    public synchronized void setCrosspointGain(DspChannel input, double db) {
        setCrosspointGain(input, db, null, false);
    }

    public synchronized void setCrosspointGain(DspChannel input,
                                               double db,
                                               String source,
                                               boolean confirmedFromDevice) {
        crosspointGainDb.put(input, db);
        updateCrosspointGainStatus(input, source, confirmedFromDevice);
    }

    synchronized void clearCrosspointGain(DspChannel input, String source) {
        crosspointGainDb.remove(input);
        updateCrosspointGainStatus(input, source, false);
    }

    private void updateCrosspointGainStatus(DspChannel input, String source, boolean confirmedFromDevice) {
        if (confirmedFromDevice) {
            crosspointGainsConfirmedFromDevice.add(input);
        } else {
            crosspointGainsConfirmedFromDevice.remove(input);
        }
        if (source == null) {
            crosspointGainUpdateSources.remove(input);
        } else {
            crosspointGainUpdateSources.put(input, source);
        }
    }

    public synchronized Double crosspointGain(DspChannel input) {
        return crosspointGainDb.get(input);
    }

    public synchronized Map<DspChannel, Double> crosspointGainsSnapshot() {
        return Map.copyOf(crosspointGainDb);
    }

    public synchronized boolean crosspointGainConfirmedFromDevice(DspChannel input) {
        return crosspointGainsConfirmedFromDevice.contains(input);
    }

    public synchronized String crosspointGainUpdateSource(DspChannel input) {
        return crosspointGainUpdateSources.get(input);
    }
}
