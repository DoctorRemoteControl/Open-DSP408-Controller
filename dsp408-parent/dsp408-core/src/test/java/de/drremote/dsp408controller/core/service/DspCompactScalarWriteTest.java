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
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import de.drremote.dsp408controller.core.net.DspConnectionConfig;
import de.drremote.dsp408controller.core.net.DspFrameCodec;
import de.drremote.dsp408controller.core.protocol.DspChannel;

class DspCompactScalarWriteTest {
    enum Case { ACCEPT, LINKED, FOREIGN_BLOCK, BAD_ACK, MUTE_NEIGHBOR_CHANGED, LINK_CHANGED, OUT_OF_RANGE }

    @ParameterizedTest
    @CsvSource({"DSP204 V0104, GAIN, ACCEPT", "DSP206 V0104, GAIN, ACCEPT",
            "DSP204 V0104, DELAY, ACCEPT", "DSP206 V0104, DELAY, ACCEPT",
            "DSP204 V0104, MUTE, ACCEPT", "DSP206 V0104, MUTE, ACCEPT",
            "DSP204 V0104, DELAY, LINKED", "DSP206 V0104, GAIN, FOREIGN_BLOCK",
            "DSP204 V0104, GAIN, BAD_ACK", "DSP206 V0104, MUTE, MUTE_NEIGHBOR_CHANGED",
            "DSP206 V0104, DELAY, LINK_CHANGED", "DSP204 V0104, DELAY, OUT_OF_RANGE",
            "DSP204 V0104P, GAIN, ACCEPT", "DSP206 V0104P, GAIN, ACCEPT",
            "DSP204 V0104P, DELAY, ACCEPT", "DSP206 V0104P, DELAY, ACCEPT",
            "DSP204 V0104P, MUTE, ACCEPT", "DSP206 V0104P, MUTE, ACCEPT"})
    void checksNativeScalarWrite(String firmware, DspParameter parameter, Case scenario) throws Exception {
        int outputs = firmware.startsWith("DSP204") ? 4 : 6;
        boolean input = parameter == DspParameter.DELAY;
        DspChannel channel = input ? DspChannel.IN_A : DspChannel.values()[outputs + 3];
        int selector = input ? 0 : outputs + 1;
        int position = switch (parameter) {
            case GAIN -> 388 + 100 * (outputs - 1);
            case DELAY -> 152;
            case MUTE -> 698 + 100 * (outputs - 4);
            case PHASE -> throw new AssertionError();
        };
        byte[] expected = switch (parameter) {
            case GAIN -> new byte[]{0, 1, 4, 0x34, (byte) selector, (byte) 250, 0};
            case MUTE -> new byte[]{0, 1, 3, 0x35, (byte) selector, 1};
            case DELAY -> new byte[]{0, 1, 4, 0x38, (byte) selector, 96, 0};
            case PHASE -> throw new AssertionError();
        };
        var controller = new DspController();
        try (ServerSocket server = new ServerSocket(0)) {
            var peer = CompletableFuture.runAsync(() -> {
                try (Socket socket = server.accept()) {
                    socket.setSoTimeout(3_000);
                    var requests = new PushbackInputStream(socket.getInputStream(), 1);
                    var replies = socket.getOutputStream();
                    handshake(requests, replies, firmware);
                    var settings = ByteBuffer.allocate(928).order(ByteOrder.LITTLE_ENDIAN);
                    for (int i = 0; i < outputs + 2; i++) {
                        boolean source = i < 2;
                        int gain = source ? 148 + 140 * i : 388 + 100 * (i - 2);
                        settings.putShort(gain, (short) 280);
                        settings.putShort(gain + 4, (short) 48);
                        settings.putShort(gain + 6, (short) (1 << (source ? i : i - 2)));
                    }
                    settings.putShort(698 + 100 * (outputs - 4), (short) 0x8101);
                    for (int i = 0; i < outputs; i++) block(requests, replies, settings, 7 + 2 * i, 1);
                    block(requests, replies, settings, 2, 1);
                    block(requests, replies, settings, 5, 1);
                    for (int i = 0; i < outputs; i++) block(requests, replies, settings, 6 + 2 * i, 1);
                    block(requests, replies, settings, 3, 1);
                    if (scenario == Case.OUT_OF_RANGE) {
                        assertEquals(-1, requests.read(), "No traffic on unsupported control");
                        return;
                    }

                    var bankBlocks = new TreeSet<Integer>();
                    bankBlocks.add(position / 50);
                    if (input) {
                        bankBlocks.add(3);
                        bankBlocks.add(5);
                    } else {
                        for (int index = 0; index < outputs; index++) bankBlocks.add(7 + 2 * index);
                    }
                    if (scenario == Case.LINKED) {
                        settings.putShort(154, (short) 3).putShort(294, (short) 0);
                    }
                    for (int index : bankBlocks) {
                        boolean foreign = scenario == Case.FOREIGN_BLOCK && index == position / 50;
                        block(requests, replies, settings, index, foreign ? 2 : 1);
                        if (foreign) break;
                    }
                    if (scenario == Case.LINKED || scenario == Case.FOREIGN_BLOCK) {
                        assertEquals(-1, requests.read(), "No write after failed preflight");
                        return;
                    }

                    assertArrayEquals(expected, DspFrameCodec.readFrame(requests).payload());
                    if (scenario == Case.BAD_ACK) {
                        send(replies, new byte[]{2, 0, 1, 1});
                        assertEquals(-1, requests.read(), "Wrong-address ACK closes without readback");
                        return;
                    }
                    int raw = parameter == DspParameter.GAIN ? 250 : parameter == DspParameter.DELAY ? 96
                            : 0x8101 | (1 << (outputs - 1));
                    if (scenario == Case.MUTE_NEIGHBOR_CHANGED) raw ^= 0x8000;
                    settings.putShort(position, (short) raw);
                    if (scenario == Case.LINK_CHANGED) settings.putShort(154, (short) 3).putShort(294, (short) 0);
                    send(replies, new byte[]{1, 0, 1, 1});
                    for (int index : bankBlocks) block(requests, replies, settings, index, 1);
                    assertEquals(-1, requests.read(), "Unexpected retry or unrelated write");
                } catch (IOException error) {
                    throw new RuntimeException(error);
                }
            });
            try {
                controller.connect(new DspConnectionConfig("127.0.0.1", server.getLocalPort(),
                        1000, 100, 60000, 60000), ignored -> {});
                assertThrows(UnsupportedDspOperationException.class, () -> controller.sendRaw(expected));
                assertThrows(UnsupportedDspOperationException.class, () -> controller.setPhase(channel, true));
                assertThrows(UnsupportedDspOperationException.class, () -> controller.setGain(DspChannel.OUT_8, -3));
                if (scenario == Case.ACCEPT) {
                    invoke(controller, channel, parameter);
                    var state = controller.state().channel(channel);
                    switch (parameter) {
                        case GAIN -> { assertEquals(-3.0, state.gainDb(), 1e-8); assertTrue(state.gainConfirmedFromDevice()); }
                        case MUTE -> { assertTrue(state.muted()); assertTrue(state.muteConfirmedFromDevice()); }
                        case DELAY -> { assertEquals(1.0, state.delayMs(), 1e-8); assertTrue(state.delayConfirmedFromDevice()); }
                        case PHASE -> throw new AssertionError();
                    }
                } else if (scenario == Case.OUT_OF_RANGE) {
                    assertThrows(IllegalArgumentException.class, () -> controller.setDelay(channel, 681));
                } else if (scenario == Case.LINKED) {
                    assertThrows(UnsupportedDspOperationException.class, () -> invoke(controller, channel, parameter));
                } else {
                    assertThrows(IOException.class, () -> invoke(controller, channel, parameter));
                    if (scenario != Case.FOREIGN_BLOCK) assertFalse(controller.isConnected());
                }
            } finally {
                controller.close();
            }
            peer.get(4, TimeUnit.SECONDS);
        }
    }

    private static void invoke(DspController controller, DspChannel channel, DspParameter parameter) throws IOException {
        switch (parameter) {
            case GAIN -> controller.setGain(channel, -3.0);
            case MUTE -> controller.setMute(channel, true);
            case DELAY -> controller.setDelay(channel, 1.01);
            case PHASE -> throw new AssertionError();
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

    private static void block(PushbackInputStream requests, OutputStream replies, ByteBuffer settings,
                              int index, int unit) throws IOException {
        assertArrayEquals(new byte[]{0, 1, 2, 0x27, (byte) index}, DspFrameCodec.readFrame(requests).payload());
        byte[] response = new byte[55];
        response[0] = (byte) unit;
        response[2] = 52;
        response[3] = 0x24;
        response[4] = (byte) index;
        System.arraycopy(settings.array(), 50 * index, response, 5, 50);
        send(replies, response);
    }

    private static void send(OutputStream output, byte[] payload) throws IOException {
        output.write(DspFrameCodec.encode(payload));
        output.flush();
    }
}
