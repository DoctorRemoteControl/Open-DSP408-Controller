package de.drremote.dsp408controller.core.net;

import de.drremote.dsp408.protocol.DecodedFrame;
import de.drremote.dsp408.protocol.DspFrameCodec;
import de.drremote.dsp408.usb.hid.DspUsbTransport;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/** Synthetic USB reports through the normal Java USB session and dispatcher. */
public final class MiniUsbFixture implements DspUsbTransport {
    private final String firmware;
    private final byte[] config;
    private final int tailSize;
    private final String endpoint;
    private final List<List<Integer>> linkWrites = new ArrayList<>();
    private boolean loseNextLinkAck;
    private final List<Integer> commands = new ArrayList<>();
    private final LinkedBlockingQueue<DecodedFrame> replies = new LinkedBlockingQueue<>();

    public MiniUsbFixture(String firmware, byte[] config, int tailSize) {
        this(firmware, config, tailSize, null);
    }

    public MiniUsbFixture(String firmware, byte[] config, int tailSize, String endpoint) {
        this.endpoint = endpoint;
        this.firmware = firmware;
        this.config = config.clone();
        this.tailSize = tailSize;
    }

    public DspClient newClient() {
        return clientFor(this);
    }

    public static DspClient clientFor(DspUsbTransport transport) {
        return new DspClient(DspConnectionConfig.usb(Optional.empty()), null,
                new DspUsbClientSession(Optional.empty(), null, selector -> transport));
    }

    public synchronized List<Integer> commands() {
        return List.copyOf(commands);
    }

    @Override
    public synchronized byte[] writePayload(byte[] payload) {
        int command = Byte.toUnsignedInt(payload[3]);
        commands.add(command);
        if (command == 0x40) {
            replies.add(DspFrameCodec.decode(DspFrameCodec.encode(new byte[]{1, 0, 1, 0x40})));
        }
        byte[] reply = switch (command) {
            case 0x10 -> new byte[]{1, 0, 2, 0x10, 0x1e};
            case 0x13 -> identity();
            case 0x14 -> new byte[]{1, 0, 2, 0x14, 30};
            case 0x27 -> block(Byte.toUnsignedInt(payload[4]));
            case 0x2c -> new byte[]{1, 0, 8, 0x2c, 0, 0, 0, 0, 0, 0, 1};
            case 0x40 -> meter();
            default -> throw new AssertionError("Unexpected USB command " + command);
        };
        replies.add(DspFrameCodec.decode(DspFrameCodec.encode(reply)));
        return DspFrameCodec.encode(payload);
    }

    public synchronized List<List<Integer>> linkWrites() { return List.copyOf(linkWrites); }

    public synchronized byte[] configuration() { return config.clone(); }

    public synchronized void loseNextLinkAck() { loseNextLinkAck = true; }

    @Override
    public Optional<String> miniLinkEndpoint() { return Optional.ofNullable(endpoint); }

    @Override
    public synchronized byte[] writeMiniLinkRow(int selector, int mask) {
        var addresses = new int[]{38, 62, 86, 110, 184, 258, 332, 406};
        int start = selector < 4 ? 0 : 4;
        int end = addresses[selector];
        int added = mask & ~Byte.toUnsignedInt(config[end]);
        for (int follower = selector + 1; follower < start + 4; follower++) {
            if ((added & (1 << (follower - start))) == 0) continue;
            int size = start == 0 ? 14 : 62;
            System.arraycopy(config, end - size, config, addresses[follower] - size, size);
        }
        config[end] = (byte) mask;
        config[end + 1] = 0;
        linkWrites.add(List.of(0x3B, selector, mask));
        if (!loseNextLinkAck) reply(new byte[]{1, 0, 1, 1});
        loseNextLinkAck = false;
        return DspFrameCodec.encode(new byte[]{0, 1, 3, 0x3B, (byte) selector, (byte) mask});
    }

    @Override
    public synchronized byte[] finishMiniLinkEdit() {
        linkWrites.add(List.of(0x12));
        reply(new byte[]{1, 0, 1, 1});
        return DspFrameCodec.encode(new byte[]{0, 1, 1, 0x12});
    }

    private void reply(byte[] payload) {
        replies.add(DspFrameCodec.decode(DspFrameCodec.encode(payload)));
    }

    private byte[] identity() {
        byte[] bytes = firmware.getBytes(StandardCharsets.US_ASCII);
        byte[] reply = Arrays.copyOf(new byte[]{1, 0, (byte) (bytes.length + 1), 0x13}, bytes.length + 4);
        System.arraycopy(bytes, 0, reply, 4, bytes.length);
        return reply;
    }

    private byte[] block(int selector) {
        int size = selector == 9 ? tailSize : 50;
        byte[] reply = Arrays.copyOf(new byte[]{1, 0, (byte) (size + 2), 0x24, (byte) selector}, size + 5);
        System.arraycopy(config, 50 * selector, reply, 5, Math.min(size, config.length - 50 * selector));
        return reply;
    }

    private static byte[] meter() {
        byte[] reply = Arrays.copyOf(new byte[]{1, 0, 0x1c, 0x40}, 31);
        reply[5] = 8; // One full-scale Q27 slot.
        reply[29] = 1;
        reply[30] = 1;
        return reply;
    }

    @Override
    public Optional<DecodedFrame> readFrame(Duration timeout) throws IOException {
        try {
            return Optional.ofNullable(replies.poll(timeout.toMillis(), TimeUnit.MILLISECONDS));
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IOException("Fixture reader interrupted", error);
        }
    }

    @Override
    public void close() { }
}
