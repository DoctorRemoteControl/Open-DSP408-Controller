package de.drremote.dsp408controller.core.protocol;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;

import org.junit.jupiter.api.Test;

class DspProtocolFirPayloadTest {

    @Test
    void singleChunkBuilderRequiresTheWordsBelongingToThatIndex() {
        assertEquals(56, DspProtocol.buildExternalFirUploadChunk(DspChannel.OUT_1, 0, 13, new byte[48]).length);
        assertEquals(12, DspProtocol.buildExternalFirUploadChunk(DspChannel.OUT_1, 1, 13, new byte[4]).length);
        assertThrows(IllegalArgumentException.class,
                () -> DspProtocol.buildExternalFirUploadChunk(DspChannel.OUT_1, 0, 13, new byte[4]));
        assertThrows(IllegalArgumentException.class,
                () -> DspProtocol.buildExternalFirUploadChunk(DspChannel.OUT_1, 1, 12, new byte[4]));
    }

    @Test
    void buildsProcessingModeAndGeneratorPayloads() {
        assertArrayEquals(
                hex("00 01 03 4C 0B 01"),
                DspProtocol.buildFirProcessingMode(DspChannel.OUT_8, FirProcessingMode.FIR));
        assertArrayEquals(
                hex("00 01 0A 4B 05 03 03 1F 00 3F 00 08 00"),
                DspProtocol.buildFirGenerator(
                        DspChannel.OUT_2,
                        FirFilterType.BAND_PASS,
                        FirWindowFunction.HAMMING,
                        40.3,
                        84.4,
                        512));
    }

    @Test
    void firCutoffsUseTheEditorFrequencyScaleAtASelectorBoundary() {
        byte[] payload = DspProtocol.buildFirGenerator(DspChannel.OUT_1, FirFilterType.BAND_PASS,
                FirWindowFunction.HAMMING, 1011.62, 1011.6194, 512);
        assertEquals(171, Byte.toUnsignedInt(payload[7]));
        assertEquals(170, Byte.toUnsignedInt(payload[9]));
    }

    @Test
    void encodesTheOriginalEditorsFirWindowNames() {
        List<String> editorNames = List.of("RECT", "BARTLETT", "HANNING", "HAMMING", "BLACKMAN",
                "SINE", "SINC", "NUTTALL", "KAISER", "BLACK-NU", "HARRIS");
        for (int raw = 0; raw < editorNames.size(); raw++) {
            String editorName = editorNames.get(raw);
            assertEquals(raw, FirWindowFunction.parse(editorName).rawValue(), editorName);
        }
        assertEquals("BARTLETT", FirWindowFunction.fromRaw(0x01).toString());
        assertEquals("HANNING", FirWindowFunction.fromRaw(0x02).toString());
        assertArrayEquals(
                hex("00 01 0A 4B 05 03 01 1F 00 3F 00 08 00"),
                DspProtocol.buildFirGenerator(DspChannel.OUT_2, "band_pass", "Bartlett", 40.3, 84.4, 512));
        assertArrayEquals(
                hex("00 01 0A 4B 05 03 02 1F 00 3F 00 08 00"),
                DspProtocol.buildFirGenerator(DspChannel.OUT_2, "band_pass", "Hanning", 40.3, 84.4, 512));
        assertEquals(FirWindowFunction.WINDOW_1, FirWindowFunction.parse("unknown1"));
        assertEquals(FirWindowFunction.WINDOW_2, FirWindowFunction.parse("window_2"));
    }

    @Test
    void encodesExternalCoefficientsAsBigEndianFloat32() {
        List<byte[]> payloads = DspProtocol.buildExternalFirUpload(
                DspChannel.IN_A,
                "fir",
                new double[]{1.0, -0.5, 0.25},
                true);

        assertEquals(3, payloads.size());
        assertArrayEquals(hex("00 01 0A 5B 00 66 69 72 20 20 20 20 20"), payloads.get(0));
        assertArrayEquals(
                hex("00 01 11 4E 00 00 03 00 3F 80 00 00 BF 00 00 00 3E 80 00 00"),
                payloads.get(1));
        assertArrayEquals(hex("00 01 03 4F 00 00"), payloads.get(2));
    }

    @Test
    void splitsExternalUploadsAfterTwelveCoefficients() {
        double[] coefficients = new double[13];
        List<byte[]> payloads = DspProtocol.buildExternalFirUpload(
                DspChannel.OUT_1, "split", coefficients, false);

        assertEquals(3, payloads.size());
        assertEquals(0x5B, payloads.get(0)[3] & 0xFF);
        assertEquals(56, payloads.get(1).length);
        assertEquals(0, payloads.get(1)[5] & 0xFF);
        assertEquals(12, payloads.get(2).length);
        assertEquals(1, payloads.get(2)[5] & 0xFF);
    }

    @Test
    void inputActivationIsOptionalAndOnlyAppliesToInputs() {
        assertEquals(2, DspProtocol.buildExternalFirUpload(DspChannel.IN_B, "name", new double[]{1.0}, false).size());
        assertEquals(2, DspProtocol.buildExternalFirUpload(DspChannel.OUT_1, "name", new double[]{1.0}, true).size());
        assertArrayEquals(hex("00 01 03 4F 01 01"), DspProtocol.buildInputFirBypass(DspChannel.IN_B, true));
        assertThrows(IllegalArgumentException.class, () -> DspProtocol.buildInputFirBypass(DspChannel.OUT_1, false));
    }

    @Test
    void keepsTapConversionAndUploadValidationAtTheFacade() {
        assertEquals(0, DspProtocol.firTapCountToRaw(256));
        assertEquals(24, DspProtocol.firTapCountToRaw(1024));
        assertEquals(512, DspProtocol.firTapRawToCount(8));
        assertThrows(IllegalArgumentException.class, () -> DspProtocol.firTapCountToRaw(257));
        assertThrows(IllegalArgumentException.class, () -> DspProtocol.firTapRawToCount(25));
        assertThrows(
                IllegalArgumentException.class,
                () -> DspProtocol.buildExternalFirUpload(
                        DspChannel.OUT_1, "fir", new double[]{Double.NaN}, false));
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
