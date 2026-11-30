package de.drremote.dsp408controller.core.service;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PushbackInputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import de.drremote.dsp408controller.core.net.DspConnectionConfig;
import de.drremote.dsp408controller.core.net.DspFrameCodec;
import de.drremote.dsp408controller.core.protocol.CrossoverSlope;
import de.drremote.dsp408controller.core.protocol.DspChannel;

class DspControllerLifecycleTest {
    @ParameterizedTest
    @ValueSource(strings = {"DSP204 V0105", "DSP206 V0104Q"})
    void stopsAfterIdentityAndSystemInfoForModelsWithoutAControllerProfile(String identity) throws Exception {
        var controller = new DspController();
        try (ServerSocket server = new ServerSocket(0)) {
            CompletableFuture<Void> peer = CompletableFuture.runAsync(() -> {
                try (Socket socket = server.accept()) {
                    socket.setSoTimeout(2_000);
                    var input = new PushbackInputStream(socket.getInputStream(), 1);
                    var output = socket.getOutputStream();
                    write(output, new byte[]{1, 0, 1, (byte) 0xBE});
                    assertEquals(0x10, DspFrameCodec.readFrame(input).payload()[3]);
                    write(output, new byte[]{1, 0, 1, 0x10});
                    assertEquals(0x13, DspFrameCodec.readFrame(input).payload()[3]);
                    byte[] name = identity.getBytes(StandardCharsets.US_ASCII);
                    byte[] device = new byte[4 + name.length];
                    device[0] = 1;
                    device[2] = (byte) (1 + name.length);
                    device[3] = 0x13;
                    System.arraycopy(name, 0, device, 4, name.length);
                    write(output, device);
                    assertEquals(0x2C, DspFrameCodec.readFrame(input).payload()[3]);
                    // A second unit's identity must not replace the selected model in the state cache.
                    byte[] foreignName = "FIR408 V0113P".getBytes(StandardCharsets.US_ASCII);
                    byte[] foreign = java.util.Arrays.copyOf(device, 4 + foreignName.length);
                    foreign[0] = (byte) 254;
                    foreign[2] = (byte) (1 + foreignName.length);
                    System.arraycopy(foreignName, 0, foreign, 4, foreignName.length);
                    write(output, foreign);
                    write(output, new byte[]{1, 0, 1, 0x2C});
                    assertEquals(-1, input.read(), "No DSP408 startup may run on the compact models");
                } catch (IOException error) {
                    throw new RuntimeException(error);
                }
            });
            var failure = assertThrows(UnsupportedDspOperationException.class,
                    () -> controller.connect(config(server), ignored -> { }));
            assertTrue(failure.getMessage().contains(identity.strip()));
            assertFalse(controller.isConnected());
            peer.get(3, TimeUnit.SECONDS);
        } finally {
            controller.close();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"DSP204 V0104", "DSP204 V0104P", "DSP206 V0104", "DSP206 V0104P", "DSP408 V0104P"})
    void readsMeterDynamicsAndCompactCrossoversAndRejectsWrites(String identity) throws Exception {
        var controller = new DspController();
        boolean fullSize = identity.startsWith("DSP408");
        int outputs = fullSize ? 8 : identity.startsWith("DSP204") ? 4 : 6;
        int firstBlock = fullSize ? 13 : 7;
        try (ServerSocket server = new ServerSocket(0)) {
            CompletableFuture<Void> peer = CompletableFuture.runAsync(() -> {
                try (Socket socket = server.accept()) {
                    socket.setSoTimeout(3_000);
                    var input = new PushbackInputStream(socket.getInputStream(), 1);
                    var output = socket.getOutputStream();
                    write(output, new byte[]{1, 0, 1, (byte) 0xBE});
                    assertEquals(0x10, DspFrameCodec.readFrame(input).payload()[3]);
                    write(output, new byte[]{1, 0, 1, 0x10});
                    assertEquals(0x13, DspFrameCodec.readFrame(input).payload()[3]);
                    byte[] name = identity.getBytes(StandardCharsets.US_ASCII);
                    byte[] version = new byte[4 + name.length];
                    version[0] = 1;
                    version[2] = (byte) (1 + name.length);
                    version[3] = 0x13;
                    System.arraycopy(name, 0, version, 4, name.length);
                    write(output, version);
                    assertEquals(0x2C, DspFrameCodec.readFrame(input).payload()[3]);
                    write(output, new byte[]{1, 0, 1, 0x2C});
                    for (int index = 0; index < outputs; index++) {
                        byte[] request = DspFrameCodec.readFrame(input).payload();
                        assertEquals(0x27, request[3]);
                        assertEquals(firstBlock + index * 2, request[4]);
                        byte[] block = new byte[55];
                        block[0] = 1;
                        block[2] = 52;
                        block[3] = 0x24;
                        block[4] = request[4];
                        int ratioOffset = fullSize ? 9 + 4 * index : 25;
                        block[ratioOffset + 1] = 1; // Ratio 0x0100
                        block[ratioOffset + 16] = (byte) 220;
                        write(output, block);
                    }
                    if (fullSize) {
                        for (int selector : new int[] {0, 2, 3, 5, 6, 8, 9, 11, 14, 16, 18, 20, 22, 24, 26}) {
                            assertArrayEquals(new byte[]{0, 1, 2, 0x27, (byte) selector},
                                    DspFrameCodec.readFrame(input).payload());
                            write(output, java.util.Arrays.copyOf(new byte[]{1, 0, 52, 0x24, (byte) selector}, 55));
                        }
                    } else {
                        for (int index = 0; index < 2 + outputs; index++) {
                            int address = index < 2 ? 142 + 140 * index : 310 + 100 * (index - 2);
                            byte[] request = DspFrameCodec.readFrame(input).payload();
                            assertEquals(0x27, request[3]);
                            assertEquals(address / 50, request[4]);
                            byte[] block = new byte[55];
                            block[0] = 1;
                            block[2] = 52;
                            block[3] = 0x24;
                            block[4] = request[4];
                            int offset = 5 + address % 50;
                            block[offset] = (byte) 170;
                            block[offset + 2] = 44;
                            block[offset + 3] = 1;
                            block[offset + 4] = (byte) (index + 1);
                            write(output, block);
                        }
                        assertArrayEquals(new byte[] {0, 1, 2, 0x27, 3}, DspFrameCodec.readFrame(input).payload());
                        byte[] block = new byte[55];
                        block[0] = 1;
                        block[2] = 52;
                        block[3] = 0x24;
                        block[4] = 3;
                        block[7] = 96;
                        write(output, block);
                    }
                    assertEquals(0x40, DspFrameCodec.readFrame(input).payload()[3]);
                    byte[] meter = new byte[42];
                    meter[0] = 1;
                    meter[2] = 0x27;
                    meter[3] = 0x40;
                    meter[4] = 0x35;
                    meter[5] = 0x3F;
                    meter[6] = 0x3B;
                    meter[16] = (byte) 0xB4;
                    meter[17] = 0x3F;
                    meter[18] = (byte) 0xCF;
                    meter[40] = (byte) 0xFF;
                    meter[41] = (byte) 0xFF;
                    write(output, meter);
                    if (fullSize) {
                        for (int size : new int[]{48, 47}) {
                            assertArrayEquals(new byte[]{0, 1, 2, 0x27, 28}, DspFrameCodec.readFrame(input).payload());
                            byte[] tail = java.util.Arrays.copyOf(new byte[]{1, 0, (byte)(size + 2), 0x24, 28}, size + 5);
                            tail[41] = 3;
                            tail[43] = 17;
                            write(output, tail);
                        }
                    }
                    assertEquals(-1, input.read(), "Settings and raw writes must stop before transmission");
                } catch (IOException error) {
                    throw new RuntimeException(error);
                }
            });
            try {
                controller.connect(config(server), ignored -> { });
                assertTrue(controller.requestRuntimeMeters());
                var meters = controller.state().meterState();
                assertNull(meters.channel(DspChannel.IN_A).clipActive());
                assertTrue(meters.channel(DspChannel.OUT_1).clipActive());
                if (fullSize) {
                    assertEquals(0, meters.channel(DspChannel.IN_C).rawValue());
                    assertEquals(0, meters.channel(DspChannel.OUT_8).rawValue());
                    assertEquals(256, controller.outputCompressorRatioWord(DspChannel.OUT_8));
                    assertEquals(220, controller.outputLimiterThresholdWord(DspChannel.OUT_8));
                } else {
                    assertNull(meters.channel(DspChannel.IN_C).rawValue());
                    assertNull(meters.channel(DspChannel.OUT_8).rawValue());
                }
                byte[] payload = meters.lastRuntimePayload();
                assertTrue(controller.outputDynamicsFlags(DspChannel.OUT_1, payload).compressorActive());
                assertTrue(controller.outputDynamicsFlags(DspChannel.OUT_1, payload).limiterActive());
                if (!fullSize) assertNull(controller.outputDynamicsFlags(DspChannel.OUT_8, payload));
                if (fullSize) {
                    assertTrue(controller.state().crossover(DspChannel.IN_A).hasAnyValues());
                    assertTrue(controller.state().crossover(DspChannel.IN_A).highPass().bypass());
                    var tone = controller.readStoredTestTone();
                    assertEquals(3, tone.sourceRaw());
                    assertEquals(17, tone.sineSelectorRaw());
                    assertFalse(tone.writable());
                    assertThrows(IOException.class, controller::readStoredTestTone);
                    assertThrows(UnsupportedDspOperationException.class, () -> controller.setTestToneSource("off"));
                    assertThrows(UnsupportedDspOperationException.class, () -> controller.setTestToneSineFrequencyRaw(17));
                    assertThrows(UnsupportedDspOperationException.class,
                            () -> controller.setCrossoverHighPass(DspChannel.OUT_2, 1000, CrossoverSlope.fromRaw(6), false));
                    assertThrows(UnsupportedDspOperationException.class,
                            () -> controller.setInputGate(DspChannel.IN_D, -50, 120, 5, 100));
                    assertThrows(UnsupportedDspOperationException.class,
                            () -> controller.setCompressor(DspChannel.OUT_8, -10, "1:2.0", 10, 200, 3));
                    assertThrows(UnsupportedDspOperationException.class,
                            () -> controller.setLimiter(DspChannel.OUT_8, -5, 10, 200));
                } else {
                    assertEquals(outputs + 2, controller.physicalChannels().size());
                    for (int index = 0; index < outputs + 2; index++) {
                        var channel = controller.physicalChannels().get(index);
                        var crossover = controller.state().crossover(channel);
                        assertEquals(1000.0, crossover.highPass().frequencyHz(), 0.0001);
                        assertEquals(CrossoverSlope.fromRaw(index + 1), crossover.highPass().slope());
                        assertTrue(crossover.highPass().frequencyConfirmedFromDevice());
                        assertFalse(crossover.highPass().bypass());
                        assertEquals(20158.736798, crossover.lowPass().frequencyHz(), 0.0001);
                        assertNull(crossover.lowPass().slope());
                        assertTrue(crossover.lowPass().bypass());
                    }
                    assertFalse(controller.state().crossover(DspChannel.IN_C).hasAnyValues());
                    assertFalse(controller.state().crossover(DspChannel.OUT_8).hasAnyValues());
                    assertNull(controller.state().getBlock(2));
                    assertThrows(UnsupportedDspOperationException.class,
                            () -> controller.sendRaw(new byte[] {0, 1, 5, 0x32, 2, (byte) 170, 0, 1}));
                }
                assertEquals(256, controller.outputCompressorRatioWord(DspChannel.OUT_1));
                assertEquals(220, controller.outputLimiterThresholdWord(DspChannel.OUT_1));
                assertNull(controller.state().getBlock(firstBlock), "A meter setting is not a settings snapshot");
                assertThrows(UnsupportedDspOperationException.class, () -> controller.loadPreset(1));
                assertThrows(UnsupportedDspOperationException.class, () -> controller.readParameterBlock(fullSize ? 1 : 0));
                assertThrows(UnsupportedDspOperationException.class,
                        () -> controller.sendRaw(new byte[]{0, 1, 2, 0x40, 0}));
                assertTrue(controller.isConnected());
            } finally {
                controller.close();
            }
            peer.get(3, TimeUnit.SECONDS);
        }
    }
    @Test
    void preferredLibraryChangeDoesNotReplaceMetadataDuringBootstrap() throws Exception {
        try (ServerSocket server = new ServerSocket(0)) {
            CountDownLatch handshakeRead = new CountDownLatch(1);
            CompletableFuture<Void> peer = CompletableFuture.runAsync(() -> {
                try (Socket socket = server.accept()) {
                    write(socket.getOutputStream(), new byte[]{1, 0, 1, (byte) 0xBE});
                    DspFrameCodec.readFrame(new PushbackInputStream(socket.getInputStream(), 1));
                    handshakeRead.countDown();
                    while (socket.getInputStream().read() >= 0) { }
                } catch (Exception error) {
                    throw new RuntimeException(error);
                }
            });
            DspController controller = new DspController();
            CompletableFuture<Void> connecting = CompletableFuture.runAsync(() ->
                    assertThrows(IOException.class, () -> controller.connect(config(server), ignored -> { })));
            try {
                assertTrue(handshakeRead.await(1, TimeUnit.SECONDS));
                controller.setPreferredLibraryType("fir408");
                assertEquals("dsp408_field_library", controller.libraryType());
            } finally {
                controller.close();
            }
            connecting.get(1, TimeUnit.SECONDS);
            peer.get(1, TimeUnit.SECONDS);
            controller.setPreferredLibraryType("fir408");
            assertEquals("dsp408_fir_field_library", controller.libraryType());
        }
    }

