package de.drremote.dsp408controller.core.net;

import java.io.Closeable;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.stream.IntStream;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;
import java.util.function.ToIntFunction;
import java.util.function.UnaryOperator;

import de.drremote.dsp408.usb.hid.DspUsbTransport;
import de.drremote.dsp408controller.core.library.DspFieldLocation;
import de.drremote.dsp408controller.core.codec.DspCodecRegistry;
import de.drremote.dsp408controller.core.library.ClassicMeterOnlyProfile;
import de.drremote.dsp408controller.core.library.CompactCrossoverRecord;
import de.drremote.dsp408controller.core.library.CompactDynamics;
import de.drremote.dsp408controller.core.library.CompactMatrix;
import de.drremote.dsp408controller.core.library.CompactPeq;
import de.drremote.dsp408controller.core.library.CompactScalar;
import de.drremote.dsp408controller.core.library.Dsp408V0104pSettings;
import de.drremote.dsp408controller.core.library.MiniUsbProfile;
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
    private volatile String miniUsbVersion;
    private volatile String usbPresetFirmware;
    private final Object compactWriteLock = new Object();
    private long compactScalarRevision;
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
                    if (miniUsbVersion != null && DspCommandPolicy.commandByte(payload) == 0x40
                            && !MiniUsbProfile.matchesMeter(payload)) {
                        return;
                    }
                    String version = DspProtocol.handshakeDeviceVersion(payload);
                    if (version != null && miniUsbVersion == null && DspProtocol.isControllerUnitReply(payload)) {
                        handshakeDeviceVersion = version;
                    }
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
                if (miniUsbVersion == null) startKeepAlive();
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
            byte[] identity = commandDispatcher.request(DspProtocol.handshakeAck());
            String version = DspProtocol.handshakeDeviceVersion(identity);
            if (MiniUsbProfile.belongsToFamily(version)) {
                if (!MiniUsbProfile.matchesIdentity(identity)) {
                    throw new IOException("Unsupported or malformed Mini USB identity");
                }
                miniUsbVersion = version;
            }
            if (DspUsbTransport.presetSlotCount(identity) > 0) {
                usbPresetFirmware = version;
            }
            byte[] system = commandDispatcher.request(DspProtocol.systemInfoRequest());
            if (miniUsbVersion != null && !MiniUsbProfile.matchesSystemInfo(system)) {
                throw new IOException("Malformed Mini USB system information");
            }
        } else {
            sessionCommands.sendHandshakeSequence();
        }
    }

    public void sendObservedStartupSequence(boolean firDevice) throws IOException {
        if (miniUsbVersion != null) {
            throw new UnsupportedDspOperationException("Use Mini USB startup reads");
        }
		sessionCommands.sendObservedStartupSequence(firDevice);
    }

    /** Restricts all subsequent traffic, including raw commands, on this connection. */
    public void restrictToClassicMeterReads(ClassicMeterOnlyProfile profile) {
        meterOnlyProfile = profile;
    }

    private void validateMeterOnlyRequest(byte[] payload, DspCommandDispatcher.RequestScope scope) {
        if (scope == DspCommandDispatcher.RequestScope.USB_PRESET) {
            if (usbPresetSlotCount() > 0 && DspUsbPresets.validRequest(payload, usbPresetFirmware, this::supportsUsbPresetWrites)) {
                return;
            }
            throw new UnsupportedDspOperationException("Invalid request for the connected USB preset profile");
        }
        if (scope == DspCommandDispatcher.RequestScope.LINK_EDIT) {
            if (validLinkEditRequest(payload)) return;
            throw new UnsupportedDspOperationException("Invalid request for the verified channel link operation");
        }
        boolean checkedCompact = scope == DspCommandDispatcher.RequestScope.COMPACT_WRITE;
        if (miniUsbVersion != null) {
            if (!checkedCompact && allowsMiniRead(payload)) return;
            throw new UnsupportedDspOperationException("This USB operation is unavailable on Mini firmware");
        }
        ClassicMeterOnlyProfile profile = meterOnlyProfile;
        if (profile == null && !checkedCompact) return;
        if (profile != null && payload != null && payload.length >= 4 && payload[0] == 0 && payload[1] == 1
                && Byte.toUnsignedInt(payload[2]) == payload.length - 3) {
            int command = Byte.toUnsignedInt(payload[3]);
            if (checkedCompact) {
                boolean gateBlock = command == 0x27 && payload.length == 5 && payload[4] == 0
                        && !usesUsb() && profile.supportsCompactDynamics()
                        && profile == ClassicMeterOnlyProfile.forVersion(handshakeDeviceVersion);
                if (gateBlock || validCompactWrite(profile, command, payload)) return;
            } else {
                if (payload.length == 4 && (command == 0x12 || command == 0x2C || command == 0x40)) return;
                if (payload.length == 5 && command == 0x27
                        && (profile.allowsBlockRead(Byte.toUnsignedInt(payload[4]))
                                || !usesUsb() && profile.allowsPeqBlockRead(Byte.toUnsignedInt(payload[4])))) return;
            }
        }
        throw new UnsupportedDspOperationException("Use the verified operation for restricted classic firmware");
    }

    private boolean validLinkEditRequest(byte[] payload) {
        String firmware = handshakeDeviceVersion;
        if (!canEditChannelLinks(firmware) || payload == null || payload.length < 4
                || payload[0] != 0 || payload[1] != 1 || Byte.toUnsignedInt(payload[2]) != payload.length - 3) {
            return false;
        }
        var layout = DspChannelLinkLayout.forVersion(firmware);
        return switch (Byte.toUnsignedInt(payload[3])) {
            case 0x12, 0x14 -> payload.length == 4;
            case 0x27 -> payload.length == 5 && Byte.toUnsignedInt(payload[4]) <= layout.finalBlock;
            case 0x3B -> payload.length == 6 && layout.validRow(Byte.toUnsignedInt(payload[4]), Byte.toUnsignedInt(payload[5]));
            default -> false;
        };
    }

    private static boolean allowsMiniRead(byte[] payload) {
        if (payload == null || payload.length < 4 || payload[0] != 0 || payload[1] != 1
                || Byte.toUnsignedInt(payload[2]) != payload.length - 3) {
            return false;
        }
        return switch (Byte.toUnsignedInt(payload[3])) {
            case 0x2C, 0x40 -> payload.length == 4;
            case 0x27 -> payload.length == 5 && Byte.toUnsignedInt(payload[4]) < MiniUsbProfile.BLOCK_COUNT;
            default -> false;
        };
    }

    public String miniUsbVersion() {
        return miniUsbVersion;
    }

    public boolean supportsMiniUsbLinkWrite() {
        return MiniUsbProfile.matches(miniUsbVersion) && session.miniLinkEndpoint().isPresent();
    }

    private boolean canEditChannelLinks(String firmware) {
        return usesUsb() ? MiniUsbProfile.matches(firmware) && firmware.equals(miniUsbVersion) && supportsMiniUsbLinkWrite()
                : supportsChannelLinkWrite(firmware);
    }

    private String linkEditEndpoint() {
        return usesUsb() ? session.miniLinkEndpoint().orElseThrow(() ->
                new IllegalStateException("The verified Mini USB endpoint is unavailable")) : config.endpointDescription();
    }

    private boolean validCompactWrite(ClassicMeterOnlyProfile profile, int command, byte[] payload) {
        if (usesUsb() || payload.length < 6) return false;
        if (command == 0x39) {
            return profile == ClassicMeterOnlyProfile.forScalarVersion(handshakeDeviceVersion)
                    && payload.length == 6 && Byte.toUnsignedInt(payload[4]) <= 3
                    && DspProtocol.isTestToneSineSelector(Byte.toUnsignedInt(payload[5]));
        }
        if (Byte.toUnsignedInt(payload[4]) >= profile.channels().size()) return false;
        var dynamics = CompactDynamics.Control.forOpcode(command);
        if (dynamics != null) {
            return profile == ClassicMeterOnlyProfile.forVersion(handshakeDeviceVersion)
                    && CompactDynamics.validWrite(profile, dynamics, payload);
        }
        if (command == CompactMatrix.ROUTE || command == CompactMatrix.CROSSPOINT_GAIN) {
            return profile == ClassicMeterOnlyProfile.forVersion(handshakeDeviceVersion)
                    && CompactMatrix.validWrite(profile, command, payload);
        }
        if (command == CompactPeq.OPCODE) {
            return profile == ClassicMeterOnlyProfile.forVersion(handshakeDeviceVersion)
                    && CompactPeq.validWrite(profile, payload);
        }
        var scalar = CompactScalar.forOpcode(command);
        if (scalar != null) {
            return profile == ClassicMeterOnlyProfile.forScalarVersion(handshakeDeviceVersion)
                    && scalar.validPayload(payload);
        }
        return !profile.crossoverBlocks().isEmpty()
                && payload.length == 8 && (command == 0x31 || command == 0x32)
                && new CompactCrossoverRecord.Filter(CompactCrossoverRecord.readWord(payload, 5),
                        Byte.toUnsignedInt(payload[7])).valid();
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
        return readExactParameterBlockData(blockIndex, ClassicMeterOnlyProfile.BLOCK_DATA_SIZE);
    }

    public Map<Integer, byte[]> readMiniConfiguration(BooleanSupplier current) throws IOException {
        if (miniUsbVersion == null) {
            throw new UnsupportedDspOperationException("Mini configuration requires a verified Mini USB session");
        }
        var blocks = new HashMap<Integer, byte[]>();
        for (int index = 0; index < MiniUsbProfile.BLOCK_COUNT; index++) {
            blocks.put(index, readExactParameterBlockData(index, MiniUsbProfile.blockSize(index), current));
        }
        return Map.copyOf(blocks);
    }

    private byte[] readExactParameterBlockData(int blockIndex, int dataLength) throws IOException {
        return readExactParameterBlockData(blockIndex, dataLength, null);
    }

    private byte[] readExactParameterBlockData(int blockIndex, int dataLength, BooleanSupplier current)
            throws IOException {
        byte[] request = DspProtocol.readParameterBlock(blockIndex);
        return exactParameterBlockData(request, commandDispatcher.request(request, current), dataLength);
    }

    private static byte[] exactParameterBlockData(byte[] request, byte[] response, int dataLength) throws IOException {
        if (!DspCommandPolicy.fullParameterBlockReplyMatches(request, response, dataLength)) {
            throw new IOException("Expected an addressed %d-byte parameter block reply for 0x%02X"
                    .formatted(dataLength, Byte.toUnsignedInt(request[4])));
        }
        return DspProtocol.blockResponseData(response);
    }

    public record CompactTestToneSettings(int sourceRaw, int sineSelectorRaw) { }

    private record TestToneBlock(int index, int dataLength, int sourceOffset, int selectorOffset) { }

    private static final TestToneBlock DSP408_TEST_TONE = new TestToneBlock(
            Dsp408V0104pSettings.TEST_TONE.blockIndex(), Dsp408V0104pSettings.FINAL_BLOCK_SIZE,
            Dsp408V0104pSettings.TEST_TONE.sourceDataOffset(), Dsp408V0104pSettings.TEST_TONE.sineFrequencyDataOffset());

    public CompactTestToneSettings readCompactTestTone(String firmware, BooleanSupplier sessionCurrent) throws IOException {
        synchronized (compactWriteLock) {
            var block = compactTestToneBlock(firmware);
            return readTestToneBlock(block, settingsSession(firmware, connectionGeneration, sessionCurrent));
        }
    }

    public CompactTestToneSettings readDsp408V0104pTestTone(BooleanSupplier sessionCurrent) throws IOException {
        synchronized (compactWriteLock) {
            if (meterOnlyProfile != ClassicMeterOnlyProfile.DSP408_V0104P
                    || !"DSP408 V0104P".equals(handshakeDeviceVersion)) {
                throw new UnsupportedDspOperationException("DSP408 V0104P is required");
            }
            return readTestToneBlock(DSP408_TEST_TONE,
                    settingsSession("DSP408 V0104P", connectionGeneration, sessionCurrent));
        }
    }

    public CompactTestToneSettings readDsp408V0104TestTone(BooleanSupplier sessionCurrent) throws IOException {
        synchronized (compactWriteLock) {
            requireDsp408V0104TestTone();
            return readTestToneBlock(DSP408_TEST_TONE,
                    settingsSession("DSP408 V0104", connectionGeneration, sessionCurrent));
        }
    }

    private void requireDsp408V0104TestTone() {
        if (meterOnlyProfile != null || !"DSP408 V0104".equals(handshakeDeviceVersion)) {
            throw new UnsupportedDspOperationException("DSP408 V0104 is required");
        }
    }

    private TestToneBlock compactTestToneBlock(String firmware) {
        var profile = ClassicMeterOnlyProfile.forScalarVersion(firmware);
        if (usesUsb() || profile == null || profile != meterOnlyProfile || !firmware.equals(handshakeDeviceVersion)) {
            throw new UnsupportedDspOperationException("Compact test-tone control requires a supported LAN connection");
        }
        int sourceOffset = profile.peqTailSize() - 12;
        return new TestToneBlock(profile.peqTailBlock(), profile.peqTailSize(), sourceOffset, sourceOffset + 2);
    }

    private BooleanSupplier settingsSession(String firmware, long generation, BooleanSupplier sessionCurrent) {
        return () -> generation == connectionGeneration && firmware.equals(handshakeDeviceVersion)
                && sessionCurrent.getAsBoolean();
    }

    private CompactTestToneSettings readTestToneBlock(TestToneBlock block, BooleanSupplier current) throws IOException {
        if (!current.getAsBoolean()) throw new IOException("DSP connection changed before test-tone read");
        byte[] data = readExactParameterBlockData(block.index(), block.dataLength());
        if (!current.getAsBoolean()) throw new IOException("DSP connection changed during test-tone read");
        return new CompactTestToneSettings(CompactCrossoverRecord.readWord(data, block.sourceOffset()),
                CompactCrossoverRecord.readWord(data, block.selectorOffset()));
    }

    /** Writes the compact generator pair and confirms it in the short final configuration block. */
    public byte[] writeVerifiedCompactTestTone(String firmware, int source, Integer newSelector,
                                               BooleanSupplier sessionCurrent) throws IOException {
        synchronized (compactWriteLock) {
            var block = compactTestToneBlock(firmware);
            return writeVerifiedTestTone(firmware, block, source, newSelector, true, sessionCurrent);
        }
    }

    public byte[] writeVerifiedDsp408V0104TestTone(int source, Integer newSelector, BooleanSupplier sessionCurrent)
            throws IOException {
        synchronized (compactWriteLock) {
            requireDsp408V0104TestTone();
            if (usesUsb()) throw new UnsupportedDspOperationException("DSP408 V0104 test-tone writes require LAN");
            return writeVerifiedTestTone("DSP408 V0104", DSP408_TEST_TONE, source, newSelector, false, sessionCurrent);
        }
    }

    private byte[] writeVerifiedTestTone(String firmware, TestToneBlock block, int source, Integer newSelector,
                                         boolean compact, BooleanSupplier sessionCurrent) throws IOException {
        long generation = connectionGeneration;
        BooleanSupplier current = settingsSession(firmware, generation, sessionCurrent);
        int selector;
        if (newSelector == null) {
            DspProtocol.buildTestToneSource(source); // Validate the source before reading.
            selector = readTestToneBlock(block, current).sineSelectorRaw();
            if (!DspProtocol.isTestToneSineSelector(selector)) {
                if (source != 0) throw new IOException("Stored test-tone sine selector is outside the known range");
                selector = 0; // Analog input restores the signal path even if the inactive selector is corrupt.
            }
        } else {
            selector = newSelector;
        }
        byte[] payload = DspProtocol.buildTestToneSource(source, selector);
        try {
            if (compact) {
                commandDispatcher.requestVerifiedCompactWrite(payload, current);
            } else {
                commandDispatcher.requestAcknowledgedWrite(payload, current);
            }
            var after = readTestToneBlock(block, current);
            if (after.sourceRaw() != source || after.sineSelectorRaw() != selector) {
                throw new IOException("Test-tone readback differs from the expected source or sine selector");
            }
            return payload;
        } catch (IOException | RuntimeException error) {
            invalidateCompactWriteSession(generation);
            throw error;
        }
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
        byte[] data = readExactParameterBlockData(spec.blockIndex(), dataLength);
        int selector = CompactCrossoverRecord.readWord(data, offset);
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
		sessionCommands.readPresetName(presetIndex, handshakeDeviceVersion);
    }

    public void loadPreset(int presetIndex) throws IOException {
		sessionCommands.loadPreset(presetIndex, handshakeDeviceVersion);
    }

    public void loadPreset(String slotLabel) throws IOException {
		loadPreset(DspProtocol.parsePresetSlot(slotLabel, handshakeDeviceVersion));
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
		sessionCommands.storePreset(presetIndex, handshakeDeviceVersion);
    }

    public void storePreset(String slotLabel) throws IOException {
		storePreset(DspProtocol.parsePresetSlot(slotLabel, handshakeDeviceVersion));
    }

    /** Stores a V0104 user preset and returns the name from its occupied directory entry. */
    public String storeDsp408PresetAndReadName(int userSlot, String name) throws IOException {
		byte[] selection = DspProtocol.storePreset(userSlot, handshakeDeviceVersion);
		commandDispatcher.request(DspProtocol.buildPresetName(name));
		commandDispatcher.request(selection);
		commandDispatcher.completePresetStore();

		int directoryIndex = userSlot - 1;
		byte[] availability = commandDispatcher.request(DspProtocol.startupZeroBlockRequest());
		if (availability[4 + directoryIndex] != (byte) 0xFF) {
			return null;
		}
		byte[] reply = commandDispatcher.request(DspProtocol.readPresetName(directoryIndex, handshakeDeviceVersion));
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
        byte[] nameReply = commandDispatcher.requestFirPreset(namePayload, current);
        if (nameReply.length == 19) {
            // The detailed name ACK identifies the active slot before the 0x21 store selects its destination.
            byte[] status = commandDispatcher.requestFirPreset(DspProtocol.startupStatusRequest(), current);
            if (nameReply[4] != status[4]) {
                throw new IllegalStateException("FIR408 preset name acknowledgement identifies a different active slot");
            }
        }
        // The dispatcher allows ten seconds for the flash ACK and sends 0x21 once.
        commandDispatcher.requestFirPreset(selection, current);
        commandDispatcher.requestFirPreset(DspProtocol.keepAlive(), current);

        int directoryIndex = userSlot - 1;
        byte[] availability = commandDispatcher.requestFirPreset(DspProtocol.startupZeroBlockRequest(), current);
        if (availability[4 + directoryIndex] != (byte) 0xFF) {
            return null;
        }
        byte[] reply = commandDispatcher.requestFirPreset(DspProtocol.readPresetName(directoryIndex, handshakeDeviceVersion), current);
        String storedName = DspProtocol.presetNameResponseName(reply);
        if (!name.stripTrailing().equals(storedName)) {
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

    public int usbPresetSlotCount() {
        return isConnected() ? DspUsbPresets.slotsFor(usbPresetFirmware) : 0;
    }

    public boolean supportsUsbPresetWrites() {
        return usbPresetSlotCount() > 0 && session.supportsPresetWrites();
    }

    public record UsbPresetSlot(int index, String name, boolean available) { }

    public record UsbPresetDirectory(String firmware, int activeSlot, String activeName, List<UsbPresetSlot> slots) { }

    public record UsbPresetReadback(String name, Map<Integer, byte[]> blocks) { }

    public UsbPresetDirectory readUsbPresetDirectory(BooleanSupplier sessionCurrent) throws IOException {
        synchronized (compactWriteLock) {
            return usbPresets(sessionCurrent).directory();
        }
    }

    public UsbPresetReadback recallUsbPreset(int slot, String previousName, BooleanSupplier sessionCurrent, Runnable beforeMutation)
            throws IOException {
        synchronized (compactWriteLock) {
            requireUsbPresetWrites();
            return usbPresets(sessionCurrent).recall(slot, previousName, beforeMutation);
        }
    }

    public UsbPresetReadback storeUsbPreset(int slot, String name, String previousName, BooleanSupplier sessionCurrent,
            Runnable beforeMutation) throws IOException {
        synchronized (compactWriteLock) {
            requireUsbPresetWrites();
            return usbPresets(sessionCurrent).store(slot, name, previousName, beforeMutation);
        }
    }

    public static byte[] buildUsbPresetName(String name, String firmware) {
        return DspUsbPresets.nameRequest(name, firmware);
    }

    public static String usbPresetNameFromBlock(byte[] block, String firmware) {
        return block == null || block.length < 16 ? null : DspUsbPresets.decodeName(block, 2, true, firmware);
    }

    private DspUsbPresets usbPresets(BooleanSupplier sessionCurrent) {
        String firmware = usbPresetFirmware;
        if (usbPresetSlotCount() == 0 || firmware == null) {
            throw new UnsupportedDspOperationException("Preset directory is unavailable for this USB firmware");
        }
        long generation = connectionGeneration;
        return new DspUsbPresets(commandDispatcher, firmware, () -> generation == connectionGeneration
                && firmware.equals(usbPresetFirmware) && sessionCurrent.getAsBoolean());
    }

    private void requireUsbPresetWrites() {
        if (!supportsUsbPresetWrites()) {
            throw new UnsupportedDspOperationException("Preset writes are unavailable for this USB firmware or endpoint");
        }
    }

    public boolean supportsUsbProcessingWrites() {
        return usesUsb() && isConnected()
                && ("FIR408 V0113P".equals(handshakeDeviceVersion) || "DSP408 V0104".equals(handshakeDeviceVersion))
                && session.supportsProcessingWrites();
    }

    public boolean supportsVerifiedUsbGain() {
        return "FIR408 V0113P".equals(handshakeDeviceVersion) && DspUsbTransport.supportsOut8GainOnHost()
                && supportsUsbProcessingWrites();
    }

    /** Return the addressed gain block only after the ACK, both link banks and neighboring bytes match. */
    public byte[] writeVerifiedUsbGain(DspFieldLocation gain, double db,
            boolean interactive, BooleanSupplier sessionCurrent, IntConsumer beforeSend,
            Runnable afterAck) throws IOException {
        synchronized (compactWriteLock) {
            if (!Double.isFinite(db) || db < -60 || db > 12) throw new IllegalArgumentException("Gain outside valid range");
            var layout = DspChannelLinkLayout.FIR;
            var channel = gain.channel();
            int address = gain.blockIndex() * 50 + gain.dataOffset();
            if (!supportsVerifiedUsbGain() || address != layout.address.applyAsInt(channel) - 6) {
                throw new UnsupportedDspOperationException("Checked gain requires the FIR408 V0113P USB gain mapping");
            }
            var current = settingsSession("FIR408 V0113P", connectionGeneration, sessionCurrent);
            var channels = layout.channels();
            var selectors = linkSelectors(channels, layout);
            selectors.add(gain.blockIndex());
            var expected = readDsp408SettingsBlocks(selectors, current, layout);
            var links = describeDsp408Links(channels, expected, layout);
            var target = links.get(channel.index());
            if (links.stream().anyMatch(link -> link.owner() == null)
                    || target.owner() != channel || !target.members().equals(List.of(channel))) {
                throw new UnsupportedDspOperationException("Gain edits require valid link banks and an independent channel");
            }
            byte[] block = expected.get(gain.blockIndex());
            int currentWord = CompactCrossoverRecord.readWord(block, gain.dataOffset());
            if (currentWord > 400) throw new UnsupportedDspOperationException("Stored FIR gain exceeds its valid range");
            byte[] payload = DspProtocol.buildGain(channel.index(), db);
            block[gain.dataOffset()] = payload[5];
            block[gain.dataOffset() + 1] = payload[6];
            beforeSend.accept(currentWord);
            commandDispatcher.requestUsbProcessing(payload, current, interactive);
            afterAck.run();
            var actual = readDsp408SettingsBlocks(selectors, current, layout);
            for (int selector : selectors) {
                if (!Arrays.equals(expected.get(selector), actual.get(selector))) {
                    throw new IOException("FIR gain or neighboring settings changed in addressed block " + selector);
                }
            }
            return actual.get(gain.blockIndex());
        }
    }

    public Map<Integer, byte[]> readUsbProcessingBlocks(Set<Integer> selectors, BooleanSupplier current) throws IOException {
        if (!supportsUsbProcessingWrites()) throw new UnsupportedDspOperationException("USB processing unavailable");
        var firmware = handshakeDeviceVersion;
        return readDsp408SettingsBlocks(selectors, settingsSession(firmware, connectionGeneration, current),
                DspChannelLinkLayout.forVersion(firmware));
    }

    public void writeUsbProcessingForReadback(byte[] payload, BooleanSupplier current) throws IOException {
        if (!supportsUsbProcessingWrites()) throw new UnsupportedDspOperationException("USB processing unavailable");
        commandDispatcher.requestUsbProcessing(payload, settingsSession(handshakeDeviceVersion, connectionGeneration, current), false);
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

    public record CrossoverWrite(byte[] payload, CompactCrossoverRecord before, CompactCrossoverRecord after) { }

    public CompactCrossoverRecord readDsp408Crossover(String firmware, DspChannel channel,
                                                      BooleanSupplier sessionCurrent) throws IOException {
        synchronized (compactWriteLock) {
            var compact = ClassicMeterOnlyProfile.forScalarVersion(firmware);
            if (compact != null && compact == meterOnlyProfile && firmware.equals(handshakeDeviceVersion)
                    && compact.channels().contains(channel)) {
                int address = compact.crossoverAddress(channel);
                int block = address / ClassicMeterOnlyProfile.BLOCK_DATA_SIZE;
                var current = settingsSession(firmware, connectionGeneration, sessionCurrent);
                var data = readCompactBlocks(compact, Set.of(block), current).get(block);
                return CompactCrossoverRecord.read(data, address % ClassicMeterOnlyProfile.BLOCK_DATA_SIZE);
            }
            if (!("DSP408 V0104".equals(firmware) || "DSP408 V0104P".equals(firmware))
                    || !firmware.equals(handshakeDeviceVersion)) {
                throw new UnsupportedDspOperationException("Crossover readback requires DSP408 V0104 or V0104P");
            }
            return readDsp408CrossoverPair(channel, settingsSession(firmware, connectionGeneration, sessionCurrent));
        }
    }

    /** Sends one classic LAN edit to an independent channel and verifies both filters and its whole link bank. */
    public CrossoverWrite writeVerifiedDsp408V0104Crossover(DspChannel channel, boolean highPass,
                                                            UnaryOperator<CompactCrossoverRecord.Filter> edit,
                                                            BooleanSupplier sessionCurrent) throws IOException {
        synchronized (compactWriteLock) {
            String firmware = "DSP408 V0104";
            if (usesUsb() || meterOnlyProfile != null || !firmware.equals(handshakeDeviceVersion)) {
                throw new UnsupportedDspOperationException("Checked DSP408 V0104 crossover writes require LAN");
            }
            long generation = connectionGeneration;
            BooleanSupplier current = settingsSession(firmware, generation, sessionCurrent);
            var bank = channelBank(List.of(DspChannel.values()), channel);
            var context = readDsp408CrossoverContext(channel, bank, current);
            if (!context.bank().hasIndependentTarget()) {
                throw new UnsupportedDspOperationException(
                        "DSP408 V0104 crossover edits require an independent target and valid bank links");
            }
            CompactCrossoverRecord before = context.filters();
            if (!before.highPass().valid() || !before.lowPass().valid()) {
                throw new UnsupportedDspOperationException("Stored crossover selectors are outside the editor range");
            }
            var target = edit.apply(before.filter(highPass));
            if (!target.valid()) throw new IllegalArgumentException("Crossover selector outside the editor range");
            boolean bypass = target.mode() == 0;
            CrossoverSlope slope = bypass ? null : CrossoverSlope.fromRaw(target.mode());
            byte[] payload = DspProtocol.buildCrossoverRaw(channel, highPass, target.frequency(), slope, bypass);
            try {
                commandDispatcher.requestAcknowledgedWrite(payload, current);
                var readback = readDsp408CrossoverContext(channel, bank, current);
                if (!readback.bank().words().equals(context.bank().words())) {
                    throw new IOException("DSP link bank changed during crossover readback");
                }
                CompactCrossoverRecord after = readback.filters();
                if (!after.equals(before.withFilter(highPass, target))) {
                    throw new IOException("DSP crossover readback did not confirm the selected and opposite filters");
                }
                return new CrossoverWrite(payload, before, after);
            } catch (IOException | RuntimeException error) {
                invalidateCompactWriteSession(generation);
                throw error;
            }
        }
    }

    public record StoredChannelLink(DspChannel channel, int storedMask, DspChannel owner, List<DspChannel> members) { }

    public record LinkEditPlan(String operation, List<String> channels, String firmware, String endpoint,
                               List<Integer> beforeMasks, String configHash, String presetSignature,
                               int activeSlot, List<String> memberIds) { }

    public record LinkEditReadback(List<StoredChannelLink> links, Map<Integer, byte[]> blocks) { }

    private record LinkEditSnapshot(int slot, byte[] configuration, Map<Integer, byte[]> blocks) { }

    public LinkEditPlan planChannelLinkEdit(String operation, List<String> ids, BooleanSupplier sessionCurrent)
            throws IOException {
        synchronized (compactWriteLock) {
            String firmware = requireLinkEditFirmware();
            var layout = DspChannelLinkLayout.forVersion(firmware);
            var current = settingsSession(firmware, connectionGeneration, sessionCurrent);
            var snapshot = readLinkEditSnapshot(layout, current);
            var channels = ids.stream().map(DspChannel::parse).toList();
            boolean fir = layout == DspChannelLinkLayout.FIR;
            var masks = DspChannelLinkEdit.masks(snapshot.configuration(), layout);
            var edit = DspChannelLinkEdit.plan(operation, channels, masks, layout);
            if (fir) edit.verifyFirBudget(snapshot.configuration());
            return new LinkEditPlan(operation, channelIds(edit.create() ? edit.members() : channels), firmware,
                    linkEditEndpoint(), masks,
                    DspChannelLinkEdit.hash(snapshot.configuration()), edit.recoverySignature(snapshot.configuration()),
                    snapshot.slot(), channelIds(edit.members()));
        }
    }

    public List<StoredChannelLink> applyChannelLinkEdit(LinkEditPlan plan, BooleanSupplier sessionCurrent)
            throws IOException {
        return applyChannelLinkEditWithReadback(plan, sessionCurrent).links();
    }

    public LinkEditReadback applyChannelLinkEditWithReadback(LinkEditPlan plan, BooleanSupplier sessionCurrent)
            throws IOException {
        synchronized (compactWriteLock) {
            String firmware = requireLinkEditFirmware();
            if (!firmware.equals(plan.firmware()) || !linkEditEndpoint().equals(plan.endpoint())) {
                throw new IllegalStateException("The saved link plan belongs to a different DSP endpoint");
            }
            var layout = DspChannelLinkLayout.forVersion(firmware);
            boolean fir = layout == DspChannelLinkLayout.FIR;
            long generation = connectionGeneration;
            var current = settingsSession(firmware, generation, sessionCurrent);
            var edit = DspChannelLinkEdit.plan(plan.operation(),
                    plan.channels().stream().map(DspChannel::parse).toList(), plan.beforeMasks(), layout);
            if (!channelIds(edit.members()).equals(plan.memberIds())) {
                throw new IllegalArgumentException("The saved group members do not match the link plan");
            }
            var snapshot = readLinkEditSnapshot(layout, current);
            int step = edit.progress(DspChannelLinkEdit.masks(snapshot.configuration(), layout));
            String expectedSignature = verifyLinkEditSnapshot(plan, edit, snapshot, step);
            if (fir) edit.verifyFirBudget(snapshot.configuration());

            try {
                for (var row : edit.rows().subList(step, edit.rows().size())) {
                    if (readLinkEditSlot(layout, current) != plan.activeSlot()) {
                        throw new IOException("The active preset changed during the link edit");
                    }
                    byte[] command = {0, 1, 3, 0x3B, (byte) layout.selector(row.channel()), (byte) row.mask()};
                    commandDispatcher.requestLinkEdit(command, current);
                    var channels = layout.channels();
                    var blocks = readDsp408SettingsBlocks(linkSelectors(channels, layout), current, layout, true);
                    var words = ChannelLinkBank.readWords(channels, layout.address, blocks);
                    if (!edit.masksAfter(++step).equals(words)) {
                        throw new IOException("The DSP did not confirm the expected link edit step");
                    }
                }
                if (readLinkEditSlot(layout, current) != plan.activeSlot()) {
                    throw new IOException("The active preset changed during the link edit");
                }
                commandDispatcher.requestLinkEdit(DspProtocol.keepAlive(), current);
                snapshot = readLinkEditSnapshot(layout, current);
                if (!edit.masksAfter(step).equals(DspChannelLinkEdit.masks(snapshot.configuration(), layout))) {
                    throw new IOException("The completed link banks do not match the plan");
                }
                if (snapshot.slot() != plan.activeSlot()
                        || !edit.recoverySignature(snapshot.configuration()).equals(expectedSignature)) {
                    throw new IOException("Unrelated settings or the active preset changed during the link edit");
                }
                return new LinkEditReadback(describeDsp408Links(layout.channels(), snapshot.blocks(), layout), snapshot.blocks());
            } catch (IOException | RuntimeException failure) {
                invalidateCompactWriteSession(generation);
                throw new IOException("Link edit needs readback. Reconnect and apply the saved plan to continue.", failure);
            }
        }
    }

    private String requireLinkEditFirmware() {
        String firmware = handshakeDeviceVersion;
        if (!canEditChannelLinks(firmware)) {
            throw new UnsupportedDspOperationException("Link edits require a supported LAN profile or a verified Mini USB endpoint");
        }
        return firmware;
    }

    private static String verifyLinkEditSnapshot(LinkEditPlan plan, DspChannelLinkEdit edit,
                                                 LinkEditSnapshot snapshot, int step) {
        byte[] configuration = snapshot.configuration();
        String signature = edit.recoverySignature(configuration);
        if (snapshot.slot() != plan.activeSlot()
                || (!signature.equals(plan.presetSignature())
                    && !edit.matchesLegacySignature(configuration, plan.presetSignature()))
                || (step == 0 && !DspChannelLinkEdit.hash(configuration).equals(plan.configHash()))) {
            throw new IllegalStateException("The active settings or preset changed since the link plan was prepared");
        }
        return signature;
    }

    private LinkEditSnapshot readLinkEditSnapshot(DspChannelLinkLayout layout, BooleanSupplier current) throws IOException {
        int slot = readLinkEditSlot(layout, current);
        var selectors = new TreeSet<>(IntStream.rangeClosed(0, layout.finalBlock).boxed().toList());
        var blocks = readDsp408SettingsBlocks(selectors, current, layout, true);
        if (readLinkEditSlot(layout, current) != slot) {
            throw new IllegalStateException("The active preset changed during the link settings read");
        }
        return new LinkEditSnapshot(slot, configuration(layout, blocks), blocks);
    }

    private static byte[] configuration(DspChannelLinkLayout layout, Map<Integer, byte[]> blocks) {
        int blockSize = ClassicMeterOnlyProfile.BLOCK_DATA_SIZE;
        byte[] configuration = new byte[layout.finalBlock * blockSize + layout.finalBlockSize];
        for (int i = 0; i <= layout.finalBlock; i++) {
            byte[] data = blocks.get(i);
            if (data == null || data.length != (i == layout.finalBlock ? layout.finalBlockSize : blockSize)) {
                throw new IllegalArgumentException("Incomplete addressed configuration");
            }
            System.arraycopy(data, 0, configuration, i * blockSize, data.length);
        }
        return configuration;
    }

    public static void verifyFirModeBudget(Map<Integer, byte[]> projectedBlocks, List<StoredChannelLink> links) {
        var layout = DspChannelLinkLayout.FIR;
        byte[] projected = configuration(layout, projectedBlocks);
        var budgetMasks = DspChannelLinkEdit.masks(projected, layout);
        if (!budgetMasks.equals(links.stream().map(StoredChannelLink::storedMask).toList())) {
            throw new IllegalStateException("Link banks changed during FIR tap budget readback");
        }
        DspChannelLinkEdit.verifyFirBudget(projected, budgetMasks);
    }

    private int readLinkEditSlot(DspChannelLinkLayout layout, BooleanSupplier current) throws IOException {
        var reply = commandDispatcher.requestLinkEdit(DspProtocol.startupStatusRequest(), current);
        int slot = Byte.toUnsignedInt(reply[4]);
        if (slot > layout.maximumPresetSlot()) {
            throw new IOException("Invalid active preset selector for link editing");
        }
        return slot;
    }

    private static List<String> channelIds(List<DspChannel> channels) {
        return channels.stream().map(channel -> channel.displayName().toLowerCase(Locale.ROOT)).toList();
    }

    public static boolean supportsChannelLinkWrite(String firmware) {
        var layout = DspChannelLinkLayout.forVersion(firmware);
        return layout != null && layout != DspChannelLinkLayout.MINI
                && (layout != DspChannelLinkLayout.FIR || "FIR408 V0115P".equals(firmware));
    }

    public static boolean supportsChannelLinkReadback(String firmware, boolean fir) {
        var layout = DspChannelLinkLayout.forVersion(firmware);
        return layout != null && layout != DspChannelLinkLayout.MINI && fir == (layout == DspChannelLinkLayout.FIR);
    }

    public List<StoredChannelLink> readDsp408ChannelLinks(BooleanSupplier sessionCurrent) throws IOException {
        synchronized (compactWriteLock) {
            String firmware = handshakeDeviceVersion;
            var layout = DspChannelLinkLayout.forVersion(firmware);
            if (layout == null || layout == DspChannelLinkLayout.MINI && !firmware.equals(miniUsbVersion)) {
                throw new UnsupportedDspOperationException("Channel link readback unavailable on this firmware");
            }
            var channels = layout.channels();
            var blocks = readDsp408LinkBlocks(channels, layout,
                    settingsSession(firmware, connectionGeneration, sessionCurrent));
            return describeDsp408Links(channels, blocks, layout);
        }
    }

    private static List<StoredChannelLink> describeDsp408Links(List<DspChannel> channels, Map<Integer, byte[]> blocks,
                                                               DspChannelLinkLayout layout) {
        int firstOutput = channels.indexOf(DspChannel.OUT_1);
        var rows = new ArrayList<StoredChannelLink>(channels.size());
        rows.addAll(describeDsp408LinkBank(channels.subList(0, firstOutput), blocks, layout.address));
        rows.addAll(describeDsp408LinkBank(channels.subList(firstOutput, channels.size()), blocks, layout.address));
        return List.copyOf(rows);
    }

    public List<StoredChannelLink> readFir408CrossoverLinks(BooleanSupplier sessionCurrent) throws IOException {
        synchronized (compactWriteLock) {
            String firmware = "FIR408 V0113P";
            if (usesUsb() || !firmware.equals(handshakeDeviceVersion)) {
                throw new UnsupportedDspOperationException("Checked FIR408 V0113P crossover writes require LAN");
            }
            var allChannels = List.of(DspChannel.values());
            var channels = allChannels.subList(DspChannel.OUT_1.index(), allChannels.size());
            var blocks = readDsp408LinkBlocks(channels, DspChannelLinkLayout.FIR,
                    settingsSession(firmware, connectionGeneration, sessionCurrent));
            return List.copyOf(describeDsp408LinkBank(channels, blocks, DspChannelLinkLayout.FIR.address));
        }
    }

    private Map<Integer, byte[]> readDsp408LinkBlocks(List<DspChannel> channels, DspChannelLinkLayout layout,
                                                     BooleanSupplier current) throws IOException {
        return readDsp408SettingsBlocks(linkSelectors(channels, layout), current, layout);
    }

    private static Set<Integer> linkSelectors(List<DspChannel> channels, DspChannelLinkLayout layout) {
        var selectors = new TreeSet<Integer>();
        addDsp408LinkSelectors(channels, selectors, layout.address);
        return selectors;
    }

    private static List<StoredChannelLink> describeDsp408LinkBank(List<DspChannel> channels,
                                                                Map<Integer, byte[]> blocks,
                                                                ToIntFunction<DspChannel> address) {
        var words = ChannelLinkBank.readWords(channels, address, blocks);
        boolean valid = ChannelLinkBank.isValid(words);
        var rows = new ArrayList<StoredChannelLink>(channels.size());
        for (int index = 0; index < channels.size(); index++) {
            DspChannel channel = channels.get(index);
            if (!valid) {
                rows.add(new StoredChannelLink(channel, words.get(index), null, List.of()));
                continue;
            }
            int selectedBit = 1 << index;
            int mask = words.stream().filter(word -> (word & selectedBit) != 0).findFirst().orElseThrow();
            DspChannel owner = channels.get(words.indexOf(mask));
            var members = channels.stream()
                    .filter(member -> (mask & (1 << (member.index() - channels.getFirst().index()))) != 0)
                    .toList();
            rows.add(new StoredChannelLink(channel, words.get(index), owner, members));
        }
        return rows;
    }

    private static void addDsp408LinkSelectors(List<DspChannel> channels, Set<Integer> selectors,
                                              ToIntFunction<DspChannel> address) {
        for (var channel : channels) {
            selectors.add(address.applyAsInt(channel) / ClassicMeterOnlyProfile.BLOCK_DATA_SIZE);
        }
    }

    Map<Integer, byte[]> readDsp408SettingsBlocks(Set<Integer> selectors, BooleanSupplier current,
                                                 DspChannelLinkLayout layout) throws IOException {
        return readDsp408SettingsBlocks(selectors, current, layout, false);
    }

    private Map<Integer, byte[]> readDsp408SettingsBlocks(Set<Integer> selectors, BooleanSupplier current,
                                                        DspChannelLinkLayout layout, boolean linkEdit) throws IOException {
        Map<Integer, byte[]> blocks = new HashMap<>();
        for (int block : selectors) {
            int size = block == layout.finalBlock ? layout.finalBlockSize : ClassicMeterOnlyProfile.BLOCK_DATA_SIZE;
            if (linkEdit) {
                byte[] request = DspProtocol.readParameterBlock(block);
                blocks.put(block, exactParameterBlockData(request, commandDispatcher.requestLinkEdit(request, current), size));
            } else {
                blocks.put(block, readExactParameterBlockData(block, size, current));
            }
        }
        if (!current.getAsBoolean()) throw new IOException("DSP connection changed during settings readback");
        return blocks;
    }

    private record Dsp408CrossoverContext(CompactCrossoverRecord filters, ChannelLinkBank bank) { }

    private Dsp408CrossoverContext readDsp408CrossoverContext(DspChannel channel, List<DspChannel> bank,
                                                             BooleanSupplier current) throws IOException {
        var selectors = new TreeSet<Integer>();
        for (int block : Dsp408V0104pSettings.crossoverBlocks(channel)) selectors.add(block);
        addDsp408LinkSelectors(bank, selectors, DspChannelLinkLayout.CLASSIC.address);
        var blocks = readDsp408SettingsBlocks(selectors, current, DspChannelLinkLayout.CLASSIC);
        return new Dsp408CrossoverContext(Dsp408V0104pSettings.crossover(blocks, channel),
                ChannelLinkBank.read(bank, channel, Dsp408V0104pSettings::linkAddress, blocks));
    }

    private CompactCrossoverRecord readDsp408CrossoverPair(DspChannel channel, BooleanSupplier current)
            throws IOException {
        if (!current.getAsBoolean()) throw new IOException("DSP connection changed before crossover readback");
        Map<Integer, byte[]> blocks = new HashMap<>();
        for (int block : Dsp408V0104pSettings.crossoverBlocks(channel)) {
            blocks.put(block, readFullParameterBlockData(block));
            if (!current.getAsBoolean()) throw new IOException("DSP connection changed during crossover readback");
        }
        return Dsp408V0104pSettings.crossover(blocks, channel);
    }

    /** Sends one checked LAN edit after reading the active crossover and the entire selected link bank. */
    public byte[] writeVerifiedCompactCrossover(String firmware, DspChannel channel, boolean highPass,
                                               CompactCrossoverRecord expected,
                                               CompactCrossoverRecord.Filter target,
                                               BooleanSupplier sessionCurrent) throws IOException {
        synchronized (compactWriteLock) {
            var profile = meterOnlyProfile;
            if (usesUsb() || profile == null || profile.crossoverBlocks().isEmpty()
                    || profile != ClassicMeterOnlyProfile.forVersion(firmware) || !profile.channels().contains(channel)) {
                throw new UnsupportedDspOperationException("Compact crossover writes require a supported LAN channel");
            }
            if (!target.valid()) throw new IllegalArgumentException("Crossover selector outside the editor range");

            long generation = connectionGeneration;
            BooleanSupplier current = () -> generation == connectionGeneration && firmware.equals(handshakeDeviceVersion)
                    && sessionCurrent.getAsBoolean();
            int address = profile.crossoverAddress(channel);
            var before = readCompactWriteContext(profile, channel, address, current);
            if (!before.hasIndependentTarget()) {
                throw new UnsupportedDspOperationException(
                        "Compact crossover edits require an independent target and valid bank links");
            }
            if (!before.filters(address).equals(expected)) {
                throw new IllegalStateException("Crossover settings changed on the DSP. Reconnect to refresh them.");
            }

            CrossoverSlope slope = target.mode() == 0 ? null : CrossoverSlope.fromRaw(target.mode());
            byte[] payload = DspProtocol.buildCrossoverRaw(channel, highPass, target.frequency(), slope, target.mode() == 0);
            payload[4] = (byte) profile.channelSelector(channel);
            try {
                commandDispatcher.requestVerifiedCompactWrite(payload, current);
                var after = readCompactWriteContext(profile, channel, address, current);
                if (!after.links().equals(before.links())) {
                    throw new IOException("DSP link bank changed during crossover readback");
                }
                if (!after.filters(address).equals(before.filters(address).withFilter(highPass, target))) {
                    throw new IOException("DSP crossover readback did not confirm the selected and opposite filters");
                }
            } catch (IOException | RuntimeException error) {
                invalidateCompactWriteSession(generation);
                throw error;
            }
            return payload;
        }
    }

    public CompactDynamics.Snapshot readCompactDynamics(String firmware, DspChannel channel,
                                                          BooleanSupplier sessionCurrent) throws IOException {
        synchronized (compactWriteLock) {
            var profile = requireCompactDynamicsProfile(firmware, channel);
            long generation = connectionGeneration;
            BooleanSupplier current = () -> generation == connectionGeneration && firmware.equals(handshakeDeviceVersion)
                    && sessionCurrent.getAsBoolean();
            int address = CompactDynamics.address(profile, channel);
            return readCompactDynamicsContext(profile, channel, address, current).dynamics(address, CompactPeq.isInput(channel));
        }
    }

    public CompactDynamicsWrite writeVerifiedCompactDynamics(String firmware, DspChannel channel,
            CompactDynamics.Edit edit, CompactDynamics.Snapshot lastObserved, BooleanSupplier sessionCurrent)
            throws IOException {
        synchronized (compactWriteLock) {
            var profile = requireCompactDynamicsProfile(firmware, channel);
            boolean input = CompactPeq.isInput(channel);
            if (input != edit.control().input()) {
                throw new UnsupportedDspOperationException("Compact dynamics require a matching input or output");
            }
            long generation = connectionGeneration;
            BooleanSupplier current = () -> generation == connectionGeneration && firmware.equals(handshakeDeviceVersion)
                    && sessionCurrent.getAsBoolean();
            int address = CompactDynamics.address(profile, channel);
            var before = readCompactDynamicsContext(profile, channel, address, current);
            var baseline = before.dynamics(address, input);
            if (!baseline.independent()) {
                throw new UnsupportedDspOperationException("Compact dynamics require an independent target and valid bank links");
            }
            if (!baseline.valid()) {
                throw new IllegalStateException("The DSP dynamics settings contain out-of-range values");
            }
            if (lastObserved != null && !lastObserved.words().equals(baseline.words())) {
                throw new IllegalStateException("Dynamics settings changed on the DSP. Read them again before editing.");
            }

            var expected = edit.apply(baseline);
            byte[] payload = edit.payload(profile.channelSelector(channel), expected);
            try {
                commandDispatcher.requestVerifiedCompactWrite(payload, current);
                var after = readCompactDynamicsContext(profile, channel, address, current);
                var actual = after.dynamics(address, input);
                if (!actual.equals(expected) || !after.links().equals(before.links())) {
                    throw new IOException("Compact dynamics readback differs from the expected settings or bank links");
                }
                return new CompactDynamicsWrite(actual, payload);
            } catch (IOException | RuntimeException error) {
                invalidateCompactWriteSession(generation);
                throw error;
            }
        }
    }

    private CompactWriteContext readCompactDynamicsContext(ClassicMeterOnlyProfile profile, DspChannel channel,
                                                           int address, BooleanSupplier current) throws IOException {
        int blockSize = ClassicMeterOnlyProfile.BLOCK_DATA_SIZE;
        if (address / blockSize != 0) {
            return readCompactWriteContext(profile, channel, address, current);
        }
        // InA's gate is in block zero, outside the ordinary restricted read policy.
        byte[] request = DspProtocol.readParameterBlock(0);
        byte[] response = commandDispatcher.requestVerifiedCompactGateBlock(current);
        byte[] gateBlock = exactParameterBlockData(request, response, blockSize);
        var context = readCompactWriteContext(profile, channel, Set.of(), current);
        context.blocks().put(0, gateBlock);
        return context;
    }

    private ClassicMeterOnlyProfile requireCompactDynamicsProfile(String firmware, DspChannel channel) {
        var profile = meterOnlyProfile;
        if (usesUsb() || profile == null || !profile.supportsCompactDynamics()
                || profile != ClassicMeterOnlyProfile.forVersion(firmware)) {
            throw new UnsupportedDspOperationException("Compact dynamics require a supported LAN connection");
        }
        if (channel == null || !profile.channels().contains(channel)) {
            throw new IllegalArgumentException("Channel is unavailable on this compact DSP");
        }
        return profile;
    }

    public record CompactDynamicsWrite(CompactDynamics.Snapshot snapshot, byte[] payload) { }

    public Map<DspChannel, CompactMatrix> readCompactMatrices(String firmware, Collection<DspChannel> outputs,
                                                               BooleanSupplier sessionCurrent) throws IOException {
        synchronized (compactWriteLock) {
            var profile = requireCompactMatrixProfile(firmware, outputs);
            long generation = connectionGeneration;
            BooleanSupplier current = () -> generation == connectionGeneration && firmware.equals(handshakeDeviceVersion)
                    && sessionCurrent.getAsBoolean();
            int blockSize = ClassicMeterOnlyProfile.BLOCK_DATA_SIZE;
            var blocks = new TreeSet<Integer>();
            for (var output : outputs) blocks.add(CompactMatrix.address(output) / blockSize);

            var replies = readCompactBlocks(profile, blocks, current);
            Map<DspChannel, CompactMatrix> rows = new HashMap<>();
            for (var output : outputs) {
                int address = CompactMatrix.address(output);
                rows.put(output, CompactMatrix.read(replies.get(address / blockSize), address % blockSize));
            }
            return rows;
        }
    }

    public CompactMatrixWrite writeVerifiedCompactMatrix(String firmware, DspChannel output, CompactMatrix.Edit edit,
                                                           BooleanSupplier sessionCurrent) throws IOException {
        synchronized (compactWriteLock) {
            var profile = requireCompactMatrixProfile(firmware, List.of(output));
            long generation = connectionGeneration;
            BooleanSupplier current = () -> generation == connectionGeneration && firmware.equals(handshakeDeviceVersion)
                    && sessionCurrent.getAsBoolean();
            int address = CompactMatrix.address(output);
            var before = readCompactWriteContext(profile, output, address, current);
            var beforeRow = before.matrix(address);
            if (!beforeRow.valid()) {
                throw new IllegalStateException("The DSP matrix row contains unsupported route bits or gain values");
            }

            var expected = edit.apply(beforeRow);
            byte[] payload = edit.payload(profile.channelSelector(output));
            try {
                commandDispatcher.requestVerifiedCompactWrite(payload, current);
                var after = readCompactWriteContext(profile, output, address, current);
                var actual = after.matrix(address);
                if (!after.links().equals(before.links()) || !actual.equals(expected)) {
                    throw new IOException("Compact matrix readback differs from the expected row or output links");
                }
                return new CompactMatrixWrite(actual, payload);
            } catch (IOException | RuntimeException error) {
                invalidateCompactWriteSession(generation);
                throw error;
            }
        }
    }

    private ClassicMeterOnlyProfile requireCompactMatrixProfile(String firmware, Collection<DspChannel> outputs) {
        var profile = meterOnlyProfile;
        if (usesUsb() || profile == null || !profile.supportsCompactMatrix()
                || profile != ClassicMeterOnlyProfile.forVersion(firmware)) {
            throw new UnsupportedDspOperationException("Compact matrix operations require a supported LAN connection");
        }
        for (var channel : outputs) {
            if (channel == null || CompactPeq.isInput(channel) || !profile.channels().contains(channel)) {
                throw new IllegalArgumentException("Output is unavailable on this compact DSP");
            }
        }
        return profile;
    }

    public record CompactMatrixWrite(CompactMatrix row, byte[] payload) { }

    public CompactPeq.Snapshot readCompactPeq(String firmware, DspChannel channel, BooleanSupplier sessionCurrent)
            throws IOException {
        synchronized (compactWriteLock) {
            var profile = requireCompactPeqProfile(firmware, channel);
            long generation = connectionGeneration;
            BooleanSupplier current = () -> generation == connectionGeneration && firmware.equals(handshakeDeviceVersion)
                    && sessionCurrent.getAsBoolean();
            var context = readCompactWriteContext(profile, channel, CompactPeq.blocks(profile, channel), current);
            return context.peq(profile, channel);
        }
    }

    public Map<DspChannel, CompactPeq.Snapshot> readCompactPeqs(String firmware, BooleanSupplier sessionCurrent)
            throws IOException {
        synchronized (compactWriteLock) {
            var profile = requireCompactPeqProfile(firmware, DspChannel.IN_A);
            long generation = connectionGeneration;
            BooleanSupplier current = () -> generation == connectionGeneration && firmware.equals(handshakeDeviceVersion)
                    && sessionCurrent.getAsBoolean();
            var blocks = new TreeSet<Integer>();
            var channels = profile.channels();
            for (var channel : channels) {
                blocks.addAll(CompactPeq.blocks(profile, channel));
                blocks.add(profile.linkAddress(channel) / ClassicMeterOnlyProfile.BLOCK_DATA_SIZE);
            }
            var replies = readCompactBlocks(profile, blocks, current);
            Map<DspChannel, CompactPeq.Snapshot> snapshots = new HashMap<>();
            for (var channel : channels) {
                var context = compactWriteContext(profile, channelBank(channels, channel), channel, replies);
                snapshots.put(channel, context.peq(profile, channel));
            }
            return snapshots;
        }
    }

    public CompactPeq.Snapshot writeVerifiedCompactPeq(String firmware, DspChannel channel, int bandIndex,
            UnaryOperator<CompactPeq.Band> edit, BooleanSupplier sessionCurrent) throws IOException {
        synchronized (compactWriteLock) {
            var profile = requireCompactPeqProfile(firmware, channel);
            if (bandIndex < 1 || bandIndex > CompactPeq.bandCount(channel)) {
                throw new IllegalArgumentException("PEQ band is outside the physical channel's range");
            }

            long generation = connectionGeneration;
            BooleanSupplier current = () -> generation == connectionGeneration && firmware.equals(handshakeDeviceVersion)
                    && sessionCurrent.getAsBoolean();
            var blocks = CompactPeq.blocks(profile, channel);
            var before = readCompactWriteContext(profile, channel, blocks, current);
            var beforePeq = before.peq(profile, channel);
            if (!beforePeq.independent()) {
                throw new UnsupportedDspOperationException(
                        "Compact PEQ edits require an independent target and valid bank links");
            }

            int index = bandIndex - 1;
            var target = edit.apply(beforePeq.bands().get(index));
            if (!target.valid()) throw new IllegalArgumentException("PEQ record outside the compact editor range");
            var expected = beforePeq.withBand(index, target);
            try {
                commandDispatcher.requestVerifiedCompactWrite(target.payload(profile.channelSelector(channel), index), current);
                var after = readCompactWriteContext(profile, channel, blocks, current);
                var actual = after.peq(profile, channel);
                if (!after.links().equals(before.links()) || !actual.equals(expected)) {
                    throw new IOException("Compact PEQ readback differs from the expected records, masks or bank links");
                }
                return actual;
            } catch (IOException | RuntimeException error) {
                invalidateCompactWriteSession(generation);
                throw error;
            }
        }
    }

    private ClassicMeterOnlyProfile requireCompactPeqProfile(String firmware, DspChannel channel) {
        var profile = meterOnlyProfile;
        if (usesUsb() || profile == null || !profile.supportsCompactPeq()
                || profile != ClassicMeterOnlyProfile.forVersion(firmware) || !profile.channels().contains(channel)) {
            throw new UnsupportedDspOperationException("Compact PEQ operations require a supported LAN channel");
        }
        return profile;
    }

    /** Reads and verifies one native scalar on a captured compact LAN connection. */
    public CompactScalarReadback writeVerifiedCompactScalar(String firmware, DspChannel channel, CompactScalar scalar,
            int value, BooleanSupplier sessionCurrent, Runnable beforeSend, Runnable afterAck) throws IOException {
        synchronized (compactWriteLock) {
            var profile = requireCompactScalarProfile(firmware, channel);
            if (!scalar.valid(value)) throw new IllegalArgumentException("Value outside the compact scalar range");

            long generation = connectionGeneration;
            BooleanSupplier current = () -> generation == connectionGeneration && firmware.equals(handshakeDeviceVersion)
                    && sessionCurrent.getAsBoolean();
            int address = scalar.address(profile, channel);
            var before = readCompactWriteContext(profile, channel, address, current);
            if (!before.hasIndependentTarget()) {
                throw new UnsupportedDspOperationException("Compact edits require an independent target and valid bank links");
            }
            int targetWord = value;
            if (scalar == CompactScalar.MUTE) {
                int bit = 1 << before.bank().targetIndex();
                targetWord = value == 0 ? before.word(address) & ~bit : before.word(address) | bit;
            }
            byte[] payload = scalar.buildWrite(profile.channelSelector(channel), value);
            beforeSend.run();
            try {
                commandDispatcher.requestVerifiedCompactWrite(payload, current);
                afterAck.run();
                var after = readCompactWriteContext(profile, channel, address, current);
                if (!after.links().equals(before.links()) || after.word(address) != targetWord) {
                    throw new IOException("Compact scalar readback differs from the expected setting or bank links");
                }
                return new CompactScalarReadback(value, address / ClassicMeterOnlyProfile.BLOCK_DATA_SIZE,
                        ++compactScalarRevision, System.currentTimeMillis());
            } catch (IOException | RuntimeException error) {
                invalidateCompactWriteSession(generation);
                throw error;
            }
        }
    }

    public CompactScalarReadback readCompactScalar(String firmware, DspChannel channel, CompactScalar scalar,
                                                  BooleanSupplier sessionCurrent) throws IOException {
        synchronized (compactWriteLock) {
            var profile = requireCompactScalarProfile(firmware, channel);
            long generation = connectionGeneration;
            int address = scalar.address(profile, channel);
            int block = address / ClassicMeterOnlyProfile.BLOCK_DATA_SIZE;
            if (!sessionCurrent.getAsBoolean()) throw new IOException("DSP connection changed before compact readback");
            byte[] data = readFullParameterBlockData(block);
            if (generation != connectionGeneration || !firmware.equals(handshakeDeviceVersion) || !sessionCurrent.getAsBoolean()) {
                throw new IOException("DSP connection changed during compact readback");
            }
            int raw = CompactCrossoverRecord.readWord(data, address % ClassicMeterOnlyProfile.BLOCK_DATA_SIZE);
            if (scalar == CompactScalar.MUTE) {
                int bit = channel.index() < DspChannel.OUT_1.index() ? channel.index()
                        : channel.index() - DspChannel.OUT_1.index();
                raw = (raw >>> bit) & 1;
            }
            if (!scalar.valid(raw)) throw new IOException("Compact parameter readback is outside the known range");
            return new CompactScalarReadback(raw, block, ++compactScalarRevision, System.currentTimeMillis());
        }
    }

    private ClassicMeterOnlyProfile requireCompactScalarProfile(String firmware, DspChannel channel) {
        var profile = meterOnlyProfile;
        if (usesUsb() || profile == null || profile != ClassicMeterOnlyProfile.forScalarVersion(firmware)
                || !profile.channels().contains(channel)) {
            throw new UnsupportedDspOperationException("Compact scalar operations require a supported LAN channel");
        }
        return profile;
    }

    public record CompactScalarReadback(int value, int block, long revision, long observedAtEpochMs) { }

    private synchronized void invalidateCompactWriteSession(long generation) {
        if (generation == connectionGeneration) internalClose(true);
    }

    private CompactWriteContext readCompactWriteContext(ClassicMeterOnlyProfile profile, DspChannel channel,
                                                        int address, BooleanSupplier current) throws IOException {
        int blockSize = ClassicMeterOnlyProfile.BLOCK_DATA_SIZE;
        return readCompactWriteContext(profile, channel, Set.of(address / blockSize), current);
    }

    private CompactWriteContext readCompactWriteContext(ClassicMeterOnlyProfile profile, DspChannel channel,
                                                        Set<Integer> dataBlocks, BooleanSupplier current) throws IOException {
        int blockSize = ClassicMeterOnlyProfile.BLOCK_DATA_SIZE;
        var bank = channelBank(profile.channels(), channel);
        var blocks = new TreeSet<>(dataBlocks);
        for (var member : bank) blocks.add(profile.linkAddress(member) / blockSize);
        return compactWriteContext(profile, bank, channel, readCompactBlocks(profile, blocks, current));
    }

    private static List<DspChannel> channelBank(List<DspChannel> channels, DspChannel channel) {
        return channels.stream().filter(member -> CompactPeq.isInput(member) == CompactPeq.isInput(channel))
                .toList();
    }

    private Map<Integer, byte[]> readCompactBlocks(ClassicMeterOnlyProfile profile, Set<Integer> blocks,
                                                    BooleanSupplier current) throws IOException {
        Map<Integer, byte[]> replies = new HashMap<>();
        for (int block : blocks) {
            if (!current.getAsBoolean()) throw new IOException("DSP connection changed during compact verification");
            int dataLength = profile.supportsCompactPeq() && block == profile.peqTailBlock()
                    ? profile.peqTailSize() : ClassicMeterOnlyProfile.BLOCK_DATA_SIZE;
            replies.put(block, readExactParameterBlockData(block, dataLength));
        }
        if (!current.getAsBoolean()) throw new IOException("DSP connection changed during compact verification");
        return replies;
    }

    private static CompactWriteContext compactWriteContext(ClassicMeterOnlyProfile profile, List<DspChannel> bank,
                                                            DspChannel channel, Map<Integer, byte[]> replies) {
        return new CompactWriteContext(replies, ChannelLinkBank.read(bank, channel, profile::linkAddress, replies));
    }

    private record CompactWriteContext(Map<Integer, byte[]> blocks, ChannelLinkBank bank) {
        List<Integer> links() {
            return bank.words();
        }

        CompactCrossoverRecord filters(int address) {
            int blockSize = ClassicMeterOnlyProfile.BLOCK_DATA_SIZE;
            return CompactCrossoverRecord.read(blocks.get(address / blockSize), address % blockSize);
        }

        int word(int address) {
            int blockSize = ClassicMeterOnlyProfile.BLOCK_DATA_SIZE;
            return CompactCrossoverRecord.readWord(blocks.get(address / blockSize), address % blockSize);
        }

        CompactDynamics.Snapshot dynamics(int address, boolean input) {
            int blockSize = ClassicMeterOnlyProfile.BLOCK_DATA_SIZE;
            return CompactDynamics.read(blocks.get(address / blockSize), address % blockSize, input, hasIndependentTarget());
        }

        CompactMatrix matrix(int address) {
            int blockSize = ClassicMeterOnlyProfile.BLOCK_DATA_SIZE;
            return CompactMatrix.read(blocks.get(address / blockSize), address % blockSize);
        }

        CompactPeq.Snapshot peq(ClassicMeterOnlyProfile profile, DspChannel channel) {
            int blockSize = ClassicMeterOnlyProfile.BLOCK_DATA_SIZE;
            return CompactPeq.read(profile, channel,
                    address -> Byte.toUnsignedInt(blocks.get(address / blockSize)[address % blockSize]),
                    hasIndependentTarget());
        }

        boolean hasIndependentTarget() {
            return bank.hasIndependentTarget();
        }
    }

    private record ChannelLinkBank(List<Integer> words, int targetIndex) {
        static ChannelLinkBank read(List<DspChannel> members, DspChannel channel, ToIntFunction<DspChannel> address,
                                    Map<Integer, byte[]> replies) {
            return new ChannelLinkBank(readWords(members, address, replies), members.indexOf(channel));
        }

        static List<Integer> readWords(List<DspChannel> members, ToIntFunction<DspChannel> address,
                                       Map<Integer, byte[]> replies) {
            int blockSize = ClassicMeterOnlyProfile.BLOCK_DATA_SIZE;
            List<Integer> words = new ArrayList<>(members.size());
            for (var member : members) {
                int link = address.applyAsInt(member);
                words.add(CompactCrossoverRecord.readWord(replies.get(link / blockSize), link % blockSize));
            }
            return List.copyOf(words);
        }

        boolean hasIndependentTarget() {
            return words.get(targetIndex) == (1 << targetIndex) && isValid(words);
        }

        static boolean isValid(List<Integer> words) {
            return DspChannelLinkEdit.validBank(words);
        }
    }

    /** Edits a classic DSP408 high-pass and verifies both filters and links on V0104. */
    public void setCrossoverHighPass(DspChannel channel,
                                     double frequencyHz,
                                     CrossoverSlope slope,
                                     boolean bypass) throws IOException {
        setClassicCrossover(channel, true, frequencyHz, slope, bypass);
    }

    /** Edits a classic DSP408 low-pass and verifies both filters and links on V0104. */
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
        if (version == null || !version.startsWith("DSP408 ") || "DSP408 V0104P".equals(version)) {
            throw new UnsupportedDspOperationException("Classic crossover writes require a writable DSP408 profile");
        }
        if (!Double.isFinite(frequencyHz)) {
            throw new IllegalArgumentException("Crossover frequency must be finite");
        }
        if (!bypass && slope == null) throw new IllegalArgumentException("Crossover slope is required when bypass is off");
        if ("DSP408 V0104".equals(version)) {
            int raw = DspCodecRegistry.v0104CrossoverFrequency().doubleToRaw(frequencyHz);
            var target = new CompactCrossoverRecord.Filter(raw, bypass ? 0 : slope.rawValue());
            writeVerifiedDsp408V0104Crossover(channel, highPass, previous -> target, () -> generation == connectionGeneration);
            return;
        }
        var codec = DspCodecRegistry.peqFrequency();
        byte[] payload = DspProtocol.buildCrossoverRaw(channel, highPass, codec.doubleToRaw(frequencyHz), slope, bypass);
        commandDispatcher.sendWhileCurrent(payload, () -> generation == connectionGeneration);
    }

    private static DspChannel peqChannel(int index, boolean input) {
        if (index < (input ? 0 : 1) || index > (input ? 3 : 8)) {
            throw new IllegalArgumentException("PEQ channel outside the physical range");
        }
        return DspChannel.values()[input ? index : index + 3];
    }

    private void editPeq(DspChannel channel, int band, UnaryOperator<CompactPeq.Band> edit) throws IOException {
        synchronized (compactWriteLock) {
            String firmware = handshakeDeviceVersion;
            if (!isConnected() || firmware == null) throw new IOException("DSP has no active identified session");
            if (band < 1 || band > CompactPeq.bandCount(channel)) {
                throw new IllegalArgumentException("Invalid PEQ band");
            }
            long generation = connectionGeneration;
            BooleanSupplier current = settingsSession(firmware, generation, () -> true);
            if (meterOnlyProfile != null && meterOnlyProfile.supportsCompactPeq()) {
                writeVerifiedCompactPeq(firmware, channel, band, edit, current);
                return;
            }
            DspFullSizePeqEdit.apply(this, commandDispatcher, firmware, current, channel, band, edit,
                    () -> invalidateCompactWriteSession(generation));
        }
    }

    public void setOutputPeqFrequency(int outputNumber, int peqIndex, double hz) throws IOException {
		editPeq(peqChannel(outputNumber, false), peqIndex, old -> old.withFrequency(DspCodecRegistry.editorFrequency().doubleToRaw(hz)));
    }

    public void setOutputPeqQRaw(int outputNumber, int peqIndex, int qRaw) throws IOException {
		editPeq(peqChannel(outputNumber, false), peqIndex, old -> old.withQ(qRaw));
    }

    public void setOutputPeqGainCode(int outputNumber, int peqIndex, int gainCode) throws IOException {
		editPeq(peqChannel(outputNumber, false), peqIndex, old -> old.withGain(gainCode));
    }

    public void setOutputPeq(int outputNumber,
                             int peqIndex,
                             double gainDb,
                             double frequencyHz,
                             double q,
                             PeqFilterType filterType) throws IOException {
        var codecs = DspCodecRegistry.editorFilters();
        int gain = DspCodecRegistry.peqGain().doubleToRaw(gainDb);
        int frequency = codecs.frequency().doubleToRaw(frequencyHz);
        int qRaw = codecs.q().doubleToRaw(q);
        int type = filterType.rawValue();
        editPeq(peqChannel(outputNumber, false), peqIndex,
                old -> new CompactPeq.Band(gain, frequency, qRaw, type, old.bypass()));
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
		editPeq(peqChannel(inputChannelIndex, true), peqIndex, old -> old.withGain(DspCodecRegistry.peqGain().doubleToRaw(gainDb)));
    }

    public void setInputPeqFrequency(int inputChannelIndex, int peqIndex, double frequencyHz) throws IOException {
		editPeq(peqChannel(inputChannelIndex, true), peqIndex, old -> old.withFrequency(DspCodecRegistry.editorFrequency().doubleToRaw(frequencyHz)));
    }

    public void setInputPeqQ(int inputChannelIndex, int peqIndex, double q) throws IOException {
		editPeq(peqChannel(inputChannelIndex, true), peqIndex, old -> old.withQ(DspCodecRegistry.editorFilters().q().doubleToRaw(q)));
    }

    public void setInputPeqType(int inputChannelIndex, int peqIndex, PeqFilterType filterType) throws IOException {
		editPeq(peqChannel(inputChannelIndex, true), peqIndex, old -> old.withType(filterType.rawValue()));
    }

    public void setInputPeqBypass(int inputChannelIndex, int peqIndex, boolean bypass) throws IOException {
		editPeq(peqChannel(inputChannelIndex, true), peqIndex, old -> old.withBypass(bypass));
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
            writeVerifiedDsp408V0104TestTone(sourceIndex, null, () -> generation == connectionGeneration);
            return;
        }
		dynamicsCommands.setTestToneSource(sourceIndex);
    }

    public void setTestToneSource(String source) throws IOException {
        setTestToneSource(DspProtocol.parseTestToneSource(source));
    }

    public void setTestToneSineFrequencyRaw(int selectorRaw) throws IOException {
        if ("DSP408 V0104".equals(handshakeDeviceVersion)) {
            long generation = connectionGeneration;
            writeVerifiedDsp408V0104TestTone(3, selectorRaw, () -> generation == connectionGeneration);
        } else {
            dynamicsCommands.setTestToneSineFrequencyRaw(selectorRaw);
        }
    }

    public void setTestToneSineFrequencyHz(double hz) throws IOException {
        setTestToneSineFrequencyRaw(DspProtocol.findNearestTestToneSineSelector(hz));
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
        miniUsbVersion = null;
        usbPresetFirmware = null;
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
