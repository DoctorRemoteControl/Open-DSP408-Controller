package de.drremote.dsp408controller.runtime;

import static org.junit.jupiter.api.Assertions.*;
import java.util.List;
import org.junit.jupiter.api.Test;
import de.drremote.dsp408.api.InputGeqDto;
import de.drremote.dsp408controller.core.protocol.DspChannel;
import de.drremote.dsp408controller.core.service.DspController;

class DspInputGeqTest {
    @Test
    void projectsOnlyConfirmedBandsOnTheRequestedClassicInput() throws Exception {
        var controller = new DspController();
        var queries = new DspStateQueries(controller, new DspRuntimeDtoMapper(controller));
        var version = DspController.class.getDeclaredField("deviceVersion");
        version.setAccessible(true);
        version.set(controller, "DSP408 V0104");
        var state = controller.state();
        state.markInputGeqBandFromDevice(DspChannel.IN_B, 3, -2.3, 31.5, "block");
        state.markInputGeqBand(DspChannel.IN_B, 4, 6, 40, "tx");
        assertEquals(new InputGeqDto("inb", List.of(new InputGeqDto.Band(3, 31.5, -2.3))), queries.inputGeq("InB"));
        assertTrue(queries.inputGeq("InA").bands().isEmpty());
        assertThrows(IllegalArgumentException.class, () -> queries.inputGeq("Out1"));
        version.set(controller, "FIR408 V0113P");
        assertThrows(UnsupportedOperationException.class, () -> queries.inputGeq("InB"));
        assertEquals(0L, controller.trafficSnapshot().submittedCommands());
    }
}
