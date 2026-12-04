package de.drremote.dsp408controller.core.service;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

import de.drremote.dsp408.api.FirBackupDto;
import de.drremote.dsp408controller.core.codec.DspCodecRegistry;
import de.drremote.dsp408controller.core.codec.DspCodecRegistry.FilterCodecs;
import de.drremote.dsp408controller.core.decode.CrossoverBlockDecoder;
import de.drremote.dsp408controller.core.decode.DspPayloadRouter;
import de.drremote.dsp408controller.core.library.ClassicMeterOnlyProfile;
import de.drremote.dsp408controller.core.library.MiniUsbProfile;
import de.drremote.dsp408controller.core.decode.MiniUsbReadback;
import de.drremote.dsp408controller.core.library.CompactCrossoverRecord;
import de.drremote.dsp408controller.core.library.CompactDynamics;
import de.drremote.dsp408controller.core.library.CompactDynamics.Control;
import de.drremote.dsp408controller.core.library.CompactDynamics.Field;
import de.drremote.dsp408controller.core.library.CompactMatrix;
import de.drremote.dsp408controller.core.library.CompactPeq;
import de.drremote.dsp408controller.core.library.DspFieldLocation;
import de.drremote.dsp408controller.core.library.Dsp408V0104pSettings;
import de.drremote.dsp408controller.core.library.DspLibrary;
import de.drremote.dsp408controller.core.library.DspLibraryLoader;
import de.drremote.dsp408controller.core.library.DspWriteCapabilities.Operation;
import de.drremote.dsp408controller.core.library.LimiterChannelLocation;
import de.drremote.dsp408controller.core.library.MuteReadSpec;
import de.drremote.dsp408controller.core.library.PeqFieldLocation;
import de.drremote.dsp408controller.core.net.DspClient;
import de.drremote.dsp408controller.core.net.DspConnectionConfig;
import de.drremote.dsp408controller.core.net.DspTrafficSnapshot;
import de.drremote.dsp408controller.core.protocol.CrossoverSlope;
import de.drremote.dsp408controller.core.protocol.DspChannel;
import de.drremote.dsp408controller.core.protocol.DspProtocol;
import de.drremote.dsp408controller.core.protocol.FirFilterType;
import de.drremote.dsp408controller.core.protocol.FirProcessingMode;
import de.drremote.dsp408controller.core.protocol.FirWindowFunction;
import de.drremote.dsp408controller.core.protocol.PeqFilterType;
import de.drremote.dsp408controller.core.state.DspState;
import de.drremote.dsp408controller.core.state.OutputDynamicsFlags;

public final class DspController {
	private static final String LIBRARY_AUTO = "auto";
	private static final String LIBRARY_DSP408 = "dsp408";
	private static final String LIBRARY_FIR408 = "fir408";
	private static final String INFERRED_FIR408 = "FIR408 (inferred from 46-byte cmd40)";

	private final DspState state = new DspState();
	private final Object firWriteLock = new Object();
    private final Object compactSettingsLock = new Object();
	private volatile DspLibrary library;
	private final DspChannelCommands channelCommands = new DspChannelCommands(
			state,
			this::requireClient,
			this::requireVerifiedWrite
	);
	private final DspPresetCommands presetCommands = new DspPresetCommands(this::requireClient, firWriteLock);
	private final DspMatrixCommands matrixCommands = new DspMatrixCommands(this, state, this::requireClient);
	private final DspPeqCommands peqCommands = new DspPeqCommands(
			this,
			state,
			this::requireClient,
			() -> library,
			this::filterCodecs,
			this::requireVerifiedWrite
	);
	private final DspCrossoverCommands crossoverCommands = new DspCrossoverCommands(
			state,
			this::openParameterSession
	);
	private final DspDynamicsCommands dynamicsCommands = new DspDynamicsCommands(
			this,
			state,
			this::requireClient,
			() -> library,
			this::requireVerifiedWrite
	);
	private final DspFirCommands firCommands = new DspFirCommands(
			this::requireClient,
			() -> library,
			this::requireVerifiedWrite,
			firWriteLock
	);
	private volatile String preferredLibraryType = LIBRARY_AUTO;

	private final Object lifecycleLock = new Object();
	private volatile DspClient client;
	private volatile boolean startupReady;
    private volatile boolean miniUsbProfile;
	private volatile DspPayloadRouter router;
	private volatile Consumer<String> activeLog;
	private volatile String deviceVersion;
	private volatile byte[] lastSystemInfoPayload;
	private volatile Map<Integer, byte[]> meterOnlySettings = Map.of();

	public DspController() {
		this(DspLibraryLoader.loadDefault());
	}

	public DspController(Path libraryPath) {
		this(DspLibraryLoader.load(libraryPath));
	}

	private DspController(DspLibrary library) {
		this.library = library;
	}

	public boolean isConnected() {
		DspClient current = client;
		return startupReady && current != null && current.isConnected();
	}

	public DspState state() {
		return state;
	}

    /** A stored channel label from received blocks. This projection never opens a device transaction. */
    public String cachedChannelName(DspChannel channel) {
        if (!isConnected()) return null;
        boolean mini = isMiniUsb();
        DspLibrary current = library;
        if (!mini && !DspParameterCatalog.recognizedLibrary(deviceVersion, current)) return null;
        Integer address = mini ? Integer.valueOf(MiniUsbProfile.nameAddress(channel)) : current.channelNameAddress(channel);
        if (address == null) return null;
        int size = mini ? MiniUsbProfile.BLOCK_DATA_SIZE : DspParameterSession.BLOCK_DATA_BYTES;
        StringBuilder name = new StringBuilder(8);
        byte[] bytes = null;
        synchronized (state) {
            for (int offset = 0; offset < 8; offset++) {
                int absolute = address + offset;
                int index = absolute % size;
                if (bytes == null || index == 0) {
                    var block = state.receivedBlock(absolute / size);
                    if (block == null) return null;
                    bytes = block.data();
                }
                if (index >= bytes.length) return null;
                int value = Byte.toUnsignedInt(bytes[index]);
                if (value == 0) break;
                if (value < 32 || value > 126) {
                    if (!mini) return null;
                    value = '?';
                }
                name.append((char)value);
            }
        }
        return name.toString();
    }

    /** Reads cached identity and bundled mappings only; does not contact the DSP. */
    public DspParameterCatalog parameterCatalog() {
        synchronized (lifecycleLock) {
            return captureParameterCatalog(client);
        }
    }

    public DspParameterSession openParameterSession() {
        synchronized (lifecycleLock) {
            DspClient capturedClient = client;
            DspLibrary capturedLibrary = library;
            String capturedVersion = deviceVersion;
            DspParameterCatalog catalog = captureParameterCatalog(capturedClient);
            return new DspParameterSession(capturedClient, catalog, state, firWriteLock, action -> {
                synchronized (lifecycleLock) {
                    if (capturedClient == null || client != capturedClient || library != capturedLibrary
                            || !Objects.equals(deviceVersion, capturedVersion) || !isConnected()) return false;
                    action.run();
                    return true;
                }
            }, blocks -> publishRestrictedSettings(ClassicMeterOnlyProfile.forVersion(capturedVersion), blocks));
        }
    }

