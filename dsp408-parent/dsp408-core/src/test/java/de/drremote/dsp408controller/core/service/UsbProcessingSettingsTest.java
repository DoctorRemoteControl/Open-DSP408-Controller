package de.drremote.dsp408controller.core.service;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import de.drremote.dsp408.protocol.DecodedFrame;
import de.drremote.dsp408.protocol.DspFrameCodec;
import de.drremote.dsp408.usb.hid.DspUsbTransport;
import de.drremote.dsp408controller.core.library.DspLibraryLoader;
import de.drremote.dsp408controller.core.net.MiniUsbFixture;
import de.drremote.dsp408controller.core.protocol.DspChannel;
import de.drremote.dsp408controller.core.protocol.PeqFilterType;
import de.drremote.dsp408controller.core.state.DspState;

class UsbProcessingSettingsTest {
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void directClientEditsOnlyOneFieldOfTheStoredOutputBand(boolean fir) throws Exception {
        var peer = new Peer(fir);
        int band = fir ? 1408 : 1376;
        byte[] original = HexFormat.of().parseHex("5a00aa001502");
        System.arraycopy(original, 0, peer.config, band, original.length);
        int mask = fir ? 1459 : 1435;
        peer.config[mask - 1] = 0x5a;
        peer.config[mask] = (byte) 0xa1;
        try (var client = MiniUsbFixture.clientFor(peer)) {
            client.connect();
            client.setOutputPeqFrequency(8, 9, 1011.62);
            assertEquals("00010a330b085a00ab00150201", peer.lastPayload);
            client.setOutputPeqQRaw(8, 9, 35);
            assertEquals("00010a330b085a00ab00230201", peer.lastPayload);
            client.setOutputPeqGainCode(8, 9, 77);
            assertEquals("00010a330b084d00ab00230201", peer.lastPayload);
            client.setOutputPeq(8, 9, -3, 1000, 1.3,
                    PeqFilterType.PEAK);
            assertEquals("00010a330b085a00aa00150001", peer.lastPayload);
            assertEquals(0x5a, Byte.toUnsignedInt(peer.config[mask - 1]));
            assertEquals(0xa1, Byte.toUnsignedInt(peer.config[mask]));
            peer.ignoreWrite = true;
            assertThrows(IOException.class, () -> client.setOutputPeqQRaw(8, 9, 10));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void writesExactProcessingRecordsAndRequiresFreshReadback(boolean fir) throws Exception {
        var peer = new Peer(fir);
        try (var client = MiniUsbFixture.clientFor(peer)) {
            client.connect();
            var operations = new UsbProcessingSettings(fir ? DspLibraryLoader.loadFir408() : DspLibraryLoader.loadDefault(),
                    peer.firmware, client, () -> true);
            for (var physical : DspChannel.values()) {
                boolean inputChannel = physical.index() < 4;
                var rows = operations.read(physical, "peq");
                assertEquals(inputChannel ? 8 : 9, rows.size(), physical.displayName());
                assertTrue(rows.stream().allMatch(UsbProcessingSettings.Row::writable), physical.displayName());
                assertEquals(1, operations.read(physical, inputChannel ? "gate" : "limiter").size());
                if (inputChannel == fir) {
                    assertEquals(1, operations.read(physical, fir ? "input-compressor" : "output-compressor").size());
                }
            }
            assertEquals(0, peer.writes);
            var channel = DspChannel.OUT_8;
            var peq = operations.read(channel, "peq");
            assertEquals(9, peq.size());
            var eqValues = Map.of("frequencyHz", 1000d, "gainDb", -3d, "q", 1.3d, "type", 2d, "bypass", 1d);
            assertThrows(IllegalStateException.class, () -> operations.write(channel, "peq", 9,
                    peq.getLast().revision(), eqValues, () -> { throw new IllegalStateException("Control revision changed"); }));
            assertEquals(0, peer.writes);
            var band = operations.write(channel, "peq", 9, peq.getLast().revision(), eqValues, () -> {});
            assertEquals(1000d, band.values().get("frequencyHz"));
            assertEquals(1d, band.values().get("bypass"));
            assertEquals("00010a330b085a00aa00150201", peer.lastPayload);
            assertThrows(IllegalStateException.class, () -> operations.write(channel, "peq", 9, peq.getLast().revision(), eqValues, () -> {}));

            var common = new HashMap<>(Map.of("attackMs", 5d, "releaseMs", 50d, "kneeDb", 3d, "thresholdDb", -4d));
            if (fir) common.put("ratio", 8d);
            var limiter = operations.read(channel, "limiter").getFirst();
            operations.write(channel, "limiter", 0, limiter.revision(), common, () -> {});
            assertEquals(fir ? "00010c3f0b0800040031000300ac00" : "00010a3f0b040031000300ac00", peer.lastPayload);
            var compressor = fir ? DspChannel.IN_A : DspChannel.OUT_8;
            String name = fir ? "input-compressor" : "output-compressor";
            var input = operations.read(compressor, name).getFirst();
            common.put("ratio", 6d);
            if (fir) { common.put("type", 3d); common.put("frequencyHz", 1000d); }
            operations.write(compressor, name, 0, input.revision(), common, () -> {});
            assertEquals(fir ? "00011030000600040031000300ac00aa005a03" : "00010c300b0600040031000300ac00", peer.lastPayload);
            var gate = operations.read(DspChannel.IN_A, "gate").getFirst();
            var gates = Map.of("attackMs", 2d, "releaseMs", 40d, "holdMs", 30d, "thresholdDb", -10d);
            operations.write(DspChannel.IN_A, "gate", 0, gate.revision(), gates, () -> {});
            assertEquals("00010a3e00010027001d00a000", peer.lastPayload);
            assertEquals(4, peer.writes);

            limiter = operations.read(channel, "limiter").getFirst();
            var saved = limiter;
            var attempt = new HashMap<>(saved.values());
            attempt.put("attackMs", 8d);
            peer.ignoreWrite = true;
            assertThrows(IOException.class, () -> operations.write(channel, "limiter", 0, saved.revision(), attempt, () -> {}));
            assertEquals(5, peer.writes);
            peer.linkLastOutputs();
            assertFalse(operations.read(channel, "limiter").getFirst().writable());
            assertThrows(IllegalStateException.class, () -> operations.write(channel, "limiter", 0, saved.revision(), attempt, () -> {}));
            assertEquals(5, peer.writes);
        }
    }

    @Test
    void firGainRequiresTheAddressedIndependentChannelAndTheReviewedValue() throws Exception {
        var peer = new Peer(true);
        try (var client = MiniUsbFixture.clientFor(peer)) {
            client.connect();
            var catalog = new DspParameterCatalog(DspLibraryLoader.loadFir408(), peer.firmware, true, true, true);
            var state = new DspState();
            var session = new DspParameterSession(client, catalog, state, new Object(), action -> { action.run(); return true; });
            for (var channel : DspChannel.values()) {
                double target = -6 + channel.index() / 10.0;
                int raw = 220 + channel.index();
                var confirmed = session.writeVerifiedUsbGain(channel, target, true, () -> {}, () -> {});
                assertEquals(target, (Double) confirmed.value(), 1e-9);
                assertTrue(confirmed.receiveRevision() > 0);
                assertEquals("00010434%02x%02x00".formatted(channel.index(), raw), peer.lastPayload);
                assertEquals(Peer.GAIN_ADDRESSES[channel.index()] / 50, confirmed.blockIndex());
            }
            var selected = DspChannel.IN_B;
            peer.config[Peer.GAIN_ADDRESSES[1]] = 20;
            assertThrows(UnsupportedDspOperationException.class, () ->
                    session.writeVerifiedUsbGain(selected, -5d, false, () -> {}, () -> {}));
            assertEquals(12, peer.writes);
            assertThrows(IllegalStateException.class, () -> session.writeVerifiedUsbGain(selected, -4d, false,
                    () -> { throw new IllegalStateException("Stale revision"); }, () -> {}));
            peer.linkLastOutputs();
            assertThrows(UnsupportedDspOperationException.class, () ->
                    session.writeVerifiedUsbGain(DspChannel.OUT_8, -5d, false, () -> {}, () -> {}));
            assertEquals(12, peer.writes);
            peer.ignoreWrite = true;
            assertThrows(IOException.class, () -> session.writeVerifiedUsbGain(selected, -4d, false, () -> {}, () -> {}));
            assertEquals(13, peer.writes);
            peer.ignoreWrite = false;
            peer.corruptLinkAfterGain = true;
            assertThrows(IOException.class, () -> session.writeVerifiedUsbGain(selected, -4d, false, () -> {}, () -> {}));
            assertEquals(14, peer.writes);
        }
    }

    @Test
    void usbFirOutputModeAndCrossoversCheckRevisionsOppositePassAndTapBudget() throws Exception {
        var peer = new Peer(true);
        try (var client = MiniUsbFixture.clientFor(peer)) {
            client.connect();
            var settings = new UsbProcessingSettings(DspLibraryLoader.loadFir408(), peer.firmware, client, () -> true);
            for (var output : DspChannel.values()) {
                if (output.index() < 4) continue;
                int pos = output.index() - 4;
                int start = 588 + 108 * pos;
                peer.config[start + 6] = 13;
                peer.config[start + 7] = 15;
                var filters = settings.read(output, "crossover");
                var hp = Map.of("frequencyHz", 1000d, "mode", 10d);
                var confirmed = settings.write(output, "crossover", 1, filters.getFirst().revision(), hp, () -> {});
                assertEquals(1000d, confirmed.values().get("frequencyHz"));
                assertEquals("00010632%02xaa000a0d".formatted(output.index()), peer.lastPayload);
                assertEquals(15, peer.config[start + 7]);
                var lp = Map.of("frequencyHz", 1000d, "mode", 5d);
                assertThrows(IllegalStateException.class, () ->
                        settings.write(output, "crossover", 2, filters.getLast().revision(), lp, () -> {}));
                var updated = settings.read(output, "crossover");
                settings.write(output, "crossover", 2, updated.getLast().revision(), lp, () -> {});
                assertEquals("00010631%02xaa00050f".formatted(output.index()), peer.lastPayload);
                var mode = settings.read(output, "fir-mode").getFirst();
                assertEquals(0d, mode.values().get("mode"));
                settings.write(output, "fir-mode", 0, mode.revision(), Map.of("mode", 1d), () -> {});
                assertEquals("0001034c%02x01".formatted(output.index()), peer.lastPayload);
                var generator = settings.read(output, "fir-generator").getFirst();
                assertFalse(generator.writable());
            }
            assertEquals(24, peer.writes);
            // Activate 1024 taps on four already-enabled outputs; Out5 would exceed 4096.
            for (int pos = 0; pos <= 4; pos++) {
                peer.config[596 + 108 * pos] = 1;
                peer.config[602 + 108 * pos] = 24;
            }
            peer.config[586 + 108 * 4] = 0;
            var mode = settings.read(DspChannel.OUT_5, "fir-mode").getFirst();
            assertThrows(IllegalStateException.class, () -> settings.write(DspChannel.OUT_5, "fir-mode", 0,
                    mode.revision(), Map.of("mode", 1d), () -> {}));
            peer.linkLastOutputs();
            assertFalse(settings.read(DspChannel.OUT_8, "fir-mode").getFirst().writable());
            assertEquals(24, peer.writes);
            assertThrows(UnsupportedDspOperationException.class, () -> settings.read(DspChannel.IN_A, "fir-mode"));
        }
    }

    /** Synthetic addressed USB replies. Firmware layout addresses are independent of the Java catalogs under test. */
    private static final class Peer implements DspUsbTransport {
        static final int[] GAIN_ADDRESSES = {146, 284, 422, 560, 668, 776, 884, 992, 1100, 1208, 1316, 1424};
        boolean corruptLinkAfterGain;
        final boolean fir;
        final String firmware;
        final byte[] config;
        final LinkedBlockingQueue<DecodedFrame> replies = new LinkedBlockingQueue<>();
        boolean ignoreWrite;
        int writes;
        String lastPayload;
        Peer(boolean fir) {
            this.fir = fir;
            firmware = fir ? "FIR408 V0113P" : "DSP408 V0104";
            config = new byte[fir ? 1556 : 1448];
            for (int i = 0; i < 4; i++) config[(fir ? 152 + 138*i : 154 + 140*i)] = (byte)(1 << i);
            for (int i = 0; i < 8; i++) config[outputLinks(i)] = (byte)(1 << i);
            if (fir) config[140] = 0x5a; // Side-chain context in the InA compressor record.
        }
        int outputLinks(int index) { return fir ? 674 + 108*index : 678 + 104*index; }
        void linkLastOutputs() { config[outputLinks(6)] = (byte)0xc0; config[outputLinks(7)] = 0; }
        @Override public byte[] writePayload(byte[] payload) {
            switch (payload[3]) {
                case 0x10 -> reply(new byte[]{1,0,2,0x10,0x1e});
                case 0x13 -> {
                    byte[] id = firmware.getBytes(StandardCharsets.US_ASCII);
                    byte[] response = Arrays.copyOf(new byte[]{1,0,(byte)(1+id.length),0x13}, 4+id.length);
                    System.arraycopy(id,0,response,4,id.length); reply(response);
                }
                case 0x2c -> reply(new byte[]{1,0,8,0x2c,0,0,0,0,0,0,1});
                case 0x27 -> {
                    int offset = Byte.toUnsignedInt(payload[4])*50, size = Math.min(50, config.length-offset);
                    byte[] response = Arrays.copyOf(new byte[]{1,0,(byte)(2+size),0x24,payload[4]},size+5);
                    System.arraycopy(config,offset,response,5,size); reply(response);
                }
                case 0x12 -> reply(new byte[]{1,0,1,1});
                default -> throw new AssertionError("Unexpected generic USB write: " + HexFormat.of().formatHex(payload));
            }
            return DspFrameCodec.encode(payload);
        }
        @Override public boolean supportsProcessingWrites() { return true; }
        @Override public byte[] writeProcessing(byte[] payload) {
            writes++;
            lastPayload = HexFormat.of().formatHex(payload);
            if (!ignoreWrite) switch (payload[3]) {
                case 0x31, 0x32 -> {
                    int pos = payload[4] - 4, pass = payload[3] == 0x32 ? 0 : 1, start = 588 + 108 * pos;
                    System.arraycopy(payload, 5, config, start + 2 * pass, 2);
                    config[start + 4 + pass] = payload[7];
                    config[start + 6 + pass] = payload[8];
                }
                case 0x4c -> config[586 + 108 * (payload[4] - 4)] = payload[5];
                case 0x34 -> {
                    assertTrue(fir);
                    int channel = Byte.toUnsignedInt(payload[4]);
                    System.arraycopy(payload, 5, config, GAIN_ADDRESSES[channel], 2);
                    if (corruptLinkAfterGain) config[outputLinks(0)] = 0;
                }
                case 0x33 -> {
                    System.arraycopy(payload,6,config,fir ? 1408 : 1376,6);
                    int mask = fir ? 1459 : 1435;
                    config[mask] = (byte) ((config[mask] & 0xfe) | payload[12]);
                }
                case 0x3f -> System.arraycopy(payload,5,config,fir ? 1414 : 1392,payload.length-5);
                case 0x30 -> System.arraycopy(payload,5,config,fir ? 128 : 1382,payload.length-5);
                case 0x3e -> System.arraycopy(payload,5,config,24,payload.length-5);
                default -> throw new AssertionError("Unexpected processing command");
            }
            reply(new byte[]{1,0,1,1});
            return DspFrameCodec.encode(payload);
        }
        void reply(byte[] payload) { replies.add(DspFrameCodec.decode(DspFrameCodec.encode(payload))); }
        @Override public Optional<DecodedFrame> readFrame(Duration timeout) throws IOException {
            try { return Optional.ofNullable(replies.poll(timeout.toMillis(),TimeUnit.MILLISECONDS)); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new IOException(interrupted); }
        }
        @Override public void close() {}
    }
}
