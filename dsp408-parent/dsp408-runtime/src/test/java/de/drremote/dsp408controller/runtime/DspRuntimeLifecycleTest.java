package de.drremote.dsp408controller.runtime;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.PushbackInputStream;
import java.lang.annotation.Annotation;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import de.drremote.dsp408.api.ParameterWriteRequestDto;
import de.drremote.dsp408.api.ParameterWriteStatus;
import de.drremote.dsp408controller.core.net.DspFrameCodec;

class DspRuntimeLifecycleTest {
    @ParameterizedTest
    @CsvSource({"DSP204 V0104P, 2, 4, 7", "DSP206 V0104, 2, 6, 7", "DSP408 V0104P, 4, 8, 13"})
    void runtimePublishesPhysicalMetersAndConfirmedSettingsWithoutAFullDump(String firmware, int inputs, int outputs,
                                                                int firstBlock) throws Exception {
        try (ServerSocket server = new ServerSocket(0)) {
            var firstMeter = new CountDownLatch(1);
            var peer = CompletableFuture.runAsync(() -> {
                try (Socket socket = server.accept()) {
                    socket.setSoTimeout(3_000);
                    var input = new PushbackInputStream(socket.getInputStream(), 1);
                    var output = socket.getOutputStream();
                    output.write(DspFrameCodec.encode(new byte[]{1, 0, 1, (byte) 0xBE}));
                    byte[] identity = firmware.getBytes(StandardCharsets.US_ASCII);
                    for (int command : new int[]{0x10, 0x13, 0x2C}) {
                        assertEquals(command, DspFrameCodec.readFrame(input).payload()[3]);
                        byte[] reply = new byte[4 + (command == 0x13 ? identity.length : 0)];
                        reply[0] = 1;
                        reply[2] = (byte) (reply.length - 3);
                        reply[3] = (byte) command;
                        if (command == 0x13) System.arraycopy(identity, 0, reply, 4, identity.length);
                        output.write(DspFrameCodec.encode(reply));
                    }
                    for (int i = 0; i < outputs; i++) {
                        byte[] request = DspFrameCodec.readFrame(input).payload();
                        assertEquals(0x27, request[3]);
                        assertEquals(firstBlock + 2 * i, request[4]);
                        byte[] block = new byte[55];
                        block[0] = 1;
                        block[2] = 52;
                        block[3] = 0x24;
                        block[4] = request[4];
                        int ratioOffset = inputs == 4 ? 9 + 4 * i : 25;
                        block[ratioOffset] = 1;
                        block[ratioOffset + 16] = (byte) 220;
                        if (inputs == 4 && i == 0) block[53] = (byte) 170;
                        if (inputs == 4 && i == 7) putWords(block, 32, 8, 14, 206, 10, 167, 16, 306, 11, 187);
                        output.write(DspFrameCodec.encode(block));
                    }
                    if (inputs == 2) {
                        for (int index = 0; index < inputs + outputs; index++) {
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
                            block[offset] = (byte) (index == 1 ? 45 : 170);
                            block[offset + 1] = (byte) (index == 1 ? 1 : 0);
                            block[offset + 2] = (byte) 200;
                            block[offset + 4] = 5;
                            output.write(DspFrameCodec.encode(block));
                        }
                        byte[] request = DspFrameCodec.readFrame(input).payload();
                        assertEquals(0x27, request[3]);
                        assertEquals(3, request[4]);
                        byte[] block = new byte[55];
                        block[0] = 1;
                        block[2] = 52;
                        block[3] = 0x24;
                        block[4] = 3;
                        block[7] = 96;
                        output.write(DspFrameCodec.encode(block));
                    } else {
                        for (int selector : new int[] {0, 2, 3, 5, 6, 8, 9, 11, 14, 16, 18, 20, 22, 24, 26}) {
                            assertArrayEquals(new byte[]{0, 1, 2, 0x27, (byte) selector},
                                    DspFrameCodec.readFrame(input).payload());
                            byte[] block = java.util.Arrays.copyOf(new byte[]{1, 0, 52, 0x24, (byte) selector}, 55);
                            switch (selector) {
                                case 8 -> putWords(block, 44, 4, 99, 120);
                                case 9 -> putWords(block, 0, 80);
                                case 14 -> putWords(block, 0, 200, 0x0F06);
                                default -> { }
                            }
                            output.write(DspFrameCodec.encode(block));
                        }
                    }
                    byte[] meter = new byte[42];
                    meter[0] = 1;
                    meter[2] = 39;
                    meter[3] = 0x40;
                    meter[5] = 0x3F;
                    meter[40] = (byte) 0xFF;
                    meter[41] = (byte) 0xFF;
                    int delayTicks = 96;
                    while (true) {
                        var frame = DspFrameCodec.readFrame(input);
                        if (frame == null) return;
                        var request = frame.payload();
                        if (request[3] == 0x40) {
                            output.write(DspFrameCodec.encode(meter));
                            firstMeter.countDown();
                        } else if (inputs == 4 && request[3] == 0x27) {
                            int selector = request[4];
                            byte[] reply = java.util.Arrays.copyOf(new byte[]{1, 0, 52, 0x24, (byte) selector}, 55);
                            switch (selector) {
                                case 8 -> putWords(reply, 44, 4, 99, 120);
                                case 9 -> putWords(reply, 0, 80);
                                case 27 -> putWords(reply, 32, 8, 14, 206, 10, 165, 16, 306, 11, 185);
                                default -> throw new AssertionError("Unexpected dynamics block " + selector);
                            }
                            output.write(DspFrameCodec.encode(reply));
                        } else if (inputs == 2 && outputs == 6 && request[3] == 0x27) {
                            assertTrue(request[4] == 3 || request[4] == 5);
                            byte[] reply = new byte[55];
                            reply[0] = 1;
                            reply[2] = 52;
                            reply[3] = 0x24;
                            reply[4] = request[4];
                            if (request[4] == 3) {
                                reply[7] = (byte) delayTicks;
                                reply[9] = 1;
                            } else {
                                reply[49] = 2;
                            }
                            output.write(DspFrameCodec.encode(reply));
                        } else {
                            assertTrue(inputs == 2 && outputs == 6);
                            assertArrayEquals(new byte[] {0, 1, 4, 0x38, 0, 97, 0}, request);
                            delayTicks = 97;
                            output.write(DspFrameCodec.encode(new byte[] {1, 0, 1, 1}));
                        }
                    }
                } catch (java.io.EOFException closed) {
                    // The runtime closes the loopback on shutdown.
                } catch (IOException error) {
                    throw new RuntimeException(error);
                }
            });
            var runtime = new DspRuntimeComponent(false);
            runtime.activate(config(server.getLocalPort(), new String[0], "auto", false));
            try {
                assertTrue(runtime.connect().contains("meter_only"));
                assertTrue(firstMeter.await(2, TimeUnit.SECONDS));
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                while (runtime.getMeters().rawPayloadHex() == null && System.nanoTime() < deadline) {
                    Thread.sleep(10);
                }
                assertEquals("METER_ONLY", runtime.getSettingsCacheStatus().phase());
                var meters = runtime.getMeters().channels();
                assertEquals(outputs + inputs, meters.size());
                assertEquals(List.of("ina", "inb"), meters.stream().limit(2).map(m -> m.id()).toList());
                assertEquals("out1", meters.get(inputs).id());
                assertEquals("out" + outputs, meters.getLast().id());
                assertEquals(-6.0206, runtime.getMeter("ina").levelDb(), 0.0001);
                if (outputs < 8) assertThrows(IllegalArgumentException.class, () -> runtime.getMeter("out8"));
                var dynamics = runtime.getMeter("out1").outputDynamics();
                assertTrue(dynamics.compressorActive());
                assertTrue(runtime.getMeter("out1").limiterActive());
                assertTrue(dynamics.overviewIndicatorActive());
                assertFalse(dynamics.limiterIndicatorActive());
                if (inputs == 2) {
                    var filters = runtime.getChannel("ina").crossover();
                    assertTrue(filters.lanWriteSupported());
                    assertEquals(1000.0, filters.highPass().frequencyHz(), 0.0001);
                    assertEquals("LR -12", filters.highPass().slope());
                    assertFalse(filters.highPass().bypass());
                    assertEquals(2000.0, filters.lowPass().frequencyHz(), 0.0001);
                    assertTrue(filters.lowPass().bypass());
                    assertNull(filters.lowPass().slope());
                    assertNull(runtime.getChannel("inb").crossover().highPass());
                    assertFalse(runtime.getChannel("inb").crossover().lanWriteSupported());
                    assertTrue(runtime.getChannel("inb").crossover().lowPass().bypass());
                    assertEquals(filters, runtime.requestRuntimeMeters().channels().getFirst().crossover());
                    assertThrows(IllegalArgumentException.class, () -> runtime.getChannel("inc"));
                } else {
                    var crossover = runtime.getChannel("out2").crossover();
                    assertNotNull(crossover);
                    assertEquals(1000.0, crossover.highPass().frequencyHz(), 0.0001);
                    assertEquals(2000.0, crossover.lowPass().frequencyHz(), 0.0001);
                    assertFalse(crossover.lanWriteSupported());
                    var gate = runtime.getInputGate("ind");
                    assertEquals(-50.0, gate.thresholdDb());
                    assertEquals(5.0, gate.attackMs());
                    assertFalse(gate.compactWritable());
                    assertEquals(-6.5, runtime.getOutputCompressors().getLast().thresholdDb());
                    assertEquals(3.5, runtime.getLimiters().getLast().thresholdDb());
                    var limiter = runtime.getLimiter("out8");
                    assertEquals(2.5, limiter.thresholdDb());
                    assertFalse(limiter.compactWritable());
                    assertTrue(runtime.getChannel("out8").compactDynamicsAvailable());
                    assertEquals(-7.5, runtime.getCompressor("out8").thresholdDb());
                    assertTrue(runtime.getInputCompressors().isEmpty());
                }
                assertEquals(outputs + inputs, runtime.getCapabilities().channels().size());
                long writable = runtime.getCapabilities().channels().stream()
                        .flatMap(c -> c.parameters().stream()).filter(p -> p.writable()).count();
                assertEquals(inputs == 2 ? 3L * (inputs + outputs) : 0L, writable);
                if (inputs == 2) assertEquals(1.0, runtime.getChannel("ina").delayMs());
                if (inputs == 2 && outputs == 6) {
                    var result = runtime.writeParameter(new ParameterWriteRequestDto("ina", "delay", 1.02, false));
                    assertEquals(ParameterWriteStatus.VERIFIED, result.status());
                    assertTrue(result.acknowledged());
                    assertEquals(97.0 / 96.0, result.readback().value());
                    assertEquals(97.0 / 96.0, runtime.getChannel("ina").delayMs());
                    assertEquals("METER_ONLY", runtime.getSettingsCacheStatus().phase());
                }
            } finally {
                runtime.deactivate();
            }
            peer.get(3, TimeUnit.SECONDS);
        }
    }

