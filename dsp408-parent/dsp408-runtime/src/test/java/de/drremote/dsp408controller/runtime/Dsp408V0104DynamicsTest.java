package de.drremote.dsp408controller.runtime;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.OutputStream;
import java.io.PushbackInputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.HexFormat;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import de.drremote.dsp408controller.core.net.DspConnectionConfig;
import de.drremote.dsp408controller.core.net.DspFrameCodec;
import de.drremote.dsp408controller.core.protocol.DspChannel;

@Timeout(12)
class Dsp408V0104DynamicsTest {
    private static final HexFormat HEX = HexFormat.ofDelimiter(" ");
    private static final int OUT_1_BLOCK = 0x0D;
    private static final int KNEE_OFFSET = 18;
    private static final int GAIN_OFFSET = 22;

    @Test
    void legacyGainUpdatesOut1GainWithoutChangingLimiterKnee() throws Exception {
        try (Peer peer = new Peer()) {
            peer.runtime.setGain("Out1", 0.0);
            assertArrayEquals(HEX.parseHex("00 01 04 34 04 18 01"), peer.write());
            byte[] block = peer.block();
            assertEquals(280, word(block, GAIN_OFFSET));
            assertEquals(0, word(block, KNEE_OFFSET));
        }
    }

    @Test
    void legacyLimiterUsesV0104PayloadAndOnlyPatchesItsOwnWords() throws Exception {
        try (Peer peer = new Peer()) {
            byte[] before = peer.block();
            var result = peer.runtime.setLimiter("Out1", 13.5, 385.0, 10.0);
            byte[] expected = HEX.parseHex("00 01 0a 3f 04 80 01 09 00 00 00 cf 00");
            assertArrayEquals(expected, peer.write());
            assertArrayEquals(expected, HEX.parseHex(result.payloadHex()));
            System.arraycopy(expected, 5, before, 14, 8);
            assertArrayEquals(before, peer.block());
        }
    }

    @Test
    void limiterUpdatePreservesTheFullKneeAndDoesNotReuseItAfterStateReset() throws Exception {
        try (Peer peer = new Peer()) {
            peer.runtime.withController(controller -> {
                controller.state().markLimiterFromDevice(DspChannel.OUT_1, 50.0, 500.0, 0x1234, 20.0, "snapshot");
                return null;
            });
            var result = peer.runtime.setLimiter("Out1", 13.5, 385.0, 10.0);
            byte[] expected = HEX.parseHex("00 01 0a 3f 04 80 01 09 00 34 12 cf 00");
            assertArrayEquals(expected, peer.write());
            assertArrayEquals(expected, HEX.parseHex(result.payloadHex()));
            assertEquals(0x1234, word(peer.block(), KNEE_OFFSET));

            peer.runtime.withController(controller -> {
                controller.state().reset();
                return null;
            });
            assertThrows(IllegalStateException.class, () -> peer.runtime.setLimiter("Out1", 13.5, 385.0, 10.0));
        }
    }

    @Test
    void rawLimiterPreservesBothBytesOfV0104Knee() throws Exception {
        try (Peer peer = new Peer()) {
            peer.runtime.withController(controller -> {
                controller.setLimiter(DspChannel.OUT_1, 998, 2999, 0x1234, 207);
                return null;
            });
            assertArrayEquals(HEX.parseHex("00 01 0a 3f 04 e6 03 b7 0b 34 12 cf 00"), peer.write());
        }
    }

    @Test
    void unsolicitedFirMeterFrameCannotOverrideKnownV0104Identity() throws Exception {
        try (Peer peer = new Peer(true)) {
            peer.runtime.withController(controller -> {
                assertEquals("dsp408_field_library", controller.libraryType());
                assertEquals(0x1C, controller.maxParameterBlockIndex());
                controller.setLimiter(DspChannel.OUT_1, 0, 9, 0, 207);
                return null;
            });
            assertEquals(13, peer.write().length);
        }
    }

    private static int word(byte[] data, int offset) {
        return Byte.toUnsignedInt(data[offset]) | (Byte.toUnsignedInt(data[offset + 1]) << 8);
    }

