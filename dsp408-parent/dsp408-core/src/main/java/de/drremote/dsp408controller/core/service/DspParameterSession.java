package de.drremote.dsp408controller.core.service;

import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

import de.drremote.dsp408controller.core.codec.DspCodecRegistry;
import de.drremote.dsp408controller.core.library.ClassicMeterOnlyProfile;
import de.drremote.dsp408controller.core.library.MiniUsbProfile;
import de.drremote.dsp408controller.core.decode.MiniUsbReadback;
import de.drremote.dsp408controller.core.library.CompactCrossoverRecord;
import de.drremote.dsp408controller.core.library.CompactScalar;
import de.drremote.dsp408controller.core.library.DspFieldLocation;
import de.drremote.dsp408controller.core.library.MuteReadSpec;
import de.drremote.dsp408controller.core.library.PeqFieldLocation;
import de.drremote.dsp408controller.core.net.DspClient;
import de.drremote.dsp408controller.core.protocol.DspChannel;
import de.drremote.dsp408controller.core.protocol.DspProtocol;
import de.drremote.dsp408controller.core.state.DspState;

/** Binds operations to one client, library and identity. Lifecycle guards never enclose I/O. */
public final class DspParameterSession {
    static final int BLOCK_DATA_BYTES = 50;

    @FunctionalInterface
    interface CurrentGuard { boolean run(Runnable action); }

    private final DspClient client;
    private final DspParameterCatalog catalog;
    private final DspState state;
    private final Object firWriteLock;
    private final CurrentGuard guard;
    private final Consumer<Map<Integer, byte[]>> restrictedSettingsPublisher;

    DspParameterSession(DspClient client, DspParameterCatalog catalog, DspState state,
                        Object firWriteLock, CurrentGuard guard) {
        this(client, catalog, state, firWriteLock, guard, blocks -> { });
    }

    DspParameterSession(DspClient client, DspParameterCatalog catalog, DspState state,
                        Object firWriteLock, CurrentGuard guard,
                        Consumer<Map<Integer, byte[]>> restrictedSettingsPublisher) {
        this.client = client;
        this.catalog = catalog;
        this.state = state;
        this.firWriteLock = firWriteLock;
        this.guard = guard;
        this.restrictedSettingsPublisher = restrictedSettingsPublisher;
    }

    public DspParameterCatalog catalog() { return catalog; }

    public boolean isCurrent() { return guard.run(() -> { }); }

    public UsbProcessingSettings usbProcessing() {
        if (!catalog.connected() || !catalog.firmwareRecognized() || !catalog.requiresWriteVerification() || !client.supportsUsbProcessingWrites()) {
            throw new UnsupportedDspOperationException("Checked processing requires DSP408 V0104 or FIR408 V0113P USB");
        }
        return new UsbProcessingSettings(catalog.library(), catalog.deviceVersion(), client, this::isCurrent);
    }

    /** A normal return means an actual ACK. A later identity change only suppresses state publication. */
    public void write(DspChannel channel, DspParameter parameter, Object value) throws IOException {
        write(channel, parameter, value, false);
    }

    public void writeInteractive(DspChannel channel, DspParameter parameter, Object value) throws IOException {
        write(channel, parameter, value, true);
    }

    /**
     * Sends the first step of a verified write and waits for its DSP ACK.
     * The caller must read the parameter back on this session in the same transaction.
     */
    public void writeForReadback(DspChannel channel, DspParameter parameter, Object value, boolean interactive)
            throws IOException {
        if (!catalog.requiresWriteVerification()) {
            write(channel, parameter, value, interactive);
            return;
        }
        if (parameter != DspParameter.GAIN) throw new UnsupportedDspOperationException("USB requires a verified gain mapping");
        writeVerifiedUsbGain(channel, value, interactive, () -> {}, () -> {});
    }

