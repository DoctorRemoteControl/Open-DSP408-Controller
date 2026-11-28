package de.drremote.dsp408controller.runtime;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.io.PushbackInputStream;
import java.net.SocketTimeoutException;
import java.util.HexFormat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import de.drremote.dsp408controller.core.net.DspFrameCodec;

class DspTestToneCommandsTest {
    private static final HexFormat HEX = HexFormat.ofDelimiter(" ");

    @ParameterizedTest
    @CsvSource({"DSP408 V0104,dsp408", "FIR408 V0113P,fir408"})
    void sourceChangesAndOffCarryTheCurrentSineSelector(String identity, String profile) throws Exception {
        try (var peer = new DspParameterWritesTest.Peer(identity, profile, (socket, input, output) -> {
            assertArrayEquals(HEX.parseHex("00 01 03 39 03 1e"), read(input));
            output.write(DspFrameCodec.encode(HEX.parseHex("01 00 01 01")));
            boolean ordinary = "dsp408".equals(profile);
            if (ordinary) {
                assertArrayEquals(HEX.parseHex("00 01 02 27 1c"), read(input));
                output.write(toneBlock(0x11, 53));
            }
            assertArrayEquals(HEX.parseHex(ordinary ? "00 01 03 39 01 11" : "00 01 03 39 01 1e"), read(input));
            output.write(DspFrameCodec.encode(HEX.parseHex("01 00 01 01")));
            if (ordinary) {
                assertArrayEquals(HEX.parseHex("00 01 02 27 1c"), read(input));
                output.write(toneBlock(0x0C, 53));
            }
            assertArrayEquals(HEX.parseHex(ordinary ? "00 01 03 39 00 0c" : "00 01 03 39 00 1e"), read(input));
            output.write(DspFrameCodec.encode(HEX.parseHex("01 00 01 01")));
        })) {
            var commands = new DspTestToneCommands(peer.controller, new DspRuntimeDtoMapper(peer.controller));
            commands.setSineFrequencyRaw(30);
            boolean ordinary = "dsp408".equals(profile);
            assertEquals(ordinary ? "00 01 03 39 01 11" : "00 01 03 39 01 1E",
                    commands.setSource(" Pink-Noise ").payloadHex());
            assertEquals(ordinary ? "00 01 03 39 00 0C" : "00 01 03 39 00 1E", commands.disable().payloadHex());
            peer.awaitScript();
            var tone = peer.controller.state().testToneState();
            assertEquals(0, tone.sourceIndex());
            assertEquals(ordinary ? 12 : 30, tone.sineFrequencyRaw());
        }
    }

    @Test
    void usesTheDspSelectorImmediatelyAfterConnecting() throws Exception {
        try (var peer = new DspParameterWritesTest.Peer("DSP408 V0104", "dsp408", (socket, input, output) -> {
            assertArrayEquals(HEX.parseHex("00 01 02 27 1c"), read(input));
            output.write(toneBlock(0x02, 53));
            assertArrayEquals(HEX.parseHex("00 01 03 39 03 02"), read(input));
            output.write(DspFrameCodec.encode(HEX.parseHex("01 00 01 01")));
        })) {
            var commands = new DspTestToneCommands(peer.controller, new DspRuntimeDtoMapper(peer.controller));
            assertEquals("00 01 03 39 03 02", commands.setSource("sine").payloadHex());
            peer.awaitScript();
            assertEquals(31.5, peer.controller.state().testToneState().sineFrequencyHz());
        }
    }

    @ParameterizedTest
    @CsvSource({"273,53", "31,53", "17,50"})
    void invalidSelectorOrTruncatedReplyPreventsTheWrite(int selector, int payloadLength) throws Exception {
        try (var peer = new DspParameterWritesTest.Peer("DSP408 V0104", "dsp408", (socket, input, output) -> {
            assertArrayEquals(HEX.parseHex("00 01 02 27 1c"), read(input));
            output.write(toneBlock(selector, payloadLength));
            socket.setSoTimeout(150);
            assertThrows(SocketTimeoutException.class, () -> read(input));
        })) {
            assertThrows(IOException.class, () -> peer.controller.setTestToneSource("sine"));
            peer.awaitScript();
        }
    }

    @Test
    void settingSineFrequencyByHertzSendsOneWriteAndAvoidsTheDefaultTone() throws Exception {
        try (var peer = new DspParameterWritesTest.Peer("DSP408 V0104", "dsp408", (socket, input, output) -> {
            assertArrayEquals(HEX.parseHex("00 01 03 39 03 11"), read(input));
            output.write(DspFrameCodec.encode(HEX.parseHex("01 00 01 01")));
            socket.setSoTimeout(150);
            assertThrows(SocketTimeoutException.class, () -> read(input));
        })) {
            var commands = new DspTestToneCommands(peer.controller, new DspRuntimeDtoMapper(peer.controller));
            assertEquals("00 01 03 39 03 11", commands.setSineFrequency(1000.0).payloadHex());
            peer.awaitScript();
            var tone = peer.controller.state().testToneState();
            assertEquals(3, tone.sourceIndex());
            assertEquals(1000.0, tone.sineFrequencyHz());
            assertFalse(tone.sineFrequencyConfirmedFromDevice());
        }
    }

    private static byte[] read(PushbackInputStream input) throws Exception {
        return DspFrameCodec.readFrame(input).payload();
    }

    private static byte[] toneBlock(int selector, int payloadLength) {
        byte[] payload = new byte[payloadLength];
        payload[0] = 1;
        payload[2] = (byte) (payloadLength - 3);
        payload[3] = 0x24;
        payload[4] = 0x1C;
        payload[43] = (byte) selector;
        payload[44] = (byte) (selector >>> 8);
        return DspFrameCodec.encode(payload);
    }
}
