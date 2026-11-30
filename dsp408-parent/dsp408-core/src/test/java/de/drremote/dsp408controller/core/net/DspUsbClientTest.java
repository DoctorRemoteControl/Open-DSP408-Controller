package de.drremote.dsp408controller.core.net;

import de.drremote.dsp408.protocol.DecodedFrame;
import de.drremote.dsp408controller.core.library.ClassicMeterOnlyProfile;
import de.drremote.dsp408controller.core.library.Dsp408V0104pSettings;
import de.drremote.dsp408controller.core.service.UnsupportedDspOperationException;
import java.nio.charset.StandardCharsets;
import de.drremote.dsp408.usb.hid.DspUsbTransport;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

class DspUsbClientTest {
    @ParameterizedTest
    @ValueSource(strings = {"4x4MINI V010", "4x4MINIPRO V010"})
    void miniPresetDirectoryAndMutationsConfirmTheSelectedSlotAndLiveName(String firmware) throws Exception {
        byte[] config = new byte[480];
        System.arraycopy("Last Preset".getBytes(StandardCharsets.US_ASCII), 0, config, 2, 11);
        var usb = new MiniUsbFixture(firmware, config, 30, "fixture");
        try (var client = usb.newClient()) {
            client.connect();
            var initial = client.readUsbPresetDirectory(() -> true);
            assertEquals(30, initial.activeSlot());
            assertEquals("Last Preset", initial.activeName());
            assertEquals(30, initial.slots().size());
            assertFalse(initial.slots().getFirst().available());
            assertTrue(initial.slots().getLast().available());

            var saved = client.storeUsbPreset(1, "Änderung", null, () -> true, () -> { });
            assertEquals("Änderung", saved.name());
            assertEquals(10, saved.blocks().size());
            assertEquals(1, client.readUsbPresetDirectory(() -> true).activeSlot());

            var restored = client.recallUsbPreset(30, null, () -> true, () -> { });
            assertEquals("Last Preset", restored.name());
            assertEquals(10, restored.blocks().size());
            assertThrows(IllegalArgumentException.class, () -> client.storeUsbPreset(0, "No", null, () -> true, () -> { }));
            assertEquals(1, usb.commands().stream().filter(op -> op == 0x20).count());
            assertEquals(1, usb.commands().stream().filter(op -> op == 0x21).count());
        }
    }

    @Test
    void miniRecallRejectsUnoccupiedSlotsAndAnAckWithoutMatchingActiveSelection() throws Exception {
        var usb = new MiniUsbFixture("4x4MINI V010", new byte[480], 30, "fixture");
        try (var client = usb.newClient()) {
            client.connect();
            assertThrows(IllegalStateException.class, () -> client.recallUsbPreset(1, null, () -> true, () -> { }));
            assertFalse(usb.commands().contains(0x20));
            client.storeUsbPreset(1, "", null, () -> true, () -> { });
            usb.ignorePresetSelection();
            assertThrows(IOException.class, () -> client.recallUsbPreset(30, null, () -> true, () -> { }));
            assertEquals(1, usb.commands().stream().filter(op -> op == 0x20).count());
        }
    }

    @ParameterizedTest
    @CsvSource({"'DSP204 V0104 ', 20, 15, 24", "DSP204 V0104P, 20, 15, 24",
            "'DSP206 V0104 ', 20, 19, 28", "DSP206 V0104P, 20, 19, 28",
            "'DSP408 V0104 ', 20, 29, 48", "DSP408 V0104P, 20, 29, 48",
            "FIR408 V0113P, 19, 32, 6", "FIR408 V0115P, 19, 32, 6"})
    void nativeUsbPresetTransactionsUseEachFirmwareDirectoryAndConfigurationSize(String version, int slots,
            int blocks, int tailSize) throws Exception {
        var config = new byte[(blocks - 1) * 50 + tailSize];
        System.arraycopy("Hall".getBytes(StandardCharsets.US_ASCII), 0, config, 2, 4);
        var fixture = new MiniUsbFixture(version, config, tailSize, "fixture", slots);
        try (var client = fixture.newClient()) {
            client.connect();
            var profile = ClassicMeterOnlyProfile.forVersion(version.trim());
            if (profile != null) client.restrictToClassicMeterReads(profile);
            var directory = client.readUsbPresetDirectory(() -> true);
            assertEquals(version.trim(), directory.firmware());
            assertEquals(slots, directory.activeSlot());
            assertEquals(slots, directory.slots().size());
            assertEquals("Hall", directory.slots().getLast().name());
            assertThrows(IllegalStateException.class,
                    () -> client.storeUsbPreset(1, "Replacement", "Outdated", () -> true, () -> { }));
            assertFalse(fixture.commands().contains(0x26));
            var stored = client.storeUsbPreset(1, "Replacement", "Default Preset", () -> true, () -> { });
            assertEquals(tailSize, stored.blocks().get(blocks - 1).length);
            var recalled = client.recallUsbPreset(slots, "Hall", () -> true, () -> { });
            assertEquals("Hall", recalled.name());
            assertEquals(blocks, recalled.blocks().size());
            assertEquals(slots, client.readUsbPresetDirectory(() -> true).activeSlot());
            assertEquals("Default Preset", client.recallUsbPreset(0, null, () -> true, () -> { }).name());
        }
    }

