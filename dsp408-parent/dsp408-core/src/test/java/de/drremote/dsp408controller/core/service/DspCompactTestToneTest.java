package de.drremote.dsp408controller.core.service;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PushbackInputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import de.drremote.dsp408controller.core.net.DspConnectionConfig;
import de.drremote.dsp408controller.core.net.DspFrameCodec;
import de.drremote.dsp408controller.core.protocol.DspProtocol;

class DspCompactTestToneTest {
    enum Scenario { SOURCE, SINE, OFF, CORRUPT_OFF, BAD_SELECTOR, WRONG_READBACK, READ, READ_UNKNOWN, SHORT_READ }

    @ParameterizedTest
    @CsvSource({"DSP204 V0104, SOURCE", "DSP204 V0104P, SOURCE", "DSP206 V0104, SOURCE",
            "DSP206 V0104P, SOURCE", "DSP206 V0104, SINE", "DSP204 V0104P, OFF",
            "DSP204 V0104, BAD_SELECTOR", "DSP204 V0104P, CORRUPT_OFF", "DSP206 V0104P, WRONG_READBACK",
            "DSP204 V0104, READ", "DSP204 V0104P, READ", "DSP206 V0104, READ", "DSP206 V0104P, READ",
            "DSP206 V0104P, READ_UNKNOWN", "DSP204 V0104, SHORT_READ"})
    void checksTheCompleteNativeTonePair(String firmware, Scenario scenario) throws Exception {
        int outputs = firmware.startsWith("DSP204") ? 4 : 6;
        int blockIndex = 6 + 2 * outputs;
        int tailSize = outputs == 4 ? 24 : 28;
        int selector = switch (scenario) {
            case SINE -> 17;
            case CORRUPT_OFF -> 0;
            default -> 29;
        };
        int source = switch (scenario) {
            case SINE -> 3;
            case OFF, CORRUPT_OFF -> 0;
            default -> 1;
        };
        byte[] expected = DspProtocol.buildTestToneSource(source, selector);
        boolean readOnly = scenario == Scenario.READ || scenario == Scenario.READ_UNKNOWN || scenario == Scenario.SHORT_READ;
        var controller = new DspController();
        try (var server = new ServerSocket(0)) {
            var peer = CompletableFuture.runAsync(() -> {
                try (Socket socket = server.accept()) {
                    socket.setSoTimeout(3000);
                    var input = new PushbackInputStream(socket.getInputStream(), 1);
                    var output = socket.getOutputStream();
                    handshake(input, output, firmware);
                    for (int i = 0; i < outputs; i++) block(input, output, 7 + 2 * i, 50);
                    block(input, output, 2, 50);
                    block(input, output, 5, 50);
                    for (int i = 0; i < outputs; i++) block(input, output, 6 + 2 * i, 50);
                    block(input, output, 3, 50);
                    if (readOnly) {
                        switch (scenario) {
                            case SHORT_READ -> block(input, output, blockIndex, tailSize - 1);
                            case READ_UNKNOWN -> toneBlock(input, output, blockIndex, tailSize, 259, 285);
                            default -> toneBlock(input, output, blockIndex, tailSize, 2, 29);
                        }
                        assertEquals(-1, input.read(), "Reading must emit no writes");
                        return;
                    }
                    if (scenario != Scenario.SINE) {
                        int storedSelector = scenario == Scenario.BAD_SELECTOR || scenario == Scenario.CORRUPT_OFF ? 285 : 29;
                        toneBlock(input, output, blockIndex, tailSize, 3, storedSelector);
                    }
                    if (scenario != Scenario.BAD_SELECTOR) {
                        assertArrayEquals(expected, DspFrameCodec.readFrame(input).payload());
                        send(output, new byte[]{1, 0, 1, 1});
                        toneBlock(input, output, blockIndex, tailSize, source,
                                scenario == Scenario.WRONG_READBACK ? selector + 1 : selector);
                    }
                    if (scenario == Scenario.SOURCE) {
                        toneBlock(input, output, blockIndex, tailSize, source, selector);
                        assertArrayEquals(DspProtocol.buildTestToneSource(2, selector), DspFrameCodec.readFrame(input).payload());
                        send(output, new byte[]{1, 0, 1, 1});
                        toneBlock(input, output, blockIndex, tailSize, 2, selector + 1);
                    }
                    assertEquals(-1, input.read());
                } catch (IOException error) {
                    throw new RuntimeException(error);
                }
            });
            try {
                controller.connect(new DspConnectionConfig("127.0.0.1", server.getLocalPort(),
                        1000, 100, 60000, 60000), ignored -> { });
                assertThrows(UnsupportedDspOperationException.class, () -> controller.sendRaw(expected));
                if (scenario == Scenario.SHORT_READ) {
                    assertThrows(IOException.class, controller::readCompactTestTone);
                } else if (readOnly) {
                    var settings = controller.readCompactTestTone();
                    assertEquals(scenario == Scenario.READ_UNKNOWN ? 259 : 2, settings.sourceRaw());
                    assertEquals(scenario == Scenario.READ_UNKNOWN ? 285 : 29, settings.sineSelectorRaw());
                } else if (scenario == Scenario.BAD_SELECTOR || scenario == Scenario.WRONG_READBACK) {
                    assertThrows(IOException.class, () -> controller.setTestToneSource("pink"));
                    assertEquals(scenario == Scenario.BAD_SELECTOR, controller.isConnected());
                    assertFalse(controller.state().testToneState().hasAnyValues());
                } else {
                    byte[] actual = switch (scenario) {
                        case OFF, CORRUPT_OFF -> controller.setTestToneSource("off");
                        case SINE -> controller.setTestToneSineFrequencyRaw(selector);
                        default -> controller.setTestToneSource("pink");
                    };
                    assertArrayEquals(expected, actual);
                    var state = controller.state().testToneState();
                    assertEquals(source, state.sourceIndex());
                    assertEquals(selector, state.sineFrequencyRaw());
                    assertTrue(state.sourceConfirmedFromDevice());
                    assertTrue(state.sineFrequencyConfirmedFromDevice());
                    if (scenario == Scenario.SOURCE) {
                        assertThrows(IOException.class, () -> controller.setTestToneSource("white"));
                        assertFalse(controller.isConnected());
                        assertFalse(state.hasAnyValues(), "Failed readback must clear the previously confirmed pair");
                    }
                }
            } finally {
                controller.close();
            }
            peer.get(4, TimeUnit.SECONDS);
        }
    }

