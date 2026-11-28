package de.drremote.dsp408controller.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import de.drremote.dsp408controller.core.protocol.DspChannel;
import de.drremote.dsp408controller.core.service.DspController;

class DspCommandProcessorErrorTest {
    @Test
    void ordinaryCommandErrorsRemainTextResponses() {
        DspController controller = new DspController();
        List<String> messages = new ArrayList<>();
        DspCommandProcessor processor = new DspCommandProcessor(controller, () -> null, messages::add,
                DspCommandProcessor.CommandMode.CLI);

        processor.process("gain invalid -20");

        assertEquals(1, messages.size());
        assertTrue(messages.getFirst().startsWith("Error: "));
    }

    @Test
    void compressorCommandsKeepTheOneBasedLegacyInputAliases() {
        DspController controller = new DspController();
        controller.state().markCompressor(DspChannel.IN_A, 3, "1:1.5", 50, 500, 0, 20,
                1000, 0, 0, "Bypass", "fixture");
        List<String> messages = new ArrayList<>();
        DspCommandProcessor processor = new DspCommandProcessor(controller, () -> null, messages::add,
                DspCommandProcessor.CommandMode.CLI);

        processor.process("compget 1");
        processor.process("compget input1");
        processor.process("compget Out1");

        assertEquals(3, messages.size());
        assertTrue(messages.get(0).startsWith("InA compressor: ratio=1:1.5"), messages::toString);
        assertTrue(messages.get(1).startsWith("InA compressor: ratio=1:1.5"), messages::toString);
        assertTrue(messages.get(2).startsWith("Out1 compressor: no data"), messages::toString);
    }
}
