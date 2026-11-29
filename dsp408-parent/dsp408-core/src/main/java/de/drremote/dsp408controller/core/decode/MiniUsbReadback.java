package de.drremote.dsp408controller.core.decode;

import static de.drremote.dsp408controller.core.library.CompactCrossoverRecord.readWord;
import static de.drremote.dsp408controller.core.library.MiniUsbProfile.BLOCK_COUNT;
import static de.drremote.dsp408controller.core.library.MiniUsbProfile.BLOCK_DATA_SIZE;
import static de.drremote.dsp408controller.core.library.MiniUsbProfile.METER_STATUS_OFFSET;
import static de.drremote.dsp408controller.core.library.MiniUsbProfile.OUTPUT_STRIDE;

import java.util.Arrays;
import java.util.Map;

import de.drremote.dsp408controller.core.codec.DspCodecRegistry;
import de.drremote.dsp408controller.core.library.CompactCrossoverRecord;
import de.drremote.dsp408controller.core.library.MiniUsbProfile;
import de.drremote.dsp408controller.core.protocol.CrossoverSlope;
import de.drremote.dsp408controller.core.protocol.DspChannel;
import de.drremote.dsp408controller.core.state.CrossoverFilterState;
import de.drremote.dsp408controller.core.state.DspState;

/** Applies complete USB readbacks for the Mini layout to the shared state. */
public final class MiniUsbReadback {
    private static final int OUTPUT_CROSSOVER = 122;
    private static final int OUTPUT_COMPRESSOR_RATIO = 170;
    private static final int DELAY_STEPS_PER_MS = 48;
    private static final int MAX_DELAY_STEPS = 680 * DELAY_STEPS_PER_MS;
    private static final int MAX_GAIN_CODE = 400;
    private static final int MAX_CROSSOVER_CUTOFF_CODE = 300;
    private static final String CONFIG_SOURCE = "mini-usb-configuration";
    private static final String METER_SOURCE = "cmd40";

    private MiniUsbReadback() {
    }

    /** Publishes the ten device data blocks and their known fields as one snapshot. */
    public static boolean publishConfiguration(DspState state, Map<Integer, byte[]> blocks) {
        if (blocks.size() != BLOCK_COUNT) {
            return false;
        }
        byte[] config = new byte[(BLOCK_COUNT - 1) * BLOCK_DATA_SIZE + MiniUsbProfile.blockSize(BLOCK_COUNT - 1)];
        for (int block = 0; block < BLOCK_COUNT; block++) {
            byte[] data = blocks.get(block);
            if (data == null || data.length != MiniUsbProfile.blockSize(block)) {
                return false;
            }
            System.arraycopy(data, 0, config, block * BLOCK_DATA_SIZE, data.length);
        }

        synchronized (state) {
            for (int block = 0; block < BLOCK_COUNT; block++) {
                int offset = block * BLOCK_DATA_SIZE;
                state.storeBlock(block, Arrays.copyOfRange(config, offset, offset + MiniUsbProfile.blockSize(block)));
            }
            for (DspChannel channel : MiniUsbProfile.channels()) {
                int output = channel.index() - DspChannel.OUT_1.index();
                int gainOffset = MiniUsbProfile.gainAddress(channel);
                int muteWord = readWord(config, MiniUsbProfile.muteWordAddress(channel));
                int muteBit = output < 0 ? channel.index() : output;
                publishChannel(state, channel, config, gainOffset, (muteWord & (1 << muteBit)) != 0);
                if (output >= 0) {
                    publishOutput(state, channel, config, output, gainOffset);
                }
            }
        }
        return true;
    }

    private static void publishChannel(DspState state, DspChannel channel, byte[] config, int gainOffset, boolean muted) {
        int gain = readWord(config, gainOffset);
        if (gain <= MAX_GAIN_CODE) {
            state.markGainFromDevice(channel, DspCodecRegistry.gain().rawToDouble(gain), CONFIG_SOURCE);
        } else {
            state.channel(channel).updateGain(null, CONFIG_SOURCE, false);
        }
        state.markPhaseFromDevice(channel, readWord(config, gainOffset + 2) != 0, CONFIG_SOURCE);
        state.markMutedFromDevice(channel, muted, CONFIG_SOURCE);
    }

    private static void publishOutput(DspState state, DspChannel channel, byte[] config, int output, int gainOffset) {
        int delay = readWord(config, gainOffset + 4);
        if (delay <= MAX_DELAY_STEPS) {
            state.markDelayFromDevice(channel, delay / (double) DELAY_STEPS_PER_MS, CONFIG_SOURCE);
        } else {
            state.channel(channel).updateDelay(null, CONFIG_SOURCE, false);
        }

        int recordOffset = OUTPUT_STRIDE * output;
        int ratio = Byte.toUnsignedInt(config[OUTPUT_COMPRESSOR_RATIO + recordOffset]);
        state.compressor(channel).updateRatio(ratio, null, CONFIG_SOURCE, true);

        var filters = CompactCrossoverRecord.read(config, OUTPUT_CROSSOVER + recordOffset);
        var crossover = state.crossover(channel);
        publishFilter(crossover.highPass(), filters.highPass());
        publishFilter(crossover.lowPass(), filters.lowPass());
    }

    private static void publishFilter(CrossoverFilterState state, CompactCrossoverRecord.Filter filter) {
        Double frequency = filter.frequency() <= MAX_CROSSOVER_CUTOFF_CODE
                ? DspCodecRegistry.v0104CrossoverFrequency().rawToDouble(filter.frequency()) : null;
        Boolean bypass = filter.mode() <= CrossoverSlope.LR_24.rawValue() ? filter.mode() == 0 : null;
        CrossoverSlope slope = Boolean.FALSE.equals(bypass) ? CrossoverSlope.fromRaw(filter.mode()) : null;
        state.updateFromReadback(frequency, slope, bypass, CONFIG_SOURCE);
    }

    /** Publishes all slots and retains the original reply for the shared input indicators. */
    public static boolean publishMeters(DspState state, byte[] payload) {
        if (!MiniUsbProfile.matchesMeter(payload)) {
            return false;
        }
        synchronized (state) {
            for (DspChannel channel : MiniUsbProfile.channels()) {
                int offset = 4 + 3 * channel.index();
                state.markMeterFromDevice(channel, Byte.toUnsignedInt(payload[offset]),
                        Byte.toUnsignedInt(payload[offset + 1]), Byte.toUnsignedInt(payload[offset + 2]), METER_SOURCE);
                state.markMeterClipFromDevice(channel, null, null);
            }
            state.markMeterStatusByteFromDevice(Byte.toUnsignedInt(payload[METER_STATUS_OFFSET]), METER_SOURCE);
            state.markMeterRuntimePayloadFromDevice(payload, METER_SOURCE);
        }
        return true;
    }
}
