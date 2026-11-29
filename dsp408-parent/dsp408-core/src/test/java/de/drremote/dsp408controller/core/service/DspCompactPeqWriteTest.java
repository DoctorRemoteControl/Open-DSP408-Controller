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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import de.drremote.dsp408controller.core.net.DspConnectionConfig;
import de.drremote.dsp408controller.core.net.DspFrameCodec;
import de.drremote.dsp408controller.core.protocol.DspChannel;
import de.drremote.dsp408controller.core.protocol.PeqFilterType;

class DspCompactPeqWriteTest {
    enum Case { ACCEPT, LINKED, BAD_TAIL, CHANGED_NEIGHBOR, CHANGED_GLOBAL, CHANGED_LINK, BAD_ACK, INVALID }

    @ParameterizedTest
    @CsvSource({"DSP204 V0104, ACCEPT", "DSP206 V0104, ACCEPT", "DSP204 V0104P, ACCEPT",
            "DSP206 V0104P, ACCEPT", "DSP204 V0104, LINKED", "DSP204 V0104, BAD_TAIL",
            "DSP204 V0104, CHANGED_NEIGHBOR", "DSP206 V0104P, CHANGED_GLOBAL",
            "DSP206 V0104P, CHANGED_LINK", "DSP206 V0104, BAD_ACK", "DSP206 V0104, INVALID"})
    void verifiesNativeIndividualPeqWrite(String firmware, Case scenario) throws Exception {
        int outputs = firmware.startsWith("DSP204") ? 4 : 6;
        int finalBlock = outputs == 4 ? 14 : 18;
        int tailLength = outputs == 4 ? 24 : 28;
        int globalWord = outputs == 4 ? 718 : 922;
        int maskAddress = finalBlock * 50 + 2;
        double gainDb = firmware.endsWith("P") ? -3.19 : 3.19;
        byte[] expected = {0, 1, 10, 0x33, 1, 2, (byte) (gainDb < 0 ? 89 : 151), 0, (byte) 170, 0, 10, 2, 1};
        var controller = new DspController();
        try (ServerSocket server = new ServerSocket(0)) {
            var peer = CompletableFuture.runAsync(() -> {
                try (Socket socket = server.accept()) {
                    socket.setSoTimeout(3000);
                    var requests = new PushbackInputStream(socket.getInputStream(), 1);
                    var replies = socket.getOutputStream();
                    handshake(requests, replies, firmware);
                    var settings = ByteBuffer.allocate(finalBlock * 50 + tailLength).order(ByteOrder.LITTLE_ENDIAN);
                    settings.putShort(154, (short) 1).putShort(294, (short) 2);
                    settings.putShort(maskAddress, (short) 0x8001).putShort(globalWord, (short) 0x4002);
                    for (int i = 0; i < outputs; i++) block(requests, replies, settings, 7 + 2 * i, 50);
                    block(requests, replies, settings, 2, 50);
                    block(requests, replies, settings, 5, 50);
                    for (int i = 0; i < outputs; i++) block(requests, replies, settings, 6 + 2 * i, 50);
                    block(requests, replies, settings, 3, 50);
                    if (scenario == Case.INVALID) {
                        assertEquals(-1, requests.read(), "Invalid controls must send no requests");
                        return;
                    }

                    if (scenario == Case.LINKED) settings.putShort(154, (short) 3).putShort(294, (short) 0);
                    for (int index : List.of(3, 4, 5)) block(requests, replies, settings, index, 50);
                    block(requests, replies, settings, finalBlock, scenario == Case.BAD_TAIL ? tailLength - 1 : tailLength);
                    if (scenario == Case.LINKED || scenario == Case.BAD_TAIL) {
                        assertEquals(-1, requests.read(), "Rejected preflight must send no write");
                        return;
                    }

                    assertArrayEquals(expected, DspFrameCodec.readFrame(requests).payload());
                    send(replies, scenario == Case.BAD_ACK ? new byte[]{2, 0, 1, 1} : new byte[]{1, 0, 1, 1});
                    if (scenario == Case.BAD_ACK) {
                        assertEquals(-1, requests.read());
                        return;
                    }
                    for (int i = 0; i < 6; i++) settings.put(246 + i, expected[6 + i]);
                    settings.putShort(maskAddress, (short) 0x8005);
                    if (scenario == Case.CHANGED_NEIGHBOR) settings.putShort(252, (short) 1);
                    if (scenario == Case.CHANGED_GLOBAL) settings.putShort(globalWord + 2, (short) 1);
                    if (scenario == Case.CHANGED_LINK) settings.putShort(154, (short) 3);
                    for (int index : List.of(3, 4, 5)) block(requests, replies, settings, index, 50);
                    block(requests, replies, settings, finalBlock, tailLength);
                    if (scenario == Case.ACCEPT) {
                        for (int index : List.of(3, 4, 5)) block(requests, replies, settings, index, 50);
                        block(requests, replies, settings, finalBlock, tailLength);
                        for (int index : List.of(3, 4, 5)) block(requests, replies, settings, index, 50);
                        block(requests, replies, settings, finalBlock, tailLength);
                        byte[] replay = expected.clone();
                        replay[12] = 0;
                        assertArrayEquals(replay, DspFrameCodec.readFrame(requests).payload());
                        settings.putShort(maskAddress, (short) 0x8001);
                        send(replies, new byte[]{1, 0, 1, 1});
                        for (int index : List.of(3, 4, 5)) block(requests, replies, settings, index, 50);
                        block(requests, replies, settings, finalBlock, tailLength);
                    }
                    assertEquals(-1, requests.read(), "Unexpected retry or unrelated write");
                } catch (IOException error) {
                    throw new RuntimeException(error);
                }
            });
            try {
                controller.connect(new DspConnectionConfig("127.0.0.1", server.getLocalPort(),
                        1000, 100, 60000, 60000), ignored -> {});
                assertThrows(UnsupportedDspOperationException.class, () -> controller.sendRaw(expected));
                assertThrows(UnsupportedDspOperationException.class, () -> controller.setAllPeqBypass(true));
                if (scenario == Case.ACCEPT) {
                    edit(controller, gainDb);
                    var band = controller.state().inputPeq(DspChannel.IN_B).band(3);
                    assertEquals(1000.0, band.frequencyHz());
                    assertEquals(gainDb < 0 ? -3.1 : 3.1, band.gainDb());
                    assertEquals(PeqFilterType.HIGH_SHELF, band.filterType());
                    assertTrue(band.bypass());
                    assertTrue(band.bypassConfirmedFromDevice());
                    assertTrue(controller.state().inputPeq(DspChannel.IN_B).band(1).bypass());
                    controller.refreshCompactPeq(DspChannel.IN_B);
                    var raw = controller.state().compactPeq(DspChannel.IN_B);
                    assertEquals(0x8005, raw.bypassMask());
                    assertTrue(raw.globalBypass(DspChannel.IN_B));
                    assertFalse(raw.bands().get(1).bypass());
                    controller.setInputPeq(DspChannel.IN_B, 3, band.filterType(), band.frequencyHz(), band.q(),
                            band.gainDb(), false);
                    assertEquals(0x8001, controller.state().compactPeq(DspChannel.IN_B).bypassMask());
                } else if (scenario == Case.INVALID) {
                    assertThrows(IllegalArgumentException.class,
                            () -> controller.setInputPeq(DspChannel.IN_B, 9, PeqFilterType.PEAK, 1000, 1, 0, false));
                    assertThrows(IllegalArgumentException.class,
                            () -> controller.setInputPeq(DspChannel.IN_B, 1, PeqFilterType.PEAK, 1000, 1, 12.01, false));
                    assertThrows(IllegalArgumentException.class,
                            () -> controller.setInputPeq(DspChannel.IN_B, 1, PeqFilterType.PEAK, Double.NaN, 1, 0, false));
                    assertThrows(UnsupportedDspOperationException.class,
                            () -> controller.setInputPeq(DspChannel.IN_C, 1, PeqFilterType.PEAK, 1000, 1, 0, false));
                    assertThrows(IllegalArgumentException.class, () -> controller.setOutputPeqQRaw(DspChannel.OUT_1, 1, 101));
                    assertThrows(IllegalArgumentException.class,
                            () -> controller.setOutputPeqGainCode(DspChannel.OUT_1, 1, -1));
                } else if (scenario == Case.LINKED) {
                    assertThrows(UnsupportedDspOperationException.class, () -> edit(controller, gainDb));
                } else {
                    assertThrows(IOException.class, () -> edit(controller, gainDb));
                    if (scenario != Case.BAD_TAIL) assertFalse(controller.isConnected());
                }
            } finally {
                controller.close();
            }
            peer.get(4, TimeUnit.SECONDS);
        }
    }

    private static void edit(DspController controller, double gainDb) throws IOException {
        controller.setInputPeq(DspChannel.IN_B, 3, PeqFilterType.HIGH_SHELF, 1000, 0.71, gainDb, true);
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
                              int index, int length) throws IOException {
        assertArrayEquals(new byte[]{0, 1, 2, 0x27, (byte) index}, DspFrameCodec.readFrame(requests).payload());
        byte[] response = new byte[length + 5];
        response[0] = 1;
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
