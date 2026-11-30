package de.drremote.dsp408controller.core.net;

import java.io.IOException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import de.drremote.dsp408controller.core.net.DspCommandQueue.ResponseCapture;
import de.drremote.dsp408controller.core.net.DspCommandQueue.WriteRoute;
import de.drremote.dsp408controller.core.protocol.DspProtocol;
import de.drremote.dsp408controller.util.Hex;

/**
 * Serializes DSP commands and correlates exactly one request with its response.
 * Socket ownership and frame decoding remain outside this class.
 */
final class DspCommandDispatcher implements DspPayloadTransport {
	private static final long MISSING_METER_RECOVERY_QUIET_MS = 200L;
	private static final long QUEUE_WAIT_TIMEOUT_SECONDS = 15L;

    enum RequestScope { STANDARD, COMPACT_WRITE, LINK_EDIT, USB_PRESET }

	@FunctionalInterface
	interface FrameWriter {
		byte[] write(byte[] payload) throws IOException;

        default byte[] writeChannelLinkCommand(byte[] payload) throws IOException {
            return write(payload);
        }

        default byte[] writeProcessing(byte[] payload) throws IOException {
            throw new IllegalArgumentException("Checked processing write requires a USB session");
        }

        default byte[] writePreset(byte[] payload) throws IOException {
            throw new IllegalArgumentException("Checked preset write requires a USB session");
        }

        default byte[] writeOut8Gain(byte[] payload) throws IOException {
            throw new IllegalArgumentException("Verified USB Out8 gain requires a USB session");
        }
	}

	private final BooleanSupplier running;
	private final BooleanSupplier connected;
	private final FrameWriter frameWriter;
	private final BiConsumer<byte[], RequestScope> validatePayload;
	private final Consumer<BooleanSupplier> connectionCloser;
	private final Consumer<String> log;
	private final DspTrafficGate trafficGate = new DspTrafficGate();
	private final DspResponseTracker responseTracker = new DspResponseTracker();
	private final DspCommandQueue commandQueue = new DspCommandQueue();

	private volatile Thread workerThread;

	DspCommandDispatcher(BooleanSupplier running, BooleanSupplier connected,
			FrameWriter frameWriter, Runnable connectionCloser, Consumer<String> log) {
		this(running, connected, frameWriter,
				stillCurrent -> { if (stillCurrent.getAsBoolean()) connectionCloser.run(); }, log);
	}

	DspCommandDispatcher(BooleanSupplier running, BooleanSupplier connected,
			FrameWriter frameWriter, Consumer<BooleanSupplier> connectionCloser, Consumer<String> log) {
		this(running, connected, frameWriter, connectionCloser, log, (payload, scope) -> { });
	}

	DspCommandDispatcher(BooleanSupplier running, BooleanSupplier connected,
			FrameWriter frameWriter, Consumer<BooleanSupplier> connectionCloser, Consumer<String> log,
			BiConsumer<byte[], RequestScope> validatePayload) {
		this.running = running;
		this.connected = connected;
		this.frameWriter = frameWriter;
		this.connectionCloser = connectionCloser;
		this.log = log;
		this.validatePayload = validatePayload;
	}

	synchronized void open() {
		trafficGate.reset();
		responseTracker.reset();
		commandQueue.open();
	}

	synchronized void start() {
		start(frameWriter);
	}

	synchronized void start(FrameWriter workerWriter) {
		workerThread = new Thread(() -> workerLoop(workerWriter), "dsp408-command-queue");
		workerThread.setDaemon(true);
		workerThread.start();
	}

	@Override
	public boolean send(byte[] payload) throws IOException {
		return enqueue(payload, false);
	}

    boolean sendWhileCurrent(byte[] payload, BooleanSupplier current) throws IOException {
        return enqueue(payload, false, false, null, current, RequestScope.STANDARD);
    }

    boolean sendInteractive(byte[] payload) throws IOException {
        return enqueue(payload, false, true);
    }

	@Override
	public void sendReliable(byte[] payload) throws IOException {
		if (!enqueue(payload, true)) {
			throw new IOException("DSP write was superseded before transmission");
		}
	}

	byte[] request(byte[] payload) throws IOException {
        return request(payload, null);
    }

    byte[] request(byte[] payload, BooleanSupplier current) throws IOException {
        if (DspCommandPolicy.commandByte(payload) == 0x34) {
            throw new IllegalArgumentException("A captured gain command requires the verified USB entry point");
        }
        return requestCaptured(payload, false, false, current, RequestScope.STANDARD, WriteRoute.STANDARD);
    }

