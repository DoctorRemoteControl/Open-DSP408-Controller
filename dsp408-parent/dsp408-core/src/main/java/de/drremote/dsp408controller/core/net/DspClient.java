package de.drremote.dsp408controller.core.net;

import java.io.Closeable;
import java.io.IOException;
import java.util.Arrays;
import java.util.function.Consumer;
import java.util.function.BooleanSupplier;

import de.drremote.dsp408controller.core.codec.DspCodecRegistry;
import de.drremote.dsp408controller.core.library.ClassicMeterOnlyProfile;
import de.drremote.dsp408controller.core.library.DspLibraryLoader;
import de.drremote.dsp408controller.core.library.TestToneReadSpec;
import de.drremote.dsp408controller.core.protocol.CrossoverSlope;
import de.drremote.dsp408controller.core.protocol.DspChannel;
import de.drremote.dsp408controller.core.protocol.DspProtocol;
import de.drremote.dsp408controller.core.protocol.FirFilterType;
import de.drremote.dsp408controller.core.protocol.FirProcessingMode;
import de.drremote.dsp408controller.core.protocol.FirWindowFunction;
import de.drremote.dsp408controller.core.protocol.PeqFilterType;
import de.drremote.dsp408controller.core.service.UnsupportedDspOperationException;

public final class DspClient implements Closeable {
    private final DspConnectionConfig config;
    private final Consumer<String> log;
    private volatile long connectionGeneration;
    private volatile boolean handshakeReady;
    private volatile String handshakeDeviceVersion;
    private volatile ClassicMeterOnlyProfile meterOnlyProfile;
    private boolean connecting;

	private final DspClientSession session;
	private final DspBackgroundTasks backgroundTasks;
	private final DspCommandDispatcher commandDispatcher;
	private final DspSessionCommands sessionCommands;
	private final DspLevelRoutingPayloadCommands levelRoutingCommands;
	private final DspFilterPayloadCommands filterCommands;
	private final DspDynamicsPayloadCommands dynamicsCommands;

    public DspClient(DspConnectionConfig config, Consumer<String> log) {
        this(config, log, config.transport() == DspConnectionConfig.Transport.USB
                ? new DspUsbClientSession(config.usbDevice(), log) : new DspSocketSession(config, log));
    }

    DspClient(DspConnectionConfig config, Consumer<String> log, DspClientSession session) {
        this.config = config;
        this.log = log;
        this.session = session;
		this.commandDispatcher = new DspCommandDispatcher(
				session::isRunning,
				session::isConnected,
				session::writeFrame,
				stillCurrent -> {
                    synchronized (this) {
                        if (stillCurrent.getAsBoolean()) {
                            internalClose(true);
                        }
                    }
                },
				this::log,
				this::validateMeterOnlyRequest
		);
		this.sessionCommands = new DspSessionCommands(commandDispatcher, log);
		this.levelRoutingCommands = new DspLevelRoutingPayloadCommands(commandDispatcher);
		this.filterCommands = new DspFilterPayloadCommands(commandDispatcher);
		this.dynamicsCommands = new DspDynamicsPayloadCommands(commandDispatcher);
		this.backgroundTasks = new DspBackgroundTasks(
				session::isRunning,
				this::sendKeepAlive,
				this::requestRuntimeMeters,
				this::log
		);
		session.setResponseListener((token, payload) -> {
            synchronized (this) {
                if (session.owns(token)) {
                    String version = DspProtocol.handshakeDeviceVersion(payload);
                    if (version != null) handshakeDeviceVersion = version;
                    commandDispatcher.signalResponse(payload);
                }
            }
        });
		session.setDisconnectHandler(token -> {
            synchronized (this) {
                if (session.owns(token)) {
                    internalClose(true);
                }
            }
        });
    }

    public boolean isConnected() {
		return handshakeReady && session.isConnected();
    }

    public void connect() throws IOException {
        connect(false);
    }

    public void connect(boolean preferFirSessionReady) throws IOException {
        connect(preferFirSessionReady, () -> true);
    }