    public DspParameterReading writeVerifiedUsbGain(DspChannel channel, Object value, boolean interactive,
                                                     Runnable beforeSend, Runnable afterAck) throws IOException {
        if (!catalog.requiresWriteVerification() || !catalog.capability(channel, DspParameter.GAIN).writable()) {
            throw new UnsupportedDspOperationException("Checked gain requires the FIR408 V0113P USB profile");
        }
        var location = catalog.readLocation(channel, DspParameter.GAIN);
        double normalized = (Double) catalog.normalize(DspParameter.GAIN, value);
        requireConnectedSession();
        Double reviewed = state.channel(channel).gainDb();
        var data = client.writeVerifiedUsbGain(location, normalized, interactive, this::isCurrent, raw -> {
            if (reviewed != null && DspCodecRegistry.gain().doubleToRaw(reviewed) != raw) {
                guard.run(() -> state.markGainFromDevice(channel, DspCodecRegistry.gain().rawToDouble(raw), "USB gain readback"));
                throw new UnsupportedDspOperationException("Stored gain changed. Review its current value before editing.");
            }
            beforeSend.run();
        }, afterAck);
        DspState.ReceivedBlock[] confirmed = new DspState.ReceivedBlock[1];
        if (!guard.run(() -> {
            state.storeBlock(location.blockIndex(), data);
            state.markGainFromDevice(channel, normalized, "USB gain readback");
            confirmed[0] = state.receivedBlock(location.blockIndex());
        })) throw stale();
        return new DspParameterReading(normalized, location.blockIndex(), confirmed[0].receiveRevision(),
                confirmed[0].observedAtEpochMs());
    }

    private void write(DspChannel channel, DspParameter parameter, Object value, boolean interactive) throws IOException {
        if (catalog.compactScalarLanProfile()) {
            writeVerifiedCompactScalar(channel, parameter, value, () -> {}, () -> {});
            return;
        }
        if (catalog.requiresWriteVerification()) {
            throw new UnsupportedDspOperationException("USB writes require fresh readback");
        }
        Object normalized = catalog.normalize(parameter, value);
        if (!catalog.capability(channel, parameter).writable()) {
            throw new UnsupportedDspOperationException("Parameter is not writable for this captured firmware profile");
        }
        requireCurrent();
        try {
            switch (parameter) {
                case GAIN -> send(DspProtocol.buildGain(channel.index(), (Double) normalized), interactive);
                case MUTE -> send(DspProtocol.buildMute(channel.index(), (Boolean) normalized), interactive);
                case PHASE -> send(DspProtocol.buildPhase(channel.index(), (Boolean) normalized), interactive);
                case DELAY -> send(DspProtocol.buildDelay(channel.index(), (Double) normalized), interactive);
            }
        } catch (CancellationException superseded) {
            throw superseded;
        } catch (IllegalStateException error) {
            throw new IOException("Captured DSP connection is no longer available", error);
        }
        guard.run(() -> publishWrite(channel, parameter, normalized));
    }

    /** Sends a legacy gain write with its usual quantization and mirrors the acknowledged value. */
    public void writeGainAndUpdateCache(DspChannel channel, double db, String source) throws IOException {
        if (catalog.compactScalarLanProfile()) {
            writeVerifiedCompactScalar(channel, DspParameter.GAIN, db, () -> {}, () -> {});
            return;
        }
        requireConnectedSession();
        var gain = DspCodecRegistry.gain();
        int raw = gain.doubleToRaw(db);
        double normalized = gain.rawToDouble(raw);
        client.setGain(channel, normalized);
        guard.run(() -> {
            state.markGain(channel, normalized, source);
            DspFieldLocation location = catalog.readLocation(channel, DspParameter.GAIN);
            if (location != null) {
                state.patchCachedBlockUInt16LE(location.blockIndex(), location.dataOffset(), raw);
            }
        });
    }

    public DspParameterReading writeVerifiedCompactScalar(DspChannel channel, DspParameter parameter, Object requested,
                                                          Runnable beforeSend, Runnable afterAck) throws IOException {
        if (!catalog.supportsCompactScalar(channel, parameter)) {
            throw new UnsupportedDspOperationException("The selected compact LAN parameter is unavailable");
        }
        requireConnectedSession();
        var scalar = CompactScalar.valueOf(parameter.name());
        Object normalized = catalog.normalize(parameter, requested);
        int value = scalar.encode(normalized, requested);
        var reply = client.writeVerifiedCompactScalar(catalog.deviceVersion(), channel, scalar, value, this::isCurrent,
                beforeSend, afterAck);
        return publishCompactReading(channel, scalar, reply);
    }