    byte[] requestUsbProcessing(byte[] payload, BooleanSupplier current, boolean interactive) throws IOException {
        return requestCaptured(payload, interactive, false, current, RequestScope.STANDARD, WriteRoute.USB_PROCESSING);
    }

    byte[] requestUsbOut8Gain(byte[] payload, boolean interactive) throws IOException {
        return requestCaptured(payload, interactive, false, null, RequestScope.STANDARD, WriteRoute.USB_OUT8_GAIN);
    }

    byte[] requestFirPreset(byte[] payload, BooleanSupplier current) throws IOException {
        return requestCaptured(payload, false, true, current, RequestScope.STANDARD, WriteRoute.STANDARD);
    }

    byte[] requestUsbPreset(byte[] payload, int slots, BooleanSupplier current) throws IOException {
        WriteRoute route = switch (DspCommandPolicy.commandByte(payload)) {
            case 0x20, 0x21, 0x26 -> WriteRoute.USB_PRESET;
            default -> WriteRoute.STANDARD;
        };
        return requestCaptured(payload, false, new ResponseCapture(false, route, slots),
                current, RequestScope.USB_PRESET);
    }

    void requestAcknowledgedWrite(byte[] payload, BooleanSupplier current) throws IOException {
        requestCaptured(payload, false, false, current, RequestScope.STANDARD, WriteRoute.STANDARD);
    }

    void requestVerifiedCompactWrite(byte[] payload, BooleanSupplier current) throws IOException {
        requestCaptured(payload, false, false, current, RequestScope.COMPACT_WRITE, WriteRoute.STANDARD);
    }

    byte[] requestVerifiedCompactGateBlock(BooleanSupplier current) throws IOException {
        return requestCaptured(DspProtocol.readParameterBlock(0), false, false, current, RequestScope.COMPACT_WRITE, WriteRoute.STANDARD);
    }

    byte[] requestLinkEdit(byte[] payload, BooleanSupplier current) throws IOException {
        boolean completion = DspProtocol.isKeepAliveRequest(payload);
        boolean mutation = completion || DspCommandPolicy.commandByte(payload) == 0x3B;
        var route = mutation ? WriteRoute.CHANNEL_LINK : WriteRoute.STANDARD;
        return requestCaptured(payload, false, completion, current, RequestScope.LINK_EDIT, route);
    }

    private byte[] requestCaptured(byte[] payload, boolean interactive, boolean firPreset, BooleanSupplier current,
                                   RequestScope scope, WriteRoute route) throws IOException {
        return requestCaptured(payload, interactive, new ResponseCapture(firPreset, route), current, scope);
    }

    private byte[] requestCaptured(byte[] payload, boolean interactive, ResponseCapture capture,
                                   BooleanSupplier current, RequestScope scope) throws IOException {
		boolean transmitted = enqueue(payload, false, interactive, capture, current, scope);
		byte[] response = capture.response;
		if (!transmitted || response == null) throw new IOException("DSP request has no matched response");
		return response;
	}

	void completePresetStore() throws IOException {
		// Capturing a reply keeps this 0x12 out of background traffic coalescing.
		if (!enqueue(DspProtocol.keepAlive(), false, false, new ResponseCapture(false), null, RequestScope.STANDARD)) {
			throw new IOException("DSP preset completion was not transmitted");
		}
	}

	void signalResponse(byte[] payload) {
		trafficGate.recordResponse(System.nanoTime());
		responseTracker.signal(payload);
	}

	DspTrafficSnapshot trafficSnapshot(boolean meterPolling, Long meterPollIntervalMs) {
		DspCommandQueue.Stats stats = commandQueue.stats();
		return new DspTrafficSnapshot(
				stats.pendingCommands(),
				stats.maxPendingCommands(),
				stats.submittedCommands(),
				stats.transmittedCommands(),
				stats.supersededCommands(),
				stats.meterTransmissions(),
				stats.coalescedMeterRequests(),
				stats.controlTransmissions(),
				stats.writeRetries(),
				stats.unacknowledgedWrites(),
				stats.activePriority(),
				stats.lastTransmitEpochMs(),
				meterPolling,
				meterPollIntervalMs
		);
	}

	synchronized boolean hasResources() {
		return workerThread != null;
	}

	synchronized void close(Throwable failure) {
		commandQueue.close(failure);
		Thread worker = workerThread;
		workerThread = null;
		if (worker != null && worker != Thread.currentThread()) {
			worker.interrupt();
		}
		responseTracker.reset();
	}

	void cancelPendingMeters() {
		commandQueue.cancelPendingMeters();
	}

    private boolean enqueue(byte[] payload, boolean reliableWrite) throws IOException {
        return enqueue(payload, reliableWrite, false);
    }

