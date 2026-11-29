package de.drremote.dsp408controller.core.library;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import de.drremote.dsp408controller.core.protocol.DspChannel;

/** DSP408 V0104 and V0104P settings layout. */
public final class Dsp408V0104pSettings {
    public static final int FINAL_BLOCK = 0x1C;
    public static final int FINAL_BLOCK_SIZE = 48;
    public static final TestToneReadSpec TEST_TONE = new TestToneReadSpec(FINAL_BLOCK, 36, 38);
    private static final int BLOCK_SIZE = ClassicMeterOnlyProfile.BLOCK_DATA_SIZE;
    private static final int CROSSOVER_SIZE = 6;
    private static final List<Integer> BLOCKS = Arrays.stream(DspChannel.values())
            .flatMapToInt(channel -> IntStream.concat(
                    recordBlocks(crossoverAddress(channel), CROSSOVER_SIZE),
                    recordBlocks(dynamicsAddress(channel), dynamicsSize(channel))))
            .distinct().sorted().boxed().toList();

    private Dsp408V0104pSettings() { }

    public static List<Integer> blocks() {
        return BLOCKS;
    }

    public static int[] crossoverBlocks(DspChannel channel) {
        return recordBlocks(crossoverAddress(channel), CROSSOVER_SIZE).toArray();
    }

    public static int linkAddress(DspChannel channel) {
        return crossoverAddress(channel) + (isInput(channel) ? 12 : 84);
    }

    public static int[] dynamicsBlocks(DspChannel channel) {
        return recordBlocks(dynamicsAddress(channel), dynamicsSize(channel)).toArray();
    }

    public static CompactCrossoverRecord crossover(Map<Integer, byte[]> blocks, DspChannel channel) {
        byte[] record = readRecord(blocks, crossoverAddress(channel), CROSSOVER_SIZE);
        return record == null ? null : CompactCrossoverRecord.read(record, 0);
    }

    public static CompactDynamics.Snapshot dynamics(Map<Integer, byte[]> blocks, DspChannel channel) {
        byte[] record = readRecord(blocks, dynamicsAddress(channel), dynamicsSize(channel));
        return record == null ? null : CompactDynamics.read(record, 0, isInput(channel), false);
    }

    private static int crossoverAddress(DspChannel channel) {
        return isInput(channel) ? 142 + 140 * channel.index() : 594 + 104 * outputIndex(channel);
    }

    private static int dynamicsAddress(DspChannel channel) {
        return isInput(channel) ? 24 + 140 * channel.index()
                : ClassicMeterOnlyProfile.DSP408_V0104P.ratioAddress(channel);
    }

    private static int dynamicsSize(DspChannel channel) {
        return isInput(channel) ? 8 : 18;
    }

    private static boolean isInput(DspChannel channel) {
        return outputIndex(channel) < 0;
    }

    private static int outputIndex(DspChannel channel) {
        return channel.index() - DspChannel.OUT_1.index();
    }

    private static IntStream recordBlocks(int address, int size) {
        return IntStream.rangeClosed(address / BLOCK_SIZE, (address + size - 1) / BLOCK_SIZE);
    }

    private static byte[] readRecord(Map<Integer, byte[]> blocks, int address, int size) {
        byte[] record = new byte[size];
        for (int index = 0; index < size; index++) {
            int at = address + index;
            byte[] block = blocks.get(at / BLOCK_SIZE);
            if (block == null || block.length != BLOCK_SIZE) return null;
            record[index] = block[at % BLOCK_SIZE];
        }
        return record;
    }
}