    @Test
    void activationAndStatusStayResponsiveDuringBlockedBootstrap() throws Exception {
        try (ServerSocket server = new ServerSocket(0)) {
            server.setSoTimeout(2_000);
            DspRuntimeComponent runtime = new DspRuntimeComponent(false);
            CompletableFuture<Void> activating = CompletableFuture.runAsync(
                    () -> runtime.activate(config(server.getLocalPort(), new String[0])));
            try (Socket peer = server.accept()) {
                try {
                    activating.get(750, TimeUnit.MILLISECONDS);
                    assertFalse(runtime.isConnected());
                    assertFalse(runtime.getDspInstances().getFirst().connected());
                    assertFalse(runtime.getSettingsCacheStatus().ready());
                    CompletableFuture.runAsync(runtime::disconnect).get(750, TimeUnit.MILLISECONDS);
                    assertEquals("DISCONNECTED", runtime.getSettingsCacheStatus().phase());
                } finally {
                    peer.close();
                    activating.get(2, TimeUnit.SECONDS);
                    runtime.deactivate();
                }
            }
        }
    }

    @Test
    void secondaryBootstrapDoesNotBlockPoolActivationOrShutdown() throws Exception {
        try (ServerSocket primaryServer = new ServerSocket(0);
             ServerSocket secondaryServer = new ServerSocket(0)) {
            secondaryServer.setSoTimeout(2_000);
            DspRuntimeComponent runtime = new DspRuntimeComponent();
            CompletableFuture<Void> activating = CompletableFuture.runAsync(() -> runtime.activate(config(
                    primaryServer.getLocalPort(),
                    new String[]{"secondary=127.0.0.1:" + secondaryServer.getLocalPort()})));
            try (Socket secondary = secondaryServer.accept()) {
                try {
                    activating.get(750, TimeUnit.MILLISECONDS);
                    assertEquals(2, runtime.getDspInstances().size());
                    assertFalse(runtime.forDsp("secondary").isConnected());
                    CompletableFuture.runAsync(runtime::deactivate).get(750, TimeUnit.MILLISECONDS);
                    assertEquals(1, runtime.getDspInstances().size());
                } finally {
                    secondary.close();
                    activating.get(2, TimeUnit.SECONDS);
                    runtime.deactivate();
                }
            }
        }
    }

