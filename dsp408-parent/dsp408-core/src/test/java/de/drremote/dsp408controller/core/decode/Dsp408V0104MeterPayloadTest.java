package de.drremote.dsp408controller.core.decode;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import de.drremote.dsp408controller.core.library.DspLibraryLoader;
import de.drremote.dsp408controller.core.state.DspState;
import de.drremote.dsp408controller.core.protocol.DspChannel;

class Dsp408V0104MeterPayloadTest {
    @Test
    void ignoresOversizedReplyForOrdinaryMeterLayout() {
        byte[] captured = HexFormat.of().parseHex(
                "0100274089352f7c35b2be3611b43613ad05b9ad05c6ad05afad05ae"
                + "ad05b9ad05c6ad05afad05ae0000");
        DspState state = new DspState();
        var decoder = new MeterPayloadDecoder(state, null, DspLibraryLoader.loadDefault());
        decoder.decode(captured);
        assertNotNull(state.meterState().lastRuntimePayload());

        byte[] oversized = Arrays.copyOf(captured, 46);
        oversized[2] = 0x2B;
        oversized[4] = 0;
        decoder.decode(oversized);
        assertArrayEquals(captured, state.meterState().lastRuntimePayload());
    }

    @ParameterizedTest
    @ValueSource(strings = {"DSP408 V0104", "DSP408 V0104P"})
    void reportsClipOnlyWhenTheFullPrecisionThresholdIsOnOneSideOfThePackedSlot(String firmware) {
        DspState state = new DspState();
        var decoder = new MeterPayloadDecoder(state, null, DspLibraryLoader.loadDefault(), () -> firmware);
        byte[] payload = HexFormat.ofDelimiter(" ").parseHex("01 00 27 40 35 3F 3A 35 3F 3B 35 3F 3C 80 7F 00 "
                + "B4 3F CD B4 3F CE B4 3F CF 00 FF 00 00 00 00 C0 7F 00 00 80 00 BC 3F 92 00 80");
        decoder.decode(payload);

        assertEquals(Boolean.FALSE, state.meterState().channel(DspChannel.IN_A).clipActive());
        assertNull(state.meterState().channel(DspChannel.IN_B).clipActive());
        assertEquals(Boolean.TRUE, state.meterState().channel(DspChannel.IN_C).clipActive());
        assertNull(state.meterState().channel(DspChannel.IN_D).clipActive());
        assertEquals(Boolean.FALSE, state.meterState().channel(DspChannel.OUT_1).clipActive());
        assertNull(state.meterState().channel(DspChannel.OUT_2).clipActive());
        assertEquals(Boolean.TRUE, state.meterState().channel(DspChannel.OUT_3).clipActive());
        assertNull(state.meterState().channel(DspChannel.OUT_4).clipActive());
        assertEquals(Boolean.FALSE, state.meterState().channel(DspChannel.OUT_5).clipActive());
        assertNull(state.meterState().channel(DspChannel.OUT_6).clipActive());
        assertEquals(Boolean.FALSE, state.meterState().channel(DspChannel.OUT_7).clipActive());
        assertEquals(Boolean.TRUE, state.meterState().channel(DspChannel.OUT_8).clipActive());
        assertTrue(state.limiter(DspChannel.OUT_8).runtimeActive());
    }

    @Test
    void doesNotInheritPanelThresholdsOnAnUnverifiedFirmware() {
        DspState state = new DspState();
        var decoder = new MeterPayloadDecoder(state, null, DspLibraryLoader.loadDefault(), () -> "DSP408 V0105P");
        byte[] payload = new byte[42];
        payload[0] = 1;
        payload[2] = 0x27;
        payload[3] = 0x40;
        payload[5] = 0x40;
        decoder.decode(payload);
        assertNull(state.meterState().channel(DspChannel.IN_A).clipActive());
    }

    @Test
    void readsMeterTailOffsetsFromTheNestedCatalog(@TempDir Path temp) throws Exception {
        var mapper = new ObjectMapper();
        JsonNode catalog;
        try (var input = getClass().getResourceAsStream("/dsp/DspLib-408.json")) {
            catalog = mapper.readTree(input);
        }
        var read = catalog.path("parameters").path("meters").path("read");
        var tail = (ArrayNode) read.path("response_structure").path("tail_bytes").path("bytes");
        ((ObjectNode) tail.get(0)).put("offset", 41);
        ((ObjectNode) tail.get(1)).put("offset", 40);
        ((ObjectNode) read.path("compressor_indicator_runtime")).put("payload_offset", 41);
        Path path = temp.resolve("DspLib-408.json");
        mapper.writeValue(path.toFile(), catalog);

        DspState state = new DspState();
        var decoder = new MeterPayloadDecoder(state, null, DspLibraryLoader.load(path));
        byte[] payload = new byte[42];
        payload[0] = 1;
        payload[2] = 0x27;
        payload[3] = 0x40;
        payload[40] = 0x02;
        payload[41] = (byte) 0x80;
        decoder.decode(payload);

        assertEquals(0x80, state.meterState().statusByteRaw());
        assertTrue(state.limiter(DspChannel.OUT_2).runtimeActive());
        assertFalse(state.limiter(DspChannel.OUT_8).runtimeActive());
    }
}
