package de.drremote.dsp408controller.core.net;

import java.util.Objects;
import java.util.Optional;

public record DspConnectionConfig(String ip, int port, int connectTimeoutMs, int readTimeoutMs,
                                  long keepAliveIntervalMs, long initialKeepAliveDelayMs,
                                  Transport transport, Optional<String> usbDevice) {
    public enum Transport { TCP, USB }

    public static final int DEFAULT_CONNECT_TIMEOUT_MS = 2000;
    public static final int DEFAULT_READ_TIMEOUT_MS = 1200;
    public static final long DEFAULT_KEEPALIVE_INTERVAL_MS = 2500;
    public static final long DEFAULT_INITIAL_KEEPALIVE_DELAY_MS = 5000;

    public DspConnectionConfig {
        Objects.requireNonNull(transport);
        Objects.requireNonNull(usbDevice);
    }

    public DspConnectionConfig(String ip, int port, int connectTimeoutMs, int readTimeoutMs,
                               long keepAliveIntervalMs, long initialKeepAliveDelayMs) {
        this(ip, port, connectTimeoutMs, readTimeoutMs, keepAliveIntervalMs, initialKeepAliveDelayMs,
                Transport.TCP, Optional.empty());
    }

    public static DspConnectionConfig defaultConfig(String ip, int port) {
        return new DspConnectionConfig(ip, port, DEFAULT_CONNECT_TIMEOUT_MS, DEFAULT_READ_TIMEOUT_MS,
                DEFAULT_KEEPALIVE_INTERVAL_MS, DEFAULT_INITIAL_KEEPALIVE_DELAY_MS);
    }

    public static DspConnectionConfig usb(Optional<String> selector) {
        return new DspConnectionConfig(null, 0, DEFAULT_CONNECT_TIMEOUT_MS, DEFAULT_READ_TIMEOUT_MS,
                DEFAULT_KEEPALIVE_INTERVAL_MS, DEFAULT_INITIAL_KEEPALIVE_DELAY_MS, Transport.USB, selector);
    }

    public String endpointDescription() {
        return transport == Transport.USB ? "USB " + usbDevice.orElse("(single device)") : ip + ":" + port;
    }
}