    /** Connects only while the caller still owns this connection attempt. */
    public void connect(boolean preferFirSessionReady, BooleanSupplier attemptActive) throws IOException {
        if (Thread.currentThread().isInterrupted() || !attemptActive.getAsBoolean()) {
            throw new IOException("DSP connection canceled");
        }
        final long attempt;
        synchronized (this) {
            if (connecting || session.isConnected()) {
                throw new IllegalStateException("Already connected or connecting");
            }
            if (!attemptActive.getAsBoolean() || Thread.currentThread().isInterrupted()) {
                throw new IOException("DSP connection canceled");
            }
            internalClose(false);
            meterOnlyProfile = null;
            attempt = ++connectionGeneration;
            connecting = true;
        }
        try {
            session.open(() -> connectionGeneration == attempt && attemptActive.getAsBoolean());
            synchronized (this) {
                ensureCurrentAttempt(attempt);
                commandDispatcher.open();
                session.startReader();
                commandDispatcher.start(session.frameWriter());
            }
            log("Connected to " + config.endpointDescription());
            if (config.transport() == DspConnectionConfig.Transport.TCP) {
                boolean sessionReadyReceived = session.awaitSessionReadyMarker();
                if (preferFirSessionReady && !sessionReadyReceived) {
                    log("FIR408 did not emit 0xBE on this TCP session; "
                            + "continuing with the observed warm-reconnect handshake.");
                }
            }
            ensureCurrentAttempt(attempt);
            sendHandshakeSequence();
            synchronized (this) {
                ensureCurrentAttempt(attempt);
                if (!session.isConnected() || !attemptActive.getAsBoolean()) {
                    throw new IOException("DSP connection closed during handshake");
                }
                startKeepAlive();
                handshakeReady = true;
            }
        } catch (IOException | RuntimeException error) {
            synchronized (this) {
                if (connectionGeneration == attempt) {
                    internalClose(false);
                }
            }
            throw error;
        } finally {
            synchronized (this) {
                connecting = false;
            }
        }
    }

    private void ensureCurrentAttempt(long attempt) throws IOException {
        if (connectionGeneration != attempt || Thread.currentThread().isInterrupted()) {
            throw new IOException("DSP connection canceled");
        }
    }

    public void sendHandshakeSequence() throws IOException {
        if (config.transport() == DspConnectionConfig.Transport.USB) {
            commandDispatcher.request(DspProtocol.handshakeInit());
            commandDispatcher.request(DspProtocol.handshakeAck());
            commandDispatcher.request(DspProtocol.systemInfoRequest());
        } else {
            sessionCommands.sendHandshakeSequence();
        }
    }

    public void sendObservedStartupSequence(boolean firDevice) throws IOException {
		sessionCommands.sendObservedStartupSequence(firDevice);
    }

    /** Restricts all subsequent traffic, including raw commands, on this connection. */
    public void restrictToClassicMeterReads(ClassicMeterOnlyProfile profile) {
        meterOnlyProfile = profile;
    }

    private void validateMeterOnlyRequest(byte[] payload) {
        ClassicMeterOnlyProfile profile = meterOnlyProfile;
        if (profile == null) return;
        if (payload != null && payload.length >= 4 && payload[0] == 0 && payload[1] == 1
                && Byte.toUnsignedInt(payload[2]) == payload.length - 3) {
            int command = Byte.toUnsignedInt(payload[3]);
            if (payload.length == 4 && (command == 0x12 || command == 0x2C || command == 0x40)) return;
            if (payload.length == 5 && command == 0x27
                    && profile.dynamicsBlocks().contains(Byte.toUnsignedInt(payload[4]))) return;
        }
        throw new UnsupportedDspOperationException("This classic firmware session supports meter reads only");
    }

    public void sendKeepAlive() throws IOException {
		sessionCommands.sendKeepAlive();
    }

    public void requestSystemInfo() throws IOException {
		sessionCommands.requestSystemInfo();
    }

    public boolean requestRuntimeMeters() throws IOException {
		return sessionCommands.requestRuntimeMeters();
    }

    public void readParameterBlock(int blockIndex) throws IOException {
		sessionCommands.readParameterBlock(blockIndex);
    }