    private DspParameterReading publishCompactReading(DspChannel channel, CompactScalar scalar,
                                                       DspClient.CompactScalarReadback reply) throws IOException {
        if (!guard.run(() -> publishCompactScalar(state, channel, scalar, reply.value()))) throw stale();
        return new DspParameterReading(scalar.decode(reply.value()), reply.block(), reply.revision(), reply.observedAtEpochMs());
    }

    static void publishCompactScalars(DspState state, ClassicMeterOnlyProfile profile, Map<Integer, byte[]> blocks) {
        int size = ClassicMeterOnlyProfile.BLOCK_DATA_SIZE;
        for (var channel : profile.channels()) {
            for (var scalar : CompactScalar.values()) {
                int address = scalar.address(profile, channel);
                byte[] data = blocks.get(address / size);
                if (data == null) continue;
                int value = CompactCrossoverRecord.readWord(data, address % size);
                if (scalar == CompactScalar.MUTE) {
                    int index = channel.index() < DspChannel.OUT_1.index() ? channel.index()
                            : channel.index() - DspChannel.OUT_1.index();
                    value = (value >>> index) & 1;
                }
                if (scalar.valid(value)) publishCompactScalar(state, channel, scalar, value);
            }
        }
    }

    private static void publishCompactScalar(DspState state, DspChannel channel, CompactScalar scalar, int value) {
        String source = "matched compact settings block";
        switch (scalar) {
            case GAIN -> state.markGainFromDevice(channel, (Double) scalar.decode(value), source);
            case MUTE -> state.markMutedFromDevice(channel, (Boolean) scalar.decode(value), source);
            case DELAY -> state.markDelayFromDevice(channel, (Double) scalar.decode(value), source);
        }
    }

    /** Returns the exact limiter payload acknowledged by the captured connection. */
    public byte[] writeLimiter(DspChannel output, int attackRaw, int releaseRaw, int kneeRaw, int thresholdRaw,
                               String source) throws IOException {
        synchronized (firWriteLock) {
            return writeLimiterUsingCurrentPreset(output, attackRaw, releaseRaw, kneeRaw, thresholdRaw, source);
        }
    }

    /** Updates FIR408 limiter timing and threshold while retaining the preset's ratio and knee words. */
    public byte[] writeFirLimiterKeepingKnee(DspChannel output, int attackRaw, int releaseRaw, int thresholdRaw,
                                            String source) throws IOException {
        synchronized (firWriteLock) {
            return writeLimiterUsingCurrentPreset(output, attackRaw, releaseRaw, null, thresholdRaw, source);
        }
    }

    private byte[] writeLimiterUsingCurrentPreset(DspChannel output, int attackRaw, int releaseRaw, Integer kneeRaw,
                                                  int thresholdRaw, String source) throws IOException {
        requireConnectedSession();
        var library = catalog.library();
        boolean fir = library.hasFirFeatures();
        var location = library.limiterReadLocation(output);
        int encodedKnee;
        byte[] payload;
        if (fir) {
            PeqFieldLocation ratio = location == null ? null : location.ratio();
            if (ratio == null) {
                throw new UnsupportedDspOperationException("FIR408 limiter ratio location is unavailable");
            }
            int ratioRaw = readLimiterWord(ratio);
            encodedKnee = kneeRaw == null ? readLimiterWord(location.knee()) : Math.clamp(kneeRaw, 0, 12);
            payload = DspProtocol.buildFirLimiter(output, ratioRaw, attackRaw, releaseRaw, encodedKnee, thresholdRaw);
            sendAcknowledged(payload);
        } else {
            if (kneeRaw == null) {
                throw new UnsupportedDspOperationException("Limiter preset preservation requires FIR408");
            }
            encodedKnee = kneeRaw;
            payload = client.setLimiter(output, attackRaw, releaseRaw, encodedKnee, thresholdRaw, false);
        }
        guard.run(() -> {
            state.markLimiter(output, DspCodecRegistry.rawToDynamicsTimeMs(attackRaw),
                    DspCodecRegistry.rawToDynamicsTimeMs(releaseRaw), encodedKnee,
                    DspCodecRegistry.rawToDynamicsThresholdDb(thresholdRaw), source);
            if (location != null) {
                patchCachedWord(location.attack(), attackRaw);
                patchCachedWord(location.release(), releaseRaw);
                patchCachedWord(location.knee(), encodedKnee);
                patchCachedWord(location.threshold(), thresholdRaw);
            }
        });
        return payload;
    }

