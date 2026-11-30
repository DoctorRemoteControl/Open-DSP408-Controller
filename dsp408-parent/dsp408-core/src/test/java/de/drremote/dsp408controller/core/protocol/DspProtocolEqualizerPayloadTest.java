package de.drremote.dsp408controller.core.protocol;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class DspProtocolEqualizerPayloadTest {

    @Test
    void engineeringBandBuildersUseTheSameSelectorsAsConfirmedFullSizeEditors() {
        for (byte[] band : java.util.List.of(
                DspProtocol.buildOutputPeq(1, 2, 0, 1011.62, 1.3, PeqFilterType.PEAK, false),
                DspProtocol.buildInputPeq(0, 2, 0, 1011.62, 1.3, PeqFilterType.PEAK, false))) {
            assertEquals(171, Byte.toUnsignedInt(band[8]));
            assertEquals(21, Byte.toUnsignedInt(band[10]));
        }
    }

    @Test
    void geqFaderSelectsNearestTenthWithDecimalMidpointsUpward() {
        for (int raw = 0; raw < 240; raw++) {
            double midpoint = (raw - 119.5) / 10;
            assertEquals(raw, Byte.toUnsignedInt(DspProtocol.buildInputGeq(0, 1, Math.nextDown(midpoint))[6]));
            assertEquals(raw + 1, Byte.toUnsignedInt(DspProtocol.buildInputGeq(0, 1, midpoint)[6]));
        }
    }

    @Test
    void buildsCrossoverPayloadsWithConfirmedCommandAndModeBytes() {
        assertArrayEquals(
                hex("00 01 05 32 06 1F 00 0A"),
                DspProtocol.buildCrossoverHighPass(
                        DspChannel.OUT_3, 40.3, CrossoverSlope.LR_24, false));
        assertArrayEquals(
                hex("00 01 05 31 00 1F 00 00"),
                DspProtocol.buildCrossoverLowPass(DspChannel.IN_A, 40.3, null, true));
    }

    @Test
    void classicCrossoverBuildersUseTheEditorFrequencyScaleAndBounds() {
        assertArrayEquals(hex("00 01 05 32 0B AB 00 13"),
                DspProtocol.buildCrossoverHighPass(DspChannel.OUT_8, 1011.61945, CrossoverSlope.BS_48, false));
        assertArrayEquals(hex("00 01 05 31 0B AA 00 14"),
                DspProtocol.buildCrossoverLowPass(DspChannel.OUT_8, 1011.6194403019225, CrossoverSlope.LR_48, false));
        assertArrayEquals(hex("00 01 05 32 0B 00 00 00"),
                DspProtocol.buildCrossoverHighPass(DspChannel.OUT_8, 1.0, null, true));
        assertArrayEquals(hex("00 01 05 31 0B 2C 01 00"),
                DspProtocol.buildCrossoverLowPass(DspChannel.OUT_8, 20160.0, null, true));
        assertThrows(IllegalArgumentException.class, () ->
                DspProtocol.buildCrossoverHighPass(DspChannel.OUT_8, Double.NaN, CrossoverSlope.BS_48, false));
    }

    @Test
    void acceptsOriginalEditorSlopeLabels() {
        assertEquals(CrossoverSlope.BS_48, CrossoverSlope.parse("BL -48"));
        assertEquals(CrossoverSlope.LR_48, CrossoverSlope.parse("LK -48"));
    }

    @Test
    void buildsInputGeqPayloadWithOneBasedBandSelection() {
        assertArrayEquals(
                hex("00 01 05 48 01 1E 78 00"),
                DspProtocol.buildInputGeq(1, 31, 0.0));
    }

    @Test
    void keepsEqualizerSelectorValidationAtThePublicFacade() {
        assertThrows(IllegalArgumentException.class, () -> DspProtocol.buildInputGeq(4, 1, 0.0));
        assertThrows(IllegalArgumentException.class, () -> DspProtocol.buildInputGeq(0, 32, 0.0));
        assertThrows(IllegalArgumentException.class, () -> DspProtocol.buildOutputPeqQRaw(1, 1, 101));
        assertThrows(IllegalArgumentException.class, () -> DspProtocol.buildOutputPeqGainCode(1, 1, 0xF1));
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
