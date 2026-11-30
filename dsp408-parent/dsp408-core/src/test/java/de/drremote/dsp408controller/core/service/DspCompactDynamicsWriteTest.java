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
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import de.drremote.dsp408controller.core.library.CompactDynamics;
import de.drremote.dsp408controller.core.net.DspConnectionConfig;
import de.drremote.dsp408controller.core.net.DspFrameCodec;
import de.drremote.dsp408controller.core.protocol.DspChannel;
import de.drremote.dsp408controller.core.protocol.DspProtocol;

class DspCompactDynamicsWriteTest {
    @Test
    void compactTypedKneeRetainsLimiterTruncationAndRequiresWholeCompressorSteps() {
        var knee = CompactDynamics.Field.KNEE;
        assertEquals(1, CompactDynamics.Control.LIMITER.raw(knee, 1.9));
        assertThrows(IllegalArgumentException.class, () -> CompactDynamics.Control.COMPRESSOR.raw(knee, 1.9));
    }

    enum Control { GATE, COMPRESSOR, LIMITER }
    enum Case { ACCEPT, GATE_PARTIAL, LIMITER_KNEE, BAD_FIELDS, LINKED, STALE, BAD_ACK, SHORT_READBACK,
                CHANGED_PAIR, CHANGED_LINK, INVALID_CONTROL, METER_REFRESH }