    /** Returns the data from this request's matched parameter block reply. */
    public byte[] readParameterBlockData(int blockIndex) throws IOException {
		byte[] response = commandDispatcher.request(DspProtocol.readParameterBlock(blockIndex));
		return DspProtocol.blockResponseData(response);
    }

    /** Requires one addressed block reply containing all 50 data bytes. */
    public byte[] readFullParameterBlockData(int blockIndex) throws IOException {
        byte[] request = DspProtocol.readParameterBlock(blockIndex);
        byte[] response = commandDispatcher.request(request);
        if (!DspCommandPolicy.fullParameterBlockReplyMatches(request, response)) {
            throw new IOException("Expected an addressed 50-byte parameter block reply for 0x%02X".formatted(blockIndex));
        }
        return DspProtocol.blockResponseData(response);
    }

    /** Reads the stored sine selector from the addressed V0104 configuration block. */
    public int readV0104TestToneSelector(TestToneReadSpec spec) throws IOException {
        if (!"DSP408 V0104".equals(handshakeDeviceVersion) || spec == null) {
            throw new IOException("Test tone selector readback requires the DSP408 V0104 mapping");
        }
        int dataLength = 48; // Final V0104 configuration block.
        int offset = spec.sineFrequencyDataOffset();
        if (spec.blockIndex() != 0x1C || offset < 0 || offset > dataLength - 2) {
            throw new IOException("Invalid V0104 test tone selector location");
        }
        byte[] request = DspProtocol.readParameterBlock(spec.blockIndex());
        byte[] response = commandDispatcher.request(request);
        if (!DspCommandPolicy.fullParameterBlockReplyMatches(request, response, dataLength)) {
            throw new IOException("Expected an addressed 48-byte parameter block reply for 0x1C");
        }
        byte[] data = DspProtocol.blockResponseData(response);
        int selector = Byte.toUnsignedInt(data[offset]) | (Byte.toUnsignedInt(data[offset + 1]) << 8);
        if (!DspProtocol.isTestToneSineSelector(selector)) {
            throw new IOException("V0104 test tone sine selector out of range: " + selector);
        }
        return selector;
    }

    /** Reads 13 little-endian Float32 slots from the FIR408 shared selector. */
    public byte[] readFirWindow(int window) throws IOException {
		byte[] response = commandDispatcher.request(DspProtocol.readFirWindow(window));
		return Arrays.copyOfRange(response, 7, response.length);
    }

    public void readPresetName(int presetIndex) throws IOException {
		sessionCommands.readPresetName(presetIndex);
    }

    public void loadPreset(int presetIndex) throws IOException {
		sessionCommands.loadPreset(presetIndex);
    }

    public void loadPreset(String slotLabel) throws IOException {
		sessionCommands.loadPreset(slotLabel);
    }

    /** Returns the addressed V0104 active slot in the load selector's zero-to-twenty range. */
    public int readDsp408ActivePresetSlot() throws IOException {
        byte[] reply = commandDispatcher.request(DspProtocol.startupStatusRequest());
        int slot = Byte.toUnsignedInt(reply[4]);
        if (slot > 20) {
            throw new IOException("Invalid DSP408 active preset selector: " + slot);
        }
        return slot;
    }

    public void setPresetName(String name) throws IOException {
		sessionCommands.setPresetName(name);
    }

    public void storePreset(int presetIndex) throws IOException {
		sessionCommands.storePreset(presetIndex);
    }

    public void storePreset(String slotLabel) throws IOException {
		sessionCommands.storePreset(slotLabel);
    }

    /** Stores a V0104 user preset and returns the name from its occupied directory entry. */
    public String storeDsp408PresetAndReadName(int userSlot, String name) throws IOException {
		byte[] selection = DspProtocol.storePreset(userSlot);
		commandDispatcher.request(DspProtocol.buildPresetName(name));
		commandDispatcher.request(selection);
		commandDispatcher.completePresetStore();

		int directoryIndex = userSlot - 1;
		byte[] availability = commandDispatcher.request(DspProtocol.startupZeroBlockRequest());
		if (availability[4 + directoryIndex] != (byte) 0xFF) {
			return null;
		}
		byte[] reply = commandDispatcher.request(DspProtocol.readPresetName(directoryIndex));
		return DspProtocol.presetNameResponseName(reply);
    }

