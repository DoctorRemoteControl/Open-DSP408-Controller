package de.drremote.dsp408controller.http;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import de.drremote.dsp408.api.DspDbInput;
import de.drremote.dsp408.api.ChannelLinkDto;
import de.drremote.dsp408.api.ChannelLinkEditPlanDto;
import de.drremote.dsp408.api.DspService;
import de.drremote.dsp408.api.StateDto;

/** Routes basic channel, meter and matrix write endpoints. */
final class DspChannelPostHandler {
    private final DspHttpRequestParser requestParser;
    private final DspHttpResponses responses;
    private final DspWriteRequestCache<List<ChannelLinkDto>> linkEdits = new DspWriteRequestCache<>();

    DspChannelPostHandler(DspHttpRequestParser requestParser, DspHttpResponses responses) {
        this.requestParser = requestParser;
        this.responses = responses;
    }

    boolean handle(
            String path,
            DspService dsp,
            HttpServletRequest request,
            HttpServletResponse response
    ) throws Exception {
        if (path.equals("/links/plan")) {
            var body = requestParser.readJsonBody(request);
            responses.writeJson(response, 200, dsp.planChannelLinkEdit(requestParser.requireString(body, "operation"),
                    requestParser.requireStringList(body, "channels")));
            return true;
        }
        if (path.equals("/links/apply")) {
            String key = request.getHeader("Idempotency-Key");
            if (key == null || !key.matches("[A-Za-z0-9._~-]{16,128}")) {
                throw new IllegalArgumentException("Link edits require an Idempotency-Key with 16 to 128 safe ASCII token characters.");
            }
            var plan = linkEditPlan(requestParser.readJsonBody(request));
            try {
                var links = linkEdits.execute(key, dsp.dspId(), dsp, dsp.getControlState().instanceId(),
                        null, plan, () -> dsp.applyChannelLinkEdit(plan));
                responses.writeJson(response, 200, Map.of("channels", links));
            } catch (IOException error) {
                responses.sendError(response, 502, "link_edit_readback_required", error.getMessage());
            }
            return true;
        }
        if (path.equals("/delay-unit")) {
            Map<String, Object> body = requestParser.readJsonBody(request);
            responses.writeJson(
                    response,
                    200,
                    dsp.setDelayUnit(requestParser.requireString(body, "unit"))
            );
            return true;
        }

        if (path.equals("/meters/read")) {
            if (!dsp.isConnected()) {
                sendDisconnected(response, dsp);
                return true;
            }
            StateDto state;
            try {
                state = dsp.requestRuntimeMeters();
            } catch (IllegalStateException e) {
                // The connection can disappear after the preflight check.
                if (dsp.isConnected()) {
                    throw e;
                }
                sendDisconnected(response, dsp);
                return true;
            }
            if (!state.connected() || !dsp.isConnected()) {
                sendDisconnected(response, dsp);
                return true;
            }
            responses.writeJson(response, 200, state);
            return true;
        }

        if (path.equals("/matrix/route")) {
            Map<String, Object> body = requestParser.readJsonBody(request);
            String output = requestParser.requireString(body, "output");
            if (body.containsKey("inputs")) {
                responses.writeJson(
                        response,
                        200,
                        dsp.setMatrixRoutes(output, requestParser.requireStringList(body, "inputs"))
                );
            } else {
                responses.writeJson(
                        response,
                        200,
                        dsp.setMatrixRoute(output, requestParser.requireString(body, "input"))
                );
            }
            return true;
        }

        if (path.equals("/matrix/crosspoint-gain")) {
            Map<String, Object> body = requestParser.readJsonBody(request);
            responses.writeJson(response, 200, dsp.setMatrixCrosspointGain(
                    requestParser.requireString(body, "output"),
                    requestParser.requireString(body, "input"),
                    requestParser.db(body, "db", DspDbInput.MATRIX)
            ));
            return true;
        }

        if (isDirectChannelGainPath(path)) {
            String channelId = path.substring("/channels/".length(), path.length() - "/gain".length());
            Map<String, Object> body = requestParser.readJsonBody(request);
            double db = requestParser.db(body, "db", DspDbInput.CHANNEL);
            responses.writeJson(response, 200, Map.of(
                    "ok", true,
                    "message", "Gain set.",
                    "channel", dsp.setGain(channelId, db)
            ));
            return true;
        }

        if (path.startsWith("/channels/") && path.endsWith("/name")) {
            String channelId = path.substring("/channels/".length(), path.length() - "/name".length());
            Map<String, Object> body = requestParser.readJsonBody(request);
            String name = requestParser.requireString(body, "name");
            String etag = DspParameterPostHandler.condition(request);
            if (etag != null && !(body.get("previousName") instanceof String)) {
                throw new IllegalArgumentException("The previously read channel name is required");
            }
            responses.writeJson(response, 200, etag == null ? dsp.setChannelName(channelId, name)
                    : dsp.renameChannel(channelId, name, (String) body.get("previousName"), etag));
            return true;
        }

        if (path.startsWith("/channels/") && path.endsWith("/phase")) {
            String channelId = path.substring("/channels/".length(), path.length() - "/phase".length());
            Map<String, Object> body = requestParser.readJsonBody(request);
            responses.writeJson(response, 200, Map.of(
                    "ok", true,
                    "message", "Phase set.",
                    "channel", dsp.setPhase(channelId, requestParser.requireBoolean(body, "inverted"))
            ));
            return true;
        }

        if (path.startsWith("/channels/") && path.endsWith("/delay")) {
            String channelId = path.substring("/channels/".length(), path.length() - "/delay".length());
            Map<String, Object> body = requestParser.readJsonBody(request);
            responses.writeJson(response, 200, Map.of(
                    "ok", true,
                    "message", "Delay set.",
                    "channel", dsp.setDelay(channelId, requestParser.requireDouble(body, "ms"))
            ));
            return true;
        }

        if (path.startsWith("/channels/") && path.endsWith("/mute")) {
            String channelId = path.substring("/channels/".length(), path.length() - "/mute".length());
            responses.writeJson(response, 200, Map.of(
                    "ok", true,
                    "message", "Muted.",
                    "channel", dsp.mute(channelId)
            ));
            return true;
        }

        if (path.startsWith("/channels/") && path.endsWith("/unmute")) {
            String channelId = path.substring("/channels/".length(), path.length() - "/unmute".length());
            responses.writeJson(response, 200, Map.of(
                    "ok", true,
                    "message", "Unmuted.",
                    "channel", dsp.unmute(channelId)
            ));
            return true;
        }

        return false;
    }

