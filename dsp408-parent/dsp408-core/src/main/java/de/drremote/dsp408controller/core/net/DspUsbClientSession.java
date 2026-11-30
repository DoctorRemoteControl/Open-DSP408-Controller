package de.drremote.dsp408controller.core.net;

import de.drremote.dsp408.usb.hid.DspUsbTransport;

import java.io.IOException;
import java.time.Duration;
import java.util.Optional;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Connects the serialized controller dispatcher to a local HID interface. */
final class DspUsbClientSession implements DspClientSession {
    private static final Duration READ_TIMEOUT = Duration.ofMillis(100);

    private static final class Connection {
        final DspUsbTransport transport;
        volatile boolean running;

        Connection(DspUsbTransport transport) {
            this.transport = transport;
        }
    }

    private final Optional<String> selector;
    private final Consumer<String> log;
    private final DspUsbTransport.Opener opener;
    private volatile Connection current;
    private volatile Consumer<byte[]> payloadListener;
    private volatile BiConsumer<Object, byte[]> responseListener;
    private volatile Consumer<Object> disconnectHandler;

    DspUsbClientSession(Optional<String> selector, Consumer<String> log) {
        this(selector, log, DspUsbTransport::open);
    }

    DspUsbClientSession(Optional<String> selector, Consumer<String> log, DspUsbTransport.Opener opener) {
        this.selector = selector;
        this.log = log;
        this.opener = opener;
    }

    @Override
    public void open(BooleanSupplier attemptActive) throws IOException {
        if (!attemptActive.getAsBoolean() || Thread.currentThread().isInterrupted()) {
            throw new IOException("DSP USB connection canceled");
        }
        var transport = opener.open(selector);
        synchronized (this) {
            if (current != null || !attemptActive.getAsBoolean() || Thread.currentThread().isInterrupted()) {
                transport.close();
                throw new IOException("DSP USB connection canceled or already open");
            }
            current = new Connection(transport);
        }
    }

    @Override
    public synchronized void startReader() {
        Connection connection = current;
        if (connection == null) throw new IllegalStateException("DSP USB session closed");
        connection.running = true;
        Thread.ofPlatform().daemon().name("dsp408-usb-reader").start(() -> readLoop(connection));
    }

    @Override public boolean isRunning() { return isActive(current); }
    @Override public boolean isConnected() { return isRunning(); }
    @Override public boolean owns(Object token) { return token != null && current == token; }
    @Override public boolean awaitSessionReadyMarker() { return false; }

    @Override
    public boolean supportsProcessingWrites() {
        Connection connection = current;
        return isActive(connection) && connection.transport.supportsProcessingWrites();
    }

    @Override
    public boolean supportsPresetWrites() {
        Connection connection = current;
        return isActive(connection) && connection.transport.supportsPresetWrites();
    }

    @Override
    public Optional<String> miniLinkEndpoint() {
        Connection connection = current;
        return isActive(connection) ? connection.transport.miniLinkEndpoint() : Optional.empty();
    }

    @Override
    public DspCommandDispatcher.FrameWriter frameWriter() {
        Connection connection = current;
        return new DspCommandDispatcher.FrameWriter() {
            @Override
            public byte[] write(byte[] payload) throws IOException {
                return writeFrame(connection, payload);
            }

            @Override
            public byte[] writeChannelLinkCommand(byte[] payload) throws IOException {
                var transport = requireActive(connection);
                if (DspCommandPolicy.commandByte(payload) == 0x3B && payload.length == 6) {
                    return transport.writeMiniLinkRow(Byte.toUnsignedInt(payload[4]), Byte.toUnsignedInt(payload[5]));
                }
                if (DspCommandPolicy.commandByte(payload) == 0x12 && payload.length == 4) {
                    return transport.finishMiniLinkEdit();
                }
                throw new IllegalArgumentException("Invalid checked USB channel link command");
            }

            @Override
            public byte[] writeProcessing(byte[] payload) throws IOException {
                return requireActive(connection).writeProcessing(payload);
            }

            @Override
            public byte[] writePreset(byte[] payload) throws IOException {
                return requireActive(connection).writePreset(payload);
            }

            @Override
            public byte[] writeOut8Gain(byte[] payload) throws IOException {
                return requireActive(connection).writeOut8Gain(payload);
            }
        };
    }

    @Override
    public byte[] writeFrame(byte[] payload) throws IOException {
        return writeFrame(current, payload);
    }

    private byte[] writeFrame(Connection connection, byte[] payload) throws IOException {
        return requireActive(connection).writePayload(payload);
    }

    private DspUsbTransport requireActive(Connection connection) throws IOException {
        if (!isActive(connection)) throw new IOException("DSP USB connection closed");
        return connection.transport;
    }

    private void readLoop(Connection connection) {
        try {
            while (isActive(connection)) {
                var frame = connection.transport.readFrame(READ_TIMEOUT);
                if (frame.isEmpty() || !isActive(connection)) continue;
                byte[] payload = frame.orElseThrow().payload();
                Consumer<byte[]> listener = payloadListener;
                if (listener != null) {
                    try {
                        listener.accept(payload.clone());
                    } catch (RuntimeException error) {
                        log("USB payload listener failed: " + error.getMessage());
                    }
                }
                BiConsumer<Object, byte[]> responses = responseListener;
                if (responses != null && isActive(connection)) responses.accept(connection, payload);
            }
        } catch (IOException | RuntimeException error) {
            if (isActive(connection)) log("DSP USB reader stopped: " + error.getMessage());
        } finally {
            connection.running = false;
            connection.transport.close();
            Consumer<Object> handler = disconnectHandler;
            if (handler != null && owns(connection)) handler.accept(connection);
        }
    }

    private boolean isActive(Connection connection) {
        return owns(connection) && connection.running;
    }

    @Override public void setPayloadListener(Consumer<byte[]> listener) { payloadListener = listener; }

    @Override
    public void setResponseListener(BiConsumer<Object, byte[]> listener) {
        responseListener = listener;
    }

    @Override public void setDisconnectHandler(Consumer<Object> handler) { disconnectHandler = handler; }

    @Override
    public synchronized CloseState beginClose() {
        Connection connection = current;
        current = null;
        if (connection == null) return new CloseState(false, false, () -> { });
        boolean wasRunning = connection.running;
        connection.running = false;
        return new CloseState(wasRunning, true, connection.transport::close);
    }

    private void log(String message) {
        if (log != null) log.accept(message);
    }
}
