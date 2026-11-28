package de.drremote.dsp408controller.matrix;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import com.fasterxml.jackson.databind.ObjectMapper;

import de.drremote.dsp408.api.DspService;

class MatrixCrossoverCommandTest {
    @ParameterizedTest
    @CsvSource({
            "crossover.hp.set, setCrossoverHighPass, BL -48, BL-48",
            "crossover.lp.set, setCrossoverLowPass, LK -48, LK-48",
            "crossover.hp.slope.set, setCrossoverHighPassSlope, BS -48, BS-48",
            "crossover.lp.slope.set, setCrossoverLowPassSlope, LR -48, LR-48"
    })
    void structuredCommandsPassTheEntireSlopeLabel(String command, String method, String label, String slope)
            throws Exception {
        List<Object> call = new ArrayList<>();
        DspService service = (DspService) Proxy.newProxyInstance(
                DspService.class.getClassLoader(),
                new Class<?>[]{DspService.class},
                (proxy, invoked, args) -> {
                    if (invoked.getName().equals("isConnected")) return true;
                    call.add(invoked.getName());
                    call.addAll(List.of(args));
                    return null;
                });
        var dispatcher = new MatrixDspCommandDispatcher(service);
        var args = new ObjectMapper().createObjectNode()
                .put("channelId", "out1").put("hz", 1000).put("slope", label).put("bypass", false);

        dispatcher.execute(MatrixMessageHandler.mapMachineCommand(command, args), true);

        assertEquals(command.contains(".slope.")
                ? List.of(method, "out1", slope)
                : List.of(method, "out1", 1000.0, slope, false), call);
    }
}