    @Test
    void lateCanceledBootstrapFailureCannotCloseItsReplacement() throws Exception {
        try (ServerSocket server = new ServerSocket(0)) {
            CountDownLatch oldBootstrapPaused = new CountDownLatch(1);
            CountDownLatch releaseOldBootstrap = new CountDownLatch(1);
            CountDownLatch checked = new CountDownLatch(1);
            CompletableFuture<Void> peer = CompletableFuture.runAsync(() -> {
                try {
                    try (Socket oldSocket = server.accept()) {
                        while (oldSocket.getInputStream().read() >= 0) { }
                    }
                    try (Socket socket = server.accept()) {
                        PushbackInputStream input = new PushbackInputStream(socket.getInputStream(), 1);
                        OutputStream output = socket.getOutputStream();
                        write(output, new byte[]{1, 0, 1, (byte) 0xBE});
                        for (int expected : new int[]{0x10, 0x13, 0x2C, 0x22, 0x14}) {
                            assertEquals(expected, DspFrameCodec.readFrame(input).payload()[3] & 0xFF);
                            write(output, new byte[]{1, 0, 1, (byte) expected});
                        }
                        for (int preset = 0; preset <= 0x13; preset++) {
                            byte[] request = DspFrameCodec.readFrame(input).payload();
                            assertEquals(0x29, request[3] & 0xFF);
                            assertEquals(preset, request[4] & 0xFF);
                            write(output, java.util.Arrays.copyOf(new byte[]{1, 0, 0x10, 0x29, (byte) preset}, 19));
                        }
                        assertTrue(checked.await(2, TimeUnit.SECONDS));
                    }
                } catch (Exception error) {
                    throw new RuntimeException(error);
                }
            });
            DspController controller = new DspController();
            CompletableFuture<Void> first = CompletableFuture.runAsync(() ->
                    assertThrows(Exception.class, () -> controller.connect(config(server), message -> {
                        if (message.startsWith("No DSP session-ready marker")) {
                            oldBootstrapPaused.countDown();
                            try {
                                assertTrue(releaseOldBootstrap.await(3, TimeUnit.SECONDS));
                            } catch (InterruptedException error) {
                                Thread.currentThread().interrupt();
                            }
                        }
                    })));
            try {
                assertTrue(oldBootstrapPaused.await(1, TimeUnit.SECONDS));
                assertTimeoutPreemptively(Duration.ofMillis(300), controller::close);
                controller.connect(config(server), ignored -> { });
                assertTrue(controller.isConnected());
                releaseOldBootstrap.countDown();
                first.get(1, TimeUnit.SECONDS);
                assertTrue(controller.isConnected(), "Late cleanup belongs to the canceled client only");
            } finally {
                releaseOldBootstrap.countDown();
                checked.countDown();
                controller.close();
            }
            peer.get(1, TimeUnit.SECONDS);
        }
    }