    @ParameterizedTest
    @CsvSource({"DSP204 V0104, GATE, ACCEPT", "DSP204 V0104P, GATE, ACCEPT",
            "DSP206 V0104, GATE, ACCEPT", "DSP206 V0104P, GATE, ACCEPT",
            "DSP204 V0104, COMPRESSOR, ACCEPT", "DSP204 V0104P, COMPRESSOR, ACCEPT",
            "DSP206 V0104, COMPRESSOR, ACCEPT", "DSP206 V0104P, COMPRESSOR, ACCEPT",
            "DSP204 V0104, LIMITER, ACCEPT", "DSP204 V0104P, LIMITER, ACCEPT",
            "DSP206 V0104, LIMITER, ACCEPT", "DSP206 V0104P, LIMITER, ACCEPT",
            "DSP204 V0104P, GATE, LINKED", "DSP206 V0104, LIMITER, LINKED",
            "DSP204 V0104P, COMPRESSOR, BAD_FIELDS", "DSP206 V0104P, GATE, BAD_ACK",
            "DSP204 V0104, COMPRESSOR, CHANGED_PAIR", "DSP206 V0104, LIMITER, CHANGED_LINK",
            "DSP206 V0104, GATE, INVALID_CONTROL", "DSP204 V0104, GATE, GATE_PARTIAL",
            "DSP206 V0104P, LIMITER, LIMITER_KNEE", "DSP204 V0104P, COMPRESSOR, STALE",
            "DSP206 V0104P, LIMITER, SHORT_READBACK",
            "DSP204 V0104, COMPRESSOR, METER_REFRESH", "DSP204 V0104P, COMPRESSOR, METER_REFRESH",
            "DSP206 V0104, COMPRESSOR, METER_REFRESH", "DSP206 V0104P, COMPRESSOR, METER_REFRESH"})
    void verifiesNativeDynamicsWrite(String firmware, Control control, Case scenario) throws Exception {
        int outputs = firmware.startsWith("DSP204") ? 4 : 6;
        boolean gate = control == Control.GATE;
        var channel = gate ? DspChannel.IN_A : DspChannel.values()[outputs + 3];
        int selector = gate ? 0 : outputs + 1;
        int firstOutput = 370 + 100 * (outputs - 1);
        int settingsAddress = switch (control) {
            case GATE -> 24;
            case COMPRESSOR -> firstOutput;
            case LIMITER -> firstOutput + 10;
        };
        int knee = scenario == Case.LIMITER_KNEE ? 11 : 3;
        byte[] expected = switch (control) {
            case GATE -> new byte[]{0, 1, 10, 0x3E, 0, (byte) (scenario == Case.GATE_PARTIAL ? 0 : 17), 0,
                    (byte) (scenario == Case.GATE_PARTIAL ? 99 : 199), 0, 99, 0, 90, 0};
            case COMPRESSOR -> new byte[]{0, 1, 12, 0x30, (byte) selector, 7, 0, 17, 0, (byte) 199, 0, 4, 0, 90, 0};
            case LIMITER -> new byte[]{0, 1, 10, 0x3F, (byte) selector, 17, 0, (byte) 199, 0, (byte) knee, 0, (byte) 220, 0};
        };
        var controller = new DspController();
        try (ServerSocket server = new ServerSocket(0)) {
            var peer = CompletableFuture.runAsync(() -> {
                try (Socket socket = server.accept()) {
                    socket.setSoTimeout(3000);
                    var requests = new PushbackInputStream(socket.getInputStream(), 1);
                    var replies = socket.getOutputStream();
                    handshake(requests, replies, firmware);
                    var settings = ByteBuffer.allocate(928).order(ByteOrder.LITTLE_ENDIAN);
                    settings.putShort(26, (short) 99).putShort(28, (short) 99).putShort(30, (short) 101);
                    settings.putShort(154, (short) 1).putShort(294, (short) 2);
                    for (int i = 0; i < outputs; i++) {
                        int address = 370 + 100 * i;
                        settings.putShort(address, (short) 2).putShort(address + 4, (short) 99)
                                .putShort(address + 8, (short) 178).putShort(address + 12, (short) 99)
                                .putShort(address + 14, (short) 3).putShort(address + 16, (short) 194)
                                .putShort(address + 24, (short) (1 << i));
                    }
                    if (scenario == Case.METER_REFRESH) {
                        settings.putShort(firstOutput, (short) 256).putShort(firstOutput + 16, (short) 221);
                    }
                    for (int i = 0; i < outputs; i++) block(requests, replies, settings, 7 + 2 * i, 1);
                    block(requests, replies, settings, 2, 1);
                    block(requests, replies, settings, 5, 1);
                    for (int i = 0; i < outputs; i++) block(requests, replies, settings, 6 + 2 * i, 1);
                    block(requests, replies, settings, 3, 1);
                    if (scenario == Case.INVALID_CONTROL) {
                        assertEquals(-1, requests.read(), "Invalid controls must send no requests");
                        return;
                    }

                    if (scenario == Case.BAD_FIELDS) settings.putShort(firstOutput + 14, (short) 13);
                    if (scenario == Case.LINKED) {
                        if (gate) settings.putShort(154, (short) 3).putShort(294, (short) 0);
                        else settings.putShort(394, (short) (1 | (1 << (outputs - 1))))
                                .putShort(firstOutput + 24, (short) 0);
                    }
                    var blocks = new TreeSet<Integer>();
                    if (gate) {
                        blocks.add(0);
                        blocks.add(3);
                        blocks.add(5);
                    } else {
                        for (int i = 0; i < outputs; i++) blocks.add(7 + 2 * i);
                    }
                    if (scenario == Case.STALE || gate && scenario == Case.ACCEPT) {
                        for (int index : blocks) block(requests, replies, settings, index, 1);
                        if (scenario == Case.STALE) settings.putShort(firstOutput + 8, (short) 179);
                    }
                    for (int index : blocks) block(requests, replies, settings, index, 1);
                    if (scenario == Case.LINKED || scenario == Case.BAD_FIELDS || scenario == Case.STALE
                            || scenario == Case.METER_REFRESH) {
                        assertEquals(-1, requests.read(), "Expected read-only traffic");
                        return;
                    }

                    assertArrayEquals(expected, DspFrameCodec.readFrame(requests).payload());
                    if (scenario == Case.BAD_ACK) {
                        send(replies, new byte[]{2, 0, 1, 1});
                        assertEquals(-1, requests.read(), "Unmatched ACK must close without post-read");
                        return;
                    }
                    for (int i = 5; i < expected.length; i++) settings.put(settingsAddress + i - 5, expected[i]);
                    if (scenario == Case.CHANGED_PAIR) settings.putShort(firstOutput + 14, (short) 4);
                    if (scenario == Case.CHANGED_LINK) settings.putShort(394, (short) 3);
                    send(replies, new byte[]{1, 0, 1, 1});
                    for (int index : blocks) {
                        boolean truncated = scenario == Case.SHORT_READBACK && index == settingsAddress / 50;
                        block(requests, replies, settings, index, 1, truncated ? 49 : 50);
                        if (truncated) break;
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
                if (gate && scenario == Case.ACCEPT) {
                    assertThrows(UnsupportedDspOperationException.class,
                            () -> controller.sendRaw(DspProtocol.readParameterBlock(0)));
                    controller.refreshCompactDynamics(channel);
                    assertEquals(-39.5, controller.state().inputGate(channel).thresholdDb());
                }
                if (scenario == Case.METER_REFRESH) {
                    assertEquals(256, controller.outputCompressorRatioWord(channel));
                    assertEquals(221, controller.outputLimiterThresholdWord(channel));
                    controller.refreshCompactDynamics(channel);
                    assertEquals(256, controller.outputCompressorRatioWord(channel));
                    assertEquals(221, controller.outputLimiterThresholdWord(channel));
                    assertNull(controller.state().compressor(channel).ratioIndex());
                    assertNull(controller.state().limiter(channel).thresholdDb());
                    assertFalse(controller.state().compactDynamics(channel).writable());
                } else if (scenario == Case.ACCEPT || scenario == Case.GATE_PARTIAL || scenario == Case.LIMITER_KNEE) {
                    edit(controller, channel, control, scenario);
                    switch (control) {
                        case GATE -> {
                            var state = controller.state().inputGate(channel);
                            assertEquals(-45.0, state.thresholdDb());
                            assertTrue(state.thresholdConfirmedFromDevice());
                        }
                        case COMPRESSOR -> {
                            var state = controller.state().compressor(channel);
                            assertEquals(7, state.ratioIndex());
                            assertTrue(state.ratioConfirmedFromDevice());
                            assertEquals(7, controller.outputCompressorRatioWord(channel));
                            assertEquals(194, controller.outputLimiterThresholdWord(channel));
                        }
                        case LIMITER -> {
                            var state = controller.state().limiter(channel);
                            assertEquals((double) knee, state.kneeDb());
                            assertTrue(state.kneeConfirmedFromDevice());
                            assertEquals(220, controller.outputLimiterThresholdWord(channel));
                            assertEquals(2, controller.outputCompressorRatioWord(channel));
                        }
                    }
                } else if (scenario == Case.INVALID_CONTROL) {
                    assertThrows(IllegalArgumentException.class,
                            () -> controller.setInputGate(channel, 0.1, 100, 18, 200));
                    assertThrows(IllegalArgumentException.class,
                            () -> controller.setInputGate(DspChannel.IN_C, -45, 100, 18, 200));
                    assertThrows(IllegalArgumentException.class,
                            () -> controller.setLimiter(DspChannel.OUT_8, 20, 18, 200));
                    assertThrows(IllegalArgumentException.class,
                            () -> controller.setLimiter(DspChannel.OUT_1, 20, 18, 3001));
                    assertThrows(IllegalArgumentException.class,
                            () -> controller.setLimiter(DspChannel.OUT_1, 20.0, 18.0, 200.0, 12.5));
                    assertThrows(UnsupportedDspOperationException.class,
                            () -> controller.setCompressor(DspChannel.IN_A, -45, "1:3.0", 18, 200, 4));
                } else if (scenario == Case.LINKED) {
                    assertThrows(UnsupportedDspOperationException.class, () -> edit(controller, channel, control, scenario));
                    assertTrue(controller.isConnected());
                } else if (scenario == Case.BAD_FIELDS || scenario == Case.STALE) {
                    if (scenario == Case.STALE) controller.refreshCompactDynamics(channel);
                    assertThrows(IllegalStateException.class, () -> edit(controller, channel, control, scenario));
                    assertTrue(controller.isConnected());
                } else {
                    assertThrows(IOException.class, () -> edit(controller, channel, control, scenario));
                    assertFalse(controller.isConnected());
                    if (!gate) assertNull(controller.outputCompressorRatioWord(channel));
                }
            } finally {
                controller.close();
            }
            peer.get(4, TimeUnit.SECONDS);
        }
    }

    private static void edit(DspController controller, DspChannel channel, Control control, Case scenario)
            throws IOException {
        if (scenario == Case.GATE_PARTIAL) {
            controller.setInputGateThreshold(channel, -45);
            return;
        }
        if (scenario == Case.LIMITER_KNEE) {
            controller.setLimiter(channel, 20.0, 18.0, 200.0, 11.0);
            return;
        }
        switch (control) {
            case GATE -> controller.setInputGate(channel, -45, 100, 18, 200);
            case COMPRESSOR -> controller.setCompressor(channel, -45, "1:3.0", 18, 200, 4);
            case LIMITER -> controller.setLimiter(channel, 20, 18, 200);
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