    private DspParameterCatalog captureParameterCatalog(DspClient capturedClient) {
        boolean usb = miniUsbProfile || capturedClient != null && capturedClient.usesUsb();
        return new DspParameterCatalog(library, deviceVersion, isConnected(), usb,
                capturedClient != null && capturedClient.supportsVerifiedUsbGain(),
                capturedClient != null && capturedClient.supportsMiniUsbLinkWrite());
    }

	public String deviceVersion() {
		return deviceVersion;
	}

	public byte[] lastSystemInfoPayload() {
		return lastSystemInfoPayload == null ? null
				: Arrays.copyOf(lastSystemInfoPayload, lastSystemInfoPayload.length);
	}

	public FilterCodecs filterCodecs() {
        var profile = ClassicMeterOnlyProfile.forVersion(deviceVersion);
		return library.filterCodecs(profile != null && profile.supportsCompactPeq() ? "DSP408 V0104" : deviceVersion);
	}

	public String libraryType() {
		return library.libraryType();
	}

	public int maxParameterBlockIndex() {
		return isMiniUsb() ? MiniUsbProfile.BLOCK_COUNT - 1 : library.maxParameterBlockIndex();
	}

	/** Returns the active library's gain read location, or null if it is unmapped. */
	public DspFieldLocation gainReadLocation(DspChannel channel) {
		return library.gainReadLocationsByBlock().values().stream()
				.flatMap(List::stream)
				.filter(location -> location.channel() == channel)
				.findFirst().orElse(null);
	}

	/** Returns the active library's limiter read locations, or null if the output is unmapped. */
	public LimiterChannelLocation limiterReadLocation(DspChannel output) {
		return library.limiterReadLocation(output);
	}

	public boolean meterChannelMappingConfirmed() {
		return isMiniUsb() || library.meterLayout().channelMappingConfirmed();
	}

    public boolean editorMeterChannelMappingConfirmed(DspChannel channel) {
        var slot = library.meterLayout().slot(channel);
        return slot != null && slot.editorMappingConfirmed();
    }

	public boolean meterLevelCalibrationConfirmed() {
		if (isMiniUsb()) return false;
		var layout = library.meterLayout();
		return layout.levelCalibrationConfirmed() && !layout.usesFir408V0115pMeterProfile(reportedDeviceVersion());
	}

	public boolean usesFir408V0115pMeterProfile() {
		return library.meterLayout().usesFir408V0115pMeterProfile(reportedDeviceVersion());
	}

	public boolean usesClassicMeterProfile() {
		return library.meterLayout().usesClassicMeterProfile(reportedDeviceVersion());
	}

	public boolean isClassicMeterOnly() {
		return ClassicMeterOnlyProfile.forVersion(reportedDeviceVersion()) != null;
	}

	public boolean isMiniUsb() {
		return miniUsbProfile;
	}

	public boolean supportsCompactCrossoverReads() {
		var profile = ClassicMeterOnlyProfile.forVersion(reportedDeviceVersion());
		return profile != null && !profile.crossoverBlocks().isEmpty();
	}

    public boolean hasDsp408V0104pReadback() {
        return ClassicMeterOnlyProfile.forVersion(reportedDeviceVersion()) == ClassicMeterOnlyProfile.DSP408_V0104P;
    }

	public boolean supportsCompactCrossoverLanWrites() {
		DspClient current = client;
		return current != null && isConnected() && !current.usesUsb() && supportsCompactCrossoverReads();
	}

    public boolean supportsUsbProcessingWrites() {
        DspClient current = client;
        return current != null && current.supportsUsbProcessingWrites();
    }

    public boolean usesUsbConnection() {
        DspClient current = client;
        return current != null && current.usesUsb();
    }

    public boolean supportsUsbPresetDirectory() {
        return usbPresetSlotCount() > 0;
    }

    public int usbPresetSlotCount() {
        DspClient current = client;
        return isConnected() && current != null ? current.usbPresetSlotCount() : 0;
    }

    public boolean supportsUsbPresetWrites() {
        DspClient current = client;
        return isConnected() && current != null && current.supportsUsbPresetWrites();
    }

    public boolean hasCompactDynamics() {
        var profile = ClassicMeterOnlyProfile.forVersion(reportedDeviceVersion());
        return profile != null && profile.supportsCompactDynamics();
    }

    public boolean supportsCompactDynamicsLan(DspChannel channel) {
        DspClient current = client;
        var profile = ClassicMeterOnlyProfile.forVersion(reportedDeviceVersion());
        return profile != null && profile.supportsCompactDynamics() && profile.channels().contains(channel)
                && current != null && !current.usesUsb() && isConnected();
    }

    public void refreshCompactDynamics(DspChannel channel) throws IOException {
        synchronized (compactSettingsLock) {
            var current = requireClient();
            var firmware = reportedDeviceVersion();
            var snapshot = current.readCompactDynamics(firmware, channel, () -> isCurrentCompactSession(current, firmware));
            publishStoredDynamics(current, firmware, channel, snapshot);
        }
    }

    public void refreshDsp408V0104pDynamics(DspChannel channel) throws IOException {
        synchronized (compactSettingsLock) {
            var current = requireClient();
            var firmware = reportedDeviceVersion();
            if (!hasDsp408V0104pReadback() || !isCurrentCompactSession(current, firmware)) {
                throw new UnsupportedDspOperationException("DSP408 V0104P settings are unavailable");
            }
            Map<Integer, byte[]> blocks = new HashMap<>();
            for (int block : Dsp408V0104pSettings.dynamicsBlocks(channel)) {
                blocks.put(block, current.readFullParameterBlockData(block));
            }
            var snapshot = Dsp408V0104pSettings.dynamics(blocks, channel);
            publishStoredDynamics(current, firmware, channel, snapshot);
        }
    }

    byte[] writeCompactDynamics(DspChannel channel, CompactDynamics.Edit edit) throws IOException {
        synchronized (compactSettingsLock) {
            var current = requireClient();
            var firmware = reportedDeviceVersion();
            try {
                var result = current.writeVerifiedCompactDynamics(firmware, channel, edit, state.compactDynamics(channel),
                        () -> isCurrentCompactSession(current, firmware));
                publishStoredDynamics(current, firmware, channel, result.snapshot());
                return result.payload();
            } catch (IOException | RuntimeException error) {
                synchronized (lifecycleLock) {
                    if (client == current && !current.isConnected()) {
                        state.clearCompactDynamics(channel);
                        meterOnlySettings = Map.of();
                    }
                }
                throw error;
            }
        }
    }

    private void publishStoredDynamics(DspClient current, String firmware, DspChannel channel,
                                        CompactDynamics.Snapshot snapshot) throws IOException {
        synchronized (lifecycleLock) {
            if (!isCurrentCompactSession(current, firmware)) {
                throw new IOException("DSP connection changed during dynamics readback");
            }
            if (hasDsp408V0104pReadback()) {
                state.markStoredDynamics(channel, snapshot, library::compressorRatioName, "DSP408 V0104P readback");
            } else {
                state.markCompactDynamics(channel, snapshot, library::compressorRatioName);
            }
        }
    }

