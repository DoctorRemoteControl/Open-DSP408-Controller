package de.drremote.dsp408controller.core.service;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PushbackInputStream;
import java.lang.reflect.Field;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;

import de.drremote.dsp408controller.core.net.DspClient;
import de.drremote.dsp408controller.core.net.DspConnectionConfig;
import de.drremote.dsp408controller.core.net.DspFrameCodec;
import de.drremote.dsp408controller.core.protocol.CrossoverSlope;
import de.drremote.dsp408controller.core.protocol.DspChannel;
import de.drremote.dsp408controller.core.protocol.DspProtocol;
import de.drremote.dsp408controller.core.protocol.PeqFilterType;

class DspParameterSessionTest {
    @Test
    void firLoginUsesItsOwnResultAndAllowsRetryAfterRejection() throws Exception {
        try (Peer peer = new Peer("FIR408 V0113P", (input, output) -> {
            byte[] login = read(input);
            assertArrayEquals(new byte[]{0, 1, 6, 0x2D, 0, '9', '2', '8', '4'}, login);
            write(output, login);
            write(output, new byte[]{1, 0, 1, 1});
            write(output, new byte[]{1, 0, 3, 0x2D, 1, 1});
            write(output, new byte[]{2, 0, 3, 0x2D, 0, 1});
            write(output, new byte[]{1, 0, 2, 0x2D, 0});
            write(output, new byte[]{1, 0, 3, 0x2D, 0, 2});
            write(output, new byte[]{1, 0, 3, 0x2D, 0, 0});

            assertArrayEquals(new byte[]{0, 1, 6, 0x2D, 0, '0', '1', '2', '3'}, read(input));
            write(output, new byte[]{1, 0, 3, 0x2D, 0, 1});
        })) {
            DspController controller = new DspController();
            var messages = new java.util.concurrent.CopyOnWriteArrayList<String>();
            peer.connect(controller, messages::add);

            IOException failure = assertThrows(IOException.class, () -> controller.login("9284"));
            assertEquals("DSP rejected the login PIN", failure.getMessage());
            assertTrue(controller.isConnected());
            controller.login("0123");
            assertTrue(controller.isConnected());
            assertTrue(messages.stream().noneMatch(message ->
                    message.contains("9284") || message.contains("0123")
                            || message.contains("39 32 38 34") || message.contains("30 31 32 33")),
                    "Login diagnostics must omit the PIN");
        }
    }

    @Test
    void v0104LoginWaitsForItsResultAndKeepsTheSessionAfterRejection() throws Exception {
        try (Peer peer = new Peer((input, output) -> {
            assertArrayEquals(new byte[]{0, 1, 6, 0x2D, 0, '1', '7', '3', '5'}, read(input));
            write(output, new byte[]{1, 0, 1, 1});
            write(output, new byte[]{1, 0, 3, 0x2D, 1, 1});
            write(output, new byte[]{1, 0, 3, 0x2D, 0, 0});

            assertArrayEquals(new byte[]{0, 1, 6, 0x2D, 0, '4', '2', '9', '6'}, read(input));
            write(output, new byte[]{1, 0, 3, 0x2D, 0, 1});
        })) {
            DspController controller = new DspController();
            var messages = new java.util.concurrent.CopyOnWriteArrayList<String>();
            peer.connect(controller, messages::add);
            IOException failure = assertThrows(IOException.class, () -> controller.login("1735"));
            assertEquals("DSP rejected the login PIN", failure.getMessage());
            assertTrue(controller.isConnected());
            controller.login("4296");
            assertTrue(controller.isConnected());
            assertTrue(messages.stream().noneMatch(message ->
                    message.contains("1735") || message.contains("4296")
                            || message.contains("31 37 33 35") || message.contains("34 32 39 36")));
        }
    }

    @Test
    void unverifiedClassicVersionRetainsTheAcknowledgementLoginPath() throws Exception {
        try (Peer peer = new Peer("DSP408 V0103", (input, output) -> {
            assertArrayEquals(new byte[]{0, 1, 6, 0x2D, 0, '4', '2', '9', '6'}, read(input));
            write(output, new byte[]{1, 0, 1, 1});
        })) {
            DspController controller = peer.connect();
            controller.login("4296");
            assertTrue(controller.isConnected());
        }
    }

    @Test
    void predictedDsp408InputDelayReadbackIsRejectedBeforeNetworkRequests() throws Exception {
        try (Peer peer = new Peer((input, output) -> {
            assertArrayEquals(new byte[]{0, 1, 2, 0x27, 3}, read(input));
            byte[] data = new byte[50];
            data[2] = (byte) 0x80;
            data[3] = 7;
            write(output, block(3, data));
        })) {
            DspParameterSession session = peer.connect().openParameterSession();
            for (DspChannel channel : new DspChannel[]{DspChannel.IN_B, DspChannel.IN_C}) {
                assertThrows(UnsupportedDspOperationException.class, () -> session.readBack(channel, DspParameter.DELAY));
            }
            assertEquals(20.0, (Double) session.readBack(DspChannel.IN_A, DspParameter.DELAY).value(), 1e-10);
        }
    }

    @Test
    void v0104PhaseReadbackUsesTheFullWordLikeTheEditor() throws Exception {
        try (Peer peer = new Peer((input, output) -> {
            for (int highByte : new int[]{1, 0}) {
                assertArrayEquals(new byte[]{0, 1, 2, 0x27, 3}, read(input));
                byte[] data = new byte[50];
                data[1] = (byte) highByte;
                write(output, block(3, data));
            }
        })) {
            var controller = peer.connect();
            var session = controller.openParameterSession();
            assertEquals(true, session.readBack(DspChannel.IN_A, DspParameter.PHASE).value());
            assertTrue(controller.state().channel(DspChannel.IN_A).phaseInverted());
            assertEquals(false, session.readBack(DspChannel.IN_A, DspParameter.PHASE).value());
            assertFalse(controller.state().channel(DspChannel.IN_A).phaseInverted());
        }
    }

    @Test
    void v0104MuteReadbackRequiresTheHighByteOfTheMask() throws Exception {
        try (Peer peer = new Peer((input, output) -> {
            assertArrayEquals(new byte[]{0, 1, 2, 0x27, 0x1C}, read(input));
            byte[] data = new byte[11];
            data[10] = (byte) 0x80;
            write(output, block(0x1C, data));
            assertArrayEquals(new byte[]{0, 1, 2, 0x27, 0x1C}, read(input));
            data = java.util.Arrays.copyOf(data, 50);
            data[11] = 0x40;
            write(output, block(0x1C, data));
        })) {
            var session = peer.connect().openParameterSession();
            assertThrows(IOException.class, () -> session.readBack(DspChannel.OUT_8, DspParameter.MUTE));
            assertEquals(true, session.readBack(DspChannel.OUT_8, DspParameter.MUTE).value());
        }
    }

    @Test
    void firReadbackUsesMeasuredFieldOffsets() throws Exception {
        try (Peer peer = new Peer("FIR408 V0113P", (input, output) -> {
            for (int i = 0; i < 4; i++) {
                assertArrayEquals(new byte[]{0, 1, 2, 0x27, 0x1C}, read(input));
                byte[] data = new byte[50];
                data[24] = 24; // FIR Out8 gain 280 => 0dB.
                data[25] = 1;
                data[26] = (byte) (i == 1 ? 1 : 0); // FIR Out8 phase.
                data[28] = (byte) 0x80; // FIR Out8 delay 1920 => 20ms.
                data[29] = 7;
                write(output, block(0x1C, data));
            }
        })) {
            DspController controller = peer.connect();
            DspParameterSession session = controller.openParameterSession();
            assertTrue(session.catalog().firmwareRecognized());
            assertEquals(0.0, (Double) session.readBack(DspChannel.OUT_8, DspParameter.GAIN).value(), 1e-10);
            assertEquals(true, session.readBack(DspChannel.OUT_8, DspParameter.PHASE).value());
            assertEquals(false, session.readBack(DspChannel.OUT_8, DspParameter.PHASE).value());
            assertEquals(20.0, (Double) session.readBack(DspChannel.OUT_8, DspParameter.DELAY).value(), 1e-10);
        }
    }

    @Test
    void usbOut8VerificationRequiresTheCompleteFirBlock() throws Exception {
        try (Peer peer = new Peer("FIR408 V0113P", (input, output) -> {
            for (int size : new int[]{26, 50}) {
                assertArrayEquals(new byte[]{0, 1, 2, 0x27, 0x1C}, read(input));
                byte[] data = new byte[size];
                data[24] = 0x13;
                data[25] = 1;
                write(output, block(0x1C, data));
            }
        })) {
            DspController controller = peer.connect();
            var catalog = new DspParameterCatalog(controller.parameterCatalog().library(),
                    "FIR408 V0113P", true, true);
            var session = new DspParameterSession(client(controller), catalog, controller.state(),
                    new Object(), action -> { action.run(); return true; });

            assertThrows(IOException.class, () -> session.readBack(DspChannel.OUT_8, DspParameter.GAIN));
            assertEquals(-0.5, session.readBack(DspChannel.OUT_8, DspParameter.GAIN).value());
        }
    }

