package de.drremote.dsp408controller.runtime;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.EOFException;
import java.io.OutputStream;
import java.io.PushbackInputStream;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import de.drremote.dsp408.api.ParameterWriteRequestDto;
import de.drremote.dsp408.api.ParameterWriteResultDto;
import de.drremote.dsp408.api.ParameterWriteStatus;
import de.drremote.dsp408controller.core.net.DspConnectionConfig;
import de.drremote.dsp408controller.core.net.DspFrameCodec;
import de.drremote.dsp408controller.core.protocol.CrossoverSlope;
import de.drremote.dsp408controller.core.protocol.DspChannel;
import de.drremote.dsp408controller.core.protocol.DspProtocol;
import de.drremote.dsp408controller.core.service.DspController;

/** Real loopback traffic distinguishes a wire ACK from a fresh parameter reply. */
@Timeout(15)
class DspParameterWritesTest {
    @Test
    void interactiveRejectsHeldRuntimeTransactionWithoutPausingMeters() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (Peer peer = new Peer("FIR408 V0113P", DspParameterWritesTest::assertNoRequest);
                ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor()) {
            peer.controller.startMeterPolling(60_000);
            var coordinator = new DspTransactionCoordinator(peer.controller, () -> peer.controller.startMeterPolling(60_000));
            var writer = new DspParameterWrites(peer.controller, coordinator, () -> "test-dsp");
            var held = callers.submit(() -> coordinator.withMetersPaused(() -> {
                entered.countDown();
                assertTrue(release.await(2, TimeUnit.SECONDS));
                return null;
            }));
            assertTrue(entered.await(1, TimeUnit.SECONDS));
            try {
                var result = callers.submit(() -> interactive(writer, false)).get(250, TimeUnit.MILLISECONDS);
                assertRejected(result, "dsp_busy");
                assertFalse(peer.controller.trafficSnapshot().centralMeterPolling());
                assertEquals(0, peer.controller.trafficSnapshot().pendingCommands());
            } finally { release.countDown(); }
            held.get(1, TimeUnit.SECONDS);
            assertTrue(peer.controller.trafficSnapshot().centralMeterPolling());
            peer.awaitScript();
        }
    }

    @Test
    void interactiveAckOnlySendsNoParameterReadback() throws Exception {
        try (Peer peer = new Peer("FIR408 V0113P", (socket, input, output) -> {
            assertControl(read(input), 0x34, 11, 157);
            ack(output);
            assertNoRequest(socket, input, output);
        })) {
            var result = interactive(peer.writer(), false);
            assertEquals(ParameterWriteStatus.ACKNOWLEDGED, result.status());
            assertEquals(Boolean.TRUE, result.transmitted());
            assertNull(result.readback());
            peer.awaitScript();
        }
    }

    @Test
    void interactiveRejectsActiveAndPendingSlowWireWork() throws Exception {
        CountDownLatch active = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (Peer peer = new Peer("FIR408 V0113P", (socket, input, output) -> {
            assertEquals(0x21, command(read(input)));
            active.countDown();
            assertTrue(release.await(3, TimeUnit.SECONDS));
            ack(output);
            assertEquals(0x3D, command(read(input)));
            ack(output);
            assertNoRequest(socket, input, output);
        }); ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor()) {
            var held = callers.submit(() -> { peer.controller.storePreset(1); return null; });
            assertTrue(active.await(1, TimeUnit.SECONDS));
            try {
                assertRejected(callers.submit(() -> interactive(peer.writer(), false)).get(250, TimeUnit.MILLISECONDS), "dsp_busy");
                fill(callers, peer.controller, 1);
                await(() -> peer.controller.trafficSnapshot().pendingCommands() == 1);
                assertRejected(callers.submit(() -> interactive(peer.writer(), false)).get(250, TimeUnit.MILLISECONDS), "dsp_busy");
                assertTrue(peer.controller.isConnected());
            } finally { release.countDown(); }
            held.get(1, TimeUnit.SECONDS);
            peer.awaitScript();
        }
    }

    @Test
    void interactiveWaitsForSingleMeterExchangeThenAcknowledges() throws Exception {
        for (boolean meter : new boolean[]{true}) {
            CountDownLatch active = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            try (Peer peer = new Peer("FIR408 V0113P", (socket, input, output) -> {
                assertEquals(meter ? 0x40 : 0x12, command(read(input)));
                active.countDown();
                assertTrue(release.await(1, TimeUnit.SECONDS));
                if (meter) send(output, new byte[]{1, 0, 1, 0x40}); else ack(output);
                assertControl(read(input), 0x34, 11, 157);
                ack(output);
                assertNoRequest(socket, input, output);
            }); ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor()) {
                var background = callers.submit(() -> {
                    if (meter) peer.controller.requestRuntimeMeters(); else peer.controller.sendKeepAlive();
                    return null;
                });
                assertTrue(active.await(1, TimeUnit.SECONDS));
                var write = callers.submit(() -> interactive(peer.writer(), false));
                try { await(() -> peer.controller.trafficSnapshot().pendingCommands() == 1); }
                finally { release.countDown(); }
                assertEquals(ParameterWriteStatus.ACKNOWLEDGED, write.get(1, TimeUnit.SECONDS).status());
                background.get(1, TimeUnit.SECONDS);
                peer.awaitScript();
            }
        }
    }

    @Test
    void interactiveReadbackBusyAfterAckIsUncertainWithKnownTransmission() throws Exception {
        CountDownLatch written = new CountDownLatch(1);
        CountDownLatch sendAck = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (Peer peer = new Peer("FIR408 V0113P", (socket, input, output) -> {
            assertControl(read(input), 0x34, 11, 157);
            written.countDown();
            assertTrue(sendAck.await(1, TimeUnit.SECONDS));
            ack(output);
            assertEquals(0x3D, command(read(input)));
            assertTrue(release.await(1, TimeUnit.SECONDS));
            ack(output);
            assertNoRequest(socket, input, output);
        }); ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor()) {
            var write = callers.submit(() -> interactive(peer.writer(), true));
            assertTrue(written.await(1, TimeUnit.SECONDS));
            fill(callers, peer.controller, 1);
            await(() -> peer.controller.trafficSnapshot().pendingCommands() == 1);
            try {
                sendAck.countDown();
                var result = write.get(500, TimeUnit.MILLISECONDS);
                assertEquals(ParameterWriteStatus.UNCERTAIN, result.status());
                assertEquals("dsp_busy", result.errorCode());
                assertTrue(result.acknowledged());
                assertEquals(Boolean.TRUE, result.transmitted());
                assertNull(result.readback());
            } finally { sendAck.countDown(); release.countDown(); }
            peer.awaitScript();
        }
    }

    private static ParameterWriteResultDto interactive(DspParameterWrites writer, boolean verify) throws Exception {
        return writer.writeInteractive(new ParameterWriteRequestDto("out8", "gain", -12.3, verify));
    }

    @Test
    void disconnectedWriteIsRejectedBeforeEffects() {
        DspController controller = new DspController();
        ParameterWriteResultDto result = writes(controller).write(
                new ParameterWriteRequestDto("Out8", "gain", -12.3));

        assertRejected(result, "dsp_not_connected");
        assertEquals("test-dsp", result.dspId());
        assertEquals("out8", result.channelId());
        assertNotNull(result.requestId());
        assertTrue(result.completedAtEpochMs() > 0);
    }

    @Test
    void unknownFirmwareCannotWriteEvenWithExplicitlyDisabledVerification() throws Exception {
        try (Peer peer = new Peer("FIR408 V9999", DspParameterWritesTest::assertNoRequest)) {
            assertRejected(peer.writer().write(new ParameterWriteRequestDto("Out8", "gain", -12.3, false)),
                    "unsupported_firmware");
            peer.awaitScript();
        }
    }

    @Test
    void defaultVerificationConfirmsFirMuteAndUnmuteForOut2() throws Exception {
        try (Peer peer = new Peer("FIR408 V0113P", (socket, input, output) -> {
            assertArrayEquals(new byte[]{0, 1, 3, 0x35, 5, 1}, read(input).payload());
            ack(output);
            assertBlockRead(read(input), 0x1C);
            block(output, 0x1C, 34, 0x03);

            assertArrayEquals(new byte[]{0, 1, 3, 0x35, 5, 0}, read(input).payload());
            ack(output);
            assertBlockRead(read(input), 0x1C);
            block(output, 0x1C, 34, 0x01);
        })) {
            ParameterWriteResultDto muted = peer.writer().write(new ParameterWriteRequestDto("Out2", "mute", true));
            assertEquals(ParameterWriteStatus.VERIFIED, muted.status());
            assertEquals(true, muted.readback().value());

            ParameterWriteResultDto unmuted = peer.writer().write(new ParameterWriteRequestDto("Out2", "mute", false));
            assertEquals(ParameterWriteStatus.VERIFIED, unmuted.status());
            assertEquals(false, unmuted.readback().value());
            assertTrue(unmuted.readback().receiveRevision() > muted.readback().receiveRevision());
            peer.awaitScript();
        }
    }

    @Test
    void invalidRangesAndParameterTypesNeverReachThePeer() throws Exception {
        try (Peer peer = new Peer("FIR408 V0113P", DspParameterWritesTest::assertNoRequest)) {
            for (ParameterWriteRequestDto request : new ParameterWriteRequestDto[]{
                    new ParameterWriteRequestDto("Out8", "gain", -60.01, false),
                    new ParameterWriteRequestDto("Out8", "gain", 12.01, false),
                    new ParameterWriteRequestDto("Out8", "delay", -0.01, false),
                    new ParameterWriteRequestDto("Out8", "delay", 680.01, false),
                    new ParameterWriteRequestDto("Out8", "gain", true, false),
                    new ParameterWriteRequestDto("Out8", "delay", false, false),
                    new ParameterWriteRequestDto("Out8", "mute", 1, false),
                    new ParameterWriteRequestDto("Out8", "phase", 0, false),
                    new ParameterWriteRequestDto("missing", "gain", 0, false),
                    new ParameterWriteRequestDto("Out8", "peq", 0, false)}) {
                assertRejected(peer.writer().write(request), "invalid_input");
            }
            peer.awaitScript();
        }
    }

    @Test
    void acknowledgedGainReportsRequestedAndNormalizedValuesWithoutReadback() throws Exception {
        try (Peer peer = new Peer("FIR408 V0113P", (socket, input, output) -> {
            assertControl(read(input), 0x34, 11, 157);
            ack(output);
            assertNoRequest(socket, input, output);
        })) {
            ParameterWriteResultDto result = peer.writer().write(
                    new ParameterWriteRequestDto("Out8", "gain", -12.34, false));

            assertEquals(ParameterWriteStatus.ACKNOWLEDGED, result.status());
            assertEquals("out8", result.channelId());
            assertEquals(-12.34, result.requestedValue());
            assertEquals(-12.3, (Double) result.normalizedValue(), 1e-9);
            assertTrue(result.acknowledged());
            assertEquals(Boolean.TRUE, result.transmitted());
            assertNull(result.readback());
            assertNull(result.errorCode());
            peer.awaitScript();
        }
    }

    @Test
    void repeatedMuteStillRequiresItsOwnWireAck() throws Exception {
        try (Peer peer = new Peer("FIR408 V0113P", (socket, input, output) -> {
            assertControl(read(input), 0x35, 11, 0);
            ack(output);
        })) {
            peer.controller.state().markMuted(DspChannel.OUT_8, false, "test");

            ParameterWriteResultDto result = peer.writer().write(
                    new ParameterWriteRequestDto("Out8", "mute", false, false));

            assertEquals(ParameterWriteStatus.ACKNOWLEDGED, result.status());
            assertTrue(result.acknowledged());
            assertEquals(Boolean.TRUE, result.transmitted());
            peer.awaitScript();
        }
    }

    @Test
    void normalizationUsesPiecewiseGainAndNinetySixthMillisecondDelay() throws Exception {
        try (Peer peer = new Peer("FIR408 V0113P", (socket, input, output) -> {
            assertControl(read(input), 0x34, 11, 79);
            ack(output);
            assertControl(read(input), 0x34, 11, 80);
            ack(output);
            assertControl(read(input), 0x38, 11, 97);
            ack(output);
        })) {
            assertEquals(-20.5, (Double) peer.writer().write(
                    new ParameterWriteRequestDto("Out8", "gain", -20.26, false)).normalizedValue(), 1e-9);
            assertEquals(-20.0, (Double) peer.writer().write(
                    new ParameterWriteRequestDto("Out8", "gain", -19.96, false)).normalizedValue(), 1e-9);
            assertEquals(97.0 / 96.0, (Double) peer.writer().write(
                    new ParameterWriteRequestDto("Out8", "delay", 1.007, false)).normalizedValue(), 1e-9);
            peer.awaitScript();
        }
    }

    @Test
    void v0104DelayUsesEditorTruncationForBothWritePaths() throws Exception {
        try (Peer peer = new Peer("DSP408 V0104", "auto", (socket, input, output) -> {
            assertControl(read(input), 0x38, 11, 96);
            ack(output);
            assertBlockRead(read(input), 0x1C);
            block(output, 0x1C, 4, 96);
            assertControl(read(input), 0x38, 11, 1535);
            ack(output);
        })) {
            var result = peer.writer().write(new ParameterWriteRequestDto("Out8", "delay", 1.007, true));
            assertEquals(ParameterWriteStatus.VERIFIED, result.status());
            assertEquals(1.0, (Double) result.normalizedValue());
            assertEquals(1.0, (Double) result.readback().value());

            peer.controller.setDelay(DspChannel.OUT_8, 15.999);
            var channel = peer.controller.state().channel(DspChannel.OUT_8);
            assertEquals(1535.0 / 96.0, channel.delayMs());
            assertFalse(channel.delayConfirmedFromDevice());
            peer.awaitScript();
        }
    }

    @Test
    void verifiedRequiresFreshRawReadbackInsteadOfOptimisticCachedState() throws Exception {
        try (Peer peer = new Peer("FIR408 V0113P", (socket, input, output) -> {
            assertControl(read(input), 0x34, 11, 157);
            ack(output);
            assertBlockRead(read(input), 0x1C);
            block(output, 0x1C, 24, 157);
        })) {
            peer.controller.state().storeBlock(0x1C, new byte[50]);
            long oldRevision = peer.controller.state().blockRevision(0x1C);

            ParameterWriteResultDto result = peer.writer().write(
                    new ParameterWriteRequestDto("Out8", "gain", -12.34));

            assertEquals(ParameterWriteStatus.VERIFIED, result.status());
            assertTrue(result.acknowledged());
            assertEquals(Boolean.TRUE, result.transmitted());
            assertNotNull(result.readback());
            assertEquals(-12.3, (Double) result.readback().value(), 1e-9);
            assertEquals("1C", result.readback().blockIndex());
            assertTrue(result.readback().receiveRevision() > oldRevision);
            assertTrue(result.readback().observedAtEpochMs() > 0);
            peer.awaitScript();
        }
    }

    @Test
    void differentFreshReadbackIsUncertainAndRetainsTheAck() throws Exception {
        try (Peer peer = new Peer("FIR408 V0113P", (socket, input, output) -> {
            assertControl(read(input), 0x34, 11, 157);
            ack(output);
            assertBlockRead(read(input), 0x1C);
            block(output, 0x1C, 24, 180);
        })) {
            ParameterWriteResultDto result = peer.writer().write(
                    new ParameterWriteRequestDto("Out8", "gain", -12.3));

            assertEquals(ParameterWriteStatus.UNCERTAIN, result.status());
            assertEquals("readback_mismatch", result.errorCode());
            assertTrue(result.acknowledged());
            assertEquals(Boolean.TRUE, result.transmitted());
            assertEquals(-10.0, (Double) result.readback().value(), 1e-9);
            peer.awaitScript();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void missingAckIsUncertainAndNeverReplaysTheWrite(boolean interactive) throws Exception {
        try (Peer peer = new Peer("FIR408 V0113P", (socket, input, output) -> {
            assertControl(read(input), 0x34, 11, 157);
            assertThrows(EOFException.class, () -> DspFrameCodec.readFrame(input));
        })) {
            ParameterWriteResultDto result = interactive ? interactive(peer.writer(), false) : peer.writer().write(
                    new ParameterWriteRequestDto("Out8", "gain", -12.3, false));

            assertEquals(ParameterWriteStatus.UNCERTAIN, result.status());
            assertEquals("write_failed", result.errorCode());
            assertFalse(result.acknowledged());
            assertNull(result.transmitted());
            assertNull(result.readback());
            peer.awaitScript();
        }
    }

    @Test
    void readbackDisconnectIsUncertainWithKnownAcknowledgement() throws Exception {
        try (Peer peer = new Peer("FIR408 V0113P", (socket, input, output) -> {
            assertControl(read(input), 0x34, 11, 157);
            ack(output);
            assertBlockRead(read(input), 0x1C);
            socket.close();
        })) {
            ParameterWriteResultDto result = peer.writer().write(
                    new ParameterWriteRequestDto("Out8", "gain", -12.3));

            assertEquals(ParameterWriteStatus.UNCERTAIN, result.status());
            assertEquals("readback_failed", result.errorCode());
            assertTrue(result.acknowledged());
            assertEquals(Boolean.TRUE, result.transmitted());
            assertNull(result.readback());
            peer.awaitScript();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void metersStayPausedAcrossBothTheWriteAndFreshReadback(boolean interactive) throws Exception {
        AtomicReference<DspController> controller = new AtomicReference<>();
        try (Peer peer = new Peer("FIR408 V0113P", (socket, input, output) -> {
            assertControl(read(input), 0x34, 11, 157);
            assertFalse(controller.get().trafficSnapshot().centralMeterPolling());
            ack(output);
            assertBlockRead(read(input), 0x1C);
            assertFalse(controller.get().trafficSnapshot().centralMeterPolling());
            block(output, 0x1C, 24, 157);
        })) {
            controller.set(peer.controller);
            peer.controller.startMeterPolling(60_000);
            DspParameterWrites writer = new DspParameterWrites(peer.controller,
                    new DspTransactionCoordinator(peer.controller, () -> peer.controller.startMeterPolling(60_000)),
                    () -> "test-dsp");

            assertEquals(ParameterWriteStatus.VERIFIED, (interactive ? interactive(writer, true) : writer.write(
                    new ParameterWriteRequestDto("Out8", "gain", -12.3))).status());
            assertTrue(peer.controller.trafficSnapshot().centralMeterPolling());
            peer.awaitScript();
        }
    }

    @Test
    void connectionLostAfterKnownAckRetainsAcknowledgementAndCannotVerify() throws Exception {
        CountDownLatch written = new CountDownLatch(1);
        CountDownLatch sendAck = new CountDownLatch(1);
        CountDownLatch closed = new CountDownLatch(1);
        try (Peer peer = new Peer("FIR408 V0113P", (socket, input, output) -> {
            assertControl(read(input), 0x34, 11, 157);
            written.countDown();
            assertTrue(sendAck.await(3, TimeUnit.SECONDS));
            ack(output);
            // The next transmitted command proves that the gain ACK was consumed.
            assertEquals(0x3D, command(read(input)));
            socket.close();
            closed.countDown();
        }); ExecutorService writers = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                var result = writers.submit(() -> peer.writer().write(
                        new ParameterWriteRequestDto("Out8", "gain", -12.3)));
                assertTrue(written.await(2, TimeUnit.SECONDS));
                fill(writers, peer.controller, 1);
                await(() -> peer.controller.trafficSnapshot().pendingCommands() == 1);
                synchronized (peer.controller.state()) {
                    sendAck.countDown();
                    assertTrue(closed.await(2, TimeUnit.SECONDS));
                    await(() -> !peer.controller.isConnected());
                }

                ParameterWriteResultDto outcome = result.get(2, TimeUnit.SECONDS);
                assertEquals(ParameterWriteStatus.UNCERTAIN, outcome.status());
                assertTrue(outcome.acknowledged());
                assertEquals(Boolean.TRUE, outcome.transmitted());
                assertNull(outcome.readback());
                peer.awaitScript();
            } finally {
                sendAck.countDown();
                peer.controller.close();
            }
        }
    }

    @Test
    void fullQueueRejectsWriteDefinitelyBeforeTransmission() throws Exception {
        CountDownLatch active = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (Peer peer = new Peer("FIR408 V0113P", (socket, input, output) -> {
            assertEquals(0x3D, command(read(input)));
            active.countDown();
            assertTrue(release.await(3, TimeUnit.SECONDS));
        }); ExecutorService fillers = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                fill(fillers, peer.controller, 1);
                assertTrue(active.await(2, TimeUnit.SECONDS));
                fill(fillers, peer.controller, 64);
                await(() -> peer.controller.trafficSnapshot().pendingCommands() == 64);

                ParameterWriteResultDto result = peer.writer().write(
                        new ParameterWriteRequestDto("Out8", "gain", -12.3, false));

                assertRejected(result, "dsp_overloaded");
                assertTrue(peer.controller.isConnected());
                assertEquals(64, peer.controller.trafficSnapshot().pendingCommands());
            } finally {
                release.countDown();
                peer.controller.close();
            }
        }
    }

    @Test
    void fullQueueAfterAckMakesReadbackUncertainInsteadOfRejectingTheWrite() throws Exception {
        CountDownLatch written = new CountDownLatch(1);
        CountDownLatch sendAck = new CountDownLatch(1);
        CountDownLatch nextActive = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (Peer peer = new Peer("FIR408 V0113P", (socket, input, output) -> {
            assertControl(read(input), 0x34, 11, 157);
            written.countDown();
            assertTrue(sendAck.await(3, TimeUnit.SECONDS));
            ack(output);
            assertEquals(0x3D, command(read(input)));
            nextActive.countDown();
            assertTrue(release.await(3, TimeUnit.SECONDS));
        }); ExecutorService fillers = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                CompletableFuture<ParameterWriteResultDto> write = CompletableFuture.supplyAsync(() ->
                        peer.writer().write(new ParameterWriteRequestDto("Out8", "gain", -12.3)));
                assertTrue(written.await(2, TimeUnit.SECONDS));
                fill(fillers, peer.controller, 64);
                await(() -> peer.controller.trafficSnapshot().pendingCommands() == 64);

                // Hold state publication in this test after ACK routing, while
                // legacy commands fill the real queue before readback admission.
                synchronized (peer.controller.state()) {
                    sendAck.countDown();
                    assertTrue(nextActive.await(2, TimeUnit.SECONDS));
                    fill(fillers, peer.controller, 1);
                    await(() -> peer.controller.trafficSnapshot().pendingCommands() == 64);
                }

                ParameterWriteResultDto result = write.get(2, TimeUnit.SECONDS);
                assertEquals(ParameterWriteStatus.UNCERTAIN, result.status());
                assertEquals("dsp_overloaded", result.errorCode());
                assertTrue(result.acknowledged());
                assertEquals(Boolean.TRUE, result.transmitted());
                assertNull(result.readback());
                assertTrue(peer.controller.isConnected());
            } finally {
                sendAck.countDown();
                release.countDown();
                peer.controller.close();
            }
        }
    }

    @Test
    void supersededPendingWriteIsDefinitelyRejectedWithoutClaimingAnAck() throws Exception {
        CountDownLatch active = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (Peer peer = new Peer("FIR408 V0113P", (socket, input, output) -> {
            assertEquals(0x3D, command(read(input)));
            active.countDown();
            assertTrue(release.await(3, TimeUnit.SECONDS));
            ack(output);
            assertControl(read(input), 0x36, 11, 1);
            ack(output);
        }); ExecutorService writers = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                fill(writers, peer.controller, 1);
                assertTrue(active.await(2, TimeUnit.SECONDS));
                var first = writers.submit(() -> peer.writer().write(
                        new ParameterWriteRequestDto("Out8", "phase", false, false)));
                await(() -> peer.controller.trafficSnapshot().pendingCommands() == 1);
                var second = writers.submit(() -> peer.writer().write(
                        new ParameterWriteRequestDto("Out8", "phase", true, false)));

                ParameterWriteResultDto superseded = assertDoesNotThrow(() -> first.get(2, TimeUnit.SECONDS));
                assertRejected(superseded, "write_superseded");
                assertEquals(1, peer.controller.trafficSnapshot().pendingCommands());
                release.countDown();
                assertEquals(ParameterWriteStatus.ACKNOWLEDGED, second.get(2, TimeUnit.SECONDS).status());
                peer.awaitScript();
            } finally {
                release.countDown();
                peer.controller.close();
            }
        }
    }

    @Test
    void operationAdmissionIsBoundedWhileLegacyTransactionHoldsTheCoordinator() throws Exception {
        CountDownLatch storeActive = new CountDownLatch(1);
        CountDownLatch releaseStore = new CountDownLatch(1);
        try (Peer peer = new Peer("FIR408 V0113P", (socket, input, output) -> {
            // Store has the existing ten-second response budget, giving the
            // concurrent producers a bounded test window without arbitrary sleeps.
            assertEquals(0x21, command(read(input)));
            storeActive.countDown();
            assertTrue(releaseStore.await(5, TimeUnit.SECONDS));
            ack(output);
            Set<Integer> received = new HashSet<>();
            for (int index = 0; index < 65; index++) {
                DspFrameCodec.DecodedFrame frame = read(input);
                assertEquals(0x34, command(frame));
                assertEquals(11, frame.payload()[4] & 0xFF);
                int raw = (frame.payload()[5] & 0xFF) | ((frame.payload()[6] & 0xFF) << 8);
                assertTrue(raw >= 0 && raw <= 64, "Only admitted request markers may reach the peer");
                assertTrue(received.add(raw), "Each admitted write reaches the peer once");
                ack(output);
            }
            assertEquals(65, received.size());
            assertControl(read(input), 0x34, 11, 157);
            ack(output);
        }); ExecutorService producers = Executors.newFixedThreadPool(2)) {
            DspTransactionCoordinator coordinator = new DspTransactionCoordinator(peer.controller, () -> { });
            DspParameterWrites writer = new DspParameterWrites(peer.controller, coordinator, () -> "test-dsp");
            List<Thread> waiting = new ArrayList<>();
            List<CompletableFuture<ParameterWriteResultDto>> outcomes = new ArrayList<>();
            try {
                var legacyStore = producers.submit(() -> coordinator.withMetersPaused(() -> {
                    peer.controller.storePreset(1);
                    return null;
                }));
                assertTrue(storeActive.await(2, TimeUnit.SECONDS));
                for (int index = 0; index < 65; index++) {
                    double requested = -60.0 + index * 0.5;
                    CompletableFuture<ParameterWriteResultDto> outcome = new CompletableFuture<>();
                    outcomes.add(outcome);
                    // Platform callers avoid Java 21 virtual-thread carrier
                    // starvation while all producers contend on one monitor.
                    Thread thread = Thread.ofPlatform().name("parameter-admission-" + index).unstarted(() -> {
                        try {
                            outcome.complete(writer.write(new ParameterWriteRequestDto("Out8", "gain", requested, false)));
                        } catch (Throwable failure) {
                            outcome.completeExceptionally(failure);
                        }
                    });
                    waiting.add(thread);
                    thread.start();
                }
                // A parked/blocked thread alone can mean initialization before
                // admission. Require every producer to have acquired its permit
                // and reached the actual shared transaction monitor.
                await(() -> waiting.stream().allMatch(thread -> (thread.getState() == Thread.State.BLOCKED || thread.getState() == Thread.State.WAITING)
                        && java.util.Arrays.stream(thread.getStackTrace()).anyMatch(frame ->
                        frame.getClassName().equals(DspTransactionCoordinator.class.getName())
                                && frame.getMethodName().equals("withMetersPaused"))));

                var excess = producers.submit(() -> writer.write(
                        new ParameterWriteRequestDto("Out8", "gain", 12.0, false)));
                ParameterWriteResultDto rejected = assertDoesNotThrow(() -> excess.get(1, TimeUnit.SECONDS),
                        "A full operation admission limit must reject without waiting for the legacy transaction");
                assertRejected(rejected, "dsp_overloaded");
                assertRejected(writer.writeInteractive(new ParameterWriteRequestDto("out8", "gain", -12.3, false)), "dsp_busy");
                assertEquals("test-dsp", rejected.dspId());
                assertEquals("out8", rejected.channelId());
                assertEquals(0, peer.controller.trafficSnapshot().pendingCommands(),
                        "Waiting runtime operations have not entered the transport queue");

                releaseStore.countDown();
                legacyStore.get(3, TimeUnit.SECONDS);
                Set<String> requestIds = new HashSet<>();
                for (CompletableFuture<ParameterWriteResultDto> outcome : outcomes) {
                    ParameterWriteResultDto result = outcome.get(3, TimeUnit.SECONDS);
                    assertEquals(ParameterWriteStatus.ACKNOWLEDGED, result.status());
                    assertTrue(result.acknowledged());
                    assertEquals(Boolean.TRUE, result.transmitted());
                    assertTrue(requestIds.add(result.requestId()));
                }
                assertEquals(65, requestIds.size());
                assertEquals(ParameterWriteStatus.ACKNOWLEDGED, writer.write(
                        new ParameterWriteRequestDto("Out8", "gain", -12.3, false)).status());
                peer.awaitScript();
            } finally {
                releaseStore.countDown();
                peer.controller.close();
                for (Thread thread : waiting) thread.join(3_000);
            }
        }
    }

    @Test
    void unexpectedProgrammingFailuresReleaseOperationAdmissionAndRemainExceptions() {
        DspController controller = new DspController();
        AtomicInteger calls = new AtomicInteger();
        DspParameterWrites writer = new DspParameterWrites(controller,
                new DspTransactionCoordinator(controller, () -> { }), () -> {
                    if (calls.incrementAndGet() <= 65) throw new IllegalStateException("Test identity supplier failure");
                    return "test-dsp";
                });

        for (int index = 0; index < 65; index++) {
            assertThrows(IllegalStateException.class, () -> writer.write(
                    new ParameterWriteRequestDto("Out8", "gain", -12.3, false)));
        }
        assertRejected(writer.write(new ParameterWriteRequestDto("Out8", "gain", -12.3, false)),
                "dsp_not_connected");
    }

    @Test
    void disconnectDuringMeterRestorationPreservesAckAndVerifiedReadback() throws Exception {
        for (boolean verify : new boolean[]{false, true}) {
            try (Peer peer = new Peer("FIR408 V0113P", (socket, input, output) -> {
                assertControl(read(input), 0x34, 11, 157);
                ack(output);
                if (verify) {
                    var request = read(input);
                    assertEquals(0x27, command(request));
                    assertEquals(0x1C, request.payload()[4] & 255);
                    block(output, 0x1C, 24, 157);
                }
            })) {
                peer.controller.startMeterPolling(60_000);
                var transactions = new DspTransactionCoordinator(peer.controller, () -> {
                    // Disconnect after the coordinator's connectivity check but
                    // before the real runtime restart obtains its client.
                    peer.controller.close();
                    peer.controller.startMeterPolling(60_000);
                });
                var writer = new DspParameterWrites(peer.controller, transactions, () -> "test-dsp");
                var result = writer.write(new ParameterWriteRequestDto("out8", "gain", -12.3, verify));
                peer.awaitScript();
                assertEquals(verify ? ParameterWriteStatus.VERIFIED : ParameterWriteStatus.ACKNOWLEDGED,
                        result.status());
                assertTrue(result.acknowledged());
                assertEquals(Boolean.TRUE, result.transmitted());
                if (verify) assertEquals(-12.3, result.readback().value());
                assertFalse(peer.controller.isConnected());
            }
        }
    }

    @Test
    void disconnectDuringMeterRestorationPreservesTheOriginalOperationFailure() throws Exception {
        try (Peer peer = new Peer("FIR408 V0113P", (socket, input, output) -> { })) {
            peer.controller.startMeterPolling(60_000);
            var transactions = new DspTransactionCoordinator(peer.controller, () -> {
                peer.controller.close();
                peer.controller.startMeterPolling(60_000);
            });
            IOException expected = new IOException("Original operation failure");
            IOException actual = assertThrows(IOException.class,
                    () -> transactions.withMetersPaused(() -> { throw expected; }));
            org.junit.jupiter.api.Assertions.assertSame(expected, actual);
        }
    }

    @Test
    void meterRestorationStillPropagatesProgrammingErrors() throws Exception {
        try (Peer peer = new Peer("FIR408 V0113P", (socket, input, output) -> {
            assertControl(read(input), 0x34, 11, 157);
            ack(output);
        })) {
            peer.controller.startMeterPolling(60_000);
            var transactions = new DspTransactionCoordinator(peer.controller,
                    () -> { throw new IllegalStateException("Programming failure"); });
            var writer = new DspParameterWrites(peer.controller, transactions, () -> "test-dsp");
            assertEquals("Programming failure", assertThrows(IllegalStateException.class,
                    () -> writer.write(new ParameterWriteRequestDto("out8", "gain", -12.3, false))).getMessage());
            peer.awaitScript();
        }
    }

    private static void fill(ExecutorService executor, DspController controller, int count) {
        for (int index = 0; index < count; index++) {
            executor.submit(() -> {
                try {
                    // Channel-name writes have no coalescing key.
                    controller.setChannelName(DspChannel.OUT_1, "queued");
                } catch (IOException | IllegalStateException expectedOnCleanup) {
                    // Closing the isolated session releases intentionally blocked callers.
                }
            });
        }
    }

    private static void await(BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(1);
        assertTrue(condition.getAsBoolean(), "Fake-peer producers did not fill the bounded queue");
    }

    private static void assertRejected(ParameterWriteResultDto result, String errorCode) {
        assertEquals(ParameterWriteStatus.REJECTED, result.status());
        assertEquals(errorCode, result.errorCode());
        assertFalse(result.acknowledged());
        assertEquals(Boolean.FALSE, result.transmitted());
        assertNull(result.readback());
    }

    private static DspParameterWrites writes(DspController controller) {
        return new DspParameterWrites(controller,
                new DspTransactionCoordinator(controller, () -> { }), () -> "test-dsp");
    }

    private static void assertControl(DspFrameCodec.DecodedFrame frame, int command, int channel, int raw) {
        assertEquals(command, command(frame));
        assertEquals(channel, frame.payload()[4] & 0xFF);
        int actual = frame.payload()[5] & 0xFF;
        if (frame.payload().length > 6) actual |= (frame.payload()[6] & 0xFF) << 8;
        assertEquals(raw, actual);
    }

    private static void assertBlockRead(DspFrameCodec.DecodedFrame frame, int index) {
        assertEquals(0x27, command(frame));
        assertEquals(index, frame.payload()[4] & 0xFF);
    }

    private static void assertNoRequest(Socket socket, PushbackInputStream input, OutputStream output)
            throws Exception {
        socket.setSoTimeout(300);
        assertThrows(SocketTimeoutException.class, () -> read(input), "Preflight must have no wire effects");
    }

    private static void block(OutputStream output, int index, int offset, int raw) throws Exception {
        byte[] payload = new byte[55];
        payload[0] = 1;
        payload[2] = 52;
        payload[3] = 0x24;
        payload[4] = (byte) index;
        payload[5 + offset] = (byte) raw;
        payload[6 + offset] = (byte) (raw >> 8);
        send(output, payload);
    }

    @Test
    void v0104DirectGainWritePublishesTheQuantizedGain() throws Exception {
        byte[] expected = {0, 1, 4, 0x34, 11, 79, 0};
        try (Peer peer = new Peer("DSP408 V0104", "auto", (socket, input, output) -> {
            assertArrayEquals(expected, read(input).payload());
            send(output, new byte[]{1, 0, 1, 1});
        })) {
            peer.controller.setGain(DspChannel.OUT_8, -20.4);
            var channel = peer.controller.state().channel(DspChannel.OUT_8);
            assertEquals(-20.5, channel.gainDb());
            assertFalse(channel.gainConfirmedFromDevice());
            peer.awaitScript();
        }
    }

    @ParameterizedTest
    @CsvSource({
            "DSP408 V0104, -70.0, 0, -60.0", "DSP408 V0104, -59.99, 1, -59.5",
            "DSP408 V0104, -20.9, 79, -20.5", "DSP408 V0104, -20.4, 80, -20.0",
            "DSP408 V0104, -6.29, 218, -6.2", "DSP408 V0104, -6.2, 218, -6.2",
            "DSP408 V0104, 2.0, 280, 0.0", "FIR408 V0113P, -20.9, 79, -20.5"
    })
    void matrixGainResponseMatchesTheWireAndTheCachedValue(String identity, double requestedDb,
                                                            int raw, double cachedDb) throws Exception {
        byte[] expected = {0, 1, 5, 0x41, 11, 3, (byte) raw, (byte) (raw >>> 8)};
        try (Peer peer = new Peer(identity, "auto", (socket, input, output) -> {
            assertArrayEquals(expected, read(input).payload());
            send(output, new byte[]{1, 0, 1, 1});
        })) {
            var routing = new DspChannelRoutingCommands(peer.controller, new DspRuntimeDtoMapper(peer.controller));
            var result = routing.setMatrixCrosspointGain("Out8", "InD", requestedDb);
            assertArrayEquals(expected, HexFormat.ofDelimiter(" ").parseHex(result.payloadHex()));
            var crosspoint = peer.controller.state().matrixOutput(DspChannel.OUT_8);
            assertEquals(cachedDb, crosspoint.crosspointGain(DspChannel.IN_D), 1e-12);
            assertFalse(crosspoint.crosspointGainConfirmedFromDevice(DspChannel.IN_D));
            peer.awaitScript();
        }
    }

    @Test
    void v0104PeqDebugPayloadMatchesTheCompleteAndPartialWrites() throws Exception {
        byte[] initial = {0, 1, 10, 0x33, 0, 7, 120, 0, (byte) 170, 0, 21, 0, 1};
        byte[] updated = {0, 1, 10, 0x33, 0, 7, 120, 0, (byte) 200, 0, 21, 0, 1};
        try (Peer peer = new Peer("DSP408 V0104", "auto", (socket, input, output) -> {
            assertArrayEquals(initial, read(input).payload());
            send(output, new byte[]{1, 0, 1, 1});
            assertArrayEquals(updated, read(input).payload());
            send(output, new byte[]{1, 0, 1, 1});
        })) {
            var filters = new DspFilterCommands(peer.controller, new DspRuntimeDtoMapper(peer.controller));
            var hex = HexFormat.ofDelimiter(" ");
            assertArrayEquals(initial, hex.parseHex(filters.setInputPeq("InA", 8, "Peak", 1000, 1.30, 0, true)
                    .payloadHex()));
            assertArrayEquals(updated, hex.parseHex(filters.setInputPeqFrequency("InA", 8, 2000).payloadHex()));
            peer.awaitScript();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void v0104StoreVerifiesTheSelectedDirectoryEntryAndIgnoresOtherReplies(boolean completionAck) throws Exception {
        try (Peer peer = new Peer("DSP408 V0104", "auto", (socket, input, output) -> {
            acknowledgePresetStore(input, output, 20, " Room Setup", completionAck);
            assertArrayEquals(new byte[]{0, 1, 1, 0x22}, read(input).payload());
            send(output, new byte[]{1, 0, 1, 0x22});
            send(output, presetFlags(19));

            assertArrayEquals(new byte[]{0, 1, 2, 0x29, 19}, read(input).payload());
            send(output, presetNameResponse(18, "wrong slot"));
            send(output, new byte[]{1, 0, 2, 0x29, 19});
            send(output, presetNameResponse(19, " Room Setup"));
            assertNoRequest(socket, input, output);
        })) {
            var result = presetManager(peer.controller).store("U20", " Room Setup ");
            assertEquals("U20", result.slot());
            assertEquals(" Room Setup", result.confirmedName());
            assertTrue(result.confirmedFromDevice());
            peer.awaitScript();
        }
    }

    @Test
    void v0104StoreDoesNotConfirmUnavailableSlot() throws Exception {
        try (Peer peer = new Peer("DSP408 V0104", "auto", (socket, input, output) -> {
            acknowledgePresetStore(input, output, 1, "Room Setup", true);
            assertArrayEquals(new byte[]{0, 1, 1, 0x22}, read(input).payload());
            send(output, presetFlags(1));
            assertNoRequest(socket, input, output);
        })) {
            var error = assertThrows(IllegalStateException.class,
                    () -> presetManager(peer.controller).store("U01", "Room Setup"));
            assertTrue(error.getMessage().contains("missing"), error::getMessage);
            peer.awaitScript();
        }
    }

    @Test
    void v0104StoreDoesNotConfirmStaleNameOrRepeatTheFlashWrite() throws Exception {
        try (Peer peer = new Peer("DSP408 V0104", "auto", (socket, input, output) -> {
            acknowledgePresetStore(input, output, 1, "Room Setup", true);
            assertArrayEquals(new byte[]{0, 1, 1, 0x22}, read(input).payload());
            send(output, presetFlags(0));
            assertArrayEquals(new byte[]{0, 1, 2, 0x29, 0}, read(input).payload());
            send(output, presetNameResponse(0, "Old Name"));
            assertNoRequest(socket, input, output);
        })) {
            var error = assertThrows(IllegalStateException.class,
                    () -> presetManager(peer.controller).store("U01", "Room Setup"));
            assertTrue(error.getMessage().contains("Old Name"), error::getMessage);
            peer.awaitScript();
        }
    }

    @Test
    void firRejectsU20AndItsZeroBasedDirectoryIndexBeforeSending() throws Exception {
        try (Peer peer = new Peer("FIR408 V0113P", (socket, input, output) -> assertNoRequest(socket, input, output))) {
            var presets = presetManager(peer.controller);
            assertThrows(IllegalArgumentException.class, () -> presets.load("U20"));
            assertThrows(IllegalArgumentException.class, () -> presets.store("U20", "Hall"));
            assertThrows(IllegalArgumentException.class, () -> presets.readName(19));
            peer.awaitScript();
        }
    }

    @Test
    void firStoreStopsBeforeFlashWhenTheDetailedNameAckIdentifiesAnotherActiveSlot() throws Exception {
        var hex = HexFormat.of();
        try (Peer peer = new Peer("FIR408 V0113P", (socket, input, output) -> {
            byte[] name = read(input).payload();
            assertEquals(0x26, name[3]);
            byte[] extendedAck = hex.parseHex("0100100102" + hex.formatHex(name, 4, 18));
            send(output, extendedAck);
            assertArrayEquals(hex.parseHex("00010114"), read(input).payload());
            send(output, hex.parseHex("0100021401"));
            assertNoRequest(socket, input, output);
        })) {
            var error = assertThrows(IllegalStateException.class,
                    () -> presetManager(peer.controller).store("U19", "Room"));
            assertTrue(error.getMessage().contains("active slot"), error::getMessage);
            peer.awaitScript();
        }
    }

    @Test
    void firStoreConfirmsOccupiedU19AfterTheDelayedFlashAck() throws Exception {
        var hex = HexFormat.of();
        try (Peer peer = new Peer("FIR408 V0113P", (socket, input, output) -> {
            assertArrayEquals(hex.parseHex("00010f262075736572313920202020202020"), read(input).payload());
            send(output, hex.parseHex("01001001142075736572313920202020202020"));
            send(output, hex.parseHex("01001001012075736572313920202020202020"));
            assertArrayEquals(hex.parseHex("00010114"), read(input).payload());
            send(output, hex.parseHex("0100021401"));
            assertArrayEquals(hex.parseHex("0001022113"), read(input).payload());
            Thread.sleep(8_100);
            ack(output);
            acknowledgeFirPresetCompletion(input, output);
            // Ignore a 20-flag reply followed by the captured 19-flag directory.
            send(output, presetFlags(0));
            send(output, hex.parseHex("01001422ff0000000000000000000000000000000000ff"));
            assertArrayEquals(hex.parseHex("0001022912"), read(input).payload());
            send(output, presetNameResponse(0x11, " user19"));
            send(output, hex.parseHex("01001029122075736572313920202020202020"));
            assertBlockRead(read(input), 0);
            sendActivePresetName(output, " user19");
            assertArrayEquals(hex.parseHex("00010114"), read(input).payload());
            send(output, hex.parseHex("0100021413"));
            assertNoRequest(socket, input, output);
        })) {
            var result = presetManager(peer.controller).store("U19", " user19 ");
            assertTrue(result.confirmedFromDevice());
            assertEquals("U19", result.slot());
            assertEquals(" user19", result.confirmedName());
            assertEquals(" user19", DspPresetManager.decodeCurrentName(peer.controller.state().getBlock(0)));
            peer.awaitScript();
        }
    }

    @Test
    void v0104RecallRejectsAnAckWhenTheActiveSelectorStillNamesAnotherSlot() throws Exception {
        try (Peer peer = new Peer("DSP408 V0104", "auto", (socket, input, output) -> {
            assertArrayEquals(new byte[]{0, 1, 2, 0x20, 20}, read(input).payload());
            ack(output);
            var request = read(input);
            if (command(request) == 0x14) {
                assertArrayEquals(new byte[]{0, 1, 1, 0x14}, request.payload());
                send(output, new byte[]{1, 0, 2, 0x14, 1});
            } else {
                answerV0104PresetDump(input, output, request);
            }
            assertNoRequest(socket, input, output);
        })) {
            var error = assertThrows(IOException.class, () -> presetManager(peer.controller).load("U20"));
            assertTrue(error.getMessage().contains("U20"), error::getMessage);
            peer.awaitScript();
        }
    }

    @ParameterizedTest
    @CsvSource({
            "false, user19, 19, missing",
            "true, Old Name, 19, Old Name",
            "true, user19, 18, Active preset slot was 18"
    })
    void firStoreRejectsUnconfirmedReadbackWithoutReplayingFlash(boolean occupied, String directoryName,
                                                               int activeSlot, String expectedError) throws Exception {
        var hex = HexFormat.of();
        try (Peer peer = new Peer("FIR408 V0113P", (socket, input, output) -> {
            assertArrayEquals(hex.parseHex("00010f267573657231392020202020202020"), read(input).payload());
            ack(output);
            assertArrayEquals(hex.parseHex("0001022113"), read(input).payload());
            ack(output);
            socket.setSoTimeout(10_000);
            byte[] next = read(input).payload();
            if (next[3] == 0x27) {
                // The active name already changed at 0x26, even if the target directory did not.
                assertArrayEquals(hex.parseHex("0001022700"), next);
                sendActivePresetName(output, "user19");
            } else {
                assertArrayEquals(hex.parseHex("00010112"), next);
                ack(output);
                assertArrayEquals(hex.parseHex("00010122"), read(input).payload());
                send(output, hex.parseHex(occupied
                        ? "01001422ff0000000000000000000000000000000000ff"
                        : "01001422ff000000000000000000000000000000000000"));
                if (occupied) {
                    assertArrayEquals(hex.parseHex("0001022912"), read(input).payload());
                    send(output, presetNameResponse(0x12, directoryName));
                    if ("user19".equals(directoryName)) {
                        assertBlockRead(read(input), 0);
                        sendActivePresetName(output, "user19");
                        assertArrayEquals(hex.parseHex("00010114"), read(input).payload());
                        send(output, new byte[]{1, 0, 2, 0x14, (byte) activeSlot});
                    }
                }
            }
            assertNoRequest(socket, input, output);
        })) {
            var error = assertThrows(IllegalStateException.class,
                    () -> presetManager(peer.controller).store("U19", "user19"));
            assertTrue(error.getMessage().contains(expectedError), error::getMessage);
            peer.awaitScript();
        }
    }

    @Test
    void v0104RecallInvalidatesTheOldSnapshotWhileWaitingForAck() throws Exception {
        CountDownLatch recalled = new CountDownLatch(1);
        CountDownLatch sendAck = new CountDownLatch(1);
        try (Peer peer = new Peer("DSP408 V0104", "auto", (socket, input, output) -> {
            answerV0104PresetDump(input, output, read(input));
            assertArrayEquals(new byte[]{0, 1, 2, 0x20, 0}, read(input).payload());
            recalled.countDown();
            assertTrue(sendAck.await(2, TimeUnit.SECONDS));
            ack(output);
            assertArrayEquals(new byte[]{0, 1, 1, 0x14}, read(input).payload());
            send(output, new byte[]{1, 0, 1, 0x14});
            send(output, new byte[]{1, 0, 2, 0x14, 0});
            answerV0104PresetDump(input, output, read(input));
        }); ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor()) {
            var controller = peer.controller;
            var transactions = new DspTransactionCoordinator(controller, () -> { });
            var cache = new DspSettingsCache(controller, transactions, () -> { });
            var presets = new DspPresetManager(controller, new DspRuntimeDtoMapper(controller), transactions,
                    cache, () -> "v0104", () -> { }, ignored -> { });
            assertTrue(cache.synchronize("test initialization").ready());

            var result = callers.submit(() -> presets.load("F00"));
            assertTrue(recalled.await(1, TimeUnit.SECONDS));
            try {
                assertFalse(cache.status().ready());
            } finally {
                sendAck.countDown();
            }
            assertEquals("00 01 02 20 00", result.get(4, TimeUnit.SECONDS).payloadHex());
            assertTrue(cache.status().ready());
            assertEquals(29, cache.status().cachedBlockCount());
            peer.awaitScript();
        }
    }

    @Test
    void firStoreDoesNotReplayAnUnacknowledgedFlashWrite() throws Exception {
        var hex = HexFormat.of();
        try (Peer peer = new Peer("FIR408 V0113P", (socket, input, output) -> {
            assertArrayEquals(hex.parseHex("00010f267573657231392020202020202020"), read(input).payload());
            ack(output);
            assertArrayEquals(hex.parseHex("0001022113"), read(input).payload());
            sendActivePresetName(output, "user19");
            socket.setSoTimeout(12_000);
            assertThrows(EOFException.class, () -> read(input));
        })) {
            assertThrows(IOException.class, () -> presetManager(peer.controller).store("U19", "user19"));
            assertFalse(peer.controller.isConnected());
            peer.awaitScript();
        }
    }

    @Test
    void v0104RecallInvalidatesUndoOutsideTheSettingsTransaction() throws Exception {
        try (Peer peer = new Peer("DSP408 V0104", "auto", (socket, input, output) -> {
            assertArrayEquals(new byte[]{0, 1, 2, 0x20, 1}, read(input).payload());
            ack(output);
            assertArrayEquals(new byte[]{0, 1, 1, 0x14}, read(input).payload());
            send(output, new byte[]{1, 0, 2, 0x14, 1});
            answerV0104PresetDump(input, output, read(input));
        }); ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor()) {
            var controller = peer.controller;
            var transactions = new DspTransactionCoordinator(controller, () -> { });
            var cache = new DspSettingsCache(controller, transactions, () -> { });
            AtomicInteger invalidations = new AtomicInteger();
            Runnable invalidateUndo = () -> {
                // Auto-Limit can already hold its monitor while waiting for the settings transaction.
                var autoLimitTransaction = callers.submit(() -> transactions.withMetersPaused(() -> null));
                assertDoesNotThrow(() -> autoLimitTransaction.get(1, TimeUnit.SECONDS));
                invalidations.incrementAndGet();
            };
            var presets = new DspPresetManager(controller, new DspRuntimeDtoMapper(controller), transactions,
                    cache, () -> "v0104", invalidateUndo, ignored -> { });

            presets.load("U01");

            assertEquals(1, invalidations.get());
            peer.awaitScript();
        }
    }

    private static void acknowledgeFirPresetCompletion(PushbackInputStream input, OutputStream output)
            throws Exception {
        assertArrayEquals(new byte[]{0, 1, 1, 0x12}, read(input).payload());
        ack(output);
        assertArrayEquals(new byte[]{0, 1, 1, 0x22}, read(input).payload());
    }

    private static void sendActivePresetName(OutputStream output, String name) throws Exception {
        var block = java.util.Arrays.copyOf(new byte[]{1, 0, 52, 0x24, 0}, 55);
        byte[] ascii = name.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(ascii, 0, block, 7, ascii.length);
        send(output, block);
    }

    private static void answerV0104PresetDump(PushbackInputStream input, OutputStream output,
                                               DspFrameCodec.DecodedFrame request) throws Exception {
        for (int index = 0; index <= 0x1C; index++) {
            assertArrayEquals(new byte[]{0, 1, 2, 0x27, (byte) index}, request.payload());
            int size = index == 0x1C ? 48 : 50;
            send(output, java.util.Arrays.copyOf(new byte[]{1, 0, (byte) (size + 2), 0x24, (byte) index}, size + 5));
            if (index < 0x1C) {
                request = read(input);
            }
        }
    }

    private static DspPresetManager presetManager(DspController controller) {
        var transactions = new DspTransactionCoordinator(controller, () -> { });
        var cache = new DspSettingsCache(controller, transactions, () -> { });
        return new DspPresetManager(controller, new DspRuntimeDtoMapper(controller), transactions,
                cache, () -> "v0104", () -> { }, ignored -> { });
    }

    private static void acknowledgePresetStore(PushbackInputStream input, OutputStream output,
                                               int userSlot, String name, boolean completionAck) throws Exception {
        assertArrayEquals(de.drremote.dsp408controller.core.protocol.DspProtocol.buildPresetName(name),
                read(input).payload());
        ack(output);
        assertArrayEquals(new byte[]{0, 1, 2, 0x21, (byte) userSlot}, read(input).payload());
        ack(output);
        assertArrayEquals(new byte[]{0, 1, 1, 0x12}, read(input).payload());
        if (completionAck) {
            ack(output);
        }
    }

    private static byte[] presetFlags(int availableIndex) {
        var response = java.util.Arrays.copyOf(new byte[]{1, 0, 0x15, 0x22}, 24);
        response[4 + availableIndex] = (byte) 0xFF;
        return response;
    }

    private static byte[] presetNameResponse(int index, String name) {
        var response = java.util.Arrays.copyOf(new byte[]{1, 0, 0x10, 0x29, (byte) index}, 19);
        java.util.Arrays.fill(response, 5, response.length, (byte) 0x20);
        byte[] ascii = name.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(ascii, 0, response, 5, ascii.length);
        return response;
    }

    @Test
    void classicCrossoverApiKeepsThePreviousSlopeWhenBypassHasNoNewSlope() throws Exception {
        var hex = java.util.HexFormat.ofDelimiter(" ");
        byte[] bypass = hex.parseHex("00 01 05 31 04 aa 00 00");
        byte[] enabled = hex.parseHex("00 01 05 31 04 aa 00 13");
        try (Peer peer = new Peer("DSP408 V0104", "auto", (socket, input, output) -> {
            byte[] data = java.util.Arrays.copyOf(new byte[]{1, 0, 52, 0x24, 0x0B}, 55);
            data[51] = (byte) 200;
            data[54] = 19;
            serveClassicOut1Crossover(input, output, data);
            assertArrayEquals(bypass, read(input).payload());
            ack(output);
            data[51] = (byte) 170;
            data[54] = 0;
            serveClassicOut1Crossover(input, output, data);
            serveClassicOut1Crossover(input, output, data);
            assertArrayEquals(enabled, read(input).payload());
            ack(output);
            data[54] = 19;
            serveClassicOut1Crossover(input, output, data);
        })) {
            var controller = peer.controller;
            var filters = new DspFilterCommands(controller, new DspRuntimeDtoMapper(controller));
            var state = controller.state().crossover(DspChannel.OUT_1).lowPass();

            assertArrayEquals(bypass, hex.parseHex(filters.setCrossoverLowPass("Out1", 1000.0, null, true).payloadHex()));
            assertEquals(CrossoverSlope.BS_48, state.slope());
            assertFalse(state.slopeConfirmedFromDevice());
            assertArrayEquals(enabled, hex.parseHex(filters.setCrossoverLowPassBypass("Out1", false).payloadHex()));
            assertEquals(CrossoverSlope.BS_48, state.slope());
            assertTrue(state.slopeConfirmedFromDevice());
            peer.awaitScript();
        }
    }

    private static void serveClassicOut1Crossover(PushbackInputStream input, OutputStream output, byte[] pairBlock)
            throws Exception {
        assertBlockRead(read(input), 0x0B);
        send(output, pairBlock);
        int[] addresses = {678, 782, 886, 990, 1094, 1198, 1302, 1406};
        for (int index = 0; index < addresses.length; index++) {
            int block = addresses[index] / 50;
            int size = block == 0x1C ? 48 : 50;
            assertBlockRead(read(input), block);
            byte[] data = java.util.Arrays.copyOf(new byte[]{1, 0, (byte) (size + 2), 0x24, (byte) block}, size + 5);
            data[addresses[index] % 50 + 5] = (byte) (1 << index);
            send(output, data);
        }
    }

    @Test
    void firLimiterApiUsesTheCurrentBlockAndReturnsTheAcknowledgedPayload() throws Exception {
        var hex = java.util.HexFormat.ofDelimiter(" ");
        byte[] expected = hex.parseHex("00 01 0c 3f 04 06 00 80 01 09 00 07 00 cf 00");
        try (Peer peer = new Peer("FIR408 V0113P", (socket, input, output) -> {
            assertArrayEquals(expected, read(input).payload());
            ack(output);
            assertNoRequest(socket, input, output);
        })) {
            byte[] before = new byte[50];
            before[8] = 6;
            before[14] = 7;
            var state = peer.controller.state();
            state.storeBlock(0x0D, before);
            state.markLimiterFromDevice(DspChannel.OUT_1, 100, 500, 4, 20, "old preset");
            var commands = new DspDynamicsCommands(peer.controller, new DspRuntimeDtoMapper(peer.controller),
                    new DspTransactionCoordinator(peer.controller, () -> { }));

            var result = commands.setLimiter("Out1", 13.5, 385, 10);
            assertArrayEquals(expected, hex.parseHex(result.payloadHex()));
            System.arraycopy(expected, 5, before, 8, 10);
            assertArrayEquals(before, state.getBlock(0x0D));
            assertEquals(7.0, state.limiter(DspChannel.OUT_1).kneeDb());
            peer.awaitScript();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"DSP408 V0104", "DSP408 V0104P"})
    void v0104CrossoverReadsBothOut2BlocksAndRetainsTheBypassFrequency(String firmware) throws Exception {
        byte[] first = java.util.Arrays.copyOf(new byte[]{1, 0, 52, 0x24, 0x0D}, 55);
        first[53] = (byte) 170;
        byte[] second = java.util.Arrays.copyOf(new byte[]{1, 0, 52, 0x24, 0x0E}, 55);
        second[5] = (byte) 200;
        second[7] = 6;
        try (Peer peer = new Peer(firmware, "auto", (socket, input, output) -> {
            assertBlockRead(read(input), 0x0D);
            send(output, first);
            assertBlockRead(read(input), 0x0E);
            send(output, second);
            assertBlockRead(read(input), 0x0D);
            send(output, first);
            assertBlockRead(read(input), 0x0E);
            second[7] = 21;
            send(output, second);
            assertBlockRead(read(input), 0x0D);
            send(output, first);
            assertBlockRead(read(input), 0x0E);
            second[2] = 51;
            send(output, java.util.Arrays.copyOf(second, 54));
        })) {
            var queries = new DspStateQueries(peer.controller, new DspRuntimeDtoMapper(peer.controller));
            var crossover = queries.crossover("out2");
            assertEquals(1000.0, crossover.highPass().frequencyHz());
            assertEquals("BW -18", crossover.highPass().slope());
            assertFalse(crossover.highPass().bypass());
            assertEquals(2000.0, crossover.lowPass().frequencyHz(), 1e-9);
            assertNull(crossover.lowPass().slope());
            assertTrue(crossover.lowPass().bypass());
            assertEquals("DSP408 V0104".equals(firmware), crossover.lanWriteSupported());
            crossover = queries.crossover("out2");
            assertNull(crossover.highPass());
            assertTrue(crossover.lowPass().bypass());
            assertThrows(IOException.class, () -> queries.crossover("out2"));
            peer.awaitScript();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"DSP408 V0104", "FIR408 V0113P"})
    void verifiesRenamedChannelFromAllAddressedNameBlocks(String firmware) throws Exception {
        boolean classic = firmware.startsWith("DSP408");
        DspChannel target = classic ? DspChannel.IN_C : DspChannel.OUT_8;
        int first = classic ? 5 : 0x1A, offset = classic ? 46 : 24;
        try (Peer peer = new Peer(firmware, "auto", (socket, input, output) -> {
            for (String name : java.util.List.of("Old", "Old", "New Name")) {
                if (name.equals("New Name")) {
                    assertArrayEquals(DspProtocol.buildChannelName(target, name), read(input).payload());
                    ack(output);
                }
                byte[] bytes = new byte[100];
                byte[] ascii = name.getBytes(StandardCharsets.US_ASCII);
                System.arraycopy(ascii, 0, bytes, offset, ascii.length);
                for (int block = first; block <= first + (offset + 7) / 50; block++) {
                    assertBlockRead(read(input), block);
                    byte[] reply = java.util.Arrays.copyOf(new byte[]{1,0,52,0x24,(byte) block},55);
                    System.arraycopy(bytes, 50 * (block - first), reply, 5, 50);
                    send(output, reply);
                }
            }
            assertNoRequest(socket, input, output);
        })) {
            var session = peer.controller.openParameterSession();
            assertThrows(IllegalStateException.class, () -> session.renameChannel(target, "Other", "New Name"));
            assertArrayEquals(DspProtocol.buildChannelName(target, "New Name"),
                    session.renameChannel(target, "Old", "New Name"));
            assertThrows(IllegalArgumentException.class, () -> session.renameChannel(target, "New Name", "Ö"));
            peer.awaitScript();
        }
    }

    @ParameterizedTest
    @CsvSource({"DSP408 V0104, false", "DSP408 V0104P, false",
            "FIR408 V0113P, true", "FIR408 V0115P, true"})
    void readsLinkOwnersFromBothCompleteBanksAndInvalidatesOnlyTheBadBank(String firmware, boolean fir)
            throws Exception {
        int[] addresses = fir ? new int[]{152, 290, 428, 566, 674, 782, 890, 998, 1106, 1214, 1322, 1430}
                : new int[]{154, 294, 434, 574, 678, 782, 886, 990, 1094, 1198, 1302, 1406};
        int[] masks = {9, 2, 4, 0, 1, 130, 4, 8, 16, 32, 64, 0};
        try (Peer peer = new Peer(firmware, "auto", (socket, input, output) -> {
            for (int attempt = 0; attempt < 3; attempt++) {
                for (int row = 0; row < addresses.length; row++) {
                    int selector = addresses[row] / 50;
                    int size = !fir && selector == 28 ? 48 : 50;
                    if (attempt == 2 && row == addresses.length - 1) size--;
                    byte[] data = java.util.Arrays.copyOf(new byte[]{1, 0, (byte) (size + 2), 0x24, (byte) selector},
                            size + 5);
                    data[5 + addresses[row] % 50] = (byte) (row == 1 && attempt == 1 ? 8 : masks[row]);
                    assertBlockRead(read(input), selector);
                    send(output, data);
                }
            }
            assertNoRequest(socket, input, output);
        })) {
            var queries = new DspStateQueries(peer.controller, new DspRuntimeDtoMapper(peer.controller));
            var rows = queries.channelLinks();
            assertEquals(12, rows.size());
            assertEquals("ina", rows.get(3).ownerId());
            assertEquals(List.of("ina", "ind"), rows.get(3).memberIds());
            assertEquals(0, rows.get(3).storedMask());
            assertEquals("out2", rows.getLast().ownerId());
            assertEquals(List.of("out2", "out8"), rows.getLast().memberIds());
            assertEquals("out1", rows.get(4).ownerId());
            assertEquals(List.of("out1"), rows.get(4).memberIds());

            rows = queries.channelLinks();
            assertTrue(rows.subList(0, 4).stream().allMatch(row -> row.ownerId() == null && row.memberIds().isEmpty()));
            assertEquals(List.of("out2", "out8"), rows.getLast().memberIds());
            assertThrows(IOException.class, queries::channelLinks);
            peer.awaitScript();
        }
    }

    @ParameterizedTest
    @CsvSource({"DSP408 V0103", "FIR408 V0114P"})
    void linkReadbackRejectsAnUnknownFirmwareWithoutSendingARead(String firmware) throws Exception {
        try (Peer peer = new Peer(firmware, "auto", DspParameterWritesTest::assertNoRequest)) {
            var queries = new DspStateQueries(peer.controller, new DspRuntimeDtoMapper(peer.controller));
            assertThrows(UnsupportedOperationException.class, queries::channelLinks);
            peer.awaitScript();
        }
    }

    @Test
    void crossoverReadbackRejectsAnUnknownClassicIdentityWithoutSendingARead() throws Exception {
        try (Peer peer = new Peer("DSP408 V0103", "auto", DspParameterWritesTest::assertNoRequest)) {
            var queries = new DspStateQueries(peer.controller, new DspRuntimeDtoMapper(peer.controller));
            assertThrows(UnsupportedOperationException.class, () -> queries.crossover("out2"));
            peer.awaitScript();
        }
    }

    @Test
    void v0104OutputCompressorSendsTheCapturedShapeAndPatchesOnlyItsWords() throws Exception {
        var hex = java.util.HexFormat.ofDelimiter(" ");
        byte[] expected = hex.parseHex("00 01 0c 30 04 0f 00 e6 03 b7 0b 0c 00 dc 00");
        try (Peer peer = new Peer("DSP408 V0104", "auto", (socket, input, output) -> {
            assertArrayEquals(expected, read(input).payload());
            ack(output);
            assertNoRequest(socket, input, output);
        })) {
            byte[] before = hex.parseHex("1d 01 23 00 00 00 31 00 f3 01 00 00 dc 00 31 00 f3 01 00 00 dc 00 2c 01 "
                    + "00 00 00 00 01 00 4f 75 74 32 00 00 00 00 01 00 18 01 18 01 18 01 18 01 00 00");
            var state = peer.controller.state();
            state.storeBlock(0x0D, before);
            var commands = new DspDynamicsCommands(peer.controller, new DspRuntimeDtoMapper(peer.controller),
                    new DspTransactionCoordinator(peer.controller, () -> { }));

            var result = commands.setCompressor("Out1", 20.0, "Limit", 999.0, 3000.0, 12.0);

            assertArrayEquals(expected, hex.parseHex(result.payloadHex()));
            System.arraycopy(expected, 5, before, 4, 10);
            assertArrayEquals(before, state.getBlock(0x0D));
            var compressor = state.compressor(DspChannel.OUT_1);
            assertEquals(15, compressor.ratioIndex());
            assertFalse(compressor.ratioConfirmedFromDevice());
            var mapper = new DspRuntimeDtoMapper(peer.controller);
            var queries = new DspStateQueries(peer.controller, mapper);
            assertEquals(8, queries.outputCompressors().size());
            assertEquals(8, mapper.state().outputCompressors().size());
            assertEquals("LIMIT", queries.compressor("output1").ratioLabel());
            peer.awaitScript();
        }
    }

    @Test
    void v0104OutputCompressorRejectsNonFiniteControlsBeforeTransmission() throws Exception {
        try (Peer peer = new Peer("DSP408 V0104", "auto", DspParameterWritesTest::assertNoRequest)) {
            var session = peer.controller.openParameterSession();
            double nan = Double.NaN;
            assertThrows(IllegalArgumentException.class,
                    () -> session.writeOutputCompressor(DspChannel.OUT_1, nan, "LIMIT", 20, 500, 3));
            assertThrows(IllegalArgumentException.class,
                    () -> session.writeOutputCompressor(DspChannel.OUT_1, 10, "LIMIT", nan, 500, 3));
            assertThrows(IllegalArgumentException.class,
                    () -> session.writeOutputCompressor(DspChannel.OUT_1, 10, "LIMIT", 20, nan, 3));
            assertThrows(IllegalArgumentException.class,
                    () -> session.writeOutputCompressor(DspChannel.OUT_1, 10, "LIMIT", 20, 500, Double.POSITIVE_INFINITY));
            peer.awaitScript();
        }
    }

    @Test
    void unknownDsp408FirmwareDoesNotPublishItsCompressorBlockAsV0104() throws Exception {
        try (Peer peer = new Peer("DSP408 V0103", "auto", (socket, input, output) -> {
            assertBlockRead(read(input), 0x0D);
            block(output, 0x0D, 4, 15);
        })) {
            peer.controller.readParameterBlock(0x0D);
            var mapper = new DspRuntimeDtoMapper(peer.controller);
            assertTrue(mapper.outputCompressors().isEmpty());
            assertFalse(peer.controller.state().compressor(DspChannel.OUT_1).ratioConfirmedFromDevice());
            peer.awaitScript();
        }
    }

    @Test
    void v0104MeterReportsTheEditorLevelWithoutPhysicalCalibration() throws Exception {
        byte[] sample = java.util.HexFormat.of().parseHex(
                "0100274089352f7c35b2be3611b43613ad05b9ad05c6ad05afad05ae"
                + "ad05b9ad05c6ad05afad05ae0000");
        sample[4] = (byte) 0xD0;
        sample[5] = 0x3C;
        sample[6] = (byte) 0xC1;
        sample[7] = 0;
        sample[8] = 0;
        sample[9] = 0;
        sample[10] = (byte) 0x80;
        sample[11] = (byte) 0xFF;
        sample[12] = 0;

        try (Peer peer = new Peer("DSP408 V0104", "auto", (socket, input, output) -> {
            assertEquals(0x40, command(read(input)));
            send(output, sample);
        })) {
            assertTrue(peer.controller.requestRuntimeMeters());
            var mapper = new DspRuntimeDtoMapper(peer.controller);
            var inputA = mapper.meter(DspChannel.IN_A);
            assertEquals(0x3CD0, inputA.rawValue());
            assertEquals(0xC1, inputA.aux());
            assertEquals(-31.875107, inputA.levelDb(), 1e-6);
            assertTrue(inputA.levelConfirmedFromDevice());
            assertFalse(inputA.levelCalibrationConfirmed());
            assertEquals(-140.0, mapper.meter(DspChannel.IN_B).levelDb(), 1e-9);
            var invalid = mapper.meter(DspChannel.IN_C);
            assertEquals(0xFF80, invalid.rawValue());
            assertNull(invalid.levelDb());
            assertFalse(invalid.levelConfirmedFromDevice());
            assertEquals(-695.734121, mapper.meter(DspChannel.OUT_2).levelDb(), 1e-6);
            peer.awaitScript();
        }
    }

    @Test
    void v0104AutoLimitRejectsUncalibratedMeterBeforeStarting() throws Exception {
        try (Peer peer = new Peer("DSP408 V0104", "auto", DspParameterWritesTest::assertNoRequest)) {
            var transactions = new DspTransactionCoordinator(peer.controller, () -> { });
            var cache = new DspSettingsCache(peer.controller, transactions, () -> { });
            try (var manager = new DspAutoLimitManager(
                    peer.controller, new DspRuntimeDtoMapper(peer.controller), transactions, cache,
                    block -> { throw new AssertionError("Unexpected block read"); },
                    (output, threshold, attack, release, source) -> { throw new AssertionError("Unexpected limiter write"); },
                    (channel, gain, source) -> { throw new AssertionError("Unexpected gain write"); },
                    () -> { })) {
                assertTrue(peer.controller.isConnected());
                assertThrows(IllegalStateException.class, () -> manager.startAutoLimit(6, "ALL_OUTPUTS", 1_500));
                assertFalse(manager.getAutoLimitLease().active());
                assertFalse(manager.getAutoLimitStatus().running());
            }
            peer.awaitScript();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"DSP408 V0104", "DSP408 V0104P"})
    void v0104PublishesDynamicsMaskBitsAndEditorIndicators(String firmware) throws Exception {
        byte[] sample = new byte[42];
        sample[0] = 1;
        sample[2] = 0x27;
        sample[3] = 0x40;
        sample[40] = (byte) 0x85;
        sample[41] = 0x0E;
        try (Peer peer = new Peer(firmware, "auto", (socket, input, output) -> {
            assertEquals(0x40, command(read(input)));
            send(output, sample);
            assertEquals(0x40, command(read(input)));
            sample[40] = 0;
            sample[41] = 0;
            send(output, sample);
        })) {
            var state = peer.controller.state();
            boolean meterOnly = firmware.equals("DSP408 V0104P");
            assertEquals(!meterOnly, peer.controller.parameterCatalog().firmwareRecognized());
            state.compressor(DspChannel.OUT_8).updateRatio(5, "1:2.0", "unconfirmed", false);
            state.storeBlock(0x0D, new byte[50]);
            byte[] out2 = new byte[50];
            out2[24] = (byte) 220;
            state.storeBlock(0x0F, out2);
            byte[] out3 = new byte[50];
            out3[13] = 1; // The firmware tests the complete 16-bit ratio.
            out3[28] = (byte) 219;
            state.storeBlock(0x11, out3);

            var dtoMapper = new DspRuntimeDtoMapper(peer.controller);
            var json = new com.fasterxml.jackson.databind.ObjectMapper();
            assertTrue(json.valueToTree(dtoMapper.meters().channels().get(4)).path("outputDynamics").isNull());
            assertTrue(peer.controller.requestRuntimeMeters());
            var channels = dtoMapper.meters().channels();
            assertEquals(-140.0, channels.get(0).editorLevelDb());
            assertTrue(json.valueToTree(channels.get(0)).path("outputDynamics").isNull());
            var first = json.valueToTree(channels.get(4)).path("outputDynamics");
            assertTrue(first.isObject());
            assertTrue(first.path("compressorActive").booleanValue());
            assertFalse(first.required("compressorIndicatorActive").booleanValue());
            assertFalse(first.required("overviewIndicatorActive").booleanValue());

            var second = json.valueToTree(channels.get(5)).path("outputDynamics");
            assertTrue(channels.get(5).limiterActive());
            assertFalse(second.required("limiterIndicatorActive").booleanValue());
            assertFalse(second.required("overviewIndicatorActive").booleanValue());

            var third = json.valueToTree(channels.get(6)).path("outputDynamics");
            assertTrue(third.path("compressorIndicatorActive").booleanValue());
            assertTrue(third.path("limiterIndicatorActive").booleanValue());
            assertTrue(third.path("overviewIndicatorActive").booleanValue());

            var fourth = json.valueToTree(channels.get(7)).path("outputDynamics");
            if (meterOnly) {
                assertEquals(Boolean.FALSE, channels.get(7).outputDynamics().limiterIndicatorActive());
                assertEquals(Boolean.FALSE, channels.get(7).outputDynamics().overviewIndicatorActive());
            } else {
                assertTrue(fourth.path("limiterIndicatorActive").isNull());
                assertTrue(fourth.path("overviewIndicatorActive").isNull());
            }
            var eighth = json.valueToTree(channels.get(11)).path("outputDynamics");
            assertTrue(eighth.path("compressorActive").booleanValue());
            if (meterOnly) {
                assertEquals(Boolean.FALSE, channels.get(11).outputDynamics().compressorIndicatorActive());
            } else {
                assertTrue(eighth.path("compressorIndicatorActive").isNull());
            }

            Thread.sleep(300); // The meter gate admits requests at the original editor's polling interval.
            assertTrue(peer.controller.requestRuntimeMeters());
            var cleared = json.valueToTree(dtoMapper.meters().channels().get(7)).path("outputDynamics");
            assertFalse(cleared.required("compressorActive").booleanValue());
            assertFalse(cleared.required("limiterIndicatorActive").booleanValue());
            assertFalse(cleared.required("overviewIndicatorActive").booleanValue());
            peer.awaitScript();
        }
    }

    private static void ack(OutputStream output) throws Exception {
        send(output, new byte[]{1, 0, 1, 1});
    }

    private static DspFrameCodec.DecodedFrame read(PushbackInputStream input) throws Exception {
        DspFrameCodec.DecodedFrame frame = DspFrameCodec.readFrame(input);
        if (frame == null) throw new EOFException("Fake DSP received no frame");
        return frame;
    }

    private static int command(DspFrameCodec.DecodedFrame frame) {
        return frame.payload()[3] & 0xFF;
    }

    private static void send(OutputStream output, byte[] payload) throws Exception {
        output.write(DspFrameCodec.encode(payload));
        output.flush();
    }

    @FunctionalInterface
    interface Script {
        void run(Socket socket, PushbackInputStream input, OutputStream output) throws Exception;
    }

    static final class Peer implements AutoCloseable {
        final DspController controller = new DspController();
        private final ServerSocket server = new ServerSocket(0);
        private final CountDownLatch close = new CountDownLatch(1);
        private final CompletableFuture<Void> scriptDone = new CompletableFuture<>();
        private final CompletableFuture<Void> peer;

        Peer(String identity, Script script) throws Exception {
            this(identity, "fir408", script);
        }

        Peer(String identity, String preferredLibrary, Script script) throws Exception {
            boolean fir = "fir408".equals(preferredLibrary) || identity.startsWith("FIR408");
            peer = CompletableFuture.runAsync(() -> {
                try (Socket socket = server.accept()) {
                    socket.setSoTimeout(5_000);
                    PushbackInputStream input = new PushbackInputStream(socket.getInputStream(), 1);
                    OutputStream output = socket.getOutputStream();
                    startup(input, output, identity, fir);
                    script.run(socket, input, output);
                    scriptDone.complete(null);
                    assertTrue(close.await(10, TimeUnit.SECONDS));
                } catch (Throwable failure) {
                    scriptDone.completeExceptionally(failure);
                    throw new RuntimeException(failure);
                }
            });
            controller.setPreferredLibraryType(preferredLibrary);
            controller.connect(new DspConnectionConfig("127.0.0.1", server.getLocalPort(),
                    1_000, 100, 60_000, 60_000), ignored -> { });
        }

        DspParameterWrites writer() {
            return writes(controller);
        }

        void awaitScript() throws Exception {
            scriptDone.get(3, TimeUnit.SECONDS);
        }

        @Override
        public void close() throws Exception {
            close.countDown();
            controller.close();
            server.close();
            peer.get(3, TimeUnit.SECONDS);
        }

        private static void startup(PushbackInputStream input, OutputStream output, String identity, boolean fir)
                throws Exception {
            send(output, new byte[]{1, 0, 5, (byte) 0xB8, (byte) 192, (byte) 168, 1, (byte) 166});
            send(output, new byte[]{1, 0, 1, (byte) 0xBE});
            for (int expected : new int[]{0x10, 0x13, 0x2C}) {
                assertEquals(expected, command(read(input)));
                if (expected == 0x13) {
                    byte[] ascii = identity.getBytes(StandardCharsets.US_ASCII);
                    byte[] version = new byte[4 + ascii.length];
                    version[0] = 1;
                    version[2] = (byte) (ascii.length + 1);
                    version[3] = 0x13;
                    System.arraycopy(ascii, 0, version, 4, ascii.length);
                    send(output, version);
                } else {
                    send(output, new byte[]{1, 0, 1, (byte) expected});
                }
            }
            if (identity.equals("DSP408 V0104P")) {
                for (int index = 0; index < 8; index++) {
                    int selector = 13 + 2 * index;
                    assertArrayEquals(new byte[]{0, 1, 2, 0x27, (byte) selector}, read(input).payload());
                    byte[] gate = java.util.Arrays.copyOf(new byte[]{1, 0, 52, 0x24, (byte) selector}, 55);
                    int ratioOffset = 9 + 4 * index;
                    if (index == 2) gate[ratioOffset + 1] = 1;
                    gate[ratioOffset + 16] = (byte) (index == 2 ? 219 : 220);
                    send(output, gate);
                }
                for (int selector : new int[] {0, 2, 3, 5, 6, 8, 9, 11, 14, 16, 18, 20, 22, 24, 26}) {
                    assertArrayEquals(new byte[]{0, 1, 2, 0x27, (byte) selector}, read(input).payload());
                    send(output, java.util.Arrays.copyOf(new byte[]{1, 0, 52, 0x24, (byte) selector}, 55));
                }
                return;
            }
            for (int command : new int[]{0x22, 0x14}) {
                assertEquals(command, command(read(input)));
                send(output, new byte[]{1, 0, 1, (byte) command});
            }
            for (int index = 0; index <= (fir ? 0x12 : 0x13); index++) {
                DspFrameCodec.DecodedFrame frame = read(input);
                assertEquals(0x29, command(frame));
                assertEquals(index, frame.payload()[4] & 0xFF);
                send(output, java.util.Arrays.copyOf(new byte[]{1, 0, 0x10, 0x29, (byte) index}, 19));
            }
            if (!fir) {
                return;
            }
            for (int offset : new int[]{0, 157, 315, 472, 630, 708, 787, 866, 945, 1024, 1102, 1181}) {
                DspFrameCodec.DecodedFrame frame = read(input);
                assertEquals(0x56, command(frame));
                assertEquals(offset, (frame.payload()[5] & 0xFF) | ((frame.payload()[6] & 0xFF) << 8));
                send(output, java.util.Arrays.copyOf(new byte[]{1, 0, 0x38, 0x56, 0,
                        (byte) (offset >>> 8), (byte) offset}, 59));
            }
        }
    }
}