    private boolean enqueue(byte[] payload, boolean reliableWrite, boolean interactive) throws IOException {
		return enqueue(payload, reliableWrite, interactive, null, null, RequestScope.STANDARD);
    }

	private boolean enqueue(byte[] payload, boolean reliableWrite, boolean interactive,
			ResponseCapture responseCapture, BooleanSupplier current, RequestScope scope) throws IOException {
		if (Thread.currentThread().isInterrupted()) {
			throw new IOException("Interrupted before submitting DSP command");
		}
		Thread owner;
		CompletableFuture<Boolean> completion;
		synchronized (this) {
            if (current != null && !current.getAsBoolean()) {
                throw new IOException("DSP connection changed before command submission");
            }
			ensureConnected();
			validatePayload.accept(payload, scope);
			owner = workerThread;
            String coalesceKey = responseCapture == null ? DspCommandPolicy.coalesceKey(payload) : null;
            completion = interactive
                    ? commandQueue.submitInteractive(payload, DspCommandPolicy.priorityOf(payload),
                            coalesceKey, reliableWrite, responseCapture)
                    : commandQueue.submit(payload, DspCommandPolicy.priorityOf(payload),
                            coalesceKey, reliableWrite, responseCapture);
		}

		try {
			return completion.get(QUEUE_WAIT_TIMEOUT_SECONDS * 1_000L
					+ DspCommandPolicy.responseTimeoutMs(payload, responseCapture != null && responseCapture.usbPresetSlots > 0),
					TimeUnit.MILLISECONDS);
		} catch (InterruptedException error) {
			cancelWaitingCommand(completion, payload, owner, error);
			Thread.currentThread().interrupt();
			throw new IOException("Interrupted while waiting for DSP command queue", error);
		} catch (TimeoutException error) {
			cancelWaitingCommand(completion, payload, owner, error);
			throw new IOException("DSP command queue timed out", error);
		} catch (ExecutionException error) {
			Throwable cause = error.getCause();
			if (cause instanceof IOException io) {
				throw io;
			}
			if (cause instanceof RuntimeException runtime) {
				throw runtime;
			}
			throw new IOException("DSP command failed", cause);
		}
	}

	private void cancelWaitingCommand(CompletableFuture<Boolean> completion, byte[] payload, Thread owner, Exception failure) {
		boolean removed = commandQueue.cancel(completion, failure);
		// An active meter may finish before the next serialized command. An
		// abandoned control command must never leave an unidentifiable ACK.
		if (!removed && !completion.isDone() && !DspProtocol.isRuntimeMeterRequest(payload)) {
			closeSession(owner);
		}
	}

	private boolean transmitAndAwaitResponse(DspCommandQueue.Command command, FrameWriter workerWriter)
			throws IOException {
		byte[] payload = command.payload();
		ensureConnected();
		boolean presetCompletion = command.capturesResponse() && DspProtocol.isKeepAliveRequest(payload);
		if (!presetCompletion && !trafficGate.mayTransmit(payload, System.nanoTime())) {
			if (DspProtocol.isRuntimeMeterRequest(payload)) {
				log("--> TX coalesced runtime meter request");
			}
			return false;
		}

		long observedResponseSequence = responseTracker.snapshot();
		byte[] lastUnexpectedResponse = null;
		ensureCurrentWorker();
		if (!commandQueue.beginTransmission(command)) return false;
		writePayload(payload, workerWriter, command.writeRoute());
		long timeoutMs = DspCommandPolicy.responseTimeoutMs(payload, command.usbPresetSlots() > 0);
		long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
		while (true) {
			long remainingNanos = deadlineNanos - System.nanoTime();
			if (remainingNanos <= 0L) {
				break;
			}

			DspResponseTracker.ObservedResponse observed;
			try {
				observed = responseTracker.awaitAfter(
						observedResponseSequence,
						Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNanos))
				);
			} catch (InterruptedException error) {
				Thread.currentThread().interrupt();
				throw new IOException("Interrupted while waiting for DSP response", error);
			}
			if (observed == null) {
				break;
			}