    @Test
    void firMuteReadbackConfirmsEachChannelFromItsBenchMask() throws Exception {
        // Single-bit markers from the archived V0113P readback, in channel order.
        int[][] masks = {{1, 0}, {2, 0}, {4, 0}, {8, 0}, {0, 1}, {0, 2},
                {0, 4}, {0, 8}, {0, 16}, {0, 32}, {0, 64}, {0, 128}};
        try (Peer peer = new Peer("FIR408 V0113P", (input, output) -> {
            for (int[] mask : masks) {
                assertArrayEquals(new byte[]{0, 1, 2, 0x27, 0x1C}, read(input));
                byte[] data = new byte[50];
                data[32] = (byte) mask[0];
                data[34] = (byte) mask[1];
                write(output, block(0x1C, data));
            }
        })) {
            DspController controller = peer.connect();
            DspParameterSession session = controller.openParameterSession();
            for (DspChannel marker : DspChannel.values()) {
                assertEquals(true, session.readBack(marker, DspParameter.MUTE).value(), marker.toString());
                for (DspChannel channel : DspChannel.values()) {
                    var state = controller.state().channel(channel);
                    assertEquals(channel == marker, state.muted(), channel.toString());
                    assertTrue(state.muteConfirmedFromDevice(), channel.toString());
                }
            }
        }
    }

    @Test
    void unknownFirFirmwareDoesNotUseExtendedMuteConfirmation() throws Exception {
        try (Peer peer = new Peer("FIR408 V9999", (input, output) -> {
            assertArrayEquals(new byte[]{0, 1, 2, 0x27, 0x1C}, read(input));
            byte[] data = new byte[50];
            data[32] = 8;
            data[34] = (byte) 0x80;
            write(output, block(0x1C, data));
        })) {
            DspController controller = peer.connect();
            controller.state().markMuted(DspChannel.IN_A, true, "tx");
            assertThrows(UnsupportedDspOperationException.class,
                    () -> controller.openParameterSession().readBack(DspChannel.IN_A, DspParameter.MUTE));
            controller.readParameterBlock(0x1C);

            var inA = controller.state().channel(DspChannel.IN_A);
            assertTrue(inA.muted());
            assertTrue(inA.muteDirty());
            assertFalse(inA.muteConfirmedFromDevice());
            assertTrue(controller.state().channel(DspChannel.IN_D).muteConfirmedFromDevice());
            assertTrue(controller.state().channel(DspChannel.OUT_8).muteConfirmedFromDevice());
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"3, 0, OUT_1", "3, 0, OUT_2", "3, 2, OUT_1", "65, 2, OUT_2"})
    void firCrossoverRejectsGroupedAndInvalidLinksBeforeSending(int firstMask, int secondMask, DspChannel channel)
            throws Exception {
        try (Peer peer = new Peer("FIR408 V0113P", (input, output) -> {
            var settings = new byte[50];
            serveCrossoverBlock(input, output, channel == DspChannel.OUT_1 ? 0x0B : 0x0D, settings);
            if (channel == DspChannel.OUT_2) serveCrossoverBlock(input, output, 0x0E, settings);
            serveFirOutputLinks(input, output, firstMask, secondMask);
            assertThrows(java.net.SocketTimeoutException.class, () -> read(input));
        })) {
            var controller = peer.connect();
            var failure = assertThrows(UnsupportedDspOperationException.class, () ->
                    controller.setCrossoverHighPass(channel, 1000.0, CrossoverSlope.LR_24, false));
            assertTrue(failure.getMessage().contains("independent channel"));
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"false, false", "true, false", "false, true"})
    void firOut8CrossoverPreservesQAcrossBlockBoundaryAndChecksReadback(boolean qChanged, boolean linksChanged) throws Exception {
        try (Peer peer = new Peer("FIR408 V0113P", (input, output) -> {
            byte[] settings = new byte[50];
            settings[44] = 20;
            settings[46] = (byte) 230;
            settings[48] = 5;
            byte[] qContext = new byte[50];
            qContext[0] = 36;
            qContext[1] = 37;
            serveCrossoverBlock(input, output, 0x1A, settings);
            serveCrossoverBlock(input, output, 0x1B, qContext);
            serveFirOutputLinks(input, output, 1, 2);
            assertArrayEquals(new byte[]{0, 1, 6, 0x32, 0x0B, (byte) 171, 0, 10, 36}, read(input));
            write(output, new byte[]{1, 0, 1, 1});
            settings[44] = (byte) 171;
            settings[48] = 10;
            if (qChanged) qContext[0] = 10;
            serveFirOutputLinks(input, output, linksChanged ? 3 : 1, linksChanged ? 0 : 2);
            serveCrossoverBlock(input, output, 0x1A, settings);
            serveCrossoverBlock(input, output, 0x1B, qContext);
        })) {
            DspController controller = peer.connect();
            if (qChanged || linksChanged) {
                IOException error = assertThrows(IOException.class, () ->
                        controller.setCrossoverHighPass(DspChannel.OUT_8, 1011.61945, CrossoverSlope.LR_24, false));
                assertTrue(error.getMessage().contains(qChanged ? "readback differs" : "link bank changed"));
            } else {
                controller.setCrossoverHighPass(DspChannel.OUT_8, 1011.61945, CrossoverSlope.LR_24, false);
                assertTrue(controller.state().crossover(DspChannel.OUT_8).highPass().frequencyConfirmedFromDevice());
                assertEquals(1023.373891996775, controller.state().crossover(DspChannel.OUT_8).highPass().frequencyHz(), 1e-10);
            }
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "short, false", "source, false", "destination, false",
            "short, true", "source, true", "destination, true"
    })
    void firCrossoverRequiresAFullAddressedBlockBeforeAndAfterWriting(String malformed, boolean afterWrite)
            throws Exception {
        try (Peer peer = new Peer("FIR408 V0113P", (input, output) -> {
            byte[] settings = new byte[50];
            byte[] record = {20, 0, 0x2C, 1, 5, 15, 17, 15};
            System.arraycopy(record, 0, settings, 38, record.length);
            if (afterWrite) {
                serveCrossoverBlock(input, output, 0x0B, settings);
                serveFirOutputLinks(input, output, 1, 2);
                assertArrayEquals(new byte[]{0, 1, 6, 0x32, 4, (byte) 170, 0, 10, 17}, read(input));
                write(output, new byte[]{1, 0, 1, 1});
                settings[38] = (byte) 170;
                settings[42] = 10;
                serveFirOutputLinks(input, output, 1, 2);
            }

            assertArrayEquals(new byte[]{0, 1, 2, 0x27, 0x0B}, read(input));
            // The truncated reply still includes all eight crossover bytes.
            byte[] reply = block(0x0B, "short".equals(malformed) ? Arrays.copyOf(settings, 46) : settings);
            if ("source".equals(malformed)) reply[0] = 2;
            if ("destination".equals(malformed)) reply[1] = 2;
            write(output, reply);
            if (!afterWrite) assertThrows(java.net.SocketTimeoutException.class, () -> read(input));
        })) {
            var log = new java.util.concurrent.CopyOnWriteArrayList<String>();
            DspController controller = new DspController();
            peer.connect(controller, log::add);
            IOException failure = assertThrows(IOException.class, () ->
                    controller.setCrossoverHighPass(DspChannel.OUT_1, 1000.0, CrossoverSlope.LR_24, false));
            if ("short".equals(malformed)) {
                assertTrue(failure.getMessage().contains("addressed 50-byte parameter block"), failure::getMessage);
            } else {
                assertTrue(log.stream().anyMatch(line -> line.contains("Ignoring unrelated DSP frame")), log::toString);
            }
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"38, 45", "40, 45", "42, 21", "43, 21", "44, 37", "44, 255"})
    void firCrossoverRejectsUnknownStoredSelectorsBeforeWriting(int blockOffset, int raw) throws Exception {
        try (Peer peer = new Peer("FIR408 V0113P", (input, output) -> {
            byte[] settings = new byte[50];
            byte[] record = {0x2C, 1, 0x2C, 1, 5, 10, 36, 10};
            System.arraycopy(record, 0, settings, 38, record.length);
            settings[blockOffset] = (byte) raw;
            serveCrossoverBlock(input, output, 0x0B, settings);
            assertThrows(java.net.SocketTimeoutException.class, () -> read(input));
        })) {
            DspController controller = peer.connect();
            var failure = assertThrows(UnsupportedDspOperationException.class, () ->
                    controller.setCrossoverHighPass(DspChannel.OUT_1, 1000.0, CrossoverSlope.LR_24, false));
            assertTrue(failure.getMessage().contains("outside the verified range"));
        }
    }