    /** Stores one FIR408 V0113P user preset and verifies the directory and live selection. */
    public String storeFir408PresetAndReadName(int userSlot, String name, BooleanSupplier sessionCurrent)
            throws IOException {
        long generation = connectionGeneration;
        if (!isConnected() || !"FIR408 V0113P".equals(handshakeDeviceVersion)) {
            throw new IllegalStateException("Verified preset storage requires a connected FIR408 V0113P");
        }
        BooleanSupplier current = () -> generation == connectionGeneration && sessionCurrent.getAsBoolean();
        byte[] selection = DspProtocol.storePreset(userSlot);
        byte[] namePayload = DspProtocol.buildPresetName(name);
        commandDispatcher.requestFirPreset(namePayload, current);
        // The dispatcher allows ten seconds for the flash ACK and sends 0x21 once.
        commandDispatcher.requestFirPreset(selection, current);
        commandDispatcher.requestFirPreset(DspProtocol.keepAlive(), current);

        int directoryIndex = userSlot - 1;
        byte[] availability = commandDispatcher.requestFirPreset(DspProtocol.startupZeroBlockRequest(), current);
        if (availability[4 + directoryIndex] != (byte) 0xFF) {
            return null;
        }
        byte[] reply = commandDispatcher.requestFirPreset(DspProtocol.readPresetName(directoryIndex), current);
        String storedName = DspProtocol.presetNameResponseName(reply);
        if (!name.trim().equals(storedName)) {
            return storedName;
        }
        byte[] blockZero = commandDispatcher.requestFirPreset(DspProtocol.readParameterBlock(0), current);
        String activeName = DspProtocol.activePresetName(DspProtocol.blockResponseData(blockZero));
        if (!storedName.equals(activeName)) {
            throw new IllegalStateException("Stored preset name matched, but the active name was " + activeName + ".");
        }
        byte[] activeSlot = commandDispatcher.requestFirPreset(DspProtocol.startupStatusRequest(), current);
        int activeIndex = Byte.toUnsignedInt(activeSlot[4]);
        if (activeIndex != userSlot) {
            throw new IllegalStateException("Active preset slot was %d after storing U%02d."
                    .formatted(activeIndex, userSlot));
        }
        return storedName;
    }

    public synchronized void startMeterPolling(long intervalMs) {
		backgroundTasks.startMeterPolling(intervalMs);
    }

    public synchronized void stopMeterPolling() {
		backgroundTasks.stopMeterPolling();
        commandDispatcher.cancelPendingMeters();
    }

    public void login(String pin) throws IOException {
		sessionCommands.login(pin);
    }

    public void loginFir408(String pin) throws IOException {
		loginWithResult(pin);
    }

    public void loginWithResult(String pin) throws IOException {
		byte[] result = commandDispatcher.request(DspProtocol.login(pin));
		if (result[5] == 0) {
			throw new IOException("DSP rejected the login PIN");
		}
		log("DSP accepted the login PIN");
    }

    public void setDelayUnit(int unitRaw) throws IOException {
		levelRoutingCommands.setDelayUnit(unitRaw);
    }

    public void setDelayUnit(String unit) throws IOException {
		levelRoutingCommands.setDelayUnit(unit);
    }

    public void setChannelName(DspChannel channel, String name) throws IOException {
		levelRoutingCommands.setChannelName(channel, name);
    }

    public boolean usesUsb() {
        return config.transport() == DspConnectionConfig.Transport.USB;
    }

    /** Low-level USB gain send. The caller must verify the ACKed value with a fresh readback. */
    public void writeUsbOut8GainForReadback(double db, boolean interactive) throws IOException {
        if (!usesUsb()) throw new IllegalArgumentException("Out8 USB gain requires a USB session");
        commandDispatcher.requestUsbOut8Gain(DspProtocol.buildGain(DspChannel.OUT_8.index(), db), interactive);
    }

    public void setGain(int channelIndex, double db) throws IOException {
		levelRoutingCommands.setGain(channelIndex, db);
    }

    public void setGain(DspChannel channel, double db) throws IOException {
        setGain(channel.index(), db);
    }