    @Test
    void configurationChangeCancelsBlockedBootstrapAndReturnsBeforeReplacementIsReady() throws Exception {
        try (ServerSocket firstServer = new ServerSocket(0);
             ServerSocket replacementServer = new ServerSocket(0)) {
            firstServer.setSoTimeout(2_000);
            replacementServer.setSoTimeout(2_000);
            DspRuntimeComponent runtime = new DspRuntimeComponent(false);
            CompletableFuture<Void> activating = CompletableFuture.runAsync(
                    () -> runtime.activate(config(firstServer.getLocalPort(), new String[0])));
            try (Socket first = firstServer.accept()) {
                CompletableFuture<Void> modifying = CompletableFuture.runAsync(
                        () -> runtime.modified(config(replacementServer.getLocalPort(), new String[0])));
                try {
                    modifying.get(750, TimeUnit.MILLISECONDS);
                    try (Socket replacement = replacementServer.accept()) {
                        assertFalse(runtime.isConnected());
                        assertEquals(replacementServer.getLocalPort(),
                                runtime.getDspInstances().getFirst().port());
                        CompletableFuture.runAsync(runtime::disconnect).get(750, TimeUnit.MILLISECONDS);
                    }
                } finally {
                    first.close();
                    activating.get(2, TimeUnit.SECONDS);
                    modifying.get(2, TimeUnit.SECONDS);
                    runtime.deactivate();
                }
            }
        }
    }

    static Dsp408Configuration config(int port, String[] devices) {
        return config(port, devices, "fir408", true);
    }

    private static Dsp408Configuration config(int port, String[] devices, String library, boolean autoConnect) {
        return new Dsp408Configuration() {
            public String registry_mode() { return "static"; }
            public String registry_file() { return ""; }
            public String dsp_id() { return "main"; }
            public String dsp_transport() { return "tcp"; }
            public String dsp_usb_device() { return ""; }
            public String dsp_ip() { return "127.0.0.1"; }
            public int dsp_port() { return port; }
            public String dsp_library() { return library; }
            public boolean auto_connect() { return autoConnect; }
            public boolean auto_read_on_connect() { return true; }
            public long meter_poll_interval_ms() { return 200L; }
            public double volume_step_db() { return 1.0; }
            public String[] dsps() { return devices; }
            public Class<? extends Annotation> annotationType() { return Dsp408Configuration.class; }
        };
    }

    private static void putWords(byte[] reply, int offset, int... words) {
        for (int word : words) {
            reply[5 + offset++] = (byte) word;
            reply[5 + offset++] = (byte) (word >>> 8);
        }
    }
}
