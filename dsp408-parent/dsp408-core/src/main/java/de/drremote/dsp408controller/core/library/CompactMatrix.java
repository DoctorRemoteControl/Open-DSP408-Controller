package de.drremote.dsp408controller.core.library;

import java.util.List;

import de.drremote.dsp408controller.core.protocol.DspChannel;

/** Native two-input routing row on DSP204 and DSP206 V0104/V0104P. */
public record CompactMatrix(int routeMask, int gainInA, int gainInB) {
    public static final int ROUTE = 0x3A;
    public static final int CROSSPOINT_GAIN = 0x41;
    public static final int MAX_MASK = 3;
    public static final int MAX_GAIN = 280;
    public static final List<DspChannel> INPUTS = List.of(DspChannel.IN_A, DspChannel.IN_B);

    public static int address(DspChannel output) {
        return 304 + 100 * (output.index() - DspChannel.OUT_1.index());
    }

    public static CompactMatrix read(byte[] data, int offset) {
        return new CompactMatrix(CompactCrossoverRecord.readWord(data, offset),
                CompactCrossoverRecord.readWord(data, offset + 2),
                CompactCrossoverRecord.readWord(data, offset + 4));
    }

    public static boolean validGain(int raw) {
        return raw >= 0 && raw <= MAX_GAIN;
    }

    public static double gainDb(int raw) {
        return raw < 80 ? raw * 0.5 - 60 : (raw - 280) / 10.0;
    }

    public boolean valid() {
        return routeMask >= 0 && routeMask <= MAX_MASK && validGain(gainInA) && validGain(gainInB);
    }

    public static boolean validWrite(ClassicMeterOnlyProfile profile, int command, byte[] payload) {
        if (!profile.supportsCompactMatrix() || payload.length < 6) return false;
        int output = Byte.toUnsignedInt(payload[4]);
        if (output < INPUTS.size() || output >= profile.channels().size()) return false;
        return command == ROUTE
                ? payload.length == 6 && Byte.toUnsignedInt(payload[5]) <= MAX_MASK
                : command == CROSSPOINT_GAIN && payload.length == 8 && Byte.toUnsignedInt(payload[5]) < INPUTS.size()
                    && validGain(CompactCrossoverRecord.readWord(payload, 6));
    }

    public record Edit(DspChannel input, int value) {
        public Edit {
            if (input == null ? value < 0 || value > MAX_MASK : !INPUTS.contains(input) || !validGain(value)) {
                throw new IllegalArgumentException("Matrix edit is outside the compact editor range");
            }
        }

        public byte[] payload(int outputSelector) {
            if (input == null) {
                return new byte[]{0, 1, 3, ROUTE, (byte) outputSelector, (byte) value};
            }
            return new byte[]{0, 1, 5, CROSSPOINT_GAIN, (byte) outputSelector, (byte) input.index(),
                    (byte) value, (byte) (value >>> 8)};
        }

        public CompactMatrix apply(CompactMatrix row) {
            if (input == null) return new CompactMatrix(value, row.gainInA(), row.gainInB());
            if (input == DspChannel.IN_A) return new CompactMatrix(row.routeMask(), value, row.gainInB());
            return new CompactMatrix(row.routeMask(), row.gainInA(), value);
        }
    }
}