    private int readLimiterWord(PeqFieldLocation field) throws IOException {
        int blockIndex = field.blockIndex();
        int offset = field.dataOffset();
        byte[] block = state.getBlock(blockIndex);
        if (block == null || block.length < offset + 2) {
            block = readFreshRecord(blockIndex * BLOCK_DATA_BYTES + offset, 2);
            offset = 0;
        }
        return Byte.toUnsignedInt(block[offset]) | (Byte.toUnsignedInt(block[offset + 1]) << 8);
    }

    public byte[] writeOutputCompressor(DspChannel output, double thresholdDb, String ratioLabel,
                                        double attackMs, double releaseMs, double kneeDb) throws IOException {
        var library = catalog.library();
        var location = library.compressorReadLocation(output);
        if (!catalog.firmwareRecognized() || library.hasFirFeatures() || location == null
                || output.index() < DspChannel.OUT_1.index()) {
            throw new UnsupportedDspOperationException("Output compressor requires a supported DSP408 V0104 output");
        }
        if (!Double.isFinite(thresholdDb) || !Double.isFinite(attackMs)
                || !Double.isFinite(releaseMs) || !Double.isFinite(kneeDb)) {
            throw new IllegalArgumentException("Compressor threshold, attack, release and knee must be finite");
        }
        int ratio = DspProtocol.compressorRatioLabelToRaw(ratioLabel);
        int attack = DspCodecRegistry.dynamicsTimeMsToRaw(attackMs, 1.0, 999.0);
        int release = DspCodecRegistry.dynamicsTimeMsToRaw(releaseMs, 10.0, 3000.0);
        int knee = DspCodecRegistry.wholeDbKnee(kneeDb);
        int threshold = DspCodecRegistry.dynamicsThresholdDbToRaw(thresholdDb, -90.0, 20.0);
        byte[] payload = DspProtocol.buildCompressor(output, ratio, attack, release, knee, threshold);

        sendAcknowledged(payload);
        guard.run(() -> {
            synchronized (state) {
                state.markOutputCompressor(output, ratio, library.compressorRatioName(ratio),
                        DspCodecRegistry.rawToDynamicsTimeMs(attack), DspCodecRegistry.rawToDynamicsTimeMs(release),
                        knee, DspCodecRegistry.rawToDynamicsThresholdDb(threshold), "tx", false);
                patchCachedWord(location.ratio(), ratio);
                patchCachedWord(location.attack(), attack);
                patchCachedWord(location.release(), release);
                patchCachedWord(location.knee(), knee);
                patchCachedWord(location.threshold(), threshold);
            }
        });
        return payload;
    }

    private void patchCachedWord(PeqFieldLocation field, int raw) {
        state.patchCachedBlockUInt16LE(field.blockIndex(), field.dataOffset(), raw);
    }

    void loadPreset(int presetIndex) throws IOException {
        requireConnectedSession();
        sendAcknowledged(DspProtocol.loadPreset(presetIndex, catalog.deviceVersion()));
        boolean v0104 = catalog.firmwareRecognized() && "DSP408 V0104".equals(catalog.deviceVersion());
        if (v0104 || catalog.library().hasFirFeatures()) {
            guard.run(state::clearCachedBlocks);
        }
        if (v0104) {
            requireCurrent();
            int active = client.readDsp408ActivePresetSlot();
            requireCurrent();
            if (active != presetIndex) {
                throw new IOException("DSP408 active preset is " + presetLabel(active)
                        + ", expected " + presetLabel(presetIndex) + ".");
            }
        }
    }

    private static String presetLabel(int slot) {
        return slot == 0 ? "F00" : String.format(Locale.ROOT, "U%02d", slot);
    }

    public DspClient.UsbPresetDirectory readUsbPresetDirectory() throws IOException {
        synchronized (firWriteLock) {
            requireConnectedSession();
            var directory = client.readUsbPresetDirectory(this::isCurrent);
            requireCurrent();
            return directory;
        }
    }

    public void recallUsbPreset(int slot, String previousName, Runnable beforeMutation) throws IOException {
        mutateUsbPreset(beforeMutation, start -> client.recallUsbPreset(slot, previousName, this::isCurrent, start));
    }