    public void setMute(int selector, boolean muted) throws IOException {
		levelRoutingCommands.setMute(selector, muted);
    }

    public void setMute(DspChannel channel, boolean muted) throws IOException {
        setMute(channel.index(), muted);
    }

    public void mute(DspChannel channel) throws IOException {
        setMute(channel.index(), true);
    }

    public void unmute(DspChannel channel) throws IOException {
        setMute(channel.index(), false);
    }

    public void setPhase(int channelIndex, boolean inverted) throws IOException {
		levelRoutingCommands.setPhase(channelIndex, inverted);
    }

    public void setPhase(DspChannel channel, boolean inverted) throws IOException {
        setPhase(channel.index(), inverted);
    }

    public void setDelay(int channelIndex, double ms) throws IOException {
		levelRoutingCommands.setDelay(channelIndex, ms);
    }

    public void setDelay(DspChannel channel, double ms) throws IOException {
        setDelay(channel.index(), ms);
    }

    public void setMatrixRoute(DspChannel output, DspChannel input) throws IOException {
		levelRoutingCommands.setMatrixRoute(output, input);
    }

    public void setMatrixRoutes(DspChannel output, java.util.Collection<DspChannel> inputs) throws IOException {
		levelRoutingCommands.setMatrixRoutes(output, inputs);
    }

    public void setMatrixCrosspointGain(DspChannel output, DspChannel input, double db) throws IOException {
		levelRoutingCommands.setMatrixCrosspointGain(output, input, db);
    }

    /** Sends a classic DSP408 high-pass write. FIR408 writes require DspController's readback context. */
    public void setCrossoverHighPass(DspChannel channel,
                                     double frequencyHz,
                                     CrossoverSlope slope,
                                     boolean bypass) throws IOException {
        setClassicCrossover(channel, true, frequencyHz, slope, bypass);
    }

    /** Sends a classic DSP408 low-pass write. FIR408 writes require DspController's readback context. */
    public void setCrossoverLowPass(DspChannel channel,
                                    double frequencyHz,
                                    CrossoverSlope slope,
                                    boolean bypass) throws IOException {
        setClassicCrossover(channel, false, frequencyHz, slope, bypass);
    }

    private void setClassicCrossover(DspChannel channel, boolean highPass, double frequencyHz,
                                     CrossoverSlope slope, boolean bypass) throws IOException {
        long generation = connectionGeneration;
        String version = handshakeDeviceVersion;
        if (!isConnected()) {
            throw new IllegalStateException("DSP is not connected");
        }
        if (version == null || !version.startsWith("DSP408 ")) {
            throw new UnsupportedOperationException("Classic crossover writes require a DSP408 handshake. "
                    + "Use DspController for FIR408 crossover writes.");
        }
        if (!Double.isFinite(frequencyHz)) {
            throw new IllegalArgumentException("Crossover frequency must be finite");
        }
        var codec = "DSP408 V0104".equals(version) ? DspCodecRegistry.v0104CrossoverFrequency()
                : DspCodecRegistry.peqFrequency();
        byte[] payload = DspProtocol.buildCrossoverRaw(channel, highPass, codec.doubleToRaw(frequencyHz), slope, bypass);
        commandDispatcher.sendWhileCurrent(payload, () -> generation == connectionGeneration);
    }

    public void setOutputPeqFrequency(int outputNumber, int peqIndex, double hz) throws IOException {
		filterCommands.setOutputPeqFrequency(outputNumber, peqIndex, hz);
    }

    public void setOutputPeqQRaw(int outputNumber, int peqIndex, int qRaw) throws IOException {
		filterCommands.setOutputPeqQRaw(outputNumber, peqIndex, qRaw);
    }

    public void setOutputPeqGainCode(int outputNumber, int peqIndex, int gainCode) throws IOException {
		filterCommands.setOutputPeqGainCode(outputNumber, peqIndex, gainCode);
    }

    public void setOutputPeq(int outputNumber,
                             int peqIndex,
                             double gainDb,
                             double frequencyHz,
                             double q,
                             PeqFilterType filterType) throws IOException {
		filterCommands.setOutputPeq(
				outputNumber,
				peqIndex,
				gainDb,
				frequencyHz,
				q,
				filterType,
				false
		);
    }