    @Test
    void observedStartupInProgressIsUnavailableAndCloseCancelsIt() throws Exception {
        try (ServerSocket server = new ServerSocket(0)) {
            CountDownLatch startupRead = new CountDownLatch(1);
            CompletableFuture<Void> peer = CompletableFuture.runAsync(() -> {
                try (Socket socket = server.accept()) {
                    PushbackInputStream input = new PushbackInputStream(socket.getInputStream(), 1);
                    OutputStream output = socket.getOutputStream();
                    write(output, new byte[]{1, 0, 1, (byte) 0xBE});
                    for (int expected : new int[]{0x10, 0x13, 0x2C}) {
                        assertEquals(expected, DspFrameCodec.readFrame(input).payload()[3] & 0xFF);
                        write(output, new byte[]{1, 0, 1, (byte) expected});
                    }
                    assertEquals(0x22, DspFrameCodec.readFrame(input).payload()[3] & 0xFF);
                    startupRead.countDown();
                    while (input.read() >= 0) { }
                } catch (Exception error) {
                    throw new RuntimeException(error);
                }
            });
            DspController controller = new DspController();
            CompletableFuture<Void> connecting = CompletableFuture.runAsync(() ->
                    assertThrows(IOException.class, () -> controller.connect(config(server), ignored -> { })));
            try {
                assertTrue(startupRead.await(1, TimeUnit.SECONDS));
                assertFalse(controller.isConnected(), "Controller is usable only after observed startup");
                assertThrows(IllegalStateException.class, controller::requestSystemInfo);
            } finally {
                assertTimeoutPreemptively(Duration.ofMillis(300), controller::close);
            }
            assertTimeoutPreemptively(Duration.ofMillis(300), () -> connecting.get(1, TimeUnit.SECONDS));
            assertFalse(controller.isConnected());
            peer.get(1, TimeUnit.SECONDS);
        }
    }

    @Test
    void interruptedWorkerCannotStartAConnectionAfterCancellation() throws Exception {
        try (ServerSocket server = new ServerSocket(0)) {
            DspController controller = new DspController();
            CompletableFuture<Void> canceled = CompletableFuture.runAsync(() -> {
                Thread.currentThread().interrupt();
                try {
                    assertThrows(IOException.class, () -> controller.connect(config(server), ignored -> { }));
                } finally {
                    Thread.interrupted();
                }
            });
            canceled.get(1, TimeUnit.SECONDS);
            server.setSoTimeout(100);
            assertThrows(java.net.SocketTimeoutException.class, server::accept);
            assertFalse(controller.isConnected());
            controller.close();
        }
    }

    private static DspConnectionConfig config(ServerSocket server) {
        return new DspConnectionConfig("127.0.0.1", server.getLocalPort(), 1_000, 100, 60_000, 60_000);
    }

    private static void write(OutputStream output, byte[] payload) throws IOException {
        output.write(DspFrameCodec.encode(payload));
        output.flush();
    }
}