    @Test
    void firLowPassBypassKeepsRawFrequencyAndReturnsTheSentPayload() throws Exception {
        byte[] payload = {0, 1, 6, 0x31, 0x04, 0x2C, 1, 0, 15};
        try (Peer peer = new Peer("FIR408 V0113P", (input, output) -> {
            byte[] settings = new byte[50];
            byte[] record = {20, 0, 0x2C, 1, 5, 15, 17, 15};
            System.arraycopy(record, 0, settings, 38, record.length);
            serveCrossoverBlock(input, output, 0x0B, settings);
            serveFirOutputLinks(input, output, 1, 2);
            assertArrayEquals(payload, read(input));
            write(output, new byte[]{1, 0, 1, 1});
            settings[43] = 0;
            serveFirOutputLinks(input, output, 1, 2);
            serveCrossoverBlock(input, output, 0x0B, settings);
            serveCrossoverBlock(input, output, 0x0B, settings);
            serveFirOutputLinks(input, output, 1, 2);
            assertArrayEquals(new byte[]{0, 1, 6, 0x31, 0x04, 0x2C, 1, 15, 15}, read(input));
            write(output, new byte[]{1, 0, 1, 1});
            settings[43] = 15;
            serveFirOutputLinks(input, output, 1, 2);
            serveCrossoverBlock(input, output, 0x0B, settings);
        })) {
            DspController controller = peer.connect();
            assertArrayEquals(payload, controller.writeCrossover(DspChannel.OUT_1, false, null, null, true));
            var lowPass = controller.state().crossover(DspChannel.OUT_1).lowPass();
            assertTrue(lowPass.bypass());
            assertEquals(CrossoverSlope.LR_36, lowPass.slope());
            assertFalse(lowPass.slopeConfirmedFromDevice());
            controller.setCrossoverLowPassBypass(DspChannel.OUT_1, false);
            assertFalse(lowPass.bypass());
            assertTrue(lowPass.slopeConfirmedFromDevice());
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "IN_A, 2, 42", "IN_B, 5, 32", "IN_C, 8, 22", "IN_D, 11, 12"
    })
    void classicInputLowPassReadsAndPreservesItsActiveSlope(DspChannel channel, int block, int offset)
            throws Exception {
        try (Peer peer = new Peer((input, output) -> {
            byte[] settings = classicCrossoverSettings();
            byte[] record = {13, 0, (byte) 200, 0, 20, 19};
            int address = block * 50 + offset;
            System.arraycopy(record, 0, settings, address, record.length);
            serveClassicCrossoverBlocks(input, output, settings, block); // Explicit scan.
            int[] selectors = block == 2 ? new int[]{2, 3, 5, 8, 11} : new int[]{3, 5, 8, 11};
            serveClassicCrossoverBlocks(input, output, settings, selectors);
            assertArrayEquals(new byte[]{0, 1, 5, 0x31, (byte) channel.index(), (byte) 170, 0, 19}, read(input));
            write(output, new byte[]{1, 0, 1, 1});
            settings[address + 2] = (byte) 170;
            serveClassicCrossoverBlocks(input, output, settings, selectors);
        })) {
            DspController controller = peer.connect();
            controller.scanParameterBlocks(List.of(block));
            var crossover = controller.state().crossover(channel);
            assertEquals(CrossoverSlope.BS_48, crossover.lowPass().slope());
            assertEquals(2000.0, crossover.lowPass().frequencyHz(), 1e-10);
            assertTrue(crossover.lowPass().slopeConfirmedFromDevice());
            assertFalse(crossover.lowPass().bypass());
            controller.setCrossoverLowPassFrequency(channel, 1000.0);
            assertEquals(1000.0, crossover.lowPass().frequencyHz());
            assertTrue(crossover.lowPass().frequencyConfirmedFromDevice());
            assertEquals(CrossoverSlope.LR_48, crossover.highPass().slope());
            assertEquals(26.58334877971397, crossover.highPass().frequencyHz(), 1e-10);
            assertTrue(crossover.highPass().frequencyConfirmedFromDevice());
        }
    }

    @Test
    void firCrossoverUsesEditorFrequencyAndPreservesOtherPassAndBothQValues() throws Exception {
        byte[] settings = new byte[50];
        byte[] record = {20, 0, 0x2C, 1, 5, 20, 17, 15};
        System.arraycopy(record, 0, settings, 38, record.length);
        byte[] payload = {0, 1, 6, 0x31, 4, (byte) 171, 0, 20, 15};
        try (Peer peer = new Peer("FIR408 V0113P", (input, output) -> {
            serveCrossoverBlock(input, output, 0x0B, settings);
            serveCrossoverBlock(input, output, 0x0B, settings);
            serveFirOutputLinks(input, output, 1, 2);
            assertArrayEquals(payload, read(input));
            write(output, new byte[]{1, 0, 1, 1});
            settings[40] = (byte) 171;
            settings[41] = 0;
            serveFirOutputLinks(input, output, 1, 2);
            serveCrossoverBlock(input, output, 0x0B, settings);
        })) {
            DspController controller = peer.connect();
            var pair = controller.readDsp408Crossover(DspChannel.OUT_1);
            assertEquals(20, pair.highPass().frequency());
            assertEquals(300, pair.lowPass().frequency());
            assertEquals(20, pair.lowPass().mode());
            assertArrayEquals(payload,
                    controller.writeCrossover(DspChannel.OUT_1, false, 1011.61945, null, null));
            var filters = controller.state().crossover(DspChannel.OUT_1);
            assertEquals(1023.373891996775, filters.lowPass().frequencyHz(), 1e-10);
            assertEquals(CrossoverSlope.LR_48, filters.lowPass().slope());
            assertTrue(filters.lowPass().frequencyConfirmedFromDevice());
            assertEquals(CrossoverSlope.LR_12, filters.highPass().slope());
            assertTrue(filters.highPass().frequencyConfirmedFromDevice());
        }
    }

    @Test
    void classicOut2EditUsesTheFreshModeAndConfirmsBothPasses() throws Exception {
        byte[] before = {(byte) 170, 0, (byte) 200, 0, 6, 15};
        byte[] after = {(byte) 170, 0, (byte) 230, 0, 6, 15};
        try (Peer peer = new Peer((input, output) -> {
            serveOut2Crossover(input, output, before);
            assertArrayEquals(new byte[]{0, 1, 5, 0x31, 5, (byte) 230, 0, 15}, read(input));
            write(output, new byte[]{1, 0, 1, 1});
            serveOut2Crossover(input, output, after);
        })) {
            DspController controller = peer.connect();
            controller.state().markCrossoverLowPassFromDevice(DspChannel.OUT_2, 800, CrossoverSlope.BW_6,
                    false, "stale preset");
            assertDoesNotThrow(() -> controller.setCrossoverLowPassFrequency(DspChannel.OUT_2, 4000));
            var filters = controller.state().crossover(DspChannel.OUT_2);
            assertEquals(CrossoverSlope.BW_18, filters.highPass().slope());
            assertEquals(CrossoverSlope.LR_36, filters.lowPass().slope());
            assertEquals(4000.0, filters.lowPass().frequencyHz(), 1e-9);
            assertTrue(filters.lowPass().frequencyConfirmedFromDevice());
        }
    }

    @Test
    void classicOut2WriteRejectsAChangedCompanionDespiteTheAck() throws Exception {
        byte[] before = {(byte) 170, 0, (byte) 200, 0, 6, 15};
        byte[] changedCompanion = {(byte) 171, 0, (byte) 230, 0, 6, 15};
        try (Peer peer = new Peer((input, output) -> {
            serveOut2Crossover(input, output, before);
            assertArrayEquals(new byte[]{0, 1, 5, 0x31, 5, (byte) 230, 0, 15}, read(input));
            write(output, new byte[]{1, 0, 1, 1});
            serveOut2Crossover(input, output, changedCompanion);
        })) {
            DspController controller = peer.connect();
            var error = assertThrows(IOException.class,
                    () -> controller.setCrossoverLowPass(DspChannel.OUT_2, 4000, CrossoverSlope.LR_36, false));
            assertTrue(error.getMessage().contains("selected and opposite filters"), error::getMessage);
            assertFalse(controller.isConnected());
        }
    }