    public String storeUsbPreset(int slot, String name, String previousName, Runnable beforeMutation) throws IOException {
        return mutateUsbPreset(beforeMutation, start -> client.storeUsbPreset(slot, name, previousName, this::isCurrent, start));
    }

    @FunctionalInterface
    private interface UsbPresetMutation { DspClient.UsbPresetReadback run(Runnable beforeMutation) throws IOException; }

    private String mutateUsbPreset(Runnable beforeMutation, UsbPresetMutation mutation) throws IOException {
        synchronized (firWriteLock) {
            requireConnectedSession();
            boolean restricted = ClassicMeterOnlyProfile.forVersion(catalog.deviceVersion()) != null;
            var attempted = new AtomicBoolean();
            try {
                var readback = mutation.run(() -> {
                    beforeMutation.run();
                    attempted.set(true);
                });
                if (!guard.run(() -> {
                    if (catalog.miniUsbProfile() && !MiniUsbReadback.publishConfiguration(state, readback.blocks())) {
                        throw new IllegalStateException("Invalid verified Mini configuration");
                    }
                    if (restricted) {
                        state.storeBlock(0, readback.blocks().get(0));
                        restrictedSettingsPublisher.accept(readback.blocks());
                    }
                })) throw stale();
                return readback.name();
            } catch (IOException | RuntimeException error) {
                if (attempted.get() && (catalog.miniUsbProfile() || restricted)) {
                    guard.run(() -> {
                        state.reset();
                        if (restricted) restrictedSettingsPublisher.accept(Map.of());
                    });
                }
                throw error;
            }
        }
    }

    String storeDsp408PresetAndReadName(int userSlot, String name) throws IOException {
        requireConnectedSession();
        if (!catalog.firmwareRecognized() || !"DSP408 V0104".equals(catalog.deviceVersion())) {
            throw new UnsupportedDspOperationException("Verified preset directory storage requires DSP408 V0104");
        }
        String readback = client.storeDsp408PresetAndReadName(userSlot, name);
        requireCurrent();
        return readback;
    }

    public String storeFir408PresetAndReadName(int userSlot, String name) throws IOException {
        synchronized (firWriteLock) {
            requireConnectedSession();
            if (!catalog.firmwareRecognized() || !"FIR408 V0113P".equals(catalog.deviceVersion())) {
                throw new UnsupportedDspOperationException("Verified preset directory storage requires FIR408 V0113P");
            }
            String readback = client.storeFir408PresetAndReadName(userSlot, name, this::isCurrent);
            requireCurrent();
            return readback;
        }
    }

    public DspParameterReading readBack(DspChannel channel, DspParameter parameter) throws IOException {
        return readBack(channel, parameter, false);
    }

    public DspParameterReading readBackInteractive(DspChannel channel, DspParameter parameter) throws IOException {
        return readBack(channel, parameter, true);
    }

    private DspParameterReading readBack(DspChannel channel, DspParameter parameter, boolean interactive) throws IOException {
        if (catalog.supportsCompactScalar(channel, parameter)) {
            requireConnectedSession();
            var scalar = CompactScalar.valueOf(parameter.name());
            return publishCompactReading(channel, scalar, client.readCompactScalar(catalog.deviceVersion(), channel, scalar,
                    this::isCurrent));
        }
        DspParameterCapability capability = catalog.capability(channel, parameter);
        if (!capability.readbackSupported()) {
            throw new UnsupportedDspOperationException("Readback mapping is not confirmed for this captured firmware and channel");
        }
        if (catalog.miniUsbProfile()) {
            return readMiniScalar(channel, parameter);
        }
        DspFieldLocation location = parameter == DspParameter.MUTE ? null : catalog.readLocation(channel, parameter);
        MuteReadSpec mute = catalog.library().muteReadSpec();
        int block = parameter == DspParameter.MUTE ? mute.blockIndex() : location.blockIndex();
        DspState.ReceivedBlock snapshot = readFreshBlock(block, interactive);
        byte[] data = snapshot.data();
        if (catalog.requiresWriteVerification() && capability.writable() && data.length != BLOCK_DATA_BYTES) {
            throw new IOException("USB gain readback requires a complete 50-byte FIR408 block");
        }
        Object value = decode(channel, parameter, location, mute, data);
        return new DspParameterReading(value, block, snapshot.receiveRevision(), snapshot.observedAtEpochMs());
    }

