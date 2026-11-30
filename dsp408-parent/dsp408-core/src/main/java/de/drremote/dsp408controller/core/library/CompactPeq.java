package de.drremote.dsp408controller.core.library;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.IntUnaryOperator;

import de.drremote.dsp408controller.core.protocol.DspChannel;

/** Native individual PEQ fields on DSP204 and DSP206 V0104/V0104P. */
public final class CompactPeq {
    public static final int OPCODE = 0x33;
    public static final int MAX_GAIN = 240;
    public static final int MAX_FREQUENCY = 300;
    public static final int MAX_Q = 100;
    public static final int MAX_TYPE = 8;
    private static final int RECORD_SIZE = 6;

    private CompactPeq() {
    }

    public static boolean isInput(DspChannel channel) {
        return channel.index() < DspChannel.OUT_1.index();
    }

    public static int bandCount(DspChannel channel) {
        return isInput(channel) ? 8 : 9;
    }

    public static Set<Integer> blocks(ClassicMeterOnlyProfile profile, DspChannel channel) {
        var blocks = new TreeSet<Integer>();
        int first = profile.peqAddress(channel);
        int last = first + RECORD_SIZE * bandCount(channel) - 1;
        for (int block = first / ClassicMeterOnlyProfile.BLOCK_DATA_SIZE;
             block <= last / ClassicMeterOnlyProfile.BLOCK_DATA_SIZE; block++) {
            blocks.add(block);
        }
        blocks.add(profile.peqTailBlock());
        return blocks;
    }

    public static Snapshot read(ClassicMeterOnlyProfile profile, DspChannel channel,
                                IntUnaryOperator bytes, boolean independent) {
        int address = profile.peqAddress(channel);
        int bypass = word(bytes, profile.peqBypassAddress(channel));
        var bands = new ArrayList<Band>(bandCount(channel));
        for (int index = 0; index < bandCount(channel); index++, address += RECORD_SIZE) {
            bands.add(new Band(word(bytes, address), word(bytes, address + 2),
                    bytes.applyAsInt(address + 4), bytes.applyAsInt(address + 5), (bypass & (1 << index)) != 0));
        }
        int global = profile.peqGlobalBypassAddress();
        return new Snapshot(bands, bypass, word(bytes, global), word(bytes, global + 2), independent);
    }

    private static int word(IntUnaryOperator bytes, int address) {
        return bytes.applyAsInt(address) | (bytes.applyAsInt(address + 1) << 8);
    }

    public static boolean validWrite(ClassicMeterOnlyProfile profile, byte[] payload) {
        if (!profile.supportsCompactPeq() || payload.length != 13) return false;
        int selector = Byte.toUnsignedInt(payload[4]);
        if (selector >= profile.channels().size()) return false;
        return Byte.toUnsignedInt(payload[5]) < bandCount(profile.channels().get(selector))
                && CompactCrossoverRecord.readWord(payload, 6) <= MAX_GAIN
                && CompactCrossoverRecord.readWord(payload, 8) <= MAX_FREQUENCY
                && Byte.toUnsignedInt(payload[10]) <= MAX_Q && Byte.toUnsignedInt(payload[11]) <= MAX_TYPE
                && Byte.toUnsignedInt(payload[12]) <= 1;
    }

    public record Band(int gain, int frequency, int q, int type, boolean bypass) {
        public Band withGain(int value) { return new Band(value, frequency, q, type, bypass); }
        public Band withFrequency(int value) { return new Band(gain, value, q, type, bypass); }
        public Band withQ(int value) { return new Band(gain, frequency, value, type, bypass); }
        public Band withType(int value) { return new Band(gain, frequency, q, value, bypass); }
        public Band withBypass(boolean value) { return new Band(gain, frequency, q, type, value); }

        public boolean valid() {
            return validGain() && validFrequency() && validQ() && validType();
        }

        public boolean validGain() { return gain >= 0 && gain <= MAX_GAIN; }
        public boolean validFrequency() { return frequency >= 0 && frequency <= MAX_FREQUENCY; }
        public boolean validQ() { return q >= 0 && q <= MAX_Q; }
        public boolean validType() { return type >= 0 && type <= MAX_TYPE; }

        public byte[] payload(int selector, int index) {
            return new byte[]{0, 1, 10, OPCODE, (byte) selector, (byte) index,
                    (byte) gain, (byte) (gain >>> 8), (byte) frequency, (byte) (frequency >>> 8),
                    (byte) q, (byte) type, (byte) (bypass ? 1 : 0)};
        }
    }

    public record Snapshot(List<Band> bands, int bypassMask, int globalInputs, int globalOutputs,
                           boolean independent) {
        public Snapshot {
            bands = List.copyOf(bands);
        }

        public Snapshot withBand(int index, Band band) {
            var updated = new ArrayList<>(bands);
            updated.set(index, band);
            int mask = 1 << index;
            return new Snapshot(updated, band.bypass() ? bypassMask | mask : bypassMask & ~mask,
                    globalInputs, globalOutputs, independent);
        }

        public boolean globalBypass(DspChannel channel) {
            int index = channel.index();
            return isInput(channel) ? (globalInputs & (1 << index)) != 0
                    : (globalOutputs & (1 << (index - DspChannel.OUT_1.index()))) != 0;
        }
    }
}