    @ParameterizedTest
    @CsvSource({"4x4MINI V010", "4x4MINIPRO V010"})
    void miniUsbRejectsBlocksOutsideTheMiniLayoutAndRawWrites(String firmware) throws Exception {
        var session = new ReplyingSession();
        session.firmware = firmware;
        try (var client = new DspClient(DspConnectionConfig.usb(Optional.empty()), null, session)) {
            client.connect();
            assertThrows(UnsupportedDspOperationException.class, () -> client.readParameterBlockData(10));
            assertThrows(UnsupportedDspOperationException.class, () -> client.sendPayload(
                    new byte[]{0, 1, 2, 0x20, 1}));
            assertEquals(List.of(0x10, 0x13, 0x2C), session.sent);
            var blocks = client.readMiniConfiguration(() -> true);
            assertEquals(10, blocks.size());
            assertEquals(30, blocks.get(9).length);
            assertEquals(List.of(0, 1, 2, 3, 4, 5, 6, 7, 8, 9), session.blockReads);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"4x4MINI V010 ", "4x4MI\0NI V010", "4x4MINIPRO V011", "4x4mini V010"})
    void miniUsbRejectsMalformedOrUnknownIdentityBeforeRequestingSystemInfo(String firmware) {
        var session = new ReplyingSession();
        session.firmware = firmware;
        try (var client = new DspClient(DspConnectionConfig.usb(Optional.empty()), null, session)) {
            assertThrows(IOException.class, client::connect);
            assertFalse(client.isConnected());
            assertEquals(List.of(0x10, 0x13), session.sent);
        }
    }

    @Test
    void miniUsbRejectsMalformedSystemInfo() {
        var session = new ReplyingSession();
        session.firmware = "4x4MINIPRO V010";
        session.malformedMiniSystemInfo = true;
        try (var client = new DspClient(DspConnectionConfig.usb(Optional.empty()), null, session)) {
            assertThrows(IOException.class, client::connect);
            assertFalse(client.isConnected());
            assertEquals(List.of(0x10, 0x13, 0x2C), session.sent);
        }
    }

    @Test
    void usesMatchedUsbHandshakeAndDoesNotWaitForTcpReadyMarker() throws Exception {
        var session = new ReplyingSession();
        try (var client = new DspClient(DspConnectionConfig.usb(Optional.empty()), null, session)) {
            client.connect(true);
            assertTrue(client.isConnected());
            assertEquals(List.of(0x10, 0x13, 0x2C), session.sent);
        }
        assertFalse(session.running);
    }

    @Test
    void restrictedDsp408V0104pUsbReadsSettingsButRejectsDedicatedGainWriter() throws Exception {
        var session = new ReplyingSession();
        session.firmware = "DSP408 V0104P";
        try (var client = new DspClient(DspConnectionConfig.usb(Optional.empty()), null, session)) {
            client.connect(true);
            client.restrictToClassicMeterReads(ClassicMeterOnlyProfile.forVersion(session.firmware));
            for (int block : Dsp408V0104pSettings.blocks()) {
                assertEquals(50, client.readFullParameterBlockData(block).length);
            }
            var tone = client.readDsp408V0104pTestTone(() -> true);
            assertEquals(0x0103, tone.sourceRaw());
            assertEquals(0x0111, tone.sineSelectorRaw());
            assertThrows(UnsupportedDspOperationException.class,
                    () -> client.writeVerifiedCompactTestTone(session.firmware, 0, null, () -> true));
            assertThrows(UnsupportedDspOperationException.class, () -> client.writeUsbOut8GainForReadback(-4, false));
            assertEquals(27, session.sent.size()); // Three handshake requests and 24 setting blocks.
            assertTrue(session.sent.subList(3, session.sent.size()).stream().allMatch(opcode -> opcode == 0x27));
        }
    }

