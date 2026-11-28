package de.drremote.dsp408controller.core.decode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import de.drremote.dsp408controller.core.library.DspLibraryLoader;
import de.drremote.dsp408controller.core.protocol.DspChannel;
import de.drremote.dsp408controller.core.state.DspState;

class V0104MatrixReadbackTest {
    @Test
    void aRouteWordCanSelectMultipleInputsAndThenClearAllOfThem() {
        var state = new DspState();
        var log = new ArrayList<String>();
        var decoder = new MatrixRoutingBlockDecoder(state, log::add, DspLibraryLoader.loadDefault());
        byte[] block = new byte[36];
        block[34] = 0x15;
        block[35] = (byte) 0x80;

        decoder.decode(0x0B, block);

        var output = state.matrixOutput(DspChannel.OUT_1);
        assertEquals(Set.of(DspChannel.IN_A, DspChannel.IN_C), output.routedInputsSnapshot());
        assertTrue(log.stream().anyMatch(line -> line.contains("raw=0x8015")), log::toString);

        block[34] = 0;
        block[35] = 0;
        decoder.decode(0x0B, block);
        assertTrue(output.routedInputsSnapshot().isEmpty());
    }

    @Test
    void aTruncatedRouteWordCannotReplaceAnExistingAssignment() {
        var state = new DspState();
        state.markMatrixRoutes(DspChannel.OUT_1, List.of(DspChannel.IN_A, DspChannel.IN_D));
        var decoder = new MatrixRoutingBlockDecoder(state, null, DspLibraryLoader.loadDefault());

        decoder.decode(0x0B, new byte[35]);

        assertEquals(Set.of(DspChannel.IN_A, DspChannel.IN_D),
                state.matrixOutput(DspChannel.OUT_1).routedInputsSnapshot());
    }
}