    public byte[] writeCompactOutputCompressor(DspChannel output, double thresholdDb, String ratioLabel,
                                                double attackMs, double releaseMs, double kneeDb) throws IOException {
        var control = Control.COMPRESSOR;
        return writeCompactDynamics(output, CompactDynamics.Edit.full(control,
                DspProtocol.compressorRatioLabelToRaw(ratioLabel), control.raw(Field.ATTACK, attackMs),
                control.raw(Field.RELEASE, releaseMs), control.raw(Field.KNEE, kneeDb),
                control.raw(Field.THRESHOLD, thresholdDb)));
    }

    public byte[] writeCompactOutputLimiter(DspChannel output, double thresholdDb, double attackMs,
                                             double releaseMs, Double kneeDb) throws IOException {
        var control = Control.LIMITER;
        var fields = new java.util.EnumMap<Field, Integer>(Field.class);
        fields.put(Field.ATTACK, control.raw(Field.ATTACK, attackMs));
        fields.put(Field.RELEASE, control.raw(Field.RELEASE, releaseMs));
        fields.put(Field.THRESHOLD, control.raw(Field.THRESHOLD, thresholdDb));
        if (kneeDb != null) fields.put(Field.KNEE, control.raw(Field.KNEE, kneeDb));
        return writeCompactDynamics(output, new CompactDynamics.Edit(control, fields));
    }

    public boolean supportsCompactMatrixLan(DspChannel output) {
        DspClient current = client;
        var profile = ClassicMeterOnlyProfile.forVersion(reportedDeviceVersion());
        return output != null && output.index() >= DspChannel.OUT_1.index()
                && profile != null && profile.supportsCompactMatrix() && profile.channels().contains(output)
                && current != null && !current.usesUsb() && isConnected();
    }

    public void refreshCompactMatrix(DspChannel output) throws IOException {
        refreshCompactMatrices(List.of(output));
    }

    public void refreshCompactMatrices() throws IOException {
        refreshCompactMatrices(physicalChannels().stream()
                .filter(channel -> channel.index() >= DspChannel.OUT_1.index()).toList());
    }

    private void refreshCompactMatrices(Collection<DspChannel> outputs) throws IOException {
        synchronized (compactSettingsLock) {
            var current = requireClient();
            var firmware = reportedDeviceVersion();
            var rows = current.readCompactMatrices(firmware, outputs, () -> isCurrentCompactSession(current, firmware));
            synchronized (lifecycleLock) {
                if (!isCurrentCompactSession(current, firmware)) {
                    throw new IOException("DSP connection changed during matrix readback");
                }
                rows.forEach(state::markCompactMatrix);
            }
        }
    }

    byte[] writeCompactMatrix(DspChannel output, CompactMatrix.Edit edit) throws IOException {
        synchronized (compactSettingsLock) {
            var current = requireClient();
            var firmware = reportedDeviceVersion();
            try {
                var result = current.writeVerifiedCompactMatrix(firmware, output, edit,
                        () -> isCurrentCompactSession(current, firmware));
                synchronized (lifecycleLock) {
                    if (!isCurrentCompactSession(current, firmware)) {
                        throw new IOException("DSP connection changed during matrix readback");
                    }
                    state.markCompactMatrix(output, result.row());
                }
                return result.payload();
            } catch (IOException | RuntimeException error) {
                synchronized (lifecycleLock) {
                    if (client == current && !current.isConnected()) state.clearCompactMatrix(output);
                }
                throw error;
            }
        }
    }

    public boolean supportsCompactPeqLan(DspChannel channel) {
        DspClient current = client;
        var profile = ClassicMeterOnlyProfile.forVersion(reportedDeviceVersion());
        return profile != null && profile.supportsCompactPeq() && profile.channels().contains(channel)
                && current != null && !current.usesUsb() && isConnected();
    }

    public void refreshCompactPeq(DspChannel channel) throws IOException {
        synchronized (compactSettingsLock) {
            var current = requireClient();
            var firmware = reportedDeviceVersion();
            var codecs = filterCodecs();
            var snapshot = current.readCompactPeq(firmware, channel, () -> isCurrentCompactSession(current, firmware));
            publishCompactPeq(current, firmware, Map.of(channel, snapshot), codecs);
        }
    }

    public void refreshCompactPeqs() throws IOException {
        synchronized (compactSettingsLock) {
            var current = requireClient();
            var firmware = reportedDeviceVersion();
            var codecs = filterCodecs();
            var snapshots = current.readCompactPeqs(firmware, () -> isCurrentCompactSession(current, firmware));
            publishCompactPeq(current, firmware, snapshots, codecs);
        }
    }

    void writeCompactPeq(DspChannel channel, int band, UnaryOperator<CompactPeq.Band> edit) throws IOException {
        synchronized (compactSettingsLock) {
            var current = requireClient();
            var firmware = reportedDeviceVersion();
            var codecs = filterCodecs();
            try {
                var snapshot = current.writeVerifiedCompactPeq(firmware, channel, band, edit,
                        () -> isCurrentCompactSession(current, firmware));
                publishCompactPeq(current, firmware, Map.of(channel, snapshot), codecs);
            } catch (IOException | RuntimeException error) {
                synchronized (lifecycleLock) {
                    if (client == current && !current.isConnected()) state.clearCompactPeq(channel);
                }
                throw error;
            }
        }
    }

    private boolean isCurrentCompactSession(DspClient current, String firmware) {
        return client == current && startupReady && current.isConnected()
                && Objects.equals(firmware, reportedDeviceVersion());
    }

    private void publishCompactPeq(DspClient current, String firmware,
                                   Map<DspChannel, CompactPeq.Snapshot> snapshots, FilterCodecs codecs) throws IOException {
        synchronized (lifecycleLock) {
            if (!isCurrentCompactSession(current, firmware)) {
                throw new IOException("DSP connection changed during PEQ readback");
            }
            snapshots.forEach((channel, snapshot) -> state.markCompactPeq(channel, snapshot, codecs));
        }
    }

	public List<DspChannel> physicalChannels() {
		return isMiniUsb() ? MiniUsbProfile.channels() : ClassicMeterOnlyProfile.channelsForVersion(reportedDeviceVersion());
	}

	public boolean meterLimiterMappingConfirmed() {
		return !isMiniUsb() && library.meterLayout().limiterMappingConfirmed();
	}

	/** Reads the output status bits from one complete classic meter response. */
	public OutputDynamicsFlags outputDynamicsFlags(DspChannel channel, byte[] payload) {
		DspLibrary activeLibrary = library;
		var meterOnly = ClassicMeterOnlyProfile.forVersion(reportedDeviceVersion());
		if (!activeLibrary.meterLayout().usesClassicMeterProfile(reportedDeviceVersion())
				|| (meterOnly != null && !meterOnly.channels().contains(channel))) {
			return null;
		}
		return activeLibrary.meterLayout().outputDynamicsFlags(channel, payload);
	}

