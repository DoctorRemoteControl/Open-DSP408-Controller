package de.drremote.dsp408controller.http;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.drremote.dsp408.api.DspService;

final class DspUsbProcessingHandler {
    private static final Pattern ROUTE = Pattern.compile("/usb-processing/(in[a-d]|out[1-8])/(peq|gate|input-compressor|output-compressor|limiter|crossover|fir-mode|fir-generator)");
    private record Edit(int band, String revision, Map<String, Double> values) {}
    private final ObjectMapper mapper;
    private final DspHttpResponses responses;

    DspUsbProcessingHandler(ObjectMapper mapper, DspHttpResponses responses) {
        this.mapper = mapper.copy().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        this.responses = responses;
    }

    boolean handle(String path, DspService dsp, HttpServletRequest post, HttpServletResponse response) throws Exception {
        var match = ROUTE.matcher(path);
        if (!match.matches()) return false;
        String channel = match.group(1), operation = match.group(2);
        if (post == null) {
            responses.writeJson(response, 200, dsp.readUsbProcessing(channel, operation));
        } else {
            String etag = DspParameterPostHandler.condition(post);
            if (etag == null) throw new IllegalArgumentException("USB processing edits require If-Match");
            Edit edit = readEdit(post);
            responses.writeJson(response, 200, dsp.editUsbProcessing(channel, operation, edit.band(), edit.revision(), etag, edit.values()));
        }
        return true;
    }

    private Edit readEdit(HttpServletRequest request) throws IOException {
        JsonNode body = mapper.readTree(request.getInputStream());
        if (body == null || !body.isObject() || body.size() != 3 || !body.path("band").isIntegralNumber()
                || !body.path("band").canConvertToInt() || !body.path("revision").isTextual()
                || body.path("revision").textValue().isBlank() || !body.path("values").isObject()) {
            throw new IllegalArgumentException("Provide a band, reviewed row revision and numeric processing values");
        }
        var values = new LinkedHashMap<String, Double>();
        body.get("values").fields().forEachRemaining(entry -> {
            if (!entry.getValue().isNumber() || !Double.isFinite(entry.getValue().doubleValue())) {
                throw new IllegalArgumentException(entry.getKey() + " must be a finite JSON number");
            }
            values.put(entry.getKey(), entry.getValue().doubleValue());
        });
        return new Edit(body.get("band").intValue(), body.get("revision").textValue(), values);
    }
}
