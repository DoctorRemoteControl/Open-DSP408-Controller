package de.drremote.dsp408controller.core.service;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PushbackInputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import de.drremote.dsp408controller.core.net.DspConnectionConfig;
import de.drremote.dsp408controller.core.net.DspFrameCodec;
import de.drremote.dsp408controller.core.protocol.CrossoverSlope;
import de.drremote.dsp408controller.core.protocol.DspChannel;

class DspCompactCrossoverWriteTest {
    enum Case { ACCEPT, INPUT_BYPASS, LINKED, OTHER_LINK, STALE, OPPOSITE_CHANGED, MALFORMED_BLOCK, LINK_CHANGED, BAD_ACK }

    @ParameterizedTest
    @CsvSource({"DSP204 V0104, ACCEPT", "DSP204 V0104P, ACCEPT", "DSP206 V0104, ACCEPT", "DSP206 V0104P, ACCEPT",
            "DSP204 V0104P, INPUT_BYPASS", "DSP204 V0104, LINKED", "DSP206 V0104P, STALE",
            "DSP206 V0104, OPPOSITE_CHANGED", "DSP206 V0104P, MALFORMED_BLOCK",
            "DSP204 V0104, LINK_CHANGED", "DSP206 V0104, BAD_ACK", "DSP206 V0104P, OTHER_LINK"})
    void verifiesCompactCrossoverOnTheWire(String firmware, Case scenario) throws Exception {
        int outputs = firmware.startsWith("DSP204") ? 4 : 6;
        boolean input = scenario == Case.INPUT_BYPASS;
        DspChannel channel = input ? DspChannel.IN_A : DspChannel.values()[outputs + 3];
        int selector = input ? 0 : outputs + 1;
        int address = input ? 142 : 310 + 100 * (outputs - 1);
        byte[] expected = input
                ? new byte[] {0, 1, 5, 0x31, 0, (byte) 200, 0, 0}
                : new byte[] {0, 1, 5, 0x32, (byte) selector, (byte) 230, 0, 5};
        var controller = new DspController();
        try (ServerSocket server = new ServerSocket(0)) {
            var peer = CompletableFuture.runAsync(() -> {
                try (Socket socket = server.accept()) {
                    socket.setSoTimeout(3_000);
                    var requests = new PushbackInputStream(socket.getInputStream(), 1);
                    var replies = socket.getOutputStream();
                    send(replies, new byte[] {1, 0, 1, (byte) 0xBE});
                    byte[] identity = firmware.getBytes(StandardCharsets.US_ASCII);
                    for (int command : new int[] {0x10, 0x13, 0x2C}) {
                        assertArrayEquals(new byte[] {0, 1, 1, (byte) command}, DspFrameCodec.readFrame(requests).payload());
                        byte[] reply = command == 0x13 ? Arrays.copyOf(new byte[] {1, 0, 0, 0x13}, identity.length + 4)
                                : new byte[] {1, 0, 1, (byte) command};
                        if (command == 0x13) {
                            reply[2] = (byte) (identity.length + 1);
                            System.arraycopy(identity, 0, reply, 4, identity.length);
                        }
                        send(replies, reply);
                    }
                    var settings = ByteBuffer.allocate(928).order(ByteOrder.LITTLE_ENDIAN);
                    for (int i = 0; i < outputs + 2; i++) {
                        int frequency = i < 2 ? 142 + 140 * i : 310 + 100 * (i - 2);
                        settings.putShort(frequency, (short) 170).putShort(frequency + 2, (short) 200);
                        settings.put(frequency + 4, (byte) 5).put(frequency + 5, (byte) 10);
                        int localIndex = i < 2 ? i : i - 2;
                        settings.putShort(frequency + (i < 2 ? 12 : 84), (short) (1 << localIndex));
                    }
                    for (int i = 0; i < outputs; i++) readBlock(requests, replies, settings, 7 + 2 * i, false);
                    readBlock(requests, replies, settings, 2, false);
                    readBlock(requests, replies, settings, 5, false);
                    for (int i = 0; i < outputs; i++) readBlock(requests, replies, settings, 6 + 2 * i, false);
                    readBlock(requests, replies, settings, 3, false);

                    if (scenario == Case.ACCEPT) {
                        readBlock(requests, replies, settings, address / 50, false);
                        readBlock(requests, replies, settings, 3, false);
                        readBlock(requests, replies, settings, 5, false);
                        for (int i = 0; i < outputs; i++) readBlock(requests, replies, settings, 7 + 2 * i, false);
                    }
                    if (scenario == Case.LINKED) {
                        settings.putShort(394, (short) (1 | 1 << (outputs - 1)));
                        settings.putShort(394 + 100 * (outputs - 1), (short) 0);
                    } else if (scenario == Case.OTHER_LINK) {
                        settings.putShort(394, (short) 3);
                        settings.putShort(494, (short) 0);
                    } else if (scenario == Case.STALE) {
                        settings.putShort(address + 2, (short) 201);
                    }
                    int[] blocks = input ? new int[] {2, 3, 5}
                            : IntStream.concat(IntStream.of(address / 50), IntStream.range(0, outputs).map(i -> 7 + 2 * i))
                                    .sorted().toArray();
                    for (int block : blocks) readBlock(requests, replies, settings, block, false);
                    if (scenario == Case.LINKED || scenario == Case.STALE) {
                        assertEquals(-1, requests.read(), "No write after unsafe preflight");
                        return;
                    }
                    assertArrayEquals(expected, DspFrameCodec.readFrame(requests).payload());
                    if (scenario == Case.BAD_ACK) {
                        send(replies, new byte[] {2, 0, 1, 1});
                        assertEquals(-1, requests.read(), "No readback after unrecognized ACK");
                        return;
                    }
                    if (input) settings.put(address + 5, (byte) 0);
                    else settings.putShort(address, (short) 230);
                    if (scenario == Case.OPPOSITE_CHANGED) settings.put(address + 5, (byte) 11);
                    if (scenario == Case.LINK_CHANGED) {
                        settings.putShort(394, (short) 3);
                        settings.putShort(494, (short) 0);
                    }
                    send(replies, new byte[] {1, 0, 1, 1});
                    for (int block : blocks) {
                        boolean malformed = scenario == Case.MALFORMED_BLOCK && block == address / 50;
                        readBlock(requests, replies, settings, block, malformed);
                        if (malformed) break;
                    }
                    assertEquals(-1, requests.read(), "No retries or unauthorized writes");
                } catch (IOException error) {
                    throw new RuntimeException(error);
                }
            });
            try {
                controller.connect(new DspConnectionConfig("127.0.0.1", server.getLocalPort(),
                        1_000, 100, 60_000, 60_000), ignored -> {});
                assertThrows(UnsupportedDspOperationException.class, () -> controller.sendRaw(expected));
                assertThrows(UnsupportedDspOperationException.class, () -> controller.setPhase(channel, true));
                assertThrows(UnsupportedDspOperationException.class,
                        () -> controller.setCrossoverHighPassFrequency(DspChannel.OUT_8, 2_000.0));
                if (scenario == Case.ACCEPT) {
                    var filters = controller.readDsp408Crossover(channel);
                    assertEquals(170, filters.highPass().frequency());
                    assertEquals(200, filters.lowPass().frequency());
                    var links = controller.readDsp408ChannelLinks();
                    assertEquals(outputs + 2, links.size());
                    assertEquals(java.util.List.of(channel), links.getLast().members());
                }
                if (input) {
                    assertArrayEquals(expected, controller.writeCrossover(channel, false, null, null, true));
                    var filter = controller.state().crossover(channel).lowPass();
                    assertTrue(filter.bypass());
                    assertNull(filter.slope(), "A bypass readback carries no active slope");
                } else if (scenario == Case.ACCEPT || scenario == Case.OTHER_LINK) {
                    assertArrayEquals(expected, controller.writeCrossover(channel, true, 4000.0, CrossoverSlope.LR_12, false));
                    assertEquals(4000.0, controller.state().crossover(channel).highPass().frequencyHz(), 0.0001);
                    assertEquals(2000.0, controller.state().crossover(channel).lowPass().frequencyHz(), 0.0001);
                } else if (scenario == Case.LINKED) {
                    assertThrows(UnsupportedDspOperationException.class,
                            () -> controller.writeCrossover(channel, true, 4000.0, CrossoverSlope.LR_12, false));
                } else if (scenario == Case.STALE) {
                    assertThrows(IllegalStateException.class,
                            () -> controller.writeCrossover(channel, true, 4000.0, CrossoverSlope.LR_12, false));
                } else {
                    assertThrows(IOException.class,
                            () -> controller.writeCrossover(channel, true, 4000.0, CrossoverSlope.LR_12, false));
                    assertFalse(controller.isConnected());
                }
            } finally {
                controller.close();
            }
            peer.get(4, TimeUnit.SECONDS);
        }
    }

    private static void readBlock(PushbackInputStream requests, OutputStream replies, ByteBuffer settings,
                                  int block, boolean malformed) throws IOException {
        assertArrayEquals(new byte[] {0, 1, 2, 0x27, (byte) block}, DspFrameCodec.readFrame(requests).payload());
        int dataLength = malformed ? 49 : 50;
        byte[] response = new byte[5 + dataLength];
        response[0] = 1;
        response[2] = (byte) (dataLength + 2);
        response[3] = 0x24;
        response[4] = (byte) block;
        System.arraycopy(settings.array(), 50 * block, response, 5, dataLength);
        send(replies, response);
    }

    private static void send(OutputStream output, byte[] payload) throws IOException {
        output.write(DspFrameCodec.encode(payload));
        output.flush();
    }
}
