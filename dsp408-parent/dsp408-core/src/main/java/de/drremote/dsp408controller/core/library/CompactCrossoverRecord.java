package de.drremote.dsp408controller.core.library;

/** The two compact crossover frequency words and mode bytes. */
public record CompactCrossoverRecord(Filter highPass, Filter lowPass) {
    public static CompactCrossoverRecord read(byte[] block, int offset) {
        return new CompactCrossoverRecord(
                new Filter(readWord(block, offset), Byte.toUnsignedInt(block[offset + 4])),
                new Filter(readWord(block, offset + 2), Byte.toUnsignedInt(block[offset + 5])));
    }

    public CompactCrossoverRecord withFilter(boolean selectHighPass, Filter filter) {
        return selectHighPass ? new CompactCrossoverRecord(filter, lowPass)
                : new CompactCrossoverRecord(highPass, filter);
    }

    public Filter filter(boolean selectHighPass) {
        return selectHighPass ? highPass : lowPass;
    }

    public static int readWord(byte[] block, int offset) {
        return Byte.toUnsignedInt(block[offset]) | Byte.toUnsignedInt(block[offset + 1]) << 8;
    }

    public record Filter(int frequency, int mode) {
        public boolean valid() {
            return frequency >= 0 && frequency <= 300 && mode >= 0 && mode <= 20;
        }
    }
}