    @Test
    void dsp408V0104UsbReadsTestToneAndRejectsCheckedAndLegacyWrites() throws Exception {
        var session = new ReplyingSession();
        session.firmware = "DSP408 V0104";
        try (var client = new DspClient(DspConnectionConfig.usb(Optional.empty()), null, session)) {
            client.connect(true);
            var tone = client.readDsp408V0104TestTone(() -> true);
            assertEquals(0x0103, tone.sourceRaw());
            assertEquals(0x0111, tone.sineSelectorRaw());
            assertThrows(UnsupportedDspOperationException.class,
                    () -> client.writeVerifiedDsp408V0104TestTone(0, null, () -> true));
            assertThrows(UnsupportedDspOperationException.class, client::setTestToneOff);
            assertThrows(UnsupportedDspOperationException.class, () -> client.setTestToneSineFrequencyHz(1000));
            assertEquals(List.of(0x10, 0x13, 0x2C, 0x27), session.sent);
        }
    }

    @ParameterizedTest
    @CsvSource({"DSP408 V0104, false", "DSP408 V0104P, false",
            "FIR408 V0113P, true", "FIR408 V0115P, true"})
    void usbReadsAllLinkWordsWithTheProfileSpecificBlockSizes(String firmware, boolean fir) throws Exception {
        var session = new ReplyingSession();
        session.firmware = firmware;
        session.linkSettings = true;
        try (var client = new DspClient(DspConnectionConfig.usb(Optional.empty()), null, session)) {
            client.connect();
            var restricted = ClassicMeterOnlyProfile.forVersion(firmware);
            if (restricted != null) client.restrictToClassicMeterReads(restricted);
            var rows = client.readDsp408ChannelLinks(() -> true);
            assertEquals(12, rows.size());
            assertEquals(0, rows.getLast().storedMask());
            assertEquals("Out2", rows.getLast().owner().displayName());
            assertEquals(List.of("Out2", "Out8"), rows.getLast().members().stream()
                    .map(channel -> channel.displayName()).toList());
            assertEquals(fir ? List.of(3, 5, 8, 11, 13, 15, 17, 19, 22, 24, 26, 28)
                    : List.of(3, 5, 8, 11, 13, 15, 17, 19, 21, 23, 26, 28), session.blockReads);
        }
    }

    @Test
    void usbFailurePreventsConnectedStateAndLaterRequests() {
        var session = new ReplyingSession();
        session.failHandshake = true;
        try (var client = new DspClient(DspConnectionConfig.usb(Optional.empty()), null, session)) {
            assertThrows(IOException.class, client::connect);
            assertFalse(client.isConnected());
            assertEquals(List.of(0x10), session.sent);
        }
        assertFalse(session.running);
    }

    @Test
    void realUsbSessionClosesOnUnplugAndCancelsThePendingExchange() throws Exception {
        var replies = new LinkedBlockingQueue<DecodedFrame>();
        var unplugged = new AtomicBoolean();
        var closed = new AtomicBoolean();
        var transport = new DspUsbTransport() {
            @Override
            public byte[] writePayload(byte[] payload) {
                if (payload[3] == 0x40) {
                    unplugged.set(true);
                } else {
                    replies.add(de.drremote.dsp408.protocol.DspFrameCodec.decode(
                            DspFrameCodec.encode(new byte[]{1, 0, 1, payload[3]})));
                }
                return DspFrameCodec.encode(payload);
            }

            @Override
            public Optional<DecodedFrame> readFrame(Duration timeout) throws IOException {
                if (unplugged.get()) throw new IOException("USB unplugged");
                try {
                    return Optional.ofNullable(replies.poll(10, TimeUnit.MILLISECONDS));
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    throw new IOException(error);
                }
            }

            @Override public void close() { closed.set(true); }
        };
        var session = new DspUsbClientSession(Optional.empty(), null, selector -> transport);
        try (var client = new DspClient(DspConnectionConfig.usb(Optional.empty()), null, session)) {
            client.connect();
            assertThrows(IOException.class, client::requestRuntimeMeters);
            assertFalse(client.isConnected());
            assertTrue(closed.get());
        }
    }