    private DspParameterReading readMiniScalar(DspChannel channel, DspParameter parameter) throws IOException {
        requireConnectedSession();
        int gain = MiniUsbProfile.gainAddress(channel);
        int address = switch (parameter) {
            case GAIN -> gain;
            case MUTE -> MiniUsbProfile.muteWordAddress(channel);
            case PHASE -> gain + 2;
            case DELAY -> gain + 4;
        };
        int block = address / MiniUsbProfile.BLOCK_DATA_SIZE;
        DspParameterReading[] reading = new DspParameterReading[1];
        if (!guard.run(() -> {
            var snapshot = state.receivedBlock(block);
            var row = state.channel(channel);
            Object value = switch (parameter) {
                case GAIN -> row.gainConfirmedFromDevice() ? row.gainDb() : null;
                case MUTE -> row.muteConfirmedFromDevice() ? row.muted() : null;
                case PHASE -> row.phaseConfirmedFromDevice() ? row.phaseInverted() : null;
                case DELAY -> row.delayConfirmedFromDevice() ? row.delayMs() : null;
            };
            if (value != null && snapshot != null) {
                reading[0] = new DspParameterReading(value, block, snapshot.receiveRevision(), snapshot.observedAtEpochMs());
            }
        })) throw stale();
        if (reading[0] == null) throw new IOException("No confirmed Mini USB value in the configuration snapshot");
        return reading[0];
    }

    private DspState.ReceivedBlock readFreshBlock(int block, boolean interactive) throws IOException {
        long[] before = new long[1];
        if (!guard.run(() -> before[0] = state.blockRevision(block))) throw stale();
        try {
            if (interactive) {
                if (!client.sendPayloadInteractive(DspProtocol.readParameterBlock(block))) {
                    throw new IOException("DSP readback was cancelled before transmission");
                }
            } else {
                client.readParameterBlock(block);
            }
        } catch (IllegalStateException error) {
            throw new IOException("Captured DSP connection is no longer available", error);
        }
        DspState.ReceivedBlock[] received = new DspState.ReceivedBlock[1];
        if (!guard.run(() -> received[0] = state.receivedBlock(block))) throw stale();
        DspState.ReceivedBlock snapshot = received[0];
        if (snapshot == null || snapshot.receiveRevision() <= before[0]) {
            throw new IOException("Readback did not produce a fresh receive revision");
        }
        return snapshot;
    }

    public String readChannelName(DspChannel channel) throws IOException {
        requireConnectedSession();
        if (catalog.miniUsbProfile()) {
            return readMiniChannelName(channel);
        }
        Integer address = catalog.library().channelNameAddress(channel);
        if (!catalog.firmwareRecognized() || address == null) {
            throw new UnsupportedDspOperationException("No confirmed channel name mapping on this firmware");
        }
        byte[] bytes = readFreshRecord(address, 8, true);
        int length = 0;
        while (length < bytes.length && bytes[length] != 0) {
            if (bytes[length] < 0x20 || bytes[length] > 0x7e) throw new IOException("Invalid stored channel name");
            length++;
        }
        return new String(bytes, 0, length, java.nio.charset.StandardCharsets.US_ASCII);
    }

    private String readMiniChannelName(DspChannel channel) throws IOException {
        if (!MiniUsbProfile.channels().contains(channel)) {
            throw new UnsupportedDspOperationException("No channel name on this Mini channel");
        }
        int address = MiniUsbProfile.nameAddress(channel);
        int block = address / MiniUsbProfile.BLOCK_DATA_SIZE;
        DspState.ReceivedBlock[] received = new DspState.ReceivedBlock[1];
        if (!guard.run(() -> received[0] = state.receivedBlock(block))) throw stale();
        if (received[0] == null) throw new IOException("No Mini USB channel name in the configuration snapshot");
        byte[] data = received[0].data();
        int start = address % MiniUsbProfile.BLOCK_DATA_SIZE;
        var name = new StringBuilder(8);
        for (int index = start; index < start + 8 && data[index] != 0; index++) {
            int value = Byte.toUnsignedInt(data[index]);
            name.append(value >= 0x20 && value <= 0x7e ? (char) value : '?');
        }
        return name.toString();
    }