    static boolean isDirectChannelGainPath(String path) {
        return path != null && path.matches("/channels/[^/]+/gain");
    }

    private ChannelLinkEditPlanDto linkEditPlan(Map<String, Object> body) {
        Object values = body.get("beforeMasks");
        if (!(values instanceof List<?> list) || !List.of(6, 8, 12).contains(list.size())
                || list.stream().anyMatch(mask -> !(mask instanceof Integer value) || value < 0 || value > 255)) {
            throw new IllegalArgumentException("The link plan must have six, eight or twelve mask bytes");
        }
        String hash = requestParser.requireString(body, "configHash");
        String signature = requestParser.requireString(body, "presetSignature");
        if (!hash.matches("[0-9a-f]{64}") || !signature.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("Invalid link plan settings signatures");
        }
        return new ChannelLinkEditPlanDto(requestParser.requireString(body, "operation"),
                requestParser.requireStringList(body, "channels"), requestParser.requireString(body, "firmware"),
                requestParser.requireString(body, "endpoint"), list.stream().map(Integer.class::cast).toList(),
                hash, signature, requestParser.requireInt(body, "activeSlot"),
                requestParser.requireStringList(body, "memberIds"));
    }

    private void sendDisconnected(HttpServletResponse response, DspService dsp) throws IOException {
        responses.sendError(response, 409, "dsp_not_connected", "DSP " + dsp.dspId() + " is not connected.");
    }
}