    public void setOutputPeq(int outputNumber,
                             int peqIndex,
                             double gainDb,
                             double frequencyHz,
                             double q,
                             PeqFilterType filterType,
                             boolean bypass) throws IOException {
		filterCommands.setOutputPeq(
                outputNumber,
                peqIndex,
                gainDb,
                frequencyHz,
                q,
                filterType,
                bypass
        );
    }

    public void setInputPeq(int inputChannelIndex,
                            int peqIndex,
                            double gainDb,
                            double frequencyHz,
                            double q,
                            PeqFilterType filterType,
                            boolean bypass) throws IOException {
		filterCommands.setInputPeq(
                inputChannelIndex,
                peqIndex,
                gainDb,
                frequencyHz,
                q,
                filterType,
                bypass
        );
    }

    public void setInputPeqGain(int inputChannelIndex, int peqIndex, double gainDb) throws IOException {
		filterCommands.setInputPeqGain(inputChannelIndex, peqIndex, gainDb);
    }

    public void setInputPeqFrequency(int inputChannelIndex, int peqIndex, double frequencyHz) throws IOException {
		filterCommands.setInputPeqFrequency(inputChannelIndex, peqIndex, frequencyHz);
    }

    public void setInputPeqQ(int inputChannelIndex, int peqIndex, double q) throws IOException {
		filterCommands.setInputPeqQ(inputChannelIndex, peqIndex, q);
    }

    public void setInputPeqType(int inputChannelIndex, int peqIndex, PeqFilterType filterType) throws IOException {
		filterCommands.setInputPeqType(inputChannelIndex, peqIndex, filterType);
    }

    public void setInputPeqBypass(int inputChannelIndex, int peqIndex, boolean bypass) throws IOException {
		filterCommands.setInputPeqBypass(inputChannelIndex, peqIndex, bypass);
    }

    public void setInputGeq(int inputChannelIndex, int bandIndex, double gainDb) throws IOException {
		filterCommands.setInputGeq(inputChannelIndex, bandIndex, gainDb);
    }

    public void setFirProcessingMode(DspChannel output, FirProcessingMode mode) throws IOException {
		filterCommands.setFirProcessingMode(output, mode);
    }

    public void setFirGenerator(DspChannel output,
                                FirFilterType type,
                                FirWindowFunction window,
                                double highPassFrequencyHz,
                                double lowPassFrequencyHz,
                                int taps) throws IOException {
		filterCommands.setFirGenerator(
                output,
                type,
                window,
                highPassFrequencyHz,
                lowPassFrequencyHz,
                taps
        );
    }

    /** Sends the FIR408 file transfer and awaits each ACK. */
    public void uploadExternalFir(DspChannel channel,
                                  String name,
                                  double[] coefficients,
                                  boolean activateInputFir) throws IOException {
		filterCommands.uploadExternalFir(channel, name, coefficients, activateInputFir);
    }

    public void setInputGate(int inputChannelIndex,
                             double thresholdDb,
                             double holdMs,
                             double attackMs,
                             double releaseMs) throws IOException {
		dynamicsCommands.setInputGate(inputChannelIndex, thresholdDb, holdMs, attackMs, releaseMs);
    }

    public void setCompressor(DspChannel output,
                              String ratioLabel,
                              double attackMs,
                              double releaseMs,
                              double kneeDb,
                              double thresholdDb) throws IOException {
		dynamicsCommands.setCompressor(
                output,
                ratioLabel,
                attackMs,
                releaseMs,
                kneeDb,
                thresholdDb
        );
    }

    public void setInputCompressor(DspChannel input,
                                   int ratioRaw,
                                   int attackRaw,
                                   int releaseRaw,
                                   int kneeRaw,
                                   int thresholdRaw,
                                   int frequencyRaw,
                                   int typeContextRaw,
                                   int typeRaw) throws IOException {
		dynamicsCommands.setInputCompressor(
                input,
                ratioRaw,
                attackRaw,
                releaseRaw,
                kneeRaw,
                thresholdRaw,
                frequencyRaw,
                typeContextRaw,
                typeRaw
        );
    }

