package de.drremote.dsp408controller.core.decode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.HexFormat;

import org.junit.jupiter.api.Test;

import de.drremote.dsp408controller.core.library.DspLibraryLoader;
import de.drremote.dsp408controller.core.state.DspState;

class TestToneBlockDecoderTest {
    private static final byte[] BLOCK = HexFormat.ofDelimiter(" ").parseHex(
            "01 00 32 24 1C 18 01 00 00 00 00 80 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 "
            + "00 00 00 00 00 00 00 00 00 00 00 00 00 00 03 00 1E 00 00 00 00 00 00 00 00 00");

    @Test
    void readsTheOriginalV0104SourceAndSelectorWords() {
        DspState state = new DspState();
        decode(state, BLOCK);
        assertEquals(3, state.testToneState().sourceIndex());
        assertEquals(30, state.testToneState().sineFrequencyRaw());
        assertEquals(20000.0, state.testToneState().sineFrequencyHz());
        assertTrue(state.testToneState().sineFrequencyConfirmedFromDevice());
    }

    @Test
    void preservesUnknownWordsWithoutTreatingTheirLowBytesAsKnownPositions() {
        DspState state = new DspState();
        byte[] unknown = BLOCK.clone();
        unknown[42] = 1;
        unknown[44] = 1;
        decode(state, unknown);
        assertEquals(0x0103, state.testToneState().sourceIndex());
        assertEquals("unknown(259)", state.testToneState().sourceLabel());
        assertEquals(0x011E, state.testToneState().sineFrequencyRaw());
        assertNull(state.testToneState().sineFrequencyHz());
    }

    @Test
    void theLiveRouterRequiresV0104EvenWithTheOrdinaryCatalogSelected() {
        DspState state = new DspState();
        var router = new DspPayloadRouter(state, null, null, null, DspLibraryLoader.loadDefault(),
                () -> "FIR408 V0113P");

        router.onPayload(BLOCK);

        assertNull(state.testToneState().sourceIndex());
        assertNull(state.testToneState().sineFrequencyRaw());
    }

    @Test
    void anIncompleteFinalBlockCannotConfirmToneState() {
        DspState state = new DspState();
        decode(state, Arrays.copyOf(BLOCK, 50));

        assertNull(state.testToneState().sourceIndex());
        assertNull(state.testToneState().sineFrequencyRaw());
    }

    private static void decode(DspState state, byte[] payload) {
        new TestToneBlockDecoder(state, null, DspLibraryLoader.loadDefault())
                .decode(0x1C, Arrays.copyOfRange(payload, 5, payload.length));
    }
}
