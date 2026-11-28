package de.drremote.dsp408controller.core.decode;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import de.drremote.dsp408controller.core.library.DspLibrary;
import de.drremote.dsp408controller.core.library.DspLibraryLoader;
import de.drremote.dsp408controller.core.protocol.DspChannel;
import de.drremote.dsp408controller.core.protocol.PeqFilterType;
import de.drremote.dsp408controller.core.state.DspState;
import de.drremote.dsp408controller.core.state.PeqBandState;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class V0104PeqReadbackTest {
    @Test void publishesOutputValuesBeforeReceivingTheBypassBlock() {
        var peer = new Readback(DspLibraryLoader.loadDefault());
        byte[] coefficients = new byte[50];
        setBand(coefficients, 0, 3);
        setBand(coefficients, 6, 5);
        peer.receive(0x0C, coefficients);

        PeqBandState first = peer.outputBand(1);
        assertNotNull(first);
        assertEquals(PeqFilterType.LOW_PASS_6, first.filterType());
        assertEquals(PeqFilterType.HIGH_PASS_6, peer.outputBand(2).filterType());
        assertEquals(1000.0, first.frequencyHz());
        assertEquals(1.3212833102830261, first.q(), 1e-12);
        assertEquals(21, first.rawQ());
        assertEquals("blocks:0C@04 raw=21", first.lastQUpdateSource());
        assertTrue(first.typeConfirmedFromDevice());
        assertNull(first.bypass());
        assertFalse(first.bypassConfirmedFromDevice());
    }

    @Test void readsPeq9FromTheHighMaskByteAndInputPeq8FromBitSeven() {
        var peer = new Readback(DspLibraryLoader.loadDefault());
        byte[] masks = new byte[48];
        masks[0x0C] = (byte) 0x80; // InA PEQ8.
        masks[0x14] = 0x02;        // Out1 PEQ2.
        masks[0x15] = (byte) 0x81;        // Out1 PEQ9.
        peer.receive(0x1C, masks);

        assertFalse(peer.outputBand(1).bypass());
        assertTrue(peer.outputBand(2).bypass());
        assertTrue(peer.outputBand(9).bypass());
        assertNull(peer.outputBand(9).frequencyHz());
        assertTrue(peer.outputBand(9).bypassConfirmedFromDevice());
        assertTrue(peer.state.inputPeq(DspChannel.IN_A).band(8).bypass());
        assertFalse(peer.state.inputPeq(DspChannel.IN_A).band(1).bypass());
    }

    @Test void coefficientReadsCannotConfirmOlderBypassWordsAfterAWrite() {
        var peer = new Readback(DspLibraryLoader.loadDefault());
        byte[] masks = new byte[48];
        masks[0x0C] = 0x01;
        masks[0x14] = 0x01;
        byte[] input = new byte[50];
        byte[] output = new byte[50];
        setBand(input, 44, 0);
        setBand(output, 0, 0);
        peer.receive(0x1C, masks);
        peer.receive(0x01, input);
        peer.receive(0x0C, output);
        var inputBand = peer.state.inputPeq(DspChannel.IN_A).band(1);
        var outputBand = peer.outputBand(1);
        assertTrue(inputBand.bypass());
        assertTrue(outputBand.bypass());

        inputBand.updateBypass(false, "tx", false);
        outputBand.updateBypass(false, "tx", false);
        peer.receive(0x01, input);
        peer.receive(0x0C, output);

        assertFalse(inputBand.bypass());
        assertFalse(outputBand.bypass());
        assertFalse(inputBand.bypassConfirmedFromDevice());
        assertFalse(outputBand.bypassConfirmedFromDevice());
        peer.receive(0x1C, masks);
        assertTrue(inputBand.bypass());
        assertTrue(outputBand.bypass());
    }

    @Test void aSplitRecordUpdatesOnlyTheFieldsInTheReceivedBlock() {
        var peer = new Readback(DspLibraryLoader.loadDefault());
        byte[] gainBlock = new byte[50];
        gainBlock[48] = (byte) 120;
        peer.receive(0x0C, gainBlock);

        var band = peer.outputBand(9);
        assertEquals(0.0, band.gainDb());
        assertTrue(band.gainConfirmedFromDevice());
        assertNull(band.frequencyHz());
        band.updateGain(1.0, "tx", false);

        byte[] next = new byte[50];
        next[0] = (byte) 170;
        next[2] = 21;
        next[3] = 6;
        peer.receive(0x0D, next);
        assertEquals(1.0, band.gainDb());
        assertFalse(band.gainConfirmedFromDevice());
        assertEquals(1000.0, band.frequencyHz());
        assertEquals(1.3212833102830261, band.q(), 1e-12);
        assertEquals(PeqFilterType.HIGH_PASS_12, band.filterType());

        next[2] = 101;
        next[3] = 9;
        peer.receive(0x0D, next);
        assertEquals(1000.0, band.frequencyHz());
        assertNull(band.q());
        assertEquals(101, band.rawQ());
        assertFalse(band.qConfirmedFromDevice());
        assertNull(band.filterType());
        assertFalse(band.typeConfirmedFromDevice());
    }

    @Test void missingCatalogMaskStaysUnknown(@TempDir Path temporary) throws Exception {
        var mapper = new ObjectMapper();
        ObjectNode catalog;
        try (var contents = getClass().getResourceAsStream("/dsp/DspLib-408.json")) {
            catalog = (ObjectNode) mapper.readTree(contents);
        }
        ((ObjectNode) catalog.at("/parameters/peq_output/read")).remove("full_output_read_map");
        var path = temporary.resolve("legacy.json");
        mapper.writeValue(path.toFile(), catalog);
        var peer = new Readback(DspLibraryLoader.load(path));
        byte[] values = new byte[50];
        setBand(values, 0, 0);
        peer.receive(0x0C, values);

        var band = peer.outputBand(1);
        assertNotNull(band);
        assertNull(band.bypass());
        assertFalse(band.bypassConfirmedFromDevice());
    }

    private static void setBand(byte[] data, int offset, int type) {
        data[offset] = 120;
        data[offset + 2] = (byte) 170;
        data[offset + 4] = 21;
        data[offset + 5] = (byte) type;
    }

    private static final class Readback {
        private final DspState state = new DspState();
        private final InputPeqBlockDecoder inputs;
        private final OutputPeqBlockDecoder outputs;

        Readback(DspLibrary library) {
            inputs = new InputPeqBlockDecoder(state, null, library, () -> "DSP408 V0104");
            outputs = new OutputPeqBlockDecoder(state, null, library, () -> "DSP408 V0104");
        }

        void receive(int block, byte[] data) {
            state.storeBlock(block, data);
            inputs.decode(block, data);
            outputs.decode(block, data);
        }

        PeqBandState outputBand(int index) {
            return state.outputPeq(DspChannel.OUT_1).band(index);
        }
    }
}