			observedResponseSequence = observed.sequence();
			byte[] response = observed.payload();
			boolean matches = command.usbPresetSlots() > 0
                    ? DspCommandPolicy.usbPresetResponseMatches(payload, response, command.usbPresetSlots())
                    : command.capturesFirPresetResponse()
					? DspCommandPolicy.firPresetResponseMatches(payload, response)
					: DspCommandPolicy.responseMatches(payload, response, command.capturesResponse());
			if (matches) {
				command.captureMatchedResponse(response);
				return true;
			}
			lastUnexpectedResponse = response;
			log("Ignoring unrelated DSP frame while waiting for "
					+ describePayload(payload) + ": " + describePayload(response));
		}

		if (presetCompletion && !command.capturesFirPresetResponse() && command.usbPresetSlots() == 0) {
			// The editor advances after sending 0x12. Directory reads provide the store confirmation.
			log("DSP preset completion sent without a separate ACK.");
			return true;
		}

		String reason = lastUnexpectedResponse == null
				? "timeout"
				: "timeout; last unrelated frame " + describePayload(lastUnexpectedResponse);
		if (DspProtocol.isRuntimeMeterRequest(payload)) {
			log("Runtime meter response absent for " + Hex.format(payload)
					+ "; dropping the best-effort sample and leaving a "
					+ MISSING_METER_RECOVERY_QUIET_MS
					+ " ms recovery window before the next queued command.");
			pause(MISSING_METER_RECOVERY_QUIET_MS, "missing DSP meter response");
			return true;
		}
		failUnansweredCommand(command, reason);
		return false;
	}

	private void writePayload(byte[] payload, FrameWriter workerWriter, WriteRoute route) throws IOException {
		ensureCurrentWorker();
		byte[] frame = switch (route) {
            case STANDARD -> workerWriter.write(payload);
            case USB_PROCESSING -> workerWriter.writeProcessing(payload);
            case USB_PRESET -> workerWriter.writePreset(payload);
            case USB_OUT8_GAIN -> workerWriter.writeOut8Gain(payload);
            case CHANNEL_LINK -> workerWriter.writeChannelLinkCommand(payload);
        };
		ensureCurrentWorker();
		long transmitNanos = System.nanoTime();
		trafficGate.recordTransmitted(payload, transmitNanos);
		if (DspProtocol.isLoginPayload(payload)) {
			log("--> TX " + describePayload(payload));
		} else {
			log("--> TX payload=" + Hex.format(payload) + " | frame=" + Hex.format(frame));
		}
	}

	private static String describePayload(byte[] payload) {
		return DspProtocol.isLoginPayload(payload) ? "DSP login (0x2D)" : Hex.format(payload);
	}

	private void pause(long delayMs, String operation) throws IOException {
		try {
			Thread.sleep(delayMs);
		} catch (InterruptedException error) {
			Thread.currentThread().interrupt();
			throw new IOException("Interrupted while waiting for " + operation, error);
		}
	}

	private void failUnansweredCommand(DspCommandQueue.Command command, String reason) throws IOException {
		byte[] payload = command.payload();
		boolean awaitsLoginResult = command.capturesResponse() && DspProtocol.isLoginPayload(payload);
		if (!awaitsLoginResult && DspCommandPolicy.expectsAck(payload)) {
			commandQueue.recordUnacknowledgedWrite();
		}
		IOException failure = new IOException(
				"DSP response failure (" + reason + ") for " + describePayload(payload)
		);
		log("DSP command/response synchronization lost: " + failure.getMessage());
		ensureCurrentWorker();
		closeSession(Thread.currentThread());
		throw failure;
	}

	private void workerLoop(FrameWriter workerWriter) {
		while (running.getAsBoolean() && workerThread == Thread.currentThread()) {
			DspCommandQueue.Command command;
			try {
				command = commandQueue.take();
			} catch (InterruptedException error) {
				Thread.currentThread().interrupt();
				break;
			}
			if (command == null) {
				break;
			}

			try {
				ensureCurrentWorker();
				if (command.completion().isDone()) {
					commandQueue.complete(command, false);
					continue;
				}
				boolean transmitted = transmitAndAwaitResponse(command, workerWriter);
				if (workerThread == Thread.currentThread()) {
					commandQueue.complete(command, transmitted);
				}
			} catch (Exception error) {
				if (workerThread != Thread.currentThread()) {
					break;
				}
				commandQueue.fail(command, error);
				if (error instanceof IOException && connected.getAsBoolean()) {
					closeSession(Thread.currentThread());
				}
				if (running.getAsBoolean()) {
					log("Command queue error: " + error.getMessage());
				}
			}
		}
	}

	private void closeSession(Thread owner) {
		connectionCloser.accept(() -> owner != null && workerThread == owner);
	}

	private void ensureCurrentWorker() throws IOException {
		if (workerThread != Thread.currentThread() || Thread.currentThread().isInterrupted()) {
			throw new IOException("DSP command belongs to a closed session");
		}
	}

	private void ensureConnected() {
		if (!connected.getAsBoolean()) {
			throw new IllegalStateException("Not connected");
		}
	}

	private void log(String message) {
		if (log != null) {
			log.accept(message);
		}
	}
}
