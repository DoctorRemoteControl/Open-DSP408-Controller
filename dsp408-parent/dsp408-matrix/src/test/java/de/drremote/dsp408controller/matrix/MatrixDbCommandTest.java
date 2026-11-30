package de.drremote.dsp408controller.matrix;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import com.fasterxml.jackson.databind.ObjectMapper;

import de.drremote.dsp408.api.DspService;

class MatrixDbCommandTest {
    @ParameterizedTest
    @CsvSource({
            "channel.gain.set, db, -19.850000000000000001, setGain, -19.9",
            "matrix.crosspoint.gain.set, db, -20.49999999999999999, setMatrixCrosspointGain, -20",
            "input.peq.gain.set, gainDb, -0.89999999999999999, setInputPeqGain, -0.8"
    })
    void machineCommandRetainsTheOriginalDecimal(String command, String field, String typed, String method,
                                                 double expected) throws Exception {
        var calls = new ArrayList<Object>();
        DspService service = (DspService) Proxy.newProxyInstance(DspService.class.getClassLoader(),
                new Class<?>[]{DspService.class}, (proxy, invoked, args) -> {
                    calls.add(invoked.getName());
                    calls.add(args[args.length - 1]);
                    return null;
                });
        var args = new ObjectMapper().createObjectNode().put("channelId", "ina").put("output", "out1")
                .put("input", "ina").put("peqIndex", 1).put(field, new BigDecimal(typed));
        new MatrixDspCommandDispatcher(service).execute(MatrixMessageHandler.mapMachineCommand(command, args), true);
        assertEquals(List.of(method, expected), calls);
    }
}
