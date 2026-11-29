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
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import de.drremote.dsp408controller.core.net.DspConnectionConfig;
import de.drremote.dsp408controller.core.net.DspFrameCodec;
import de.drremote.dsp408controller.core.protocol.DspChannel;

class DspCompactMatrixWriteTest {
    enum Case { ACCEPT, BAD_ROUTE, BAD_GAIN, BAD_ACK, SHORT_READBACK, CHANGED_NEIGHBOR, CHANGED_LINK, INVALID_CONTROL }

    @ParameterizedTest
    @CsvSource({"DSP204 V0104, true, ACCEPT", "DSP204 V0104P, true, ACCEPT",
            "DSP206 V0104, true, ACCEPT", "DSP206 V0104P, true, ACCEPT",
            "DSP204 V0104, false, ACCEPT", "DSP204 V0104P, false, ACCEPT",
            "DSP206 V0104, false, ACCEPT", "DSP206 V0104P, false, ACCEPT",
            "DSP204 V0104, true, BAD_ROUTE", "DSP206 V0104, false, BAD_GAIN",
            "DSP204 V0104P, true, BAD_ACK", "DSP206 V0104P, false, CHANGED_NEIGHBOR",
            "DSP204 V0104, false, CHANGED_LINK", "DSP206 V0104, true, INVALID_CONTROL",
            "DSP206 V0104P, true, SHORT_READBACK"})
    void verifiesNativeMatrixWritesWithoutChangingLinkedPeers(String firmware, boolean route, Case scenario)
            throws Exception {
        int outputs = firmware.startsWith("DSP204") ? 4 : 6;
        int selected = outputs - 1;
        var output = DspChannel.values()[DspChannel.OUT_1.index() + selected];
        int row = 304 + 100 * selected;
        int mask = firmware.endsWith("P") ? 3 : 0;
        List<DspChannel> inputs = mask == 0 ? List.of() : List.of(DspChannel.IN_B, DspChannel.IN_A);
        byte[] expected = route
                ? new byte[]{0, 1, 3, 0x3a, (byte) (selected + 2), (byte) mask}
                : new byte[]{0, 1, 5, 0x41, (byte) (selected + 2), 1, 79, 0};
        var controller = new DspController();
        try (ServerSocket server = new ServerSocket(0)) {
            var peer = CompletableFuture.runAsync(() -> {
                try (Socket socket = server.accept()) {
                    socket.setSoTimeout(3000);
                    var requests = new PushbackInputStream(socket.getInputStream(), 1);
                    var replies = socket.getOutputStream();
                    handshake(requests, replies, firmware);
                    var settings = ByteBuffer.allocate(928).order(ByteOrder.LITTLE_ENDIAN);
                    settings.putShort(154, (short) 3);
                    for (int i = 0; i < outputs; i++) {
                        int address = 304 + 100 * i;
                        settings.putShort(address, (short) 1).putShort(address + 2, (short) 280)
                                .putShort(address + 4, (short) 147);
                        settings.putShort(address + 90, (short) (i == 0 ? 1 | (1 << selected)
                                : i == selected ? 0 : 1 << i));
                    }
                    for (int i = 0; i < outputs; i++) block(requests, replies, settings, 7 + 2 * i, 1);
                    block(requests, replies, settings, 2, 1);
                    block(requests, replies, settings, 5, 1);
                    for (int i = 0; i < outputs; i++) block(requests, replies, settings, 6 + 2 * i, 1);
                    block(requests, replies, settings, 3, 1);
                    if (scenario == Case.INVALID_CONTROL) {
                        assertEquals(-1, requests.read(), "Out-of-scope controls must send no requests");
                        return;
                    }

                    if (scenario == Case.BAD_ROUTE) settings.putShort(row, (short) 0x8001);
                    if (scenario == Case.BAD_GAIN) settings.putShort(row + 2, (short) 281);
                    if (scenario != Case.BAD_ACK && scenario != Case.SHORT_READBACK) {
                        block(requests, replies, settings, row / 50, 1);
                    }
                    var blocks = new TreeSet<Integer>();
                    blocks.add(row / 50);
                    for (int i = 0; i < outputs; i++) blocks.add(7 + 2 * i);
                    for (int index : blocks) block(requests, replies, settings, index, 1);
                    if (scenario == Case.BAD_ROUTE || scenario == Case.BAD_GAIN) {
                        assertEquals(-1, requests.read(), "Invalid baseline must not send a write");
                        return;
                    }

                    assertArrayEquals(expected, DspFrameCodec.readFrame(requests).payload());
                    if (scenario == Case.BAD_ACK) {
                        send(replies, new byte[]{2, 0, 1, 1});
                        assertEquals(-1, requests.read(), "Unmatched ACK must close without post-read");
                        return;
                    }
                    settings.putShort(route ? row : row + 4, (short) (route ? mask : 79));
                    if (scenario == Case.CHANGED_NEIGHBOR) settings.putShort(row + 2, (short) 277);
                    if (scenario == Case.CHANGED_LINK) settings.putShort(394, (short) 1);
                    send(replies, new byte[]{1, 0, 1, 1});
                    for (int index : blocks) {
                        boolean shortBlock = scenario == Case.SHORT_READBACK && index == row / 50;
                        block(requests, replies, settings, index, 1, shortBlock ? 49 : 50);
                        if (shortBlock) break;
                    }
                    assertEquals(-1, requests.read(), "No retries or unrelated writes");
                } catch (IOException error) {
                    throw new RuntimeException(error);
                }
            });
            try {
                controller.connect(new DspConnectionConfig("127.0.0.1", server.getLocalPort(),
                        1000, 100, 60000, 60000), ignored -> {});
                assertThrows(UnsupportedDspOperationException.class, () -> controller.sendRaw(expected));
                if (scenario != Case.BAD_ACK && scenario != Case.SHORT_READBACK && scenario != Case.INVALID_CONTROL) {
                    controller.refreshCompactMatrix(output);
                    var matrix = controller.state().matrixOutput(output);
                    assertEquals(scenario == Case.BAD_ROUTE ? 0x8001 : 1, matrix.compactRow().routeMask());
                    assertEquals(scenario != Case.BAD_GAIN, matrix.crosspointGainConfirmedFromDevice(DspChannel.IN_A));
                }
                if (scenario == Case.ACCEPT) {
                    edit(controller, output, inputs, route);
                    var matrix = controller.state().matrixOutput(output);
                    assertEquals(route ? Set.copyOf(inputs) : Set.of(DspChannel.IN_A), matrix.routedInputsSnapshot());
                    assertEquals(0.0, matrix.crosspointGain(DspChannel.IN_A));
                    assertEquals(route ? -13.3 : -20.5, matrix.crosspointGain(DspChannel.IN_B), 1e-8);
                    assertTrue(matrix.crosspointGainConfirmedFromDevice(DspChannel.IN_B));
                } else if (scenario == Case.INVALID_CONTROL) {
                    assertThrows(IllegalArgumentException.class,
                            () -> controller.setMatrixRoutes(output, List.of(DspChannel.IN_C)));
                    assertThrows(IllegalArgumentException.class,
                            () -> controller.setMatrixRoute(DspChannel.OUT_8, DspChannel.IN_A));
                    assertThrows(IllegalArgumentException.class,
                            () -> controller.setMatrixCrosspointGain(output, DspChannel.IN_A, 0.1));
                    assertThrows(IllegalArgumentException.class,
                            () -> controller.setMatrixCrosspointGain(output, DspChannel.IN_A, Double.NaN));
                } else if (scenario == Case.BAD_ROUTE || scenario == Case.BAD_GAIN) {
                    assertThrows(IllegalStateException.class, () -> edit(controller, output, inputs, route));
                    assertTrue(controller.isConnected());
                } else {
                    assertThrows(IOException.class, () -> edit(controller, output, inputs, route));
                    assertFalse(controller.isConnected());
                    assertEquals(null, controller.state().matrixOutput(output).compactRow());
                }
            } finally {
                controller.close();
            }
            peer.get(4, TimeUnit.SECONDS);
        }
    }

    private static void edit(DspController controller, DspChannel output, List<DspChannel> inputs, boolean route)
            throws IOException {
        if (route) controller.setMatrixRoutes(output, inputs);
        else controller.setMatrixCrosspointGain(output, DspChannel.IN_B, -20.9);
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

    private static void block(PushbackInputStream requests, OutputStream replies, ByteBuffer settings,
                              int index, int unit) throws IOException {
        block(requests, replies, settings, index, unit, 50);
    }

    private static void block(PushbackInputStream requests, OutputStream replies, ByteBuffer settings,
                              int index, int unit, int length) throws IOException {
        assertArrayEquals(new byte[]{0, 1, 2, 0x27, (byte) index}, DspFrameCodec.readFrame(requests).payload());
        byte[] response = new byte[length + 5];
        response[0] = (byte) unit;
        response[2] = (byte) (length + 2);
        response[3] = 0x24;
        response[4] = (byte) index;
        System.arraycopy(settings.array(), 50 * index, response, 5, length);
        send(replies, response);
    }

    private static void send(OutputStream output, byte[] payload) throws IOException {
        output.write(DspFrameCodec.encode(payload));
        output.flush();
    }
}