    private static void serveOut2Crossover(PushbackInputStream input, OutputStream output, byte[] pair)
            throws Exception {
        byte[] settings = classicCrossoverSettings();
        System.arraycopy(pair, 0, settings, 698, pair.length);
        settings[886] = 12; // Out3 and Out4 may be linked while Out2 is independent.
        settings[990] = 0;
        serveClassicOut2Crossover(input, output, settings);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "IN_A, 154, 294, false", "IN_B, 154, 294, false",
            "OUT_1, 678, 782, true", "OUT_2, 678, 782, true"
    })
    void classicCrossoverRefusesLinkedLeadersAndFollowersBeforeTransmission(
            DspChannel channel, int leader, int follower, boolean lowLevel) throws Exception {
        byte[] settings = classicCrossoverSettings();
        settings[leader] = 3;
        settings[follower] = 0;
        try (Peer peer = new Peer((input, output) -> {
            switch (channel) {
                case IN_A -> serveClassicCrossoverBlocks(input, output, settings, 2, 3, 5, 8, 11);
                case IN_B -> serveClassicCrossoverBlocks(input, output, settings, 3, 5, 8, 11);
                case OUT_1 -> serveClassicOut1Crossover(input, output, settings);
                case OUT_2 -> serveClassicOut2Crossover(input, output, settings);
                default -> throw new AssertionError(channel);
            }
            assertThrows(java.net.SocketTimeoutException.class, () -> read(input));
        })) {
            DspController controller = peer.connect();
            var error = assertThrows(UnsupportedDspOperationException.class, () -> {
                if (lowLevel) {
                    client(controller).setCrossoverHighPass(channel, 1000, CrossoverSlope.LR_24, false);
                } else {
                    controller.setCrossoverLowPassFrequency(channel, 4000);
                }
            });
            assertTrue(error.getMessage().contains("independent target"), error::getMessage);
            assertTrue(controller.isConnected());
        }
    }

    @Test
    void classicCrossoverRefusesAnIndependentTargetWhenAnotherLinkWordIsInvalid() throws Exception {
        byte[] settings = classicCrossoverSettings();
        settings[1407] = 1; // Invalid high byte of the Out8 link word.
        try (Peer peer = new Peer((input, output) -> {
            serveClassicOut1Crossover(input, output, settings);
            assertThrows(java.net.SocketTimeoutException.class, () -> read(input));
        })) {
            DspController controller = peer.connect();
            assertThrows(UnsupportedDspOperationException.class,
                    () -> controller.setCrossoverLowPass(DspChannel.OUT_1, 1000, CrossoverSlope.LR_24, false));
            assertTrue(controller.isConnected());
        }
    }

    @Test
    void classicCrossoverRejectsAnAckWhenAnotherLinkGroupChanges() throws Exception {
        byte[] settings = classicCrossoverSettings();
        try (Peer peer = new Peer((input, output) -> {
            serveClassicOut1Crossover(input, output, settings);
            assertArrayEquals(new byte[]{0, 1, 5, 0x31, 4, (byte) 170, 0, 10}, read(input));
            write(output, new byte[]{1, 0, 1, 1});
            settings[596] = (byte) 170;
            settings[599] = 10;
            settings[1302] = (byte) 192; // Out7 leads the new Out7+Out8 group. Out1 is still independent.
            settings[1406] = 0;
            serveClassicOut1Crossover(input, output, settings);
        })) {
            DspController controller = peer.connect();
            var error = assertThrows(IOException.class,
                    () -> controller.setCrossoverLowPass(DspChannel.OUT_1, 1000, CrossoverSlope.LR_24, false));
            assertTrue(error.getMessage().contains("link bank changed"), error::getMessage);
            assertFalse(controller.isConnected());
        }
    }

    @Test
    void classicCrossoverRejectsATruncatedTailBeforeSending() throws Exception {
        byte[] settings = classicCrossoverSettings();
        try (Peer peer = new Peer((input, output) -> {
            serveClassicOut1Crossover(input, output, Arrays.copyOf(settings, settings.length - 1));
            assertThrows(java.net.SocketTimeoutException.class, () -> read(input));
        })) {
            DspController controller = peer.connect();
            var error = assertThrows(IOException.class,
                    () -> controller.setCrossoverLowPass(DspChannel.OUT_1, 1000, CrossoverSlope.LR_24, false));
            assertTrue(error.getMessage().contains("48-byte parameter block reply for 0x1C"), error::getMessage);
            assertTrue(controller.isConnected());
        }
    }

    private static byte[] classicCrossoverSettings() {
        int[] linkAddresses = {154, 294, 434, 574, 678, 782, 886, 990, 1094, 1198, 1302, 1406};
        byte[] settings = new byte[1448];
        for (int index = 0; index < linkAddresses.length; index++) {
            settings[linkAddresses[index]] = (byte) (1 << (index < 4 ? index : index - 4));
        }
        return settings;
    }

    private static void serveClassicOut1CrossoverPair(PushbackInputStream input, OutputStream output, byte[] block)
            throws Exception {
        byte[] settings = classicCrossoverSettings();
        System.arraycopy(block, 0, settings, 550, block.length);
        serveClassicOut1Crossover(input, output, settings);
    }

    private static void serveClassicOut1Crossover(PushbackInputStream input, OutputStream output, byte[] settings)
            throws Exception {
        serveClassicCrossoverBlocks(input, output, settings, 11, 13, 15, 17, 19, 21, 23, 26, 28);
    }

    private static void serveClassicOut2Crossover(PushbackInputStream input, OutputStream output, byte[] settings)
            throws Exception {
        serveClassicCrossoverBlocks(input, output, settings, 13, 14, 15, 17, 19, 21, 23, 26, 28);
    }

    private static void serveClassicCrossoverBlocks(PushbackInputStream input, OutputStream output, byte[] settings,
                                                    int... selectors) throws Exception {
        for (int selector : selectors) {
            int start = selector * 50;
            serveCrossoverBlock(input, output, selector, Arrays.copyOfRange(settings, start,
                    Math.min(start + 50, settings.length)));
        }
    }

    @Test
    void lowLevelClientUsesTheV0104CodecOnClassicDsp408() throws Exception {
        try (Peer peer = new Peer((input, output) -> {
            byte[] settings = new byte[50];
            serveClassicOut1CrossoverPair(input, output, settings);
            assertArrayEquals(new byte[]{0, 1, 5, 0x32, 4, (byte) 171, 0, 19}, read(input));
            write(output, new byte[]{1, 0, 1, 1});
            settings[44] = (byte) 171;
            settings[48] = 19;
            serveClassicOut1CrossoverPair(input, output, settings);
        })) {
            client(peer.connect()).setCrossoverHighPass(DspChannel.OUT_1, 1011.61945, CrossoverSlope.BS_48, false);
        }
    }

    @Test
    void classicCrossoverKeepsItsFiveByteBody() throws Exception {
        try (Peer peer = new Peer((input, output) -> {
            byte[] settings = new byte[50];
            serveClassicOut1CrossoverPair(input, output, settings);
            assertArrayEquals(new byte[]{0, 1, 5, 0x31, 0x04, (byte) 170, 0, 10}, read(input));
            write(output, new byte[]{1, 0, 1, 1});
            settings[46] = (byte) 170;
            settings[49] = 10;
            serveClassicOut1CrossoverPair(input, output, settings);
        })) {
            peer.connect().setCrossoverLowPass(DspChannel.OUT_1, 1000.0, CrossoverSlope.LR_24, false);
        }
    }

    @Test
    void lowLevelLegacyCrossoverRefusesBothShortWritesOnFir408() throws Exception {
        try (Peer peer = new Peer("FIR408 V0113P", (input, output) -> {
            assertThrows(java.net.SocketTimeoutException.class, () -> read(input));
        })) {
            DspClient client = client(peer.connect());
            assertThrows(UnsupportedOperationException.class,
                    () -> client.setCrossoverHighPass(DspChannel.OUT_1, 1000.0, CrossoverSlope.LR_24, false));
            assertThrows(UnsupportedOperationException.class,
                    () -> client.setCrossoverLowPass(DspChannel.OUT_1, 1000.0, CrossoverSlope.LR_24, false));
        }
    }

    @Test
    void lowLevelV0104CrossoverRetainsBothShortWriteCommandsAndVerifiesThem() throws Exception {
        try (Peer peer = new Peer((input, output) -> {
            byte[] settings = new byte[50];
            serveClassicOut1CrossoverPair(input, output, settings);
            assertArrayEquals(new byte[]{0, 1, 5, 0x32, 0x04, (byte) 170, 0, 10}, read(input));
            write(output, new byte[]{1, 0, 1, 1});
            settings[44] = (byte) 170;
            settings[48] = 10;
            serveClassicOut1CrossoverPair(input, output, settings);
            serveClassicOut1CrossoverPair(input, output, settings);
            assertArrayEquals(new byte[]{0, 1, 5, 0x31, 0x04, (byte) 170, 0, 10}, read(input));
            write(output, new byte[]{1, 0, 1, 1});
            settings[46] = (byte) 170;
            settings[49] = 10;
            serveClassicOut1CrossoverPair(input, output, settings);
        })) {
            DspClient client = client(peer.connect());
            client.setCrossoverHighPass(DspChannel.OUT_1, 1000.0, CrossoverSlope.LR_24, false);
            client.setCrossoverLowPass(DspChannel.OUT_1, 1000.0, CrossoverSlope.LR_24, false);
        }
    }

    @Test
    void lowLevelV0104CrossoverRejectsAnAckWithoutTheSelectedChange() throws Exception {
        try (Peer peer = new Peer((input, output) -> {
            byte[] unchanged = new byte[50];
            serveClassicOut1CrossoverPair(input, output, unchanged);
            assertArrayEquals(new byte[]{0, 1, 5, 0x32, 4, (byte) 170, 0, 10}, read(input));
            write(output, new byte[]{1, 0, 1, 1});
            serveClassicOut1CrossoverPair(input, output, unchanged);
        })) {
            DspClient client = client(peer.connect());
            assertThrows(IOException.class,
                    () -> client.setCrossoverHighPass(DspChannel.OUT_1, 1000.0, CrossoverSlope.LR_24, false));
            assertFalse(client.isConnected());
        }
    }

    @Test
    void classicOut2WriteDiscardsAnAckFromAnotherAddressWithoutRetrying() throws Exception {
        byte[] before = {(byte) 170, 0, (byte) 200, 0, 6, 15};
        try (Peer peer = new Peer((input, output) -> {
            serveOut2Crossover(input, output, before);
            assertArrayEquals(new byte[]{0, 1, 5, 0x31, 5, (byte) 230, 0, 15}, read(input));
            write(output, new byte[]{2, 0, 1, 1});
            assertThrows(IOException.class, () -> read(input));
        })) {
            DspController controller = peer.connect();
            assertThrows(IOException.class,
                    () -> controller.setCrossoverLowPass(DspChannel.OUT_2, 4000, CrossoverSlope.LR_36, false));
            assertFalse(controller.isConnected());
        }
    }

    @Test
    void directFirTcpClientChangesOnlyTheInputBandQ() throws Exception {
        byte[] config = new byte[1556];
        for (int ch = 0; ch < 4; ch++) config[152 + 138 * ch] = (byte) (1 << ch);
        for (int ch = 0; ch < 8; ch++) config[674 + 108 * ch] = (byte) (1 << ch);
        byte[] original = {89, 0, (byte) 201, 0, 35, 4};
        System.arraycopy(original, 0, config, 122, original.length);
        config[1436] = (byte) 0xA1;
        try (Peer peer = new Peer("FIR408 V0113P", (input, output) -> {
            serveMatchingSettingsReads(input, output, config, 14);
            assertArrayEquals(new byte[]{0, 1, 10, 0x33, 0, 7, 89, 0, (byte) 201, 0, 21, 4, 1}, read(input));
            config[126] = 21;
            write(output, new byte[]{1, 0, 1, 1});
            serveMatchingSettingsReads(input, output, config, 14);
        })) {
            client(peer.connect()).setInputPeqQ(0, 8, 1.3);
        }
    }

    private static void serveMatchingSettingsReads(PushbackInputStream input, OutputStream output,
                                                   byte[] config, int count) throws Exception {
        for (int index = 0; index < count; index++) {
            byte[] request = read(input);
            assertEquals(0x27, request[3] & 255);
            int selector = request[4] & 255;
            int offset = selector * 50;
            write(output, block(selector, java.util.Arrays.copyOfRange(config, offset, Math.min(offset + 50, config.length))));
        }
    }

    @Test
    void directFirTcpClientCannotWriteAfterAShortPreRead() throws Exception {
        try (Peer peer = new Peer("FIR408 V0113P", (input, output) -> {
            byte[] request = read(input);
            assertEquals(0x27, request[3] & 255);
            write(output, block(request[4] & 255, new byte[49]));
            assertNoFurtherUpload(input);
        })) {
            var direct = client(peer.connect());
            assertThrows(IOException.class, () -> direct.setOutputPeqFrequency(8, 9, 1000));
        }
    }

    @Test
    void firPeqWritesTheEditorQSelectorForInputsAndOutputs() throws Exception {
        byte[] inputFields = new byte[50];
        inputFields[22] = 120;
        inputFields[24] = (byte) 170;
        inputFields[26] = 20;
        byte[] outputFields = new byte[50];
        outputFields[4] = 120;
        outputFields[6] = (byte) 170;
        outputFields[8] = 20;
        byte[] bypass = new byte[50];
        bypass[36] = (byte) 0x80;
        bypass[44] = 1;

        try (Peer peer = new Peer("FIR408 V0113P", (input, output) -> {
            serveCrossoverBlock(input, output, 0x02, inputFields);
            serveCrossoverBlock(input, output, 0x0C, outputFields);
            serveCrossoverBlock(input, output, 0x1C, bypass);
            assertArrayEquals(new byte[]{0, 1, 10, 0x33, 0, 7, 120, 0, (byte) 170, 0, 21, 0, 1}, read(input));
            write(output, new byte[]{1, 0, 1, 1});
            assertArrayEquals(new byte[]{0, 1, 10, 0x33, 4, 0, 120, 0, (byte) 170, 0, 21, 0, 1}, read(input));
            write(output, new byte[]{1, 0, 1, 1});
            inputFields[26] = 21;
            outputFields[8] = 21;
            serveCrossoverBlock(input, output, 0x02, inputFields);
            serveCrossoverBlock(input, output, 0x0C, outputFields);
        })) {
            DspController controller = peer.connect();
            controller.scanParameterBlocks(List.of(0x02, 0x0C, 0x1C));
            controller.setInputPeqQ(DspChannel.IN_A, 8, 1.30);
            controller.setOutputPeqQ(DspChannel.OUT_1, 1, 1.30);
            controller.scanParameterBlocks(List.of(0x02, 0x0C));

            var inputPeq = controller.state().inputPeq(DspChannel.IN_A).band(8);
            var outputPeq = controller.state().outputPeq(DspChannel.OUT_1).band(1);
            for (var band : List.of(inputPeq, outputPeq)) {
                assertEquals(1000.0, band.frequencyHz());
                assertEquals(1.3, band.q(), 1e-12);
                assertEquals(21, band.rawQ());
                assertTrue(band.qConfirmedFromDevice());
                assertTrue(band.bypass());
            }
        }
    }

    @Test
    void v0104PeqWritesEditorQAndRetainsTheOtherFieldsFromReadback() throws Exception {
        byte[] inputFields = new byte[50];
        inputFields[36] = 120;
        inputFields[38] = (byte) 170;
        inputFields[40] = 21;
        byte[] outputFields = new byte[50];
        outputFields[0] = 120;
        outputFields[2] = (byte) 170;
        outputFields[4] = 21;
        byte[] bypass = new byte[48];
        bypass[12] = (byte) 0x80;
        try (Peer peer = new Peer((input, output) -> {
            serveCrossoverBlock(input, output, 0x02, inputFields);
            serveCrossoverBlock(input, output, 0x0C, outputFields);
            serveCrossoverBlock(input, output, 0x1C, bypass);

            assertArrayEquals(new byte[]{0, 1, 10, 0x33, 0, 7, 122, 0, (byte) 170, 0, 21, 0, 1}, read(input));
            write(output, new byte[]{1, 0, 1, 1});
            assertArrayEquals(new byte[]{0, 1, 10, 0x33, 4, 0, 120, 0, (byte) 200, 0, 21, 0, 0}, read(input));
            write(output, new byte[]{1, 0, 1, 1});
            assertArrayEquals(new byte[]{0, 1, 10, 0x33, 4, 0, 120, 0, (byte) 200, 0, 100, 0, 0}, read(input));
            write(output, new byte[]{1, 0, 1, 1});
            assertArrayEquals(new byte[]{0, 1, 10, 0x33, 4, 0, 120, 0, (byte) 200, 0, 21, 0, 0}, read(input));
            write(output, new byte[]{1, 0, 1, 1});
            assertArrayEquals(new byte[]{0, 1, 10, 0x33, 4, 0, 120, 0, (byte) 200, 0, 21, 0, 0}, read(input));
            write(output, new byte[]{1, 0, 1, 1});

            outputFields[2] = (byte) 200;
            serveCrossoverBlock(input, output, 0x0C, outputFields);
        })) {
            DspController controller = peer.connect();
            controller.scanParameterBlocks(List.of(0x02, 0x0C, 0x1C));
            var inputPeq = controller.state().inputPeq(DspChannel.IN_A).band(8);
            var outputPeq = controller.state().outputPeq(DspChannel.OUT_1).band(1);
            assertEquals(1000.0, inputPeq.frequencyHz());
            assertEquals(1.3, inputPeq.q(), 1e-12);
            assertEquals(21, inputPeq.rawQ());
            assertEquals(1000.0, outputPeq.frequencyHz());
            assertEquals(1.3, outputPeq.q(), 1e-12);
            assertEquals(21, outputPeq.rawQ());
            assertTrue(inputPeq.bypass());

            controller.setInputPeqGain(DspChannel.IN_A, 8, 0.2);
            controller.setOutputPeqFrequency(DspChannel.OUT_1, 1, 2000.0);
            controller.setOutputPeqQRaw(DspChannel.OUT_1, 1, 100);
            controller.setOutputPeqQ(DspChannel.OUT_1, 1, 1.30);
            controller.setOutputPeqQRaw(DspChannel.OUT_1, 1, 0x15);
            assertEquals(2000.0, outputPeq.frequencyHz(), 1e-10);
            assertEquals(1.3, outputPeq.q(), 1e-12);
            assertFalse(outputPeq.qConfirmedFromDevice());

            controller.scanParameterBlocks(List.of(0x0C));
            assertEquals(2000.0, outputPeq.frequencyHz(), 1e-10);
            assertEquals(1.3, outputPeq.q(), 1e-12);
            assertTrue(outputPeq.qConfirmedFromDevice());
        }
    }

    @Test
    void v0104CrossoverUsesEditorFrequencyForReadsAndBothWriteCommands() throws Exception {
        byte[] settings = new byte[50];
        settings[46] = 44;
        settings[47] = 1;
        try (Peer peer = new Peer((input, output) -> {
            serveCrossoverBlock(input, output, 0x0B, settings); // Explicit scan.
            serveClassicOut1CrossoverPair(input, output, settings);
            assertArrayEquals(new byte[]{0, 1, 5, 0x32, 4, (byte) 170, 0, 20}, read(input));
            write(output, new byte[]{1, 0, 1, 1});
            settings[44] = (byte) 170;
            settings[48] = 20;
            serveClassicOut1CrossoverPair(input, output, settings);
            serveClassicOut1CrossoverPair(input, output, settings);
            assertArrayEquals(new byte[]{0, 1, 5, 0x31, 4, (byte) 171, 0, 0}, read(input));
            write(output, new byte[]{1, 0, 1, 1});
            settings[46] = (byte) 171;
            settings[47] = 0;
            serveClassicOut1CrossoverPair(input, output, settings);
        })) {
            DspController controller = peer.connect();
            controller.scanParameterBlocks(List.of(0x0B));
            var crossover = controller.state().crossover(DspChannel.OUT_1);
            assertEquals(19.686266404607178, crossover.highPass().frequencyHz(), 1e-10);
            assertEquals(20158.73679831814, crossover.lowPass().frequencyHz(), 1e-10);

            controller.setCrossoverHighPass(DspChannel.OUT_1, 1011.6194403019225, CrossoverSlope.LR_48, false);
            controller.setCrossoverLowPassFrequency(DspChannel.OUT_1, 1011.61945);
            assertEquals(1000.0, crossover.highPass().frequencyHz());
            assertEquals(1023.373891996775, crossover.lowPass().frequencyHz(), 1e-10);
            assertTrue(crossover.lowPass().bypass());
        }
    }

    @Test
    void olderClassicFirmwareKeepsItsExistingPeqEncoding() throws Exception {
        try (Peer peer = new Peer("DSP408 V0103", (input, output) -> {
            assertArrayEquals(new byte[]{0, 1, 10, 0x33, 0, 7, 120, 0, (byte) 170, 0, 20, 0, 0}, read(input));
            write(output, new byte[]{1, 0, 1, 1});
        })) {
            DspController controller = peer.connect();
            controller.setInputPeq(DspChannel.IN_A, 8, PeqFilterType.PEAK, 1000.0, 1.30, 0.0, false);
            var band = controller.state().inputPeq(DspChannel.IN_A).band(8);
            assertEquals(1000.0626627399658, band.frequencyHz(), 1e-10);
            assertEquals(1.264911064067352, band.q(), 1e-10);
        }
    }

    private static void serveFirOutputLinks(PushbackInputStream input, OutputStream output, int first, int second)
            throws Exception {
        for (int index = 0; index < 8; index++) {
            int address = 674 + index * 108;
            int word = index == 0 ? first : index == 1 ? second : 1 << index;
            byte[] data = new byte[50];
            data[address % 50] = (byte) word;
            serveCrossoverBlock(input, output, address / 50, data);
        }
    }

    private static void serveCrossoverBlock(PushbackInputStream input, OutputStream output, int selector, byte[] data)
            throws Exception {
        assertArrayEquals(new byte[]{0, 1, 2, 0x27, (byte) selector}, read(input));
        write(output, block(selector, data));
    }

    private enum FirUploadResult { VERIFIED, NO_ACK, WRONG_NAME, WRONG_TAP, UNAVAILABLE, SHORT_FILE }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "IN_A, VERIFIED, false", "IN_B, VERIFIED, false", "OUT_1, VERIFIED, false", "OUT_8, VERIFIED, false",
            "IN_B, NO_ACK, false", "OUT_8, WRONG_NAME, false", "IN_B, WRONG_TAP, false", "OUT_8, UNAVAILABLE, false", "IN_B, SHORT_FILE, false",
            "IN_A, VERIFIED, true", "IN_B, VERIFIED, true", "OUT_8, VERIFIED, true",
            "IN_A, WRONG_NAME, true", "OUT_8, WRONG_TAP, true"
    })
    void externalFirUploadVerifiesSupportedReadback(DspChannel channel, FirUploadResult result, boolean checked)
            throws Exception {
        boolean reject = result == FirUploadResult.NO_ACK;
        boolean wrongName = result == FirUploadResult.WRONG_NAME;
        int tapCount = result == FirUploadResult.SHORT_FILE ? 13 : 512;
        int chunkCount = tapCount == 512 ? 43 : 2;
        boolean inputChannel = channel.index() < 4;
        boolean shortName = channel == DspChannel.IN_A;
        String requestedName = checked ? " FIR" : shortName ? "fir" : "fir_512_";
        byte selector = (byte) channel.index();
        byte[] filename = {0, 1, 10, 0x5B, selector, 'f', 'i', 'r', '_', '5', '1', '2', '_'};
        if (shortName) Arrays.fill(filename, 8, 13, (byte) ' ');
        if (checked) System.arraycopy(" FIR    ".getBytes(StandardCharsets.US_ASCII), 0, filename, 5, 8);
        byte[] activation = {0, 1, 3, 0x4F, selector, 0};
        try (Peer peer = new Peer("FIR408 V0113P", (input, output) -> {
            assertArrayEquals(filename, read(input));
            write(output, new byte[]{1, 0, 1, 1});
            for (int chunk = 0; chunk < chunkCount; chunk++) {
                boolean last = chunk == chunkCount - 1;
                int bodySize = last ? (tapCount == 512 ? 0x25 : 0x09) : 0x35;
                byte[] bytes = read(input);
                assertEquals(bodySize + 3, bytes.length);
                assertArrayEquals(new byte[]{0, 1, (byte) bodySize, 0x4E, selector, (byte) chunk,
                        (byte) tapCount, (byte) (tapCount >>> 8)}, Arrays.copyOf(bytes, 8));
                if (chunk == 21) {
                    assertArrayEquals(new byte[]{0x3F, (byte) 0x80, 0, 0}, Arrays.copyOfRange(bytes, 20, 24));
                }
                write(output, new byte[]{1, 0, 1, (byte) (reject && last ? 2 : 1)});
            }
            if (reject) {
                assertNoFurtherUpload(input);
            } else {
                if (inputChannel) {
                    assertArrayEquals(activation, read(input));
                    write(output, new byte[]{1, 0, 1, 1});
                }
                byte[] name = Arrays.copyOf((wrongName ? "old_file" : requestedName)
                        .getBytes(StandardCharsets.US_ASCII), 8);
                serveFirUploadMetadata(input, output, channel, tapCount, name);
                if (!wrongName && tapCount == 512 && channel != DspChannel.OUT_1) {
                    serveFirCoefficients(input, output, channel, result);
                }
            }
        })) {
            DspController controller = peer.connect();
            double[] taps = new double[tapCount];
            if (tapCount == 512) {
                taps[255] = 1;
                taps[511] = -0.0;
            }
            if (checked) {
                int[] admissions = {0};
                Runnable admit = () -> admissions[0]++;
                if (result == FirUploadResult.VERIFIED) {
                    assertEquals(requestedName, controller.uploadVerifiedExternalFir(channel, requestedName, taps, admit));
                } else {
                    assertThrows(IOException.class, () -> controller.uploadVerifiedExternalFir(channel, requestedName, taps, admit));
                }
                assertEquals(1, admissions[0]);
            } else if (reject) {
                assertThrows(IOException.class, () -> controller.uploadExternalFir(channel, requestedName, taps));
            } else if (wrongName) {
                IOException error = assertThrows(IOException.class, () ->
                        controller.uploadExternalFir(channel, requestedName, taps));
                assertTrue(error.getMessage().contains("filename"));
            } else if (result == FirUploadResult.WRONG_TAP || result == FirUploadResult.UNAVAILABLE) {
                IOException error = assertThrows(IOException.class, () ->
                        controller.uploadExternalFir(channel, requestedName, taps));
                String detail = result == FirUploadResult.WRONG_TAP ? "coefficient 511" : "unavailable";
                assertTrue(error.getMessage().contains(detail), error::getMessage);
            } else {
                var receipt = controller.uploadExternalFir(channel, requestedName, taps);
                assertEquals(chunkCount + (inputChannel ? 2 : 1), receipt.size());
                assertArrayEquals(filename, receipt.getFirst());
                if (inputChannel) assertArrayEquals(activation, receipt.getLast());
                else assertEquals(0x4E, receipt.getLast()[3] & 255);
            }
        }
    }

    @Test
    void checkedFirRejectsUnsupportedInputsAndStaleRevisionsBeforeTransmission() throws Exception {
        try (Peer peer = new Peer("FIR408 V0113P", (input, output) -> assertNoFurtherUpload(input))) {
            DspController controller = peer.connect();
            Runnable unexpectedAdmission = () -> { throw new AssertionError("Admitted unsupported upload"); };
            assertThrows(UnsupportedOperationException.class, () -> controller.uploadVerifiedExternalFir(
                    DspChannel.OUT_1, "ok", new double[512], unexpectedAdmission));
            assertThrows(UnsupportedOperationException.class, () -> controller.uploadVerifiedExternalFir(
                    DspChannel.IN_B, "ok", new double[256], unexpectedAdmission));
            assertThrows(IllegalArgumentException.class, () -> controller.uploadVerifiedExternalFir(
                    DspChannel.IN_A, "too-long-name", new double[512], unexpectedAdmission));
            assertThrows(IllegalStateException.class, () -> controller.uploadVerifiedExternalFir(
                    DspChannel.OUT_8, "ok", new double[512], () -> { throw new IllegalStateException("Stale revision"); }));
        }
    }

    @Test
    void storedFirNameReadsBothOut8BlocksAndPreservesLeadingSpaces() throws Exception {
        try (Peer peer = new Peer("FIR408 V0113P", (input, output) -> {
            serveFirField(input, output, 0x1E, 50, 48, new byte[]{' ', 'F'});
            serveFirField(input, output, 0x1F, 6, 0, new byte[]{'I', 'R', 0, 0, ' ', ' '});
        })) {
            assertEquals(" FIR", peer.connect().readExternalFirName(DspChannel.OUT_8));
        }
    }

    @Test
    void storedFirBackupReadsOnlyTheRequestedSlotIncludingItsLastTap() throws Exception {
        try (Peer peer = new Peer("FIR408 V0113P", (input, output) -> {
            serveFirField(input, output, 0x1D, 50, 18, new byte[]{' ', 'F', 'I', 'R', 0, 0, 0, 0});
            serveFirCoefficients(input, output, DspChannel.IN_B, FirUploadResult.VERIFIED);
        })) {
            var backup = peer.connect().readExternalFir(DspChannel.IN_B);
            assertEquals("inb", backup.channel());
            assertEquals("FIR408 V0113P", backup.firmware());
            assertEquals(" FIR", backup.name());
            assertEquals(512, backup.coefficients().length);
            assertEquals(1.0, backup.coefficients()[255]);
            assertEquals(-0.0, backup.coefficients()[511]);
        }
    }

    @Test
    void storedFirBackupRejectsUnknownSlotsAndReportsEmptySlots() throws Exception {
        try (Peer peer = new Peer("FIR408 V0113P", (input, output) -> {
            serveFirField(input, output, 0x1D, 50, 10, new byte[8]);
            serveFirCoefficients(input, output, DspChannel.IN_A, FirUploadResult.UNAVAILABLE);
        })) {
            DspController controller = peer.connect();
            assertThrows(UnsupportedOperationException.class, () -> controller.readExternalFir(DspChannel.OUT_1));
            var error = assertThrows(UnsupportedOperationException.class, () -> controller.readExternalFir(DspChannel.IN_A));
            assertEquals("The DSP has no readable FIR coefficients for this channel.", error.getMessage());
        }
    }

    @Test
    void presetRecallWaitsForExternalFirReadback() throws Exception {
        CountDownLatch reading = new CountDownLatch(1);
        CountDownLatch reply = new CountDownLatch(1);
        double[] taps = {1.0};
        try (Peer peer = new Peer("FIR408 V0113P", (input, output) -> {
            for (byte[] payload : DspProtocol.buildExternalFirUpload(DspChannel.OUT_8, "filter", taps, false)) {
                assertArrayEquals(payload, read(input));
                write(output, new byte[]{1, 0, 1, 1});
            }
            assertArrayEquals(DspProtocol.readParameterBlock(0x1B), read(input));
            reading.countDown();
            assertTrue(reply.await(1, TimeUnit.SECONDS));
            byte[] settings = new byte[50];
            settings[2] = 4;
            settings[8] = 1;
            write(output, block(0x1B, settings));
            serveFirField(input, output, 0x1E, 50, 48, new byte[]{'f', 'i'});
            serveFirField(input, output, 0x1F, 6, 0, new byte[]{'l', 't', 'e', 'r', 0, 0});
            assertArrayEquals(DspProtocol.loadPreset(1), read(input));
            write(output, new byte[]{1, 0, 1, 1});
        })) {
            DspController controller = peer.connect();
            var upload = new FutureTask<>(() -> controller.uploadExternalFir(DspChannel.OUT_8, "filter", taps));
            Thread.ofPlatform().daemon().start(upload);
            assertTrue(reading.await(1, TimeUnit.SECONDS));
            var recall = new FutureTask<>(() -> {
                controller.loadPreset(1);
                return null;
            });
            Thread caller = Thread.ofPlatform().daemon().start(recall);
            try {
                long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500);
                while (caller.getState() != Thread.State.BLOCKED && controller.trafficSnapshot().pendingCommands() == 0
                        && !recall.isDone() && System.nanoTime() < deadline) {
                    Thread.sleep(2);
                }
                assertTrue(caller.getState() == Thread.State.BLOCKED || controller.trafficSnapshot().pendingCommands() > 0);
            } finally {
                reply.countDown();
            }
            upload.get(2, TimeUnit.SECONDS);
            recall.get(2, TimeUnit.SECONDS);
        }
    }

    private static void serveFirCoefficients(PushbackInputStream input, OutputStream output,
            DspChannel channel, FirUploadResult result) throws Exception {
        int firstWindow = switch (channel) {
            case IN_A -> 0;
            case IN_B -> 157;
            case OUT_8 -> 1181;
            default -> throw new AssertionError(channel);
        };
        int firstSlot = channel == DspChannel.IN_A ? 0 : 7;
        for (int window = firstWindow; window < firstWindow + 40; window++) {
            assertArrayEquals(new byte[]{0, 1, 4, 0x56, 0, (byte) window, (byte) (window >>> 8)}, read(input));
            if (window == firstWindow && channel == DspChannel.IN_B) {
                write(output, firWindowReply(window + 1));
            }
            byte[] reply = firWindowReply(window);
            ByteBuffer data = ByteBuffer.wrap(reply).order(ByteOrder.LITTLE_ENDIAN);
            for (int slot = 0; slot < 13; slot++) {
                int tap = (window - firstWindow) * 13 + slot - firstSlot;
                if (tap >= 0 && tap < 512 && result != FirUploadResult.UNAVAILABLE) {
                    int bits = switch (tap) {
                        case 255 -> 0x3F800000;
                        case 511 -> result == FirUploadResult.WRONG_TAP ? 0 : 0x80000000;
                        default -> 0;
                    };
                    data.putInt(7 + slot * Float.BYTES, bits);
                }
            }
            write(output, reply);
            if (result == FirUploadResult.UNAVAILABLE) return;
        }
    }

    private static byte[] firWindowReply(int window) {
        byte[] reply = new byte[59];
        Arrays.fill(reply, 7, reply.length, (byte) 0xFF);
        reply[0] = 1;
        reply[2] = 0x38;
        reply[3] = 0x56;
        reply[5] = (byte) (window >>> 8);
        reply[6] = (byte) window;
        return reply;
    }

    private static void serveFirUploadMetadata(PushbackInputStream input, OutputStream output, DspChannel channel,
            int tapCount, byte[] name) throws Exception {
        switch (channel) {
            case IN_A -> {
                serveFirField(input, output, 0x02, 50, 42, new byte[]{0, 2, 0, 0});
                serveFirField(input, output, 0x1D, 50, 10, name);
            }
            case IN_B -> {
                serveFirField(input, output, 0x05, 50, 30, new byte[]{(byte) tapCount, (byte) (tapCount >>> 8), 0, 0});
                serveFirField(input, output, 0x1D, 50, 18, name);
            }
            case OUT_1 -> {
                serveFirField(input, output, 0x0B, 50, 46, new byte[]{4, 10, (byte) 0x91, 0});
                serveFirField(input, output, 0x0C, 50, 0, new byte[]{(byte) 0x92, 0, 0, 2});
                serveFirField(input, output, 0x1D, 50, 42, name);
            }
            case OUT_8 -> {
                serveFirField(input, output, 0x1B, 50, 2, new byte[]{4, 6, 0x6E, 0, 0x2C, 1, 0, 2});
                serveFirField(input, output, 0x1E, 50, 48, Arrays.copyOf(name, 2));
                serveFirField(input, output, 0x1F, 6, 0, Arrays.copyOfRange(name, 2, 8));
            }
            default -> throw new AssertionError(channel);
        }
    }

    private static void serveFirField(PushbackInputStream input, OutputStream output, int block, int size,
            int offset, byte[] field) throws Exception {
        byte[] data = new byte[size];
        System.arraycopy(field, 0, data, offset, field.length);
        serveCrossoverBlock(input, output, block, data);
    }

    private static void assertNoFurtherUpload(PushbackInputStream input) throws Exception {
        try {
            int next = input.read();
            if (next != -1) {
                input.unread(next);
                assertEquals(0x11, read(input)[3] & 255, "Only a session-end notice may follow a failed upload");
            }
        } catch (java.net.SocketTimeoutException expected) {
            // No further transfer frame reached the peer.
        }
    }

    @Test
    void unknownRawCodesCannotBeClampedIntoApparentlyValidReadback() throws Exception {
        try (Peer peer = new Peer((input, output) -> {
            for (int[] item : new int[][]{{2, 48, 401}, {3, 2, 65535}}) {
                assertEquals(item[0], read(input)[4] & 255);
                byte[] data = new byte[50];
                data[item[1]] = (byte) item[2];
                data[item[1] + 1] = (byte) (item[2] >> 8);
                write(output, block(item[0], data));
            }
        })) {
            DspParameterSession session = peer.connect().openParameterSession();
            for (DspParameter parameter : new DspParameter[]{DspParameter.GAIN, DspParameter.DELAY}) {
                assertThrows(IOException.class, () -> session.readBack(DspChannel.IN_A, parameter));
            }
        }
    }

    @Test
    void concurrentLegacyCachePatchCannotChangeFreshDeviceReadback() throws Exception {
        try (Peer peer = new Peer((input, output) -> {
            assertEquals(0x27, read(input)[3] & 255);
            byte[] data = new byte[50];
            data[48] = (byte) 220;
            write(output, block(2, data));
        })) {
            DspController controller = peer.connect();
            AtomicInteger checks = new AtomicInteger();
            DspParameterSession session = new DspParameterSession(client(controller), controller.parameterCatalog(),
                    controller.state(), new Object(), action -> {
                        if (checks.getAndIncrement() == 1) {
                            assertTrue(controller.state().patchCachedBlockUInt16LE(2, 48, 280));
                        }
                        action.run();
                        return true;
                    });
            assertEquals(-6.0, (Double) session.readBack(DspChannel.IN_A, DspParameter.GAIN).value(), 1e-10);
            assertEquals(24, controller.state().getBlock(2)[48] & 255, "Legacy cache remains optimistic");
        }
    }

    @Test
    void supersededPendingGainIsDefinitelyUnsentAndDoesNotPublish() throws Exception {
        CountDownLatch blocked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (Peer peer = new Peer((input, output) -> {
            // Hold a real ACK-requiring command with a ten-second response budget,
            // so producer scheduling does not consume a one-second read deadline.
            assertEquals(0x21, read(input)[3] & 255);
            blocked.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            write(output, new byte[]{1, 0, 1, 1});
            assertArrayEquals(new byte[]{0, 1, 4, 0x34, 0, (byte) 250, 0}, read(input));
            write(output, new byte[]{1, 0, 1, 1});
        }); ExecutorService calls = Executors.newFixedThreadPool(3)) {
            DspController controller = peer.connect();
            var active = calls.submit(() -> {
                try { controller.storePreset(1); } catch (IOException error) { throw new RuntimeException(error); }
            });
            assertTrue(blocked.await(1, TimeUnit.SECONDS));
            var canceled = calls.submit(() ->
                    assertThrows(CancellationException.class,
                            () -> controller.openParameterSession().write(DspChannel.IN_A, DspParameter.GAIN, -6.0)));
            awaitPending(controller);
            var replacement = calls.submit(() -> {
                try { controller.setGain(DspChannel.IN_A, -3); } catch (IOException error) { throw new RuntimeException(error); }
            });
            try {
                canceled.get(2, TimeUnit.SECONDS);
                assertNull(controller.state().channel(DspChannel.IN_A).gainDb());
            } finally {
                release.countDown();
            }
            active.get(2, TimeUnit.SECONDS);
            replacement.get(2, TimeUnit.SECONDS);
        } finally {
            release.countDown();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void knownAckSurvivesLostCurrentGuardWithoutPublishingIntoNewState(boolean interactive) throws Exception {
        try (Peer peer = new Peer((input, output) -> {
            assertEquals(0x34, read(input)[3] & 255);
            write(output, new byte[]{1, 0, 1, 1});
        })) {
            DspController controller = peer.connect();
            controller.state().markGain(DspChannel.IN_A, 3, "replacement");
            AtomicInteger checks = new AtomicInteger();
            DspParameterSession session = new DspParameterSession(client(controller), controller.parameterCatalog(),
                    controller.state(), new Object(), action -> {
                        if (checks.getAndIncrement() > 0) return false;
                        action.run();
                        return true;
                    });
            assertDoesNotThrow(() -> writeSession(session, DspChannel.IN_A, DspParameter.GAIN, -6.0, interactive));
            assertEquals(3, controller.state().channel(DspChannel.IN_A).gainDb());
            assertFalse(session.isCurrent());
        }
    }

    @Test
    void readsFreshRawMappingRatherThanCachedOrOptimisticGain() throws Exception {
        try (Peer peer = new Peer((input, output) -> {
            byte[] request = read(input);
            assertArrayEquals(new byte[]{0, 1, 2, 0x27, 2}, request);
            byte[] data = new byte[50];
            data[48] = (byte) 220; // DSP408 InA gain, -6dB (not FIR offset 46).
            write(output, block(2, data));
        })) {
            DspController controller = peer.connect();
            byte[] cached = new byte[50];
            cached[48] = 24;
            cached[49] = 1;
            controller.state().storeBlock(2, cached);
            long revision = controller.state().blockRevision(2);
            controller.state().markGain(DspChannel.IN_A, 12, "tx");

            DspParameterReading reading = controller.openParameterSession().readBack(DspChannel.IN_A, DspParameter.GAIN);

            assertEquals(-6.0, (Double) reading.value(), 1e-10);
            assertEquals(2, reading.blockIndex());
            assertTrue(reading.receiveRevision() > revision);
            assertTrue(reading.observedAtEpochMs() > 0);
        }
    }

    @Test
    void matchingButShortFreshResponseCannotVerifyTheCachedValue() throws Exception {
        try (Peer peer = new Peer((input, output) -> {
            assertEquals(0x27, read(input)[3] & 255);
            write(output, block(2, new byte[2]));
        })) {
            DspController controller = peer.connect();
            controller.state().storeBlock(2, new byte[50]);
            controller.state().markGainFromDevice(DspChannel.IN_A, -6, "cached");
            assertThrows(IOException.class,
                    () -> controller.openParameterSession().readBack(DspChannel.IN_A, DspParameter.GAIN));
        }
    }

    @Test
    void matchingWireResponseRequiresAFreshReceivedStateRevision() throws Exception {
        try (Peer peer = new Peer((input, output) -> {
            assertEquals(0x27, read(input)[3] & 255);
            write(output, block(2, new byte[50]));
        })) {
            DspController controller = peer.connect();
            controller.state().storeBlock(2, new byte[50]);
            client(controller).setPayloadListener(ignored -> { }); // Simulate an unprocessed response.
            assertThrows(IOException.class,
                    () -> controller.openParameterSession().readBack(DspChannel.IN_A, DspParameter.GAIN));
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void closeDoesNotWaitForSessionIoAndOldSessionCannotUseAReplacement(boolean interactive) throws Exception {
        CountDownLatch readStarted = new CountDownLatch(1);
        try (Peer first = new Peer((input, output) -> {
            assertEquals(0x27, read(input)[3] & 255);
            readStarted.countDown();
            while (input.read() >= 0) { }
        })) {
            DspController controller = first.connect();
            DspParameterSession session = controller.openParameterSession();
            CompletableFuture<Void> read = CompletableFuture.runAsync(() ->
                    assertThrows(IOException.class, () -> readSession(session, DspChannel.IN_A, DspParameter.GAIN, interactive)));
            assertTrue(readStarted.await(1, TimeUnit.SECONDS));
            assertTimeoutPreemptively(Duration.ofMillis(300), controller::close);
            read.get(1, TimeUnit.SECONDS);
            assertFalse(session.isCurrent());
            try (Peer replacement = new Peer((input, output) -> {
                assertThrows(java.net.SocketTimeoutException.class, () -> read(input));
            })) {
                replacement.connect(controller);
                assertTrue(controller.isConnected());
                assertFalse(session.isCurrent());
                assertThrows(IOException.class, () -> writeSession(session, DspChannel.IN_A, DspParameter.GAIN, -6.0, interactive));
                assertThrows(IOException.class, () -> readSession(session, DspChannel.IN_A, DspParameter.GAIN, interactive));
            }
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void acknowledgementPublishesNormalizedGainWithoutInventingAReceiveRevision(boolean interactive) throws Exception {
        try (Peer peer = new Peer((input, output) -> {
            assertArrayEquals(new byte[]{0, 1, 4, 0x34, 0, 80, 0}, read(input));
            write(output, new byte[]{1, 0, 1, 1});
        })) {
            DspController controller = peer.connect();
            controller.state().storeBlock(2, new byte[50]);
            long revision = controller.state().blockRevision(2);
            writeSession(controller.openParameterSession(), DspChannel.IN_A, DspParameter.GAIN, -20.24, interactive);
            assertEquals(-20.0, controller.state().channel(DspChannel.IN_A).gainDb());
            assertFalse(controller.state().channel(DspChannel.IN_A).gainConfirmedFromDevice());
            assertEquals(revision, controller.state().blockRevision(2));
        }
    }

    private static void writeSession(DspParameterSession session, DspChannel channel,
            DspParameter parameter, Object value, boolean interactive) throws IOException {
        if (interactive) session.writeInteractive(channel, parameter, value);
        else session.write(channel, parameter, value);
    }

    private static DspParameterReading readSession(DspParameterSession session, DspChannel channel,
            DspParameter parameter, boolean interactive) throws IOException {
        return interactive ? session.readBackInteractive(channel, parameter) : session.readBack(channel, parameter);
    }

    private static DspClient client(DspController controller) throws Exception {
        Field field = DspController.class.getDeclaredField("client");
        field.setAccessible(true);
        return (DspClient) field.get(controller);
    }

    private static void awaitPending(DspController controller) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
        while (controller.trafficSnapshot().pendingCommands() == 0 && System.nanoTime() < deadline) Thread.sleep(5);
        assertEquals(1, controller.trafficSnapshot().pendingCommands());
    }

    private static byte[] block(int index, byte[] data) {
        byte[] payload = new byte[data.length + 5];
        payload[0] = 1;
        payload[2] = (byte) (data.length + 2);
        payload[3] = 0x24;
        payload[4] = (byte) index;
        System.arraycopy(data, 0, payload, 5, data.length);
        return payload;
    }

    private static byte[] read(PushbackInputStream input) throws Exception {
        return DspFrameCodec.readFrame(input).payload();
    }

    private static void write(OutputStream output, byte[] payload) throws IOException {
        output.write(DspFrameCodec.encode(payload));
        output.flush();
    }

    @FunctionalInterface
    private interface Script { void run(PushbackInputStream input, OutputStream output) throws Exception; }

    private static final class Peer implements AutoCloseable {
        final ServerSocket server = new ServerSocket(0);
        final CountDownLatch finished = new CountDownLatch(1);
        final CompletableFuture<Void> future;
        DspController controller;

        Peer(Script script) throws IOException {
            this("DSP408 V0104", script);
        }

        Peer(String identity, Script script) throws IOException {
            future = CompletableFuture.runAsync(() -> {
                try (Socket socket = server.accept()) {
                    socket.setSoTimeout(600);
                    PushbackInputStream input = new PushbackInputStream(socket.getInputStream(), 1);
                    OutputStream output = socket.getOutputStream();
                    write(output, new byte[]{1, 0, 1, (byte) 0xBE});
                    for (int command : new int[]{0x10, 0x13, 0x2C, 0x22, 0x14}) {
                        assertEquals(command, read(input)[3] & 255);
                        byte[] response = new byte[]{1, 0, 1, (byte) command};
                        if (command == 0x13) {
                            byte[] version = identity.getBytes(StandardCharsets.US_ASCII);
                            response = Arrays.copyOf(response, 4 + version.length);
                            response[2] = (byte) (version.length + 1);
                            System.arraycopy(version, 0, response, 4, version.length);
                        }
                        write(output, response);
                    }
                    boolean fir = identity.startsWith("FIR408");
                    for (int preset = 0; preset <= (fir ? 0x12 : 0x13); preset++) {
                        byte[] request = read(input);
                        assertEquals(0x29, request[3] & 255);
                        assertEquals(preset, request[4] & 255);
                        write(output, java.util.Arrays.copyOf(new byte[]{1, 0, 0x10, 0x29, (byte) preset}, 19));
                    }
                    if (fir) {
                        for (int offset : new int[]{0, 157, 315, 472, 630, 708, 787, 866, 945, 1024, 1102, 1181}) {
                            byte[] request = read(input);
                            assertEquals(0x56, request[3] & 255);
                            assertEquals(offset, (request[5] & 255) | ((request[6] & 255) << 8));
                            write(output, firWindowReply(offset));
                        }
                    }
                    script.run(input, output);
                    assertTrue(finished.await(3, TimeUnit.SECONDS));
                } catch (Exception error) {
                    throw new RuntimeException(error);
                }
            });
        }

        DspController connect() throws IOException {
            DspController result = new DspController();
            connect(result);
            return result;
        }

        void connect(DspController controller) throws IOException {
            connect(controller, ignored -> { });
        }

        void connect(DspController controller, Consumer<String> log) throws IOException {
            this.controller = controller;
            controller.connect(new DspConnectionConfig("127.0.0.1", server.getLocalPort(), 1_000, 100, 60_000, 60_000), log);
        }

        @Override
        public void close() throws Exception {
            finished.countDown();
            try {
                future.get(4, TimeUnit.SECONDS);
            } finally {
                if (controller != null) controller.close();
                server.close();
            }
        }
    }
}
