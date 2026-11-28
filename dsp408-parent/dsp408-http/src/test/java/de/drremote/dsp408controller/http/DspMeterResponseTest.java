package de.drremote.dsp408controller.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;
import de.drremote.dsp408.api.DeviceInfoDto;
import de.drremote.dsp408.api.DspService;
import de.drremote.dsp408.api.MeterStateDto;

class DspMeterResponseTest {
    @Test
    void includesReportedFirmwareWithTheCachedMeters() {
        var cached = new MeterStateDto(List.of(), null, false, null);
        var responses = new DspHttpResponses(new ObjectMapper());
        Map<String, Object> known = responses.meterState(dsp("DSP408 V0104", cached));
        assertEquals("DSP408 V0104", known.get("deviceVersion"));
        assertSame(cached, known.get("meters"));
        assertFalse(responses.meterState(dsp(null, cached)).containsKey("deviceVersion"));
    }

    private static DspService dsp(String firmware, MeterStateDto cached) {
        return (DspService) Proxy.newProxyInstance(DspService.class.getClassLoader(), new Class<?>[]{DspService.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "dspId" -> "main";
                    case "isConnected" -> true;
                    case "getMeters" -> cached;
                    case "getDeviceInfo" -> new DeviceInfoDto(firmware, null, null, null);
                    default -> throw new AssertionError("Unexpected meter API call " + method.getName());
                });
    }
}
