package de.drremote.dsp408controller.core.net;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertThrows;
import java.io.IOException;

import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import de.drremote.dsp408controller.core.protocol.DspProtocol;

class DspCommandDispatcherTest {
    @Test
    void firWindowRequestReturnsOnlyItsMatchedResponse() throws Exception {
        var owner = new java.util.concurrent.atomic.AtomicReference<DspCommandDispatcher>();
        byte[] expected = firWindow(1181);
        expected[7] = 42;
        var dispatcher = new DspCommandDispatcher(() -> true, () -> true, payload -> {
            owner.get().signalResponse(firWindow(1180));
            owner.get().signalResponse(expected);
            owner.get().signalResponse(firWindow(1182));
            return DspFrameCodec.encode(payload);
        }, () -> { }, ignored -> { });
        owner.set(dispatcher);
        dispatcher.open();
        dispatcher.start();
        try {
            assertArrayEquals(expected, dispatcher.request(DspProtocol.readFirWindow(1181)));
        } finally {
            dispatcher.close(null);
        }
    }

    private static byte[] firWindow(int index) {
        return Arrays.copyOf(new byte[]{1, 0, 0x38, 0x56, 0, (byte) (index >>> 8), (byte) index}, 59);
    }

    @Test
    void regularBlockReadCannotCoalesceAnAwaitedBlockReply() throws Exception {
        var owner = new AtomicReference<DspCommandDispatcher>();
        byte[] request = DspProtocol.readParameterBlock(0x1F);
        byte[] reply = {1, 0, 8, 0x24, 0x1F, 1, 2, 3, 4, 5, 6};
        var dispatcher = new DspCommandDispatcher(() -> true, () -> true, payload -> {
            owner.get().signalResponse(reply);
            return DspFrameCodec.encode(payload);
        }, () -> { }, ignored -> { });
        owner.set(dispatcher);
        dispatcher.open();
        try {
            var verification = new FutureTask<>(() -> dispatcher.request(request));
            Thread.ofPlatform().daemon().start(verification);
            assertTimeoutPreemptively(Duration.ofSeconds(1), () -> {
                while (dispatcher.trafficSnapshot(false, null).pendingCommands() == 0) Thread.sleep(1);
            });
            var scan = new FutureTask<>(() -> dispatcher.send(request));
            Thread.ofPlatform().daemon().start(scan);
            assertTimeoutPreemptively(Duration.ofSeconds(1), () -> {
                while (dispatcher.trafficSnapshot(false, null).pendingCommands() < 2 && !verification.isDone()) {
                    Thread.sleep(1);
                }
            });
            dispatcher.start();
            assertArrayEquals(reply, verification.get(1, TimeUnit.SECONDS));
            assertEquals(true, scan.get(1, TimeUnit.SECONDS));
        } finally {
            dispatcher.close(null);
        }
    }

    @Test
    void interactiveCommandCanFollowOneStartedKeepaliveWithoutWaitingForOtherWork() throws Exception {
        var active = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var reference = new java.util.concurrent.atomic.AtomicReference<DspCommandDispatcher>();
        var commands = new java.util.concurrent.CopyOnWriteArrayList<Integer>();
        var dispatcher = new DspCommandDispatcher(() -> true, () -> true, payload -> {
            int command = payload[3] & 255;
            commands.add(command);
            if (command == 0x12) {
                active.countDown();
                try {
                    if (!release.await(1, java.util.concurrent.TimeUnit.SECONDS)) throw new IOException("Test release timed out");
                } catch (InterruptedException error) { throw new IOException(error); }
            }
            reference.get().signalResponse(new byte[]{1, 0, 1, 1});
            return DspFrameCodec.encode(payload);
        }, () -> { }, ignored -> { });
        reference.set(dispatcher);
        dispatcher.open();
        dispatcher.start();
        try (var callers = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var background = callers.submit(() -> dispatcher.send(DspProtocol.keepAlive()));
            org.junit.jupiter.api.Assertions.assertTrue(active.await(1, java.util.concurrent.TimeUnit.SECONDS));
            var interactive = callers.submit(() -> dispatcher.sendInteractive(DspProtocol.buildGain(0, -6)));
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(1);
            while (dispatcher.trafficSnapshot(false, null).pendingCommands() == 0 && System.nanoTime() < deadline) Thread.sleep(1);
            assertEquals(1, dispatcher.trafficSnapshot(false, null).pendingCommands());
            release.countDown();
            org.junit.jupiter.api.Assertions.assertTrue(background.get(1, java.util.concurrent.TimeUnit.SECONDS));
            org.junit.jupiter.api.Assertions.assertTrue(interactive.get(1, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(java.util.List.of(0x12, 0x34), commands);
        } finally {
            release.countDown();
            dispatcher.close(null);
        }
    }

    @Test
    void routesOnlyCheckedLinkMutationsThroughTheDedicatedFrameWriter() throws Exception {
        var owner = new AtomicReference<DspCommandDispatcher>();
        var writes = new java.util.ArrayList<String>();
        byte[] ack = {1, 0, 1, 1};
        byte[] slot = {1, 0, 2, 0x14, 0};
        byte[] row = {0, 1, 3, 0x3B, 0, 9};
        var writer = new DspCommandDispatcher.FrameWriter() {
            @Override
            public byte[] write(byte[] payload) {
                writes.add("regular:" + Integer.toHexString(payload[3]));
                owner.get().signalResponse(payload[3] == 0x14 ? slot : ack);
                return DspFrameCodec.encode(payload);
            }

            @Override
            public byte[] writeChannelLinkCommand(byte[] payload) {
                writes.add("checked:" + Integer.toHexString(payload[3]));
                owner.get().signalResponse(ack);
                return DspFrameCodec.encode(payload);
            }
        };
        var dispatcher = new DspCommandDispatcher(() -> true, () -> true, writer, () -> { }, ignored -> { });
        owner.set(dispatcher);
        dispatcher.open();
        dispatcher.start();
        try {
            assertEquals(true, dispatcher.send(DspProtocol.keepAlive()));
            assertArrayEquals(slot, dispatcher.requestLinkEdit(DspProtocol.startupStatusRequest(), () -> true));
            assertArrayEquals(ack, dispatcher.requestLinkEdit(row, () -> true));
            assertArrayEquals(ack, dispatcher.requestLinkEdit(DspProtocol.keepAlive(), () -> true));
            assertEquals(java.util.List.of("regular:12", "regular:14", "checked:3b", "checked:12"), writes);
        } finally {
            dispatcher.close(null);
        }
    }

    @Test
    void unansweredKeepAliveClosesAnUnverifiedSession() {
        AtomicBoolean running = new AtomicBoolean(true);
        AtomicBoolean connected = new AtomicBoolean(true);
        AtomicInteger connectionCloses = new AtomicInteger();
        DspCommandDispatcher dispatcher = new DspCommandDispatcher(
                running::get,
                connected::get,
                payload -> DspFrameCodec.encode(payload),
                () -> { connected.set(false); connectionCloses.incrementAndGet(); },
                ignored -> { }
        );
        dispatcher.open();
        dispatcher.start();

        try {
            assertTimeoutPreemptively(
                    Duration.ofSeconds(2),
                    () -> assertThrows(IOException.class, () -> dispatcher.send(DspProtocol.keepAlive()))
            );

            assertEquals(1, connectionCloses.get());
        } finally {
            running.set(false);
            dispatcher.close(null);
        }
    }
}