    public void setCompressor(DspChannel output,
                              int ratioRaw,
                              int attackRaw,
                              int releaseRaw,
                              int kneeRaw,
                              int thresholdRaw) throws IOException {
		dynamicsCommands.setCompressor(
                output,
                ratioRaw,
                attackRaw,
                releaseRaw,
                kneeRaw,
                thresholdRaw
        );
    }

    public void setLimiter(DspChannel output,
                           double attackMs,
                           double releaseMs,
                           int kneeRaw,
                           double thresholdDb) throws IOException {
		dynamicsCommands.setLimiter(
                output,
                attackMs,
                releaseMs,
                kneeRaw,
                thresholdDb
        );
    }

    public void setLimiter(DspChannel output,
                           int attackRaw,
                           int releaseRaw,
                           int kneeRaw,
                           int thresholdRaw) throws IOException {
		dynamicsCommands.setLimiter(
                output,
                attackRaw,
                releaseRaw,
                kneeRaw,
                thresholdRaw
        );
    }

    public byte[] setLimiter(DspChannel output, int attackRaw, int releaseRaw, int kneeRaw, int thresholdRaw,
                             boolean firFormat) throws IOException {
        return dynamicsCommands.setLimiter(output, attackRaw, releaseRaw, kneeRaw, thresholdRaw, firFormat);
    }

    public void setTestToneSource(int sourceIndex) throws IOException {
        if ("DSP408 V0104".equals(handshakeDeviceVersion)) {
            long generation = connectionGeneration;
            DspProtocol.buildTestToneSource(sourceIndex); // Check the source before requesting readback.
            int selector = readV0104TestToneSelector(DspLibraryLoader.loadDefault().testToneReadSpec());
            if (!commandDispatcher.sendWhileCurrent(DspProtocol.buildTestToneSource(sourceIndex, selector),
                    () -> generation == connectionGeneration)) {
                throw new IOException("DSP test tone source write was superseded");
            }
            return;
        }
		dynamicsCommands.setTestToneSource(sourceIndex);
    }

    public void setTestToneSource(String source) throws IOException {
        setTestToneSource(DspProtocol.parseTestToneSource(source));
    }

    public void setTestToneSineFrequencyRaw(int selectorRaw) throws IOException {
		dynamicsCommands.setTestToneSineFrequencyRaw(selectorRaw);
    }

    public void setTestToneSineFrequencyHz(double hz) throws IOException {
		dynamicsCommands.setTestToneSineFrequencyHz(hz);
    }

    public void setTestToneOff() throws IOException {
        setTestToneSource(0);
    }

    public void setPayloadListener(Consumer<byte[]> listener) {
		session.setPayloadListener(listener);
    }

    public boolean sendPayload(byte[] payload) throws IOException {
		return commandDispatcher.send(payload);
    }

    /** Reserves the next exchange or rejects definitely before transmission. */
    public boolean sendPayloadInteractive(byte[] payload) throws IOException {
        return commandDispatcher.sendInteractive(payload);
    }

    public DspTrafficSnapshot trafficSnapshot() {
		return commandDispatcher.trafficSnapshot(
				backgroundTasks.isMeterPolling(),
				backgroundTasks.meterPollIntervalMs()
        );
    }

    private synchronized void startKeepAlive() {
		backgroundTasks.startKeepAlive(
				config.initialKeepAliveDelayMs(),
				config.keepAliveIntervalMs()
		);
    }

    @Override
    public synchronized void close() {
        internalClose(true);
    }

    private synchronized void internalClose(boolean logClose) {
        connectionGeneration++;
        handshakeReady = false;
        handshakeDeviceVersion = null;
		DspClientSession.CloseState sessionState = session.beginClose();
		boolean hadResources = sessionState.hadResources()
				|| backgroundTasks.hasResources()
                || commandDispatcher.hasResources();

		commandDispatcher.close(new IOException("DSP connection closed"));

		backgroundTasks.close();

		session.finishClose(sessionState);

		if (logClose && (sessionState.wasRunning() || hadResources)) {
            log("Connection closed");
        }
    }

    private void log(String message) {
        if (log != null) {
            log.accept(message);
        }
    }
}