    @Test
    void verifiedGainUsesDedicatedWriterAndDoesNotRetryAnUnansweredWrite() throws Exception {
        var replies = new LinkedBlockingQueue<DecodedFrame>();
        var gainWrites = new AtomicInteger();
        var transport = new DspUsbTransport() {
            @Override
            public byte[] writePayload(byte[] payload) {
                if (payload[3] == 0x34) throw new IllegalArgumentException("Ordinary USB writes are unavailable");
                replies.add(reply(payload[3]));
                return DspFrameCodec.encode(payload);
            }

            @Override
            public byte[] writeOut8Gain(byte[] payload) {
                assertArrayEquals(new byte[]{0, 1, 4, 0x34, 0x0b, 0x13, 1}, payload);
                if (gainWrites.incrementAndGet() == 1) replies.add(reply((byte) 1));
                return DspFrameCodec.encode(payload);
            }

            @Override
            public Optional<DecodedFrame> readFrame(Duration timeout) throws IOException {
                try {
                    return Optional.ofNullable(replies.poll(10, TimeUnit.MILLISECONDS));
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    throw new IOException(error);
                }
            }

            @Override public void close() { }

            private static DecodedFrame reply(byte command) {
                return de.drremote.dsp408.protocol.DspFrameCodec.decode(
                        DspFrameCodec.encode(new byte[]{1, 0, 1, command}));
            }
        };
        var session = new DspUsbClientSession(Optional.empty(), null, selector -> transport);
        try (var client = new DspClient(DspConnectionConfig.usb(Optional.empty()), null, session)) {
            client.connect();
            assertThrows(IllegalArgumentException.class, () -> client.setGain(11, -0.5));
            assertEquals(0, gainWrites.get());
            client.writeUsbOut8GainForReadback(-0.5, true);
            assertEquals(1, gainWrites.get());
            assertThrows(IOException.class, () -> client.writeUsbOut8GainForReadback(-0.5, false));
            assertEquals(2, gainWrites.get());
        }
    }

    private static final class ReplyingSession implements DspClientSession {
        final List<Integer> sent = new ArrayList<>();
        final List<Integer> blockReads = new ArrayList<>();
        boolean linkSettings;
        boolean running;
        boolean failHandshake;
        boolean malformedMiniSystemInfo;
        String firmware;
        BiConsumer<Object, byte[]> responses;

        @Override public boolean isRunning() { return running; }
        @Override public boolean isConnected() { return running; }
        @Override public boolean owns(Object token) { return running && token == this; }
        @Override public void open(BooleanSupplier attemptActive) { }
        @Override public void startReader() { running = true; }
        @Override public DspCommandDispatcher.FrameWriter frameWriter() { return this::writeFrame; }
        @Override public byte[] writeFrame(byte[] payload) throws IOException {
            sent.add(payload[3] & 0xff);
            if (failHandshake) throw new IOException("USB disconnected");
            byte[] reply = {1, 0, 1, payload[3]};
            if (payload[3] == 0x13 && firmware != null) {
                byte[] name = firmware.getBytes(StandardCharsets.US_ASCII);
                reply = java.util.Arrays.copyOf(reply, name.length + 4);
                reply[2] = (byte) (name.length + 1);
                System.arraycopy(name, 0, reply, 4, name.length);
            } else if (payload[3] == 0x2c && firmware != null && firmware.startsWith("4x4MINI") && !malformedMiniSystemInfo) {
                reply = new byte[]{1, 0, 8, 0x2c, 0, 0, 0, 0, 0, 0, 1};
            } else if (payload[3] == 0x27) {
                blockReads.add(Byte.toUnsignedInt(payload[4]));
                boolean fir = firmware != null && firmware.startsWith("FIR408 ");
                boolean miniTail = firmware != null && firmware.startsWith("4x4MINI") && payload[4] == 9;
                int size = miniTail ? 30 : payload[4] == 28 && !fir ? 48 : 50;
                reply = java.util.Arrays.copyOf(new byte[]{1, 0, (byte)(size + 2), 0x24, payload[4]}, size + 5);
                if (payload[4] == 28) {
                    reply[41] = 3;
                    reply[42] = 1;
                    reply[43] = 17;
                    reply[44] = 1;
                }
                if (linkSettings) {
                    int[] addresses = fir ? new int[]{152, 290, 428, 566, 674, 782, 890, 998, 1106, 1214, 1322, 1430}
                            : new int[]{154, 294, 434, 574, 678, 782, 886, 990, 1094, 1198, 1302, 1406};
                    int[] masks = {9, 2, 4, 0, 1, 130, 4, 8, 16, 32, 64, 0};
                    for (int index = 0; index < addresses.length; index++) {
                        if (addresses[index] / 50 == payload[4]) reply[5 + addresses[index] % 50] = (byte) masks[index];
                    }
                }
            }
            responses.accept(this, reply);
            return DspFrameCodec.encode(payload);
        }
        @Override public boolean awaitSessionReadyMarker() { throw new AssertionError("TCP-ready marker wait"); }
        @Override public void setPayloadListener(Consumer<byte[]> listener) { }
        @Override public void setResponseListener(BiConsumer<Object, byte[]> listener) { responses = listener; }
        @Override public void setDisconnectHandler(Consumer<Object> handler) { }
        @Override public CloseState beginClose() {
            boolean wasRunning = running;
            running = false;
            return new CloseState(wasRunning, wasRunning, () -> { });
        }
    }
}
