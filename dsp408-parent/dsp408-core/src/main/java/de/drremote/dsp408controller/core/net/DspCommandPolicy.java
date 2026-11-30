package de.drremote.dsp408controller.core.net;

import java.util.Arrays;

import de.drremote.dsp408controller.core.library.ClassicMeterOnlyProfile;
import de.drremote.dsp408controller.core.protocol.DspProtocol;

/** Pure command classification and response-correlation rules for one DSP transaction. */
final class DspCommandPolicy {
	private static final long DEFAULT_RESPONSE_TIMEOUT_MS = 500L;
	private static final long READ_RESPONSE_TIMEOUT_MS = 1_000L;
	private static final long METER_RESPONSE_TIMEOUT_MS = 150L;
	private static final long FIR_GENERATOR_RESPONSE_TIMEOUT_MS = 3_000L;
	private static final long CHANNEL_LINK_RESPONSE_TIMEOUT_MS = 10_000L;
	private static final long FIR_TRANSFER_RESPONSE_TIMEOUT_MS = 1_000L;
	private static final long PRESET_RECALL_RESPONSE_TIMEOUT_MS = 6_000L;
    // The physical USB recall on the classic processor exceeded six seconds.
    private static final long USB_PRESET_RECALL_RESPONSE_TIMEOUT_MS = 10_000L;
	// Store may remain silent for approximately eight seconds while writing flash.
	private static final long PRESET_STORE_RESPONSE_TIMEOUT_MS = 10_000L;

	private DspCommandPolicy() {
	}

	static DspCommandQueue.Priority priorityOf(byte[] payload) {
		if (DspProtocol.isRuntimeMeterRequest(payload)) {
			return DspCommandQueue.Priority.METER;
		}
		int command = commandByte(payload);
		if (command == 0x35 || command == 0x3F) {
			return DspCommandQueue.Priority.SAFETY;
		}
		if (command == 0x27) {
			return DspCommandQueue.Priority.READ;
		}
		if (command == 0x12) {
			return DspCommandQueue.Priority.KEEPALIVE;
		}
		return DspCommandQueue.Priority.CONTROL;
	}

	static String coalesceKey(byte[] payload) {
        // Only managed unit-1 traffic shares the controller's coalescing lane.
        if (payload == null || payload.length < 4 || payload[0] != 0 || payload[1] != 1) return null;
		if (DspProtocol.isRuntimeMeterRequest(payload)) {
			return "meter";
		}
		int command = commandByte(payload);
		if (command == 0x12) {
			return "keepalive";
		}
		if (command == 0x27 && payload.length > 4) {
			return "block:" + (payload[4] & 0xFF);
		}
		if ((command == 0x34
				|| command == 0x35
				|| command == 0x36
				|| command == 0x38
				|| command == 0x3F)
				&& payload.length > 4) {
			return "command:" + command + ":channel:" + (payload[4] & 0xFF);
		}
		return null;
	}

	static int commandByte(byte[] payload) {
		return payload != null && payload.length > 3 ? payload[3] & 0xFF : -1;
	}

	static long responseTimeoutMs(byte[] request) {
		if (isIdempotentReadRequest(request)) return READ_RESPONSE_TIMEOUT_MS;
		return switch (commandByte(request)) {
			case 0x20 -> PRESET_RECALL_RESPONSE_TIMEOUT_MS;
			case 0x21 -> PRESET_STORE_RESPONSE_TIMEOUT_MS;
			case 0x3B -> CHANNEL_LINK_RESPONSE_TIMEOUT_MS;
			case 0x4B -> FIR_GENERATOR_RESPONSE_TIMEOUT_MS;
			case 0x4E, 0x4F -> FIR_TRANSFER_RESPONSE_TIMEOUT_MS;
			case 0x40 -> METER_RESPONSE_TIMEOUT_MS;
			default -> DEFAULT_RESPONSE_TIMEOUT_MS;
		};
	}

    static long responseTimeoutMs(byte[] request, boolean checkedUsbPreset) {
        if (checkedUsbPreset && commandByte(request) == 0x20) return USB_PRESET_RECALL_RESPONSE_TIMEOUT_MS;
        return responseTimeoutMs(request);
    }

	static boolean responseMatches(byte[] request, byte[] response) {
		return responseMatches(request, response, false);
	}

	static boolean fullParameterBlockReplyMatches(byte[] request, byte[] response) {
		return fullParameterBlockReplyMatches(request, response, 50);
	}

	static boolean fullParameterBlockReplyMatches(byte[] request, byte[] response, int dataLength) {
		return responseMatches(request, response) && fullReplyMatches(request, response, dataLength + 5);
	}