    private static void handshake(PushbackInputStream requests, OutputStream replies, String firmware) throws IOException {
        send(replies, new byte[]{1, 0, 1, (byte) 0xBE});
        byte[] identity = firmware.getBytes(StandardCharsets.US_ASCII);
        for (int command : new int[]{0x10, 0x13, 0x2C}) {
            assertArrayEquals(new byte[]{0, 1, 1, (byte) command}, DspFrameCodec.readFrame(requests).payload());
            byte[] reply = command == 0x13 ? Arrays.copyOf(new byte[]{1, 0, 0, 0x13}, identity.length + 4)
                    : new byte[]{1, 0, 1, (byte) command};
            if (command == 0x13) {
                reply[2] = (byte) (identity.length + 1);
                System.arraycopy(identity, 0, reply, 4, identity.length);
            }
            send(replies, reply);
        }
    }

    private static void toneBlock(PushbackInputStream input, OutputStream output, int index,
                                  int size, int source, int selector) throws IOException {
        byte[] reply = blockReply(index, size);
        int at = 5 + size - 12;
        reply[at] = (byte) source;
        reply[at + 1] = (byte) (source >>> 8);
        reply[at + 2] = (byte) selector;
        reply[at + 3] = (byte) (selector >>> 8);
        exchangeBlock(input, output, index, reply);
    }

    private static void block(PushbackInputStream input, OutputStream output, int index, int size) throws IOException {
        exchangeBlock(input, output, index, blockReply(index, size));
    }

    private static byte[] blockReply(int index, int size) {
        return Arrays.copyOf(new byte[]{1, 0, (byte) (size + 2), 0x24, (byte) index}, size + 5);
    }

    private static void exchangeBlock(PushbackInputStream input, OutputStream output, int index, byte[] reply)
            throws IOException {
        assertArrayEquals(DspProtocol.readParameterBlock(index), DspFrameCodec.readFrame(input).payload());
        send(output, reply);
    }

    private static void send(OutputStream output, byte[] payload) throws IOException {
        output.write(DspFrameCodec.encode(payload));
        output.flush();
    }
}