    private static class Peer implements AutoCloseable {
        final DspRuntimeComponent runtime = new DspRuntimeComponent(false);
        final ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        final CompletableFuture<byte[]> sent = new CompletableFuture<>();
        final CompletableFuture<Void> handler;

        Peer() throws Exception {
            this(false);
        }

        Peer(boolean sendUnsolicitedMeter) throws Exception {
            handler = serve(sendUnsolicitedMeter);
            try {
                connect();
            } catch (Throwable failure) {
                runtime.withController(controller -> { controller.close(); return null; });
                server.close();
                throw failure;
            }
        }

        private CompletableFuture<Void> serve(boolean sendUnsolicitedMeter) {
            return CompletableFuture.runAsync(() -> {
                try (var socket = server.accept()) {
                    socket.setSoTimeout(4_000);
                    var input = new PushbackInputStream(socket.getInputStream(), 1);
                    var output = socket.getOutputStream();
                    send(output, "01 00 01 be");
                    respond(input, output, 0x10, "01 00 02 10 13");
                    respond(input, output, 0x13, "01 00 0e 13 44 53 50 34 30 38 20 56 30 31 30 34 20");
                    respond(input, output, 0x2C, "01 00 07 2c 00 27 0f 00 00 00");
                    respond(input, output, 0x22, "01 00 01 22");
                    respond(input, output, 0x14, "01 00 02 14 00");
                    for (int index = 0; index < 20; index++) {
                        assertArrayEquals(new byte[]{0, 1, 2, 0x29, (byte) index}, read(input));
                        if (sendUnsolicitedMeter && index == 19) {
                            byte[] meter = new byte[46];
                            System.arraycopy(new byte[]{1, 0, 43, 0x40}, 0, meter, 0, 4);
                            output.write(DspFrameCodec.encode(meter));
                        }
                        output.write(DspFrameCodec.encode(java.util.Arrays.copyOf(new byte[]{1, 0, 0x10, 0x29, (byte) index}, 19)));
                        output.flush();
                    }
                    sent.complete(read(input));
                    send(output, "01 00 01 01");
                    // Keep the connection open until the controller releases it after the ACK.
                    input.transferTo(OutputStream.nullOutputStream());
                } catch (Throwable error) {
                    sent.completeExceptionally(error);
                    if (!server.isClosed()) {
                        throw new IllegalStateException(error);
                    }
                }
            });
        }

        private void connect() throws Exception {
            runtime.withController(controller -> {
                controller.connect(new DspConnectionConfig(server.getInetAddress().getHostAddress(), server.getLocalPort(),
                        1_000, 100, 60_000, 60_000), ignored -> { });
                assertEquals("DSP408 V0104", controller.deviceVersion());
                // Saved V0104 block 0x0D data, with Out1 gain 300 and limiter knee 0.
                byte[] data = HEX.parseHex("1d 01 23 00 00 00 31 00 f3 01 00 00 dc 00 31 00 f3 01 "
                        + "00 00 dc 00 2c 01 00 00 00 00 01 00 4f 75 74 32 00 00 00 00 "
                        + "01 00 18 01 18 01 18 01 18 01 00 00");
                controller.state().storeBlock(OUT_1_BLOCK, data);
                controller.state().markLimiterFromDevice(DspChannel.OUT_1, 50.0, 500.0, 0.0, 20.0, "snapshot");
                return null;
            });
        }

        byte[] block() throws Exception {
            return runtime.withController(controller -> controller.state().getBlock(OUT_1_BLOCK));
        }

        byte[] write() throws Exception {
            return sent.get(2, TimeUnit.SECONDS);
        }

        @Override
        public void close() throws Exception {
            runtime.withController(controller -> { controller.close(); return null; });
            server.close();
            handler.get(3, TimeUnit.SECONDS);
        }

        private static void respond(PushbackInputStream input, OutputStream output, int command, String reply)
                throws Exception {
            assertEquals(command, Byte.toUnsignedInt(read(input)[3]));
            send(output, reply);
        }

        private static byte[] read(PushbackInputStream input) throws Exception {
            var frame = DspFrameCodec.readFrame(input);
            assertNotNull(frame);
            return frame.payload();
        }

        private static void send(OutputStream output, String payload) throws Exception {
            output.write(DspFrameCodec.encode(HEX.parseHex(payload)));
            output.flush();
        }
    }
}