	static boolean responseMatches(byte[] request, byte[] response, boolean capturesResponse) {
        if (request == null || request.length < 4 || response == null || response.length < 4) return false;
        // A broadcast does not identify an individual responder. Keep raw discovery separate.
        if (request[0] == 0 && request[1] != 0 && request[1] != (byte) 255
                && (request[1] != response[0] || request[0] != response[1])) {
			return false;
		}
		int requestCommand = commandByte(request);
		int responseCommand = commandByte(response);
		return switch (requestCommand) {
			case 0x10, 0x2C, 0x40 -> responseCommand == requestCommand;
			case 0x13 -> responseCommand == requestCommand
					&& (ClassicMeterOnlyProfile.forVersion(DspProtocol.handshakeDeviceVersion(response)) == null
					|| fullReplyMatches(request, response, response.length));
			case 0x14 -> responseCommand == 0x14
					&& (!capturesResponse || fullReplyMatches(request, response, 5));
			case 0x22 -> responseCommand == 0x22
					&& (!capturesResponse || fullReplyMatches(request, response, 24));
			case 0x27 -> responseCommand == 0x24 && selectorMatches(request, response);
			case 0x29 -> DspProtocol.isPresetNameResponse(response) && selectorMatches(request, response)
					&& (!capturesResponse || fullReplyMatches(request, response, 19));
			case 0x2D -> capturesResponse ? loginResultMatches(request, response) : DspProtocol.isAck(response);
			case 0x56 -> responseCommand == 0x56 && firWindowMatches(request, response);
			default -> DspProtocol.isAck(response);
		};
	}

	static boolean firPresetResponseMatches(byte[] request, byte[] response) {
		if (request == null || response == null || request.length < 4 || response.length < 4
                || request[0] != response[1] || request[1] != response[0]) return false;
		int responseCommand = commandByte(response);
		return switch (commandByte(request)) {
			case 0x14 -> responseCommand == 0x14 && fullReplyMatches(request, response, 5)
					&& Byte.toUnsignedInt(response[4]) <= 19;
			case 0x22 -> responseCommand == 0x22 && fullReplyMatches(request, response, 23);
			case 0x26 -> DspProtocol.isAck(response) || responseCommand == 0x01
					&& request.length == 18 && request[2] == 0x0F
					&& fullReplyMatches(request, response, 19) && Byte.toUnsignedInt(response[4]) <= 19
					&& Arrays.equals(request, 4, 18, response, 5, 19);
			case 0x27 -> fullParameterBlockReplyMatches(request, response);
			default -> responseMatches(request, response, true);
		};
	}

    static boolean usbPresetResponseMatches(byte[] request, byte[] response, int slots) {
        if (response == null || response.length < 4 || request[0] != response[1] || request[1] != response[0]) {
            return false;
        }
        int responseCommand = commandByte(response);
        return switch (commandByte(request)) {
            case 0x14 -> responseCommand == 0x14 && fullReplyMatches(request, response, 5)
                    && Byte.toUnsignedInt(response[4]) <= slots;
            case 0x22 -> responseCommand == 0x22 && fullReplyMatches(request, response, slots + 4);
            case 0x29 -> responseCommand == 0x29 && fullReplyMatches(request, response, 19)
                    && selectorMatches(request, response);
            case 0x26 -> responseCommand == 0x01
                    && (slots == 19 && DspProtocol.isAck(response)
                            || fullReplyMatches(request, response, 19)
                            && Byte.toUnsignedInt(response[4]) <= slots
                            && Arrays.equals(request, 4, 18, response, 5, 19));
            default -> responseMatches(request, response, true);
        };
    }

	static boolean expectsAck(byte[] request) {
		return switch (commandByte(request)) {
			case 0x10, 0x13, 0x14, 0x22, 0x27, 0x29, 0x2C, 0x40, 0x56 -> false;
			default -> true;
		};
	}

	static boolean isIdempotentReadRequest(byte[] request) {
		return switch (commandByte(request)) {
			case 0x13, 0x14, 0x22, 0x27, 0x29, 0x2C, 0x56 -> true;
			default -> false;
		};
	}

	private static boolean selectorMatches(byte[] request, byte[] response) {
		return request.length <= 4
				|| response.length > 4 && request[4] == response[4];
	}

	private static boolean fullReplyMatches(byte[] request, byte[] response, int length) {
		return response.length == length && response[2] == length - 3
				&& request[0] == response[1] && request[1] == response[0];
	}

	private static boolean firWindowMatches(byte[] request, byte[] response) {
		// The request sends the window little-endian. The response echoes it big-endian.
		return request.length == 7 && request[2] == 0x04
				&& response.length == 59 && response[2] == 0x38
				&& request[0] == response[1] && request[1] == response[0]
				&& request[4] == response[4] && request[5] == response[6] && request[6] == response[5];
	}

	private static boolean loginResultMatches(byte[] request, byte[] response) {
		return request.length == 9 && request[2] == 0x06
				&& response.length == 6 && response[2] == 0x03 && response[3] == 0x2D
				&& request[0] == response[1] && request[1] == response[0]
				&& request[4] == response[4] && (response[5] == 0 || response[5] == 1);
	}
}
