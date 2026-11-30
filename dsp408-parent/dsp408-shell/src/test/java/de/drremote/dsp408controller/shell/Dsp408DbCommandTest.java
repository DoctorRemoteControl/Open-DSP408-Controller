package de.drremote.dsp408controller.shell;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.ArrayList;

import org.junit.jupiter.api.Test;

import de.drremote.dsp408.api.DspService;

class Dsp408DbCommandTest {
    @Test
    void typedDbValuesReachTheServiceOnTheCorrectSideOfTheDeviceStep() throws Exception {
        var recorded = new ArrayList<Double>();
        DspService service = (DspService) Proxy.newProxyInstance(DspService.class.getClassLoader(),
                new Class<?>[]{DspService.class}, (proxy, method, arguments) -> {
                    if (method.getName().equals("forDsp")) return proxy;
                    recorded.add((Double) arguments[arguments.length - 1]);
                    return null;
                });
        var cmd = new Dsp408Command();
        cmd.bindService(service);
        cmd.ipeqgain("InA", "1", "-0.89999999999999999");
        cmd.dsp("unit", "xgain", "Out1", "InA", "-20.49999999999999999");
        cmd.gatethreshold("InA", "-60.49999999999999999");
        cmd.gain("Out1", "-19.850000000000000001");
        assertEquals(List.of(-0.8, -20.0, -60.0, -19.9), recorded);
        assertThrows(IllegalArgumentException.class,
                () -> cmd.opeqgain("Out1", "1", "12.000000000000000001"));
    }
}
