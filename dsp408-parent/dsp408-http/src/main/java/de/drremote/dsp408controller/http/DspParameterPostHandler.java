package de.drremote.dsp408controller.http;

import java.util.Iterator;
import java.util.Locale;
import java.util.Set;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import de.drremote.dsp408.api.DspService;
import de.drremote.dsp408.api.ParameterWriteRequestDto;
import de.drremote.dsp408.api.ParameterWriteResultDto;

/** Strict request handling for the additive parameter-write endpoint. */
final class DspParameterPostHandler {
    private static final Set<String> FIELDS = Set.of("channelId", "parameter", "value", "verify");
    private static final Set<String> PARAMETERS = Set.of("gain", "mute", "phase", "delay");

    private final ObjectMapper bodyMapper;
    private final DspHttpResponses responses;
    private final DspWriteRequestCache<ParameterWriteResultDto> requests = new DspWriteRequestCache<>();

    DspParameterPostHandler(ObjectMapper mapper, DspHttpResponses responses) {
        // Keep legacy endpoints' coercion and duplicate-key behavior unchanged.
        bodyMapper = mapper.copy()
                .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
        this.responses = responses;
    }

    boolean handle(String path, DspService dsp, HttpServletRequest request,
                   HttpServletResponse response) throws Exception {
        if (!path.equals("/parameters/write")) return false;

        long started = System.nanoTime();
        try {
            String key = request.getHeader("Idempotency-Key");
            if (key != null && !key.matches("[A-Za-z0-9._~-]{16,128}")) {
                throw new IllegalArgumentException("Idempotency-Key must contain 16 to 128 safe ASCII token characters.");
            }
            String condition = condition(request);
            ParameterWriteRequestDto write = readRequest(request);
            boolean interactive = interactive(request.getHeader("Prefer"));
            DspWriteRequestCache.WriteOperation<ParameterWriteResultDto> operation = () -> condition != null
                    ? dsp.writeParameterConditional(write, condition, interactive)
                    : interactive ? dsp.writeParameterInteractive(write) : dsp.writeParameter(write);
            // Instance identity is stable across revisions; sampling it never
            // evaluates the condition or transmits a command. Replays bypass the
            // operation (and its comparison) even after the original ACK.
            String instanceId = condition == null || key == null ? null : dsp.getControlState().instanceId();
            ParameterWriteResultDto result = key == null ? operation.execute()
                    : requests.execute(key, dsp.dspId(), dsp, instanceId, condition, write, operation);
            setTiming(response, started);
            responses.writeJson(response, httpStatus(result), result);
        } catch (Exception | Error failure) {
            setTiming(response, started);
            throw failure;
        }
        return true;
    }

    static String condition(HttpServletRequest request) {
        String value = request.getHeader("If-Match");
        if (value == null) return null;
        // Exactly one strong entity tag; wildcard, weak tags and lists do not
        // identify the cached revision the caller actually reviewed.
        if (!value.matches("\"[\\x21\\x23-\\x7E\\x80-\\xFF]*\"")) {
            throw new IllegalArgumentException("If-Match must contain one exact quoted strong control state tag.");
        }
        var headers = request.getHeaders("If-Match");
        if (headers != null) {
            if (!headers.hasMoreElements() || !value.equals(headers.nextElement()) || headers.hasMoreElements()) {
                throw new IllegalArgumentException("Only one If-Match control state tag is accepted.");
            }
        }
        return value;
    }

    private static boolean interactive(String prefer) {
        if (prefer == null) return false;
        for (String preference : prefer.split(",")) {
            if (preference.trim().matches("(?i)wait\\s*=\\s*0")) return true;
        }
        return false;
    }

    private static void setTiming(HttpServletResponse response, long started) {
        double milliseconds = Math.max(0L, System.nanoTime() - started) / 1_000_000.0;
        response.setHeader("Server-Timing", String.format(Locale.ROOT, "backend;dur=%.3f", milliseconds));
    }

    private ParameterWriteRequestDto readRequest(HttpServletRequest request) throws Exception {
        JsonNode body = bodyMapper.readTree(request.getInputStream());
        if (body == null || !body.isObject()) {
            throw new IllegalArgumentException("Request body must be a JSON object.");
        }
        Iterator<String> fields = body.fieldNames();
        while (fields.hasNext()) {
            String field = fields.next();
            if (!FIELDS.contains(field)) {
                throw new IllegalArgumentException("Unknown field: " + field + ".");
            }
        }

        String channelId = requireString(body, "channelId");
        String parameter = requireString(body, "parameter");
        if (!PARAMETERS.contains(parameter)) {
            throw new IllegalArgumentException("Unknown parameter: " + parameter + ".");
        }
        boolean verify = !body.has("verify") || requireBoolean(body, "verify");
        Object value;
        if (parameter.equals("mute") || parameter.equals("phase")) {
            value = requireBoolean(body, "value");
        } else {
            JsonNode number = body.get("value");
            if (number == null || !number.isNumber() || !Double.isFinite(number.doubleValue())) {
                throw new IllegalArgumentException("value must be a finite JSON number.");
            }
            value = parameter.equals("gain") ? number.decimalValue() : (Number) number.doubleValue();
        }
        return new ParameterWriteRequestDto(channelId, parameter, value, verify);
    }

    private static String requireString(JsonNode body, String field) {
        JsonNode value = body.get(field);
        if (value == null || !value.isTextual() || value.textValue().isBlank()) {
            throw new IllegalArgumentException(field + " must be a non-empty JSON string.");
        }
        return value.textValue();
    }

    private static boolean requireBoolean(JsonNode body, String field) {
        JsonNode value = body.get(field);
        if (value == null || !value.isBoolean()) {
            throw new IllegalArgumentException(field + " must be a JSON boolean.");
        }
        return value.booleanValue();
    }

    private static int httpStatus(ParameterWriteResultDto result) {
        return switch (result.status()) {
            case ACKNOWLEDGED, VERIFIED -> 200;
            case REJECTED -> overloaded(result.errorCode()) ? 503
                    : "invalid_input".equals(result.errorCode()) ? 422 : 409;
            case UNCERTAIN -> overloaded(result.errorCode()) ? 503
                    : "readback_mismatch".equals(result.errorCode()) ? 409 : 502;
        };
    }

    private static boolean overloaded(String errorCode) {
        return "dsp_overloaded".equals(errorCode) || "dsp_busy".equals(errorCode);
    }
}