    public byte[] renameChannel(DspChannel channel, String expectedName, String name) throws IOException {
        if (catalog.requiresWriteVerification() || !catalog.firmwareRecognized()) {
            throw new UnsupportedDspOperationException("Verified channel names require a supported LAN connection");
        }
        byte[] payload = DspProtocol.buildChannelName(channel, name);
        synchronized (firWriteLock) {
            if (!readChannelName(channel).equals(expectedName)) throw new IllegalStateException("Channel name changed");
            sendAcknowledged(payload);
            if (!readChannelName(channel).equals(name)) throw new IOException("Channel name readback mismatch");
            return payload;
        }
    }

    byte[] readFreshRecord(int address, int length) throws IOException {
        return readFreshRecord(address, length, false);
    }

    public DspClient.LinkEditPlan planChannelLinkEdit(String operation, List<String> channels) throws IOException {
        synchronized (firWriteLock) {
            requireConnectedSession();
            requireLinkEditLibrary();
            return client.planChannelLinkEdit(operation, channels, this::isCurrent);
        }
    }

    public List<DspClient.StoredChannelLink> applyChannelLinkEdit(DspClient.LinkEditPlan plan) throws IOException {
        synchronized (firWriteLock) {
            requireConnectedSession();
            requireLinkEditLibrary();
            var readback = client.applyChannelLinkEditWithReadback(plan, this::isCurrent);
            if (catalog.miniUsbProfile() && !guard.run(() -> {
                if (!MiniUsbReadback.publishConfiguration(state, readback.blocks())) {
                    throw new IllegalStateException("Invalid verified Mini configuration");
                }
            })) throw stale();
            return readback.links();
        }
    }

    private void requireLinkEditLibrary() {
        if (!catalog.channelLinksWritable()) {
            throw new UnsupportedDspOperationException("Link edits require a supported LAN profile or a verified Mini USB endpoint");
        }
    }

    List<DspClient.StoredChannelLink> readDsp408ChannelLinks() throws IOException {
        synchronized (firWriteLock) {
            requireConnectedSession();
            if (!catalog.miniUsbProfile()
                    && !DspClient.supportsChannelLinkReadback(catalog.deviceVersion(), catalog.library().hasFirFeatures())) {
                throw new UnsupportedDspOperationException("Channel link readback unavailable for this firmware and library");
            }
            return client.readDsp408ChannelLinks(this::isCurrent);
        }
    }

    CompactCrossoverRecord readDsp408Crossover(DspChannel channel) throws IOException {
        synchronized (firWriteLock) {
            requireConnectedSession();
            if (catalog.library().hasFirFeatures()) {
                throw new UnsupportedDspOperationException("Crossover readback requires the ordinary DSP408 library");
            }
            return client.readDsp408Crossover(catalog.deviceVersion(), channel, this::isCurrent);
        }
    }

    DspClient.CrossoverWrite writeVerifiedDsp408V0104Crossover(DspChannel channel, boolean highPass,
                                                               UnaryOperator<CompactCrossoverRecord.Filter> edit)
            throws IOException {
        synchronized (firWriteLock) {
            requireConnectedSession();
            return client.writeVerifiedDsp408V0104Crossover(channel, highPass, edit, this::isCurrent);
        }
    }

    List<DspClient.StoredChannelLink> readFir408CrossoverLinks() throws IOException {
        requireConnectedSession();
        return client.readFir408CrossoverLinks(this::isCurrent);
    }

    byte[] readFreshFirCrossoverRecord(int address, int length) throws IOException {
        return readFreshRecord(address, length, true);
    }

    private byte[] readFreshRecord(int address, int length, boolean requireFullBlock) throws IOException {
        byte[] record = new byte[length];
        int position = 0;
        while (position < record.length) {
            int absolute = address + position;
            int offset = absolute % BLOCK_DATA_BYTES;
            int count = Math.min(record.length - position, BLOCK_DATA_BYTES - offset);
            requireCurrent();
            final byte[] block;
            try {
                int blockIndex = absolute / BLOCK_DATA_BYTES;
                block = requireFullBlock ? client.readFullParameterBlockData(blockIndex)
                        : client.readParameterBlockData(blockIndex);
            } catch (IllegalStateException error) {
                throw new IOException("Captured DSP connection is no longer available", error);
            }
            requireCurrent();
            requireLength(block, offset, count);
            System.arraycopy(block, offset, record, position, count);
            position += count;
        }
        return record;
    }

