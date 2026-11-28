package de.drremote.dsp408controller.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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

import de.drremote.dsp408controller.core.net.DspFrameCodec;

class DspRuntimeLifecycleTest {
    @ParameterizedTest
    @CsvSource({"DSP204 V0104P, 2, 4, 7", "DSP206 V0104, 2, 6, 7", "DSP408 V0104P, 4, 8, 13"})
    void runtimePublishesOnlyPhysicalMetersWithoutASettingsDump(String firmware, int inputs, int outputs,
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
                        output.write(DspFrameCodec.encode(block));
                    }
                    byte[] meter = new byte[42];
                    meter[0] = 1;
                    meter[2] = 39;
                    meter[3] = 0x40;
                    meter[5] = 0x3F;
                    meter[40] = (byte) 0xFF;
                    meter[41] = (byte) 0xFF;
                    while (true) {
                        var frame = DspFrameCodec.readFrame(input);
                        if (frame == null) return;
                        assertEquals(0x40, frame.payload()[3]);
                        output.write(DspFrameCodec.encode(meter));
                        firstMeter.countDown();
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
                assertEquals(outputs + inputs, runtime.getCapabilities().channels().size());
                assertFalse(runtime.getCapabilities().channels().stream()
                        .flatMap(c -> c.parameters().stream()).anyMatch(p -> p.writable()));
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
}
