package de.drremote.dsp408controller.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;

import de.drremote.dsp408.api.MatrixCrosspointDto;
import de.drremote.dsp408.api.MatrixOutputDto;
import de.drremote.dsp408.api.StateDto;
import de.drremote.dsp408controller.core.decode.DspPayloadRouter;
import de.drremote.dsp408controller.core.library.DspLibraryLoader;
import de.drremote.dsp408controller.core.protocol.DspChannel;

class DspRuntimeMatrixDtoTest {

    @Test
    void exposesEveryDecodedMatrixGainThroughPublicState() throws Exception {
        DspRuntimeComponent runtime = new DspRuntimeComponent();
        runtime.withController(controller -> {
            for (DspChannel output : List.of(
                    DspChannel.OUT_1, DspChannel.OUT_2, DspChannel.OUT_3, DspChannel.OUT_4,
                    DspChannel.OUT_5, DspChannel.OUT_6, DspChannel.OUT_7, DspChannel.OUT_8
            )) {
                controller.state().markMatrixRoutes(output, List.of(DspChannel.IN_A));
                for (DspChannel input : List.of(
                        DspChannel.IN_A, DspChannel.IN_B, DspChannel.IN_C, DspChannel.IN_D
                )) {
                    double gainDb = output == DspChannel.OUT_1 && input == DspChannel.IN_C
                            ? -60.0
                            : output == DspChannel.OUT_5 && input == DspChannel.IN_B
                                    ? -6.0
                                    : 0.0;
                    controller.state().markMatrixCrosspointGainFromDevice(
                            output,
                            input,
                            gainDb,
                            "test-live-block"
                    );
                }
            }
            return null;
        });

        StateDto state = runtime.requestRuntimeMeters();
        assertEquals(8, state.matrixOutputs().size());
        assertEquals(32, state.matrixOutputs().stream()
                .mapToInt(output -> output.crosspoints().size())
                .sum());

        MatrixOutputDto out1 = matrixOutput(state, "out1");
        MatrixOutputDto out5 = matrixOutput(state, "out5");
        assertEquals(List.of("ina"), out1.routedInputIds());
        assertEquals(-60.0, crosspoint(out1, "inc").gainDb());
        assertEquals(-6.0, crosspoint(out5, "inb").gainDb());
        assertTrue(crosspoint(out1, "inc").gainConfirmedFromDevice());
        assertEquals("test-live-block", crosspoint(out5, "inb").lastGainUpdateSource());
    }

    @Test
    void v0104CrosspointReadbackRequiresACompleteWordInRange() throws Exception {
        var runtime = new DspRuntimeComponent();
        var router = runtime.withController(controller -> new DspPayloadRouter(
                controller.state(), null, null, null, DspLibraryLoader.loadDefault()));
        byte[] payload = new byte[45];
        payload[0] = 0x01;
        payload[2] = 42;
        payload[3] = 0x24;
        payload[4] = 0x0B;
        assertNull(matrixOutput(runtime.requestRuntimeMeters(), "out1").routeMask());
        payload[41] = 0x18; // Out1/InA starts at payload offset 41, raw 280.
        payload[42] = 0x01;
        router.onPayload(payload);

        MatrixOutputDto out1 = matrixOutput(runtime.requestRuntimeMeters(), "out1");
        assertEquals(0, out1.routeMask()); // A decoded, empty route and an unread route differ.
        MatrixCrosspointDto previous = crosspoint(out1, "ina");
        assertEquals(0.0, previous.gainDb());
        assertTrue(previous.gainConfirmedFromDevice());
        assertEquals(-60.0, crosspoint(out1, "inb").gainDb());
        assertTrue(crosspoint(out1, "inb").gainConfirmedFromDevice());

        payload[41] = 0x19;
        byte[] truncated = Arrays.copyOf(payload, 42);
        truncated[2] = 39;
        router.onPayload(truncated);
        assertEquals(previous, crosspoint(matrixOutput(runtime.requestRuntimeMeters(), "out1"), "ina"));

        payload[39] = 5; // Enable InA and InC even when the InA gain is invalid.
        payload[43] = 0x50; // InB changes to raw 80, -20 dB.
        router.onPayload(payload); // InA raw 281 exceeds the maximum.
        out1 = matrixOutput(runtime.requestRuntimeMeters(), "out1");
        assertEquals(5, out1.routeMask());
        MatrixCrosspointDto invalid = crosspoint(out1, "ina");
        assertNull(invalid.gainDb());
        assertFalse(invalid.gainConfirmedFromDevice());
        assertEquals("block:0B@24 raw=281", invalid.lastGainUpdateSource());
        assertEquals(-20.0, crosspoint(out1, "inb").gainDb());
        assertTrue(crosspoint(out1, "inb").gainConfirmedFromDevice());

        payload[41] = 0x0E; // 270, -1 dB
        router.onPayload(payload);
        MatrixCrosspointDto recovered = crosspoint(matrixOutput(runtime.requestRuntimeMeters(), "out1"), "ina");
        assertEquals(-1.0, recovered.gainDb());
        assertTrue(recovered.gainConfirmedFromDevice());
        assertEquals("block:0B@24 raw=270", recovered.lastGainUpdateSource());
    }

    private static MatrixOutputDto matrixOutput(StateDto state, String id) {
        return state.matrixOutputs().stream()
                .filter(output -> output.id().equals(id))
                .findFirst()
                .orElseThrow();
    }

    private static MatrixCrosspointDto crosspoint(MatrixOutputDto output, String inputId) {
        return output.crosspoints().stream()
                .filter(crosspoint -> crosspoint.inputId().equals(inputId))
                .findFirst()
                .orElseThrow();
    }
}
