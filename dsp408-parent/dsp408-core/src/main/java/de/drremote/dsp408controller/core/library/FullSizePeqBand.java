package de.drremote.dsp408controller.core.library;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import de.drremote.dsp408controller.core.protocol.DspChannel;

/** Addresses of one full-size PEQ record and its separately stored bypass bit. */
public record FullSizePeqBand(int band, PeqFieldLocation gain, PeqFieldLocation frequency,
                              PeqFieldLocation q, PeqFieldLocation type, PeqFieldLocation bypass, int bit) {
    public static List<FullSizePeqBand> forChannel(DspLibrary library, DspChannel channel) {
        var bands = new TreeMap<Integer, FullSizePeqBand>();
        for (int block = 0; block <= library.maxParameterBlockIndex(); block++) {
            if (CompactPeq.isInput(channel)) {
                for (var row : library.inputPeqLocationsForBlock(block)) {
                    if (row.channel() != channel) continue;
                    var mask = library.inputPeqBypassLocations(channel).stream()
                            .filter(entry -> entry.bitIndex() == row.bandIndex() - 1).findFirst().orElseThrow();
                    bands.put(row.bandIndex(), new FullSizePeqBand(row.bandIndex(), row.gain(), row.frequency(),
                            row.q(), row.filterType(), new PeqFieldLocation(mask.blockIndex(), mask.dataOffset()), mask.bitIndex()));
                }
            } else {
                for (var row : library.outputPeqLocationsForBlock(block)) {
                    if (row.channel() != channel) continue;
                    bands.put(row.bandIndex(), new FullSizePeqBand(row.bandIndex(), row.gain(), row.frequency(),
                            row.q(), row.filterType(), row.bypassMask(), row.bypassBitIndex()));
                }
            }
        }
        return List.copyOf(bands.values());
    }

    public Set<Integer> blocks() {
        var indices = new TreeSet<Integer>();
        for (var field : List.of(gain, frequency, q, type, bypass)) indices.add(field.blockIndex());
        indices.add((address(gain) + 1) / 50);
        indices.add((address(frequency) + 1) / 50);
        return indices;
    }

    public CompactPeq.Band read(Map<Integer, byte[]> blocks) {
        return new CompactPeq.Band(word(blocks, gain), word(blocks, frequency),
                octet(blocks, address(q)), octet(blocks, address(type)), (octet(blocks, address(bypass)) & (1 << bit)) != 0);
    }

    public void store(Map<Integer, byte[]> blocks, CompactPeq.Band target) {
        set(blocks, address(gain), target.gain());
        set(blocks, address(gain) + 1, target.gain() >>> 8);
        set(blocks, address(frequency), target.frequency());
        set(blocks, address(frequency) + 1, target.frequency() >>> 8);
        set(blocks, address(q), target.q());
        set(blocks, address(type), target.type());
        int previous = octet(blocks, address(bypass));
        set(blocks, address(bypass), target.bypass() ? previous | (1 << bit) : previous & ~(1 << bit));
    }

    private static int address(PeqFieldLocation field) { return field.blockIndex() * 50 + field.dataOffset(); }
    private static int word(Map<Integer, byte[]> blocks, PeqFieldLocation field) {
        return octet(blocks, address(field)) | octet(blocks, address(field) + 1) << 8;
    }
    private static int octet(Map<Integer, byte[]> blocks, int address) {
        return Byte.toUnsignedInt(blocks.get(address / 50)[address % 50]);
    }
    private static void set(Map<Integer, byte[]> blocks, int address, int value) {
        blocks.get(address / 50)[address % 50] = (byte) value;
    }
}