	public Integer outputCompressorRatioWord(DspChannel channel) {
		if (isMiniUsb()) {
			var stored = state.compressor(channel);
			return stored == null ? null : stored.ratioIndex();
		}
		var meterOnly = ClassicMeterOnlyProfile.forVersion(reportedDeviceVersion());
		if (meterOnly != null) {
			return meterOnlyWord(meterOnly, channel, 0);
		}
		var location = library.compressorReadLocation(channel);
		return location == null ? null : receivedMeterSetting(location.ratio());
	}

	public Integer outputLimiterThresholdWord(DspChannel channel) {
		if (isMiniUsb()) return null;
		var meterOnly = ClassicMeterOnlyProfile.forVersion(reportedDeviceVersion());
		if (meterOnly != null) {
			return meterOnlyWord(meterOnly, channel, ClassicMeterOnlyProfile.LIMITER_THRESHOLD_OFFSET);
		}
		var location = library.limiterReadLocation(channel);
		return location == null ? null : receivedMeterSetting(location.threshold());
	}

	private Integer meterOnlyWord(ClassicMeterOnlyProfile profile, DspChannel channel, int wordOffset) {
		if (channel == null || channel.index() < DspChannel.OUT_1.index() || !profile.channels().contains(channel)) {
			return null;
		}
        var dynamics = state.compactDynamics(channel);
        if (dynamics != null) {
            // The panel compares the stored words directly against its bypass values.
            return wordOffset == 0 ? dynamics.raw(Control.COMPRESSOR, Field.RATIO)
                    : dynamics.raw(Control.LIMITER, Field.THRESHOLD);
        }
		int address = profile.ratioAddress(channel) + wordOffset;
		byte[] block = meterOnlySettings.get(address / ClassicMeterOnlyProfile.BLOCK_DATA_SIZE);
		int offset = address % ClassicMeterOnlyProfile.BLOCK_DATA_SIZE;
		return block == null ? null : (block[offset] & 0xff) | ((block[offset + 1] & 0xff) << 8);
	}

	private Integer receivedMeterSetting(PeqFieldLocation location) {
		if (location == null) {
			return null;
		}
		var block = state.receivedBlock(location.blockIndex());
		if (block == null) {
			return null;
		}
		byte[] bytes = block.data();
		int offset = location.dataOffset();
		return offset < 0 || offset + 1 >= bytes.length ? null
				: (bytes[offset] & 0xff) | ((bytes[offset + 1] & 0xff) << 8);
	}

	public boolean meterClipThresholdConfirmed(DspChannel channel) {
		if (isMiniUsb()) return false;
		DspLibrary activeLibrary = library;
		var layout = activeLibrary.meterLayout();
		if (isClassicMeterOnly()) {
			return physicalChannels().contains(channel) && layout.clipBracket(channel, reportedDeviceVersion()) != null;
		}
		String firmware = activeLibrary.hasFirFeatures() ? reportedDeviceVersion() : null;
		return layout.measuredClipBracket(channel, firmware) != null
				|| layout.legacyClipThresholdRaw(channel, firmware) != null;
	}

	public boolean hasFirFeatures() {
		return library.hasFirFeatures();
	}

	public void setPreferredLibraryType(String libraryType) {
		String normalized = libraryType == null
				? LIBRARY_AUTO
				: libraryType.trim().toLowerCase(Locale.ROOT);
		if (normalized.isBlank()) {
			normalized = LIBRARY_AUTO;
		}
		if (!List.of(LIBRARY_AUTO, LIBRARY_DSP408, LIBRARY_FIR408).contains(normalized)) {
			throw new IllegalArgumentException("DSP library must be auto|dsp408|fir408: " + libraryType);
		}
        synchronized (lifecycleLock) {
            preferredLibraryType = normalized;
            if (client == null) {
                library = loadPreferredLibrary();
            }
        }
	}

	public void connect(DspConnectionConfig config, Consumer<String> log) throws IOException {
        connect(new DspClient(config, log), log);
    }