    byte[] readFirWindow(int window) throws IOException {
        requireCurrent();
        final byte[] coefficients;
        try {
            coefficients = client.readFirWindow(window);
        } catch (IllegalStateException error) {
            throw new IOException("Captured DSP connection is no longer available", error);
        }
        requireCurrent();
        return coefficients;
    }

    byte[] writeVerifiedCompactCrossover(DspChannel channel, boolean highPass, CompactCrossoverRecord expected,
                                         CompactCrossoverRecord.Filter target) throws IOException {
        requireConnectedSession();
        return client.writeVerifiedCompactCrossover(catalog.deviceVersion(), channel, highPass, expected, target,
                this::isCurrent);
    }

    void sendAcknowledged(byte[] payload) throws IOException {
        requireCurrent();
        send(payload, false);
    }

    void publishIfCurrent(Runnable action) {
        guard.run(action);
    }

    private Object decode(DspChannel channel, DspParameter parameter, DspFieldLocation location,
            MuteReadSpec mute, byte[] data) throws IOException {
        if (parameter == DspParameter.MUTE) {
            boolean input = channel.index() < 4;
            int offset = input ? mute.inputDataOffset() : mute.outputDataOffset();
            requireLength(data, offset, mute.maskByteWidth());
            return (data[offset] & (1 << (input ? channel.index() : channel.index() - 4))) != 0;
        }
        int offset = location.dataOffset();
        requireLength(data, offset, 2);
        int raw = (data[offset] & 255) | ((data[offset + 1] & 255) << 8);
        return switch (parameter) {
            case GAIN -> {
                if (raw > 400) throw new IOException("Gain readback is outside the known raw range");
                yield DspCodecRegistry.gain().rawToDouble(raw);
            }
            case DELAY -> {
                if (raw > 65280) throw new IOException("Delay readback is outside the known raw range");
                yield DspCodecRegistry.delayMs().rawToDouble(raw);
            }
            case PHASE -> {
                if (raw > 1 && !"DSP408 V0104".equals(catalog.deviceVersion())) {
                    throw new IOException("Phase readback is outside the known raw states");
                }
                yield raw != 0;
            }
            case MUTE -> throw new AssertionError("Mute uses a mask");
        };
    }

    private void send(byte[] payload, boolean interactive) throws IOException {
        boolean acknowledged = interactive ? client.sendPayloadInteractive(payload) : client.sendPayload(payload);
        if (!acknowledged) throw new CancellationException("DSP write was superseded before transmission");
    }

    private void publishWrite(DspChannel channel, DspParameter parameter, Object value) {
        switch (parameter) {
            case GAIN -> state.markGain(channel, (Double) value, "tx");
            case MUTE -> {
                state.markMuted(channel, (Boolean) value, "tx");
                MuteReadSpec spec = catalog.library().muteReadSpec();
                if (spec != null) {
                    boolean input = channel.index() < 4;
                    int bit = input ? channel.index() : channel.index() - 4;
                    state.patchCachedBlockBit(spec.blockIndex(),
                            input ? spec.inputDataOffset() : spec.outputDataOffset(), 1 << bit, (Boolean) value);
                }
            }
            case PHASE -> state.markPhase(channel, (Boolean) value, "tx");
            case DELAY -> state.markDelay(channel, (Double) value, "tx");
        }
    }

    private void requireConnectedSession() throws IOException {
        if (!catalog.connected()) {
            throw new DspNotConnectedException("Not connected to DSP");
        }
        requireCurrent();
    }

    private void requireCurrent() throws IOException {
        if (!isCurrent()) throw stale();
    }

    private static IOException stale() { return new IOException("DSP parameter session is no longer current"); }

    private static void requireLength(byte[] data, int offset, int width) throws IOException {
        if (data == null || offset < 0 || data.length < offset + width) {
            throw new IOException("Fresh parameter block is too short for the confirmed readback mapping");
        }
    }
}
