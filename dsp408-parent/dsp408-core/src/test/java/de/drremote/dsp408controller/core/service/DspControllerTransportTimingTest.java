package de.drremote.dsp408controller.core.service;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.io.OutputStream;
import java.io.PushbackInputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.file.Path;
import java.util.List;
import java.util.ArrayList;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import org.junit.jupiter.api.Timeout;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import de.drremote.dsp408controller.command.DspCommandProcessor;
import de.drremote.dsp408controller.core.net.DspConnectionConfig;
import de.drremote.dsp408controller.core.net.DspFrameCodec;
import de.drremote.dsp408controller.core.protocol.DspChannel;

class DspControllerTransportTimingTest {
    private static final Path FIR_LIBRARY =
            Path.of("src", "main", "resources", "dsp", "DspLib-408-fir.json");

    @Test
    @Timeout(15)
    void overloadedGainWriteLeavesCachedStateAndSocketIntact() throws Exception {
        try (ServerSocket server = new ServerSocket(0)) {
            CountDownLatch activeWritten = new CountDownLatch(1);
            CountDownLatch releaseActive = new CountDownLatch(1);
            CountDownLatch checked = new CountDownLatch(1);
            CompletableFuture<Void> fakeDsp = CompletableFuture.runAsync(() -> {
                try (Socket socket = server.accept()) {
                    socket.setSoTimeout(5_000);
                    PushbackInputStream input = new PushbackInputStream(socket.getInputStream(), 1);
                    OutputStream output = socket.getOutputStream();
                    answerFirStartup(input, output);
                    assertEquals(0x21, command(read(input)));
                    activeWritten.countDown();
                    assertTrue(releaseActive.await(5, TimeUnit.SECONDS));
                    write(output, new byte[]{1, 0, 1, 1});
                    for (int index = 0; index < 64; index++) {
                        assertEquals(0x37, command(read(input)), "Rejected gain must never reach the DSP");
                        write(output, new byte[]{1, 0, 1, 1});
                    }
                    assertEquals(0x34, command(read(input)));
                    write(output, new byte[]{1, 0, 1, 1});
                    assertTrue(checked.await(2, TimeUnit.SECONDS));
                } catch (Exception error) {
                    throw new RuntimeException(error);
                }
            });
            DspController controller = new DspController(FIR_LIBRARY);
            try (var producers = Executors.newVirtualThreadPerTaskExecutor()) {
                controller.setPreferredLibraryType("fir408");
                controller.connect(config(server), ignored -> { });
                controller.state().markGain(DspChannel.OUT_1, -40.0, "test baseline");
                Future<?> active = producers.submit(() -> {
                    controller.sendRaw(new byte[]{0, 1, 2, 0x21, 0});
                    return null;
                });
                assertTrue(activeWritten.await(2, TimeUnit.SECONDS));
                List<Future<?>> pending = new ArrayList<>();
                for (int index = 0; index < 64; index++) {
                    int selector = index;
                    pending.add(producers.submit(() -> {
                        controller.sendRaw(new byte[]{0, 1, 2, 0x37, (byte) selector});
                        return null;
                    }));
                }
                try {
                    assertTimeoutPreemptively(Duration.ofSeconds(2), () -> {
                        while (controller.trafficSnapshot().pendingCommands() < 64) Thread.sleep(1);
                    });
                    assertTimeoutPreemptively(Duration.ofMillis(500), () ->
                            assertThrows(RejectedExecutionException.class,
                                    () -> controller.setGain(DspChannel.OUT_1, -20.0)));
                    List<String> commandMessages = new ArrayList<>();
                    DspCommandProcessor processor = new DspCommandProcessor(controller, () -> config(server),
                            commandMessages::add, DspCommandProcessor.CommandMode.CLI);
                    assertThrows(RejectedExecutionException.class, () -> processor.process("gain out1 -20"));
                    assertTrue(commandMessages.isEmpty(), "Overload must propagate to the HTTP command gateway");
                    assertEquals(-40.0, controller.state().channel(DspChannel.OUT_1).gainDb());
                    assertTrue(controller.isConnected());
                    assertEquals(64, controller.trafficSnapshot().pendingCommands());
                } finally {
                    releaseActive.countDown();
                }
                active.get(3, TimeUnit.SECONDS);
                for (Future<?> command : pending) command.get(3, TimeUnit.SECONDS);
                controller.setGain(DspChannel.OUT_1, -19.85);
                assertEquals(-19.8, controller.state().channel(DspChannel.OUT_1).gainDb());
                assertTrue(controller.isConnected());
                checked.countDown();
                fakeDsp.get(3, TimeUnit.SECONDS);
            } finally {
                releaseActive.countDown();
                checked.countDown();
                controller.close();
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"true,false", "false,false", "true,true"})
    void acknowledgedFirLimiterWritePreservesRatioAndKneeAcrossBothBlocks(boolean cached, boolean recall)
            throws Exception {
        byte[] ratioBlock = new byte[50];
        ratioBlock[48] = 0x05;
        ratioBlock[49] = 0x01;
        byte[] kneeBlock = new byte[50];
        kneeBlock[4] = 0x07;
        kneeBlock[5] = 0x01;
        try (ServerSocket server = new ServerSocket(0)) {
            CompletableFuture<Void> fakeDsp = CompletableFuture.runAsync(() -> {
                try (Socket socket = server.accept()) {
                    socket.setSoTimeout(2_000);
                    PushbackInputStream input = new PushbackInputStream(socket.getInputStream(), 1);
                    OutputStream output = socket.getOutputStream();
                    answerFirStartup(input, output);

                    if (recall) {
                        var load = read(input);
                        assertEquals(0x20, command(load));
                        assertEquals(1, load.payload()[4] & 0xFF);
                        write(output, new byte[]{0x01, 0x00, 0x01, 0x01});
                    }
                    if (!cached || recall) {
                        assertBlockRequest(read(input), 0x17);
                        write(output, blockReply(0x17, ratioBlock));
                        assertBlockRequest(read(input), 0x18);
                        write(output, blockReply(0x18, kneeBlock));
                    }
                    var frame = read(input);
                    assertEquals(0x3F, command(frame));
                    write(output, new byte[]{0x01, 0x00, 0x01, 0x01});
                    assertEquals(0x09, frame.payload()[4] & 0xFF);
                    assertEquals(0x05, frame.payload()[5] & 0xFF);
                    assertEquals(0x01, frame.payload()[6] & 0xFF);
                    assertEquals(0x07, frame.payload()[11] & 0xFF);
                    assertEquals(0x01, frame.payload()[12] & 0xFF);

                    socket.setSoTimeout(900);
                    assertThrows(SocketTimeoutException.class, () -> read(input));
                } catch (Exception error) {
                    throw new RuntimeException(error);
                }
            });

            DspController controller = new DspController(FIR_LIBRARY);
            try {
                controller.setPreferredLibraryType("fir408");
                controller.connect(config(server), ignored -> { });
                if (cached) {
                    byte[] cachedRatio = ratioBlock.clone();
                    byte[] cachedKnee = kneeBlock.clone();
                    if (recall) {
                        cachedRatio[48] = 0x03;
                        cachedKnee[4] = 0x04;
                        cachedKnee[5] = 0;
                        controller.state().markLimiterFromDevice(DspChannel.OUT_6, 10, 10, 4, -20, "old preset");
                    }
                    controller.state().storeBlock(0x17, cachedRatio);
                    controller.state().storeBlock(0x18, cachedKnee);
                }
                if (recall) {
                    controller.loadPreset("U01");
                }
                controller.setLimiter(DspChannel.OUT_6, -20.0, 10.0, 1_000.0);
                assertArrayEquals(ratioBlock, controller.state().getBlock(0x17));
                assertEquals(263.0, controller.state().limiter(DspChannel.OUT_6).kneeDb());
                fakeDsp.get(2, TimeUnit.SECONDS);
            } finally {
                controller.close();
            }
        }
    }

    @Test
    void blockReadsFollowCorrelatedResponsesWithoutFixedQuietDelay() throws Exception {
        try (ServerSocket server = new ServerSocket(0)) {
            CountDownLatch checked = new CountDownLatch(1);
            AtomicLong handshakeToFirstBlockMs = new AtomicLong();
            AtomicLong firstToSecondBlockMs = new AtomicLong();

            CompletableFuture<Void> fakeDsp = CompletableFuture.runAsync(() -> {
                try (Socket socket = server.accept()) {
                    socket.setSoTimeout(2_000);
                    PushbackInputStream input = new PushbackInputStream(socket.getInputStream(), 1);
                    OutputStream output = socket.getOutputStream();
                    long startupReplyAt = answerFirStartup(input, output);

                    DspFrameCodec.DecodedFrame first = read(input);
                    handshakeToFirstBlockMs.set(elapsedMillis(startupReplyAt));
                    assertBlockRequest(first, 0);
                    write(output, blockReply(0));
                    long firstReplyAt = System.nanoTime();

                    DspFrameCodec.DecodedFrame second = read(input);
                    firstToSecondBlockMs.set(elapsedMillis(firstReplyAt));
                    assertBlockRequest(second, 1);
                    write(output, blockReply(1));
                    // This test measures response pacing, so keep the peer alive
                    // until the caller has consumed the final exchange.
                    assertTrue(checked.await(2, TimeUnit.SECONDS));
                } catch (Exception error) {
                    throw new RuntimeException(error);
                }
            });

            DspController controller = new DspController(FIR_LIBRARY);
            try {
                controller.setPreferredLibraryType("fir408");
                controller.connect(config(server), ignored -> { });
                controller.scanParameterBlocks(List.of(0, 1));
                checked.countDown();
                fakeDsp.get(2, TimeUnit.SECONDS);
            } finally {
                checked.countDown();
                controller.close();
            }

            assertTrue(handshakeToFirstBlockMs.get() < 225,
                    "First block request still has a synthetic post-handshake delay");
            assertTrue(firstToSecondBlockMs.get() < 225,
                    "Second block request still has a synthetic post-response delay");
        }
    }

    private static DspConnectionConfig config(ServerSocket server) {
        return new DspConnectionConfig(
                "127.0.0.1",
                server.getLocalPort(),
                1_000,
                100,
                60_000,
                60_000
        );
    }

    private static long answerFirStartup(PushbackInputStream input, OutputStream output) throws Exception {
        write(output, new byte[]{0x01, 0x00, 0x05, (byte) 0xB8, (byte) 192, (byte) 168, 1, (byte) 166});
        write(output, new byte[]{0x01, 0x00, 0x01, (byte) 0xBE});
        for (int expected : new int[]{0x10, 0x13, 0x2C}) {
            assertEquals(expected, command(read(input)));
            write(output, new byte[]{0x01, 0x00, 0x01, (byte) expected});
        }

        for (int expected : new int[]{0x22, 0x14}) {
            assertEquals(expected, command(read(input)));
            write(output, new byte[]{0x01, 0x00, 0x01, (byte) expected});
        }

        for (int presetIndex = 0; presetIndex <= 0x12; presetIndex++) {
            DspFrameCodec.DecodedFrame request = read(input);
            assertEquals(0x29, command(request));
            assertEquals(presetIndex, request.payload()[4] & 0xFF);
            write(output, java.util.Arrays.copyOf(new byte[]{0x01, 0x00, 0x10, 0x29, (byte) presetIndex}, 19));
        }

        int[] firOffsets = {0, 157, 315, 472, 630, 708, 787, 866, 945, 1024, 1102, 1181};
        for (int expectedOffset : firOffsets) {
            DspFrameCodec.DecodedFrame request = read(input);
            assertEquals(0x56, command(request));
            int actualOffset = (request.payload()[5] & 0xFF) | ((request.payload()[6] & 0xFF) << 8);
            assertEquals(expectedOffset, actualOffset);
            write(output, java.util.Arrays.copyOf(new byte[]{1, 0, 0x38, 0x56, 0,
                    (byte) (actualOffset >>> 8), (byte) actualOffset}, 59));
        }
        return System.nanoTime();
    }

    private static void assertBlockRequest(DspFrameCodec.DecodedFrame frame, int selector) {
        assertEquals(0x27, command(frame));
        assertEquals(selector, frame.payload()[4] & 0xFF);
    }

    private static byte[] blockReply(int selector) {
        return new byte[]{0x01, 0x00, 0x02, 0x24, (byte) selector};
    }

    private static byte[] blockReply(int selector, byte[] data) {
        byte[] payload = {0x01, 0x00, 0x34, 0x24, (byte) selector};
        byte[] response = java.util.Arrays.copyOf(payload, payload.length + data.length);
        System.arraycopy(data, 0, response, payload.length, data.length);
        return response;
    }

    private static DspFrameCodec.DecodedFrame read(PushbackInputStream input) throws Exception {
        DspFrameCodec.DecodedFrame frame = DspFrameCodec.readFrame(input);
        if (frame == null) {
            throw new IllegalStateException("DSP test peer received no frame");
        }
        return frame;
    }

    private static int command(DspFrameCodec.DecodedFrame frame) {
        return frame.payload()[3] & 0xFF;
    }

    private static void write(OutputStream output, byte[] payload) throws Exception {
        output.write(DspFrameCodec.encode(payload));
        output.flush();
    }

    private static long elapsedMillis(long startNanos) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
    }
}
