package de.drremote.dsp408controller.core.net;

import java.io.IOException;
import java.util.Optional;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

interface DspClientSession {
    record CloseState(boolean wasRunning, boolean hadResources, Runnable dispose) { }

    boolean isRunning();
    boolean isConnected();
    boolean owns(Object token);
    void open(BooleanSupplier attemptActive) throws IOException;
    void startReader();
    byte[] writeFrame(byte[] payload) throws IOException;
    DspCommandDispatcher.FrameWriter frameWriter();
    boolean awaitSessionReadyMarker() throws IOException;
    void setPayloadListener(Consumer<byte[]> listener);
    void setResponseListener(BiConsumer<Object, byte[]> listener);
    void setDisconnectHandler(Consumer<Object> handler);
    CloseState beginClose();

    default boolean supportsProcessingWrites() { return false; }

    default boolean supportsPresetWrites() { return false; }

    default Optional<String> miniLinkEndpoint() { return Optional.empty(); }

    default void finishClose(CloseState state) {
        state.dispose().run();
    }
}
