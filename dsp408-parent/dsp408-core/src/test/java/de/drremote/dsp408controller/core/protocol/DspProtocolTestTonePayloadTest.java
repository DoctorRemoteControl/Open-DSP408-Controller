package de.drremote.dsp408controller.core.protocol;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class DspProtocolTestTonePayloadTest {
    @Test
    void rejectsInvalidHertzAndClampsLargePositiveValuesToTheHighestSelector() {
        for (double invalid : new double[]{Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, 0, -20}) {
            assertThrows(IllegalArgumentException.class, () -> DspProtocol.buildTestToneSineFrequencyHz(invalid));
        }
        assertArrayEquals(hex("00 01 03 39 03 1E"), DspProtocol.buildTestToneSineFrequencyHz(Double.MAX_VALUE));
    }

    @Test
    void buildsSourceAndSineSelectorPayloads() {
        assertArrayEquals(
                hex("00 01 03 39 01 00"),
                DspProtocol.buildTestToneSource(" Pink-Noise "));
        assertArrayEquals(
                hex("00 01 03 39 03 1E"),
                DspProtocol.buildTestToneSineFrequencyRaw(30));
        assertArrayEquals(hex("00 01 03 39 00 00"), DspProtocol.buildTestToneOff());
    }

    @Test
    void selectsTheNearestOriginalGuiSineFrequency() {
        assertEquals(17, DspProtocol.findNearestTestToneSineSelector(1125.0));
        assertEquals(1000.0, DspProtocol.testToneSineFrequencyHz(17));
        assertArrayEquals(
                hex("00 01 03 39 03 11"),
                DspProtocol.buildTestToneSineFrequencyHz(1125.0));
    }

    @Test
    void allOriginalEditorSinePositionsConvertToTheSameWriteSelector() {
        double[] editorPositionsHz = {20, 25, 31.5, 40, 50, 63, 80, 100, 125, 160, 200, 250,
                315, 400, 500, 630, 800, 1000, 1250, 1600, 2000, 2500, 3150, 4000,
                5000, 6300, 8000, 10000, 12500, 16000, 20000};
        for (int position = 0; position < editorPositionsHz.length; position++) {
            double hz = editorPositionsHz[position];
            assertEquals(hz, DspProtocol.testToneSineFrequencyHz(position));
            assertArrayEquals(new byte[]{0, 1, 3, 0x39, 3, (byte) position}, DspProtocol.buildTestToneSineFrequencyHz(hz));
        }
    }

    @Test
    void keepsLabelsAndSelectorValidationAtTheFacade() {
        assertEquals("analoginput", DspProtocol.testToneSourceLabel(0));
        assertEquals("sine", DspProtocol.testToneSourceLabel(3));
        assertEquals("unknown(7)", DspProtocol.testToneSourceLabel(7));
        assertThrows(IllegalArgumentException.class, () -> DspProtocol.buildTestToneSource(4));
        assertThrows(IllegalArgumentException.class, () -> DspProtocol.testToneSineFrequencyHz(31));
    }

    private static byte[] hex(String value) {
        String[] tokens = value.split("\\s+");
        byte[] bytes = new byte[tokens.length];
        for (int i = 0; i < tokens.length; i++) {
            bytes[i] = (byte) Integer.parseInt(tokens[i], 16);
        }
        return bytes;
    }
}