    void connect(DspClient candidate, Consumer<String> log) throws IOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new IOException("DSP connection canceled");
        }
        DspClient previous;
        synchronized (lifecycleLock) {
            if (Thread.currentThread().isInterrupted()) {
                throw new IOException("DSP connection canceled");
            }
            previous = client;
            startupReady = false;
            miniUsbProfile = false;
            client = candidate;
            state.reset();
            meterOnlySettings = Map.of();
            deviceVersion = null;
            lastSystemInfoPayload = null;
            activeLog = log;
            library = loadPreferredLibrary();
            router = createRouter(log);
            candidate.setPayloadListener(payload -> {
                synchronized (lifecycleLock) {
                    if (client == candidate) {
                        routePayload(payload);
                    }
                }
            });
        }
        if (previous != null) {
            previous.close();
        }
        try {
            ensureCurrentClient(candidate);
            candidate.connect(library.hasFirFeatures(), () -> client == candidate);
            ensureCurrentClient(candidate);
            String miniVersion = candidate.miniUsbVersion();
            boolean mini = miniVersion != null;
            if (mini) {
                synchronized (lifecycleLock) {
                    ensureCurrentClient(candidate);
                    deviceVersion = miniVersion;
                    if (library.hasFirFeatures()) library = DspLibraryLoader.loadDefault();
                    miniUsbProfile = true;
                }
                if (log != null) log.accept("Device version detected: " + miniVersion);
            }
            String version = deviceVersion;
            if (!mini && MiniUsbProfile.belongsToFamily(version)) {
                throw new UnsupportedDspOperationException("Mini firmware requires a verified USB profile");
            }
            var meterOnly = ClassicMeterOnlyProfile.forVersion(version);
            if (meterOnly != null && library.hasFirFeatures()) {
                throw new UnsupportedDspOperationException(
                        "Firmware " + version + " requires the ordinary DSP library for meter reads.");
            }
            if (meterOnly == null && version != null && version.matches("(?i)DSP ?20[46](?: .*|$)")) {
                throw new UnsupportedDspOperationException(
                        "Firmware " + version + " requires a matching controller profile.");
            }
            boolean compactScalars = !candidate.usesUsb() && ClassicMeterOnlyProfile.forScalarVersion(version) != null;
            Map<Integer, byte[]> meterSettings = new HashMap<>();
            if (mini) {
                meterSettings.putAll(candidate.readMiniConfiguration(() -> client == candidate));
            } else if (meterOnly == null) {
                candidate.sendObservedStartupSequence(library.hasFirFeatures());
            } else {
                candidate.restrictToClassicMeterReads(meterOnly);
                for (int block : meterOnly.dynamicsBlocks()) {
                    ensureCurrentClient(candidate);
                    meterSettings.put(block, candidate.readFullParameterBlockData(block));
                }
                for (int block : meterOnly.crossoverBlocks()) {
                    ensureCurrentClient(candidate);
                    meterSettings.put(block, candidate.readFullParameterBlockData(block));
                }
                if (meterOnly == ClassicMeterOnlyProfile.DSP408_V0104P) {
                    for (int block : Dsp408V0104pSettings.blocks()) {
                        if (meterSettings.containsKey(block)) continue;
                        ensureCurrentClient(candidate);
                        meterSettings.put(block, candidate.readFullParameterBlockData(block));
                    }
                }
                if (compactScalars) {
                    ensureCurrentClient(candidate);
                    // InA's delay word follows the crossover/gain block.
                    meterSettings.put(3, candidate.readFullParameterBlockData(3));
                }
            }
            synchronized (lifecycleLock) {
                ensureCurrentClient(candidate);
                if (!candidate.isConnected()) {
                    throw new IOException("DSP connection closed during startup");
                }
                if (mini && (!isMiniUsb() || !MiniUsbReadback.publishConfiguration(state, meterSettings))) {
                    throw new IOException("Mini USB configuration readback is invalid");
                }
                if (meterOnly != null) publishRestrictedSettings(meterOnly, meterSettings);
                if (compactScalars) DspParameterSession.publishCompactScalars(state, meterOnly, meterSettings);
                startupReady = true;
            }
        } catch (IOException | RuntimeException error) {
            synchronized (lifecycleLock) {
                if (client == candidate) {
                    startupReady = false;
                    client = null;
                    router = null;
                    activeLog = null;
                }
            }
            candidate.close();
            throw error;
        }
	}

    private void publishRestrictedSettings(ClassicMeterOnlyProfile profile, Map<Integer, byte[]> blocks) {
        if (profile == null) return;
        meterOnlySettings = Map.copyOf(blocks);
        if (blocks.isEmpty()) return;
        if (!profile.crossoverBlocks().isEmpty()) CrossoverBlockDecoder.decodeCompact(state, profile, blocks);
        if (profile == ClassicMeterOnlyProfile.DSP408_V0104P) {
            for (DspChannel channel : profile.channels()) {
                var crossover = Dsp408V0104pSettings.crossover(blocks, channel);
                var dynamics = Dsp408V0104pSettings.dynamics(blocks, channel);
                if (crossover != null) {
                    CrossoverBlockDecoder.publishCompact(state, channel, crossover, "DSP408 V0104P readback");
                }
                if (dynamics != null) {
                    state.markStoredDynamics(channel, dynamics, library::compressorRatioName, "DSP408 V0104P readback");
                }
            }
        }
    }

    private void ensureCurrentClient(DspClient candidate) throws IOException {
        if (client != candidate || Thread.currentThread().isInterrupted()) {
            throw new IOException("DSP connection canceled");
        }
    }

	public void close() {
        DspClient previous;
        synchronized (lifecycleLock) {
            startupReady = false;
            previous = client;
            client = null;
            router = null;
            activeLog = null;
        }
        if (previous != null) {
            previous.close();
        }
	}

	public void sendHandshakeSequence() throws IOException {
		requireClient().sendHandshakeSequence();
	}

	public void sendKeepAlive() throws IOException {
		requireClient().sendKeepAlive();
	}

	public void requestSystemInfo() throws IOException {
		requireClient().requestSystemInfo();
	}

	public boolean requestRuntimeMeters() throws IOException {
		return requireClient().requestRuntimeMeters();
	}

	public void startMeterPolling(long intervalMs) {
		requireClient().startMeterPolling(intervalMs);
	}

	public void stopMeterPolling() {
		requireClient().stopMeterPolling();
	}

	public DspTrafficSnapshot trafficSnapshot() {
        DspClient current = client;
		if (current == null) {
			return new DspTrafficSnapshot(
					0, 0, 0L, 0L, 0L, 0L, 0L, 0L, 0L, 0L,
					null, 0L, false, null
			);
		}
		return current.trafficSnapshot();
	}

	public void login(String pin) throws IOException {
		DspClient current;
		boolean reportsResult;
		synchronized (lifecycleLock) {
			current = requireClient();
			reportsResult = library.hasFirFeatures() || "DSP408 V0104".equals(deviceVersion);
		}
		if (reportsResult) {
			current.loginWithResult(pin);
		} else {
			current.login(pin);
		}
	}

	public void setGain(DspChannel channel, double db) throws IOException {
		if ("DSP408 V0104".equals(deviceVersion) || ClassicMeterOnlyProfile.forScalarVersion(deviceVersion) != null) {
			openParameterSession().writeGainAndUpdateCache(channel, db, "tx");
			return;
		}
		channelCommands.setGain(channel, db);
	}

	public void mute(DspChannel channel) throws IOException {
		setMute(channel, true);
	}

	public void unmute(DspChannel channel) throws IOException {
		setMute(channel, false);
	}

	public void setPhase(DspChannel channel, boolean inverted) throws IOException {
		channelCommands.setPhase(channel, inverted);
	}

	public void setDelay(DspChannel channel, double ms) throws IOException {
		if (ClassicMeterOnlyProfile.forScalarVersion(deviceVersion) != null) {
			openParameterSession().write(channel, DspParameter.DELAY, ms);
			return;
		}
		if ("DSP408 V0104".equals(deviceVersion)) {
			openParameterSession().write(channel, DspParameter.DELAY, DspCodecRegistry.clampDelayMs(ms));
			return;
		}
		channelCommands.setDelay(channel, ms);
	}

	public void sendRaw(byte[] payload) throws IOException {
		requireClient().sendPayload(payload);
	}

	public void readParameterBlock(int blockIndex) throws IOException {
		if (isMiniUsb()) {
			throw new UnsupportedDspOperationException("Mini USB configuration is read as one snapshot on connection");
		}
		requireClient().readParameterBlock(blockIndex);
	}

	public void readPresetName(int presetIndex) throws IOException {
		presetCommands.readName(presetIndex);
	}

	public void loadPreset(int presetIndex) throws IOException {
		presetCommands.load(openParameterSession(), presetIndex);
	}

	public void loadPreset(String slotLabel) throws IOException {
		loadPreset(DspProtocol.parsePresetSlot(slotLabel, deviceVersion()));
	}

	public void setPresetName(String name) throws IOException {
		presetCommands.setName(name);
	}

	public void storePreset(int presetIndex) throws IOException {
		presetCommands.store(presetIndex);
	}

	public void storePreset(String slotLabel) throws IOException {
		presetCommands.store(slotLabel);
	}

	/** Returns the freshly read V0104 slot name, or null if the device reports an empty slot. */
	public String storeDsp408PresetAndReadName(int userSlot, String name) throws IOException {
		return presetCommands.storeDsp408PresetAndReadName(openParameterSession(), userSlot, name);
	}

	public void setDelayUnit(int unitRaw) throws IOException {
		channelCommands.setDelayUnit(unitRaw);
	}

	public void setDelayUnit(String unit) throws IOException {
		channelCommands.setDelayUnit(unit);
	}

	public void setChannelName(DspChannel channel, String name) throws IOException {
		channelCommands.setChannelName(channel, name);
	}

	public void setMute(DspChannel channel, boolean muted) throws IOException {
		if (ClassicMeterOnlyProfile.forScalarVersion(deviceVersion) != null) {
			openParameterSession().write(channel, DspParameter.MUTE, muted);
			return;
		}
		channelCommands.setMute(channel, muted);
		mirrorMuteIntoCachedBlock(channel, muted);
	}

	private void mirrorMuteIntoCachedBlock(DspChannel channel, boolean muted) {
		MuteReadSpec spec = library.muteReadSpec();
		if (spec == null || channel == null) {
			return;
		}
		boolean input = channel.index() < DspChannel.OUT_1.index();
		int bitIndex = input ? channel.index() : channel.index() - DspChannel.OUT_1.index();
		if (bitIndex < 0 || bitIndex > 7) {
			return;
		}
		int dataOffset = input ? spec.inputDataOffset() : spec.outputDataOffset();
		state.patchCachedBlockBit(spec.blockIndex(), dataOffset, 1 << bitIndex, muted);
	}

	public void setOutputPeqFrequency(DspChannel channel, int peqIndex, double hz) throws IOException {
		peqCommands.setOutputPeqFrequency(channel, peqIndex, hz);
	}

	public void setOutputPeqQRaw(DspChannel channel, int peqIndex, int qRaw) throws IOException {
		peqCommands.setOutputPeqQRaw(channel, peqIndex, qRaw);
	}

	public void setOutputPeqGainCode(DspChannel channel, int peqIndex, int gainCode) throws IOException {
		peqCommands.setOutputPeqGainCode(channel, peqIndex, gainCode);
	}

	public void setOutputPeqQ(DspChannel channel, int peqIndex, double q) throws IOException {
		peqCommands.setOutputPeqQ(channel, peqIndex, q);
	}

	public void setOutputPeqGain(DspChannel channel, int peqIndex, double gainDb) throws IOException {
		peqCommands.setOutputPeqGain(channel, peqIndex, gainDb);
	}

	public void setOutputPeqType(DspChannel channel, int peqIndex, PeqFilterType filterType) throws IOException {
		peqCommands.setOutputPeqType(channel, peqIndex, filterType);
	}

	public void setOutputPeq(DspChannel channel, int peqIndex, PeqFilterType filterType, double frequencyHz, double q,
			double gainDb) throws IOException {
		peqCommands.setOutputPeq(channel, peqIndex, filterType, frequencyHz, q, gainDb);
	}

	public void setOutputPeq(DspChannel channel, int peqIndex, PeqFilterType filterType, double frequencyHz, double q,
			double gainDb, boolean bypass) throws IOException {
		peqCommands.setOutputPeq(channel, peqIndex, filterType, frequencyHz, q, gainDb, bypass);
	}

	public void setOutputPeqBypass(DspChannel channel, int peqIndex, boolean bypass) throws IOException {
		peqCommands.setOutputPeqBypass(channel, peqIndex, bypass);
	}

	public void setInputPeq(DspChannel channel, int peqIndex, PeqFilterType filterType, double frequencyHz, double q,
			double gainDb, boolean bypass) throws IOException {
		peqCommands.setInputPeq(channel, peqIndex, filterType, frequencyHz, q, gainDb, bypass);
	}

	public void setInputPeqGain(DspChannel channel, int peqIndex, double gainDb) throws IOException {
		peqCommands.setInputPeqGain(channel, peqIndex, gainDb);
	}

	public void setInputPeqFrequency(DspChannel channel, int peqIndex, double frequencyHz) throws IOException {
		peqCommands.setInputPeqFrequency(channel, peqIndex, frequencyHz);
	}

	public void setInputPeqQ(DspChannel channel, int peqIndex, double q) throws IOException {
		peqCommands.setInputPeqQ(channel, peqIndex, q);
	}

	public void setInputPeqType(DspChannel channel, int peqIndex, PeqFilterType filterType) throws IOException {
		peqCommands.setInputPeqType(channel, peqIndex, filterType);
	}

	public void setInputPeqBypass(DspChannel channel, int peqIndex, boolean bypass) throws IOException {
		peqCommands.setInputPeqBypass(channel, peqIndex, bypass);
	}

	/**
	 * Sets all 104 FIR408 PEQ bypass flags after validating the complete command state up front.
	 * No write is sent when any band is missing gain, frequency, Q, type or bypass readback.
	 */
	public void setAllPeqBypass(boolean bypass) throws IOException {
		peqCommands.setAllPeqBypass(bypass);
	}

	public void setInputGeq(DspChannel channel, int bandIndex, double gainDb) throws IOException {
		peqCommands.setInputGeq(channel, bandIndex, gainDb);
	}

	public void setFirProcessingMode(DspChannel output, FirProcessingMode mode) throws IOException {
		firCommands.setProcessingMode(output, mode);
	}

	public void setFirGenerator(DspChannel output, FirFilterType type, FirWindowFunction window,
			double highPassFrequencyHz, double lowPassFrequencyHz, int taps) throws IOException {
		firCommands.setGenerator(output, type, window, highPassFrequencyHz, lowPassFrequencyHz, taps);
	}

	public List<byte[]> uploadExternalFir(DspChannel channel, String name, double[] coefficients) throws IOException {
		DspParameterSession session = openParameterSession();
		synchronized (firWriteLock) {
			return firCommands.uploadExternalFir(session, channel, name, coefficients, null);
		}
	}

	public String uploadVerifiedExternalFir(DspChannel channel, String name, double[] coefficients, Runnable admit) throws IOException {
		var session = openParameterSession();
		synchronized (firWriteLock) {
			firCommands.uploadExternalFir(session, channel, name, coefficients, Objects.requireNonNull(admit));
			return name.stripTrailing();
		}
	}

	public String readExternalFirName(DspChannel channel) throws IOException {
		var session = openParameterSession();
		synchronized (firWriteLock) {
			return DspFirCommands.readExternalFirName(session, channel);
		}
	}

	public FirBackupDto readExternalFir(DspChannel channel) throws IOException {
		var session = openParameterSession();
		synchronized (firWriteLock) {
			return DspFirCommands.readExternalFir(session, channel);
		}
	}

	public void setInputGate(DspChannel channel, double thresholdDb, double holdMs, double attackMs, double releaseMs)
			throws IOException {
		dynamicsCommands.setInputGate(channel, thresholdDb, holdMs, attackMs, releaseMs);
	}

	public void setInputGateThreshold(DspChannel channel, double thresholdDb) throws IOException {
		dynamicsCommands.setInputGateThreshold(channel, thresholdDb);
	}

	public void setInputGateHold(DspChannel channel, double holdMs) throws IOException {
		dynamicsCommands.setInputGateHold(channel, holdMs);
	}

	public void setInputGateAttack(DspChannel channel, double attackMs) throws IOException {
		dynamicsCommands.setInputGateAttack(channel, attackMs);
	}

	public void setInputGateRelease(DspChannel channel, double releaseMs) throws IOException {
		dynamicsCommands.setInputGateRelease(channel, releaseMs);
	}

	public void setMatrixRoute(DspChannel output, DspChannel input) throws IOException {
		matrixCommands.setRoute(output, input);
	}

	public void setMatrixRoutes(DspChannel output, java.util.Collection<DspChannel> inputs) throws IOException {
		writeMatrixRoutes(output, inputs);
	}

    public byte[] writeMatrixRoutes(DspChannel output, Collection<DspChannel> inputs) throws IOException {
        return matrixCommands.setRoutes(output, inputs);
    }

	public void setMatrixCrosspointGain(DspChannel output, DspChannel input, double db) throws IOException {
		writeMatrixCrosspointGain(output, input, db);
	}

	public byte[] writeMatrixCrosspointGain(DspChannel output, DspChannel input, double db) throws IOException {
		return matrixCommands.setCrosspointGain(output, input, db);
	}

	public void setCrossoverHighPass(DspChannel channel, double frequencyHz, CrossoverSlope slope, boolean bypass)
			throws IOException {
		writeCrossover(channel, true, frequencyHz, slope, bypass);
	}

	public void setCrossoverHighPassFrequency(DspChannel channel, double frequencyHz) throws IOException {
		writeCrossover(channel, true, frequencyHz, null, null);
	}

	public void setCrossoverHighPassSlope(DspChannel channel, CrossoverSlope slope) throws IOException {
		writeCrossover(channel, true, null, slope, null);
	}

	public void setCrossoverHighPassBypass(DspChannel channel, boolean bypass) throws IOException {
		writeCrossover(channel, true, null, null, bypass);
	}

	public void setCrossoverLowPass(DspChannel channel, double frequencyHz, CrossoverSlope slope, boolean bypass)
			throws IOException {
		writeCrossover(channel, false, frequencyHz, slope, bypass);
	}

	public void setCrossoverLowPassFrequency(DspChannel channel, double frequencyHz) throws IOException {
		writeCrossover(channel, false, frequencyHz, null, null);
	}

	public void setCrossoverLowPassSlope(DspChannel channel, CrossoverSlope slope) throws IOException {
		writeCrossover(channel, false, null, slope, null);
	}

	public void setCrossoverLowPassBypass(DspChannel channel, boolean bypass) throws IOException {
		writeCrossover(channel, false, null, null, bypass);
	}

	/**
	 * Writes a complete or partial crossover change and returns the transmitted payload.
	 * A null setting retains its current value. DSP408 V0104 and FIR408 return after verified readback.
	 */
	public byte[] writeCrossover(DspChannel channel, boolean highPass, Double frequencyHz,
			CrossoverSlope slope, Boolean bypass) throws IOException {
		return crossoverCommands.write(channel, highPass, frequencyHz, slope, bypass);
	}

    public List<DspClient.StoredChannelLink> readDsp408ChannelLinks() throws IOException {
        return openParameterSession().readDsp408ChannelLinks();
    }

    public CompactCrossoverRecord readDsp408Crossover(DspChannel channel) throws IOException {
        return crossoverCommands.readDsp408(Objects.requireNonNull(channel, "channel"));
    }

	public boolean supportsOutputCompressor(DspChannel output) {
        return output != null && output.index() >= DspChannel.OUT_1.index()
                && (supportsCompactDynamicsLan(output) || hasDsp408V0104pReadback()
                    || "DSP408 V0104".equals(deviceVersion) && library.compressorReadLocation(output) != null);
	}

	public void setCompressor(DspChannel channel, double thresholdDb, String ratioLabel, double attackMs,
			double releaseMs, double kneeDb) throws IOException {
		if (channel != null && channel.index() >= DspChannel.OUT_1.index()) {
            if (hasCompactDynamics()) {
                writeCompactOutputCompressor(channel, thresholdDb, ratioLabel, attackMs, releaseMs, kneeDb);
            } else {
			    openParameterSession().writeOutputCompressor(channel, thresholdDb, ratioLabel, attackMs, releaseMs, kneeDb);
            }
		} else {
			dynamicsCommands.setCompressor(channel, thresholdDb, ratioLabel, attackMs, releaseMs, kneeDb);
		}
	}

	public void setLimiter(DspChannel output, double thresholdDb, double attackMs, double releaseMs)
			throws IOException {
        if (hasCompactDynamics()) {
            writeCompactOutputLimiter(output, thresholdDb, attackMs, releaseMs, null);
        } else {
		    dynamicsCommands.setLimiter(openParameterSession(), output, thresholdDb, attackMs, releaseMs);
        }
	}

    public void setLimiter(DspChannel output, double thresholdDb, double attackMs, double releaseMs, double kneeDb)
            throws IOException {
        writeCompactOutputLimiter(output, thresholdDb, attackMs, releaseMs, kneeDb);
    }

	public void setLimiter(DspChannel output,
			int attackRaw,
			int releaseRaw,
			int kneeRaw,
			int thresholdRaw) throws IOException {
        if (hasCompactDynamics()) {
            writeCompactDynamics(output, CompactDynamics.Edit.full(Control.LIMITER, attackRaw, releaseRaw, kneeRaw, thresholdRaw));
        } else {
		    openParameterSession().writeLimiter(output, attackRaw, releaseRaw, kneeRaw, thresholdRaw, "tx");
        }
	}

	public void enableTestTone(double frequencyHz) throws IOException {
		setTestToneSineFrequencyRaw(DspProtocol.findNearestTestToneSineSelector(frequencyHz));
	}

	/**
	 * Legacy overload for the global generator. The output is validated and the
	 * generator command carries the frequency selector without a level field.
	 */
	public void enableTestTone(DspChannel output, double frequencyHz, double levelDb) throws IOException {
		requireOutputChannel(output);
		enableTestTone(frequencyHz);
	}

    public record StoredTestTone(int sourceRaw, int sineSelectorRaw, boolean writable) { }

    public StoredTestTone readStoredTestTone() throws IOException {
        DspClient current = requireClient();
        String firmware = reportedDeviceVersion();
        BooleanSupplier sessionCurrent = () -> isCurrentCompactSession(current, firmware);
        if ("DSP408 V0104P".equals(firmware)) {
            var settings = current.readDsp408V0104pTestTone(sessionCurrent);
            return new StoredTestTone(settings.sourceRaw(), settings.sineSelectorRaw(), false);
        }
        if ("DSP408 V0104".equals(firmware)) {
            var settings = current.readDsp408V0104TestTone(sessionCurrent);
            return new StoredTestTone(settings.sourceRaw(), settings.sineSelectorRaw(), !current.usesUsb());
        }
        var settings = current.readCompactTestTone(firmware, sessionCurrent);
        return new StoredTestTone(settings.sourceRaw(), settings.sineSelectorRaw(), true);
    }

    public DspClient.CompactTestToneSettings readCompactTestTone() throws IOException {
        DspClient current = requireClient();
        String firmware = reportedDeviceVersion();
        return current.readCompactTestTone(firmware, () -> isCurrentCompactSession(current, firmware));
    }

	public void disableTestTone() throws IOException {
		setTestToneSource("off");
	}

	public byte[] setTestToneSource(String source) throws IOException {
		int sourceIndex = DspProtocol.parseTestToneSource(source);
		// Preset recall can replace the generator settings between the read and the source write.
		synchronized (firWriteLock) {
			DspParameterSession session = openParameterSession();
            if (usesVerifiedTestTone(session.catalog().deviceVersion())) {
                return sendVerifiedTestTone(session, sourceIndex, null);
            }
			Integer selector = state.testToneState().sineFrequencyRaw();
			int currentSelector = selector != null && DspProtocol.isTestToneSineSelector(selector) ? selector : 0;
			return sendTestTone(session, DspProtocol.buildTestToneSource(sourceIndex, currentSelector));
		}
	}

	public byte[] setTestToneSineFrequencyRaw(int selector) throws IOException {
		synchronized (firWriteLock) {
			byte[] payload = DspProtocol.buildTestToneSineFrequencyRaw(selector);
            DspParameterSession session = openParameterSession();
            if (usesVerifiedTestTone(session.catalog().deviceVersion())) {
                return sendVerifiedTestTone(session, 3, selector);
            }
            return sendTestTone(session, payload);
		}
	}

    private static boolean usesVerifiedTestTone(String firmware) {
        return "DSP408 V0104".equals(firmware) || ClassicMeterOnlyProfile.forScalarVersion(firmware) != null;
    }

    private byte[] sendVerifiedTestTone(DspParameterSession session, int source, Integer selector) throws IOException {
        DspClient current;
        synchronized (lifecycleLock) {
            if (!session.isCurrent()) throw new IOException("DSP connection changed before test-tone write");
            current = client;
        }
        final byte[] payload;
        try {
            String firmware = session.catalog().deviceVersion();
            payload = "DSP408 V0104".equals(firmware)
                    ? current.writeVerifiedDsp408V0104TestTone(source, selector, session::isCurrent)
                    : current.writeVerifiedCompactTestTone(firmware, source, selector, session::isCurrent);
        } catch (IOException | RuntimeException error) {
            synchronized (lifecycleLock) {
                if (client == current && !current.isConnected()) state.testToneState().reset();
            }
            throw error;
        }
        synchronized (lifecycleLock) {
            if (!session.isCurrent()) throw new IOException("DSP connection changed after test-tone readback");
            int confirmedSelector = Byte.toUnsignedInt(payload[5]);
            synchronized (state) {
                state.markTestToneSourceFromDevice(source, DspProtocol.testToneSourceLabel(source), "readback");
                state.markTestToneSineFrequencyFromDevice(confirmedSelector,
                        DspProtocol.testToneSineFrequencyHz(confirmedSelector), "readback");
            }
        }
        return payload;
    }

	private byte[] sendTestTone(DspParameterSession session, byte[] payload) throws IOException {
		session.sendAcknowledged(payload);
		int source = Byte.toUnsignedInt(payload[4]);
		int selector = Byte.toUnsignedInt(payload[5]);
		session.publishIfCurrent(() -> {
			synchronized (state) {
				state.markTestToneSource(source, DspProtocol.testToneSourceLabel(source), "tx");
				state.markTestToneSineFrequency(selector, DspProtocol.testToneSineFrequencyHz(selector), "tx");
			}
		});
		return payload;
	}

	public void scanParameterBlocks() throws IOException {
		for (int i = 0x00; i <= library.maxParameterBlockIndex(); i++) {
			readParameterBlockPaced(i);
		}
	}

	public void scanParameterBlocks(Iterable<Integer> blockIndices) throws IOException {
		if (blockIndices == null) {
			return;
		}
		for (Integer blockIndex : blockIndices) {
			if (blockIndex == null
					|| blockIndex < 0x00
					|| blockIndex > library.maxParameterBlockIndex()) {
				continue;
			}
			readParameterBlockPaced(blockIndex);
		}
	}

	private void readParameterBlockPaced(int blockIndex) throws IOException {
		readParameterBlock(blockIndex);
	}

	private DspClient requireClient() {
        DspClient current = client;
        if (!startupReady || current == null || !current.isConnected()) {
            throw new DspNotConnectedException("Not connected. Run 'connect' first.");
        }
        return current;
	}

	private void requireVerifiedWrite(Operation operation, DspChannel channel, String label) {
		if (!library.writeCapabilities().supports(operation, channel)) {
			throw new UnsupportedDspOperationException(
					label + " write is not verified for " + channel.displayName() + " in "
							+ library.libraryType()
							+ ". Use rawhex only for an explicit unsafe protocol test."
			);
		}
	}

	private void updateDeviceVersion(String version) {
		if (isClassicMeterOnly()) {
			return;
		}
		this.deviceVersion = version;
		selectLibraryForDeviceVersion(version);
	}

	private void updateSystemInfo(byte[] payload) {
		this.lastSystemInfoPayload = payload == null ? null : Arrays.copyOf(payload, payload.length);
	}

	private DspPayloadRouter createRouter(Consumer<String> log) {
		return new DspPayloadRouter(state, log, this::updateDeviceVersion, this::updateSystemInfo, library,
				this::reportedDeviceVersion);
	}

	private String reportedDeviceVersion() {
		String version = deviceVersion;
		return INFERRED_FIR408.equals(version) ? null : version;
	}

	private void routePayload(byte[] payload) {
        if (!DspProtocol.isControllerUnitReply(payload)) return;
		if (isMiniUsb() || client != null && client.miniUsbVersion() != null) {
			if (startupReady && MiniUsbProfile.matchesMeter(payload)) {
				MiniUsbReadback.publishMeters(state, payload);
			} else if (MiniUsbProfile.matchesSystemInfo(payload)) {
				updateSystemInfo(payload);
			}
			return;
		}
		if (client != null && client.usesUsb() && DspProtocol.isHandshakeAckReply(payload)
				&& MiniUsbProfile.belongsToFamily(DspProtocol.handshakeDeviceVersion(payload))) {
			// Install Mini identity only from the completed, matched USB handshake.
			return;
		}
		if ((deviceVersion == null || deviceVersion.isBlank())
				&& LIBRARY_AUTO.equals(preferredLibraryType)
				&& payload != null
				&& payload.length == 46
				&& DspProtocol.isRuntimeMeterResponse(payload)) {
			deviceVersion = INFERRED_FIR408;
			selectLibraryForDeviceVersion("FIR408");
		}

		DspPayloadRouter currentRouter = router;
		if (currentRouter != null) {
			currentRouter.onPayload(payload);
		}
	}

	private void selectLibraryForDeviceVersion(String version) {
		if (!LIBRARY_AUTO.equals(preferredLibraryType)) {
			return;
		}
		DspLibrary selected = DspLibraryLoader.loadForDeviceVersion(version);
		if (selected.libraryType().equals(library.libraryType())) {
			return;
		}

		library = selected;
		Consumer<String> log = activeLog;
		router = createRouter(log);
		if (log != null) {
			log.accept("DSP library selected: " + library.libraryType()
					+ " blocks=00.." + String.format("%02X", library.maxParameterBlockIndex()));
		}
	}

	private DspLibrary loadPreferredLibrary() {
		return LIBRARY_FIR408.equals(preferredLibraryType)
				? DspLibraryLoader.loadFir408()
				: DspLibraryLoader.loadDefault();
	}

	private static void requireOutputChannel(DspChannel channel) {
		if (channel == null || channel.index() < 4 || channel.index() > 11) {
			throw new IllegalArgumentException("Output channel required: Out1..Out8");
		}
	}

}
