package de.drremote.dsp408controller.core.decode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HexFormat;

import org.junit.jupiter.api.Test;

import de.drremote.dsp408controller.core.library.DspLibraryLoader;
import de.drremote.dsp408controller.core.protocol.DspChannel;
import de.drremote.dsp408controller.core.state.DspState;

class OutputCompressorBlockDecoderTest {
    @Test
    void readsOut1FromTheCapturedV0104ConfigurationBlock() {
        byte[] data = HexFormat.ofDelimiter(" ").parseHex(
                "1d 01 23 00 00 00 31 00 f3 01 00 00 dc 00 31 00 f3 01 00 00 dc 00 2c 01 "
                + "00 00 00 00 01 00 4f 75 74 32 00 00 00 00 01 00 18 01 18 01 18 01 18 01 00 00");
        DspState state = new DspState();
        state.storeBlock(0x0D, data);
        new CompressorBlockDecoder(state, null, DspLibraryLoader.loadDefault()).decode(0x0D, data);

        var compressor = state.compressor(DspChannel.OUT_1);
        assertNotNull(compressor);
        assertEquals(0, compressor.ratioIndex());
        assertEquals("1:1.0", compressor.ratioLabel());
        assertEquals(50.0, compressor.attackMs());
        assertEquals(500.0, compressor.releaseMs());
        assertEquals(0.0, compressor.kneeDb());
        assertEquals(20.0, compressor.thresholdDb());
        assertTrue(compressor.thresholdConfirmedFromDevice());
        assertNull(compressor.frequencyHz());
        assertNull(compressor.typeRaw());
    }

    @Test
    void readsFiveFullWordsAtEachOutputPosition() {
        DspState state = new DspState();
        var decoder = new CompressorBlockDecoder(state, null, DspLibraryLoader.loadDefault());
        DspChannel[] outputs = {DspChannel.OUT_1, DspChannel.OUT_2, DspChannel.OUT_3, DspChannel.OUT_4,
                DspChannel.OUT_5, DspChannel.OUT_6, DspChannel.OUT_7, DspChannel.OUT_8};
        for (int index = 0; index < outputs.length; index++) {
            int block = 0x0D + index * 2;
            byte[] data = new byte[50];
            ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).position(4 + index * 4)
                    .putShort((short) (0x100 + index))
                    .putShort((short) (0x180 + index))
                    .putShort((short) (0x200 + index))
                    .putShort((short) (0x300 + index))
                    .putShort((short) (150 + index));
            state.storeBlock(block, data);
            decoder.decode(block, data);

            var compressor = state.compressor(outputs[index]);
            assertNotNull(compressor, outputs[index].displayName());
            assertEquals(0x100 + index, compressor.ratioIndex());
            assertEquals(0x181 + index, compressor.attackMs().intValue());
            assertEquals(0x201 + index, compressor.releaseMs().intValue());
            assertEquals(0x300 + index, compressor.kneeDb().intValue());
            assertEquals((150 + index) / 2.0 - 90.0, compressor.thresholdDb());
            assertTrue(compressor.ratioConfirmedFromDevice());
            assertTrue(compressor.kneeConfirmedFromDevice());
        }
    }
}
