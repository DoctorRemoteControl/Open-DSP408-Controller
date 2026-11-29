package de.drremote.dsp408controller.core.service;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.function.Supplier;

import de.drremote.dsp408controller.core.codec.DspCodecRegistry;
import de.drremote.dsp408controller.core.decode.CrossoverBlockDecoder;
import de.drremote.dsp408controller.core.library.ClassicMeterOnlyProfile;
import de.drremote.dsp408controller.core.library.CompactCrossoverRecord;
import de.drremote.dsp408controller.core.library.DspLibrary;
import de.drremote.dsp408controller.core.library.DspWriteCapabilities.Operation;
import de.drremote.dsp408controller.core.protocol.CrossoverSlope;
import de.drremote.dsp408controller.core.protocol.DspChannel;
import de.drremote.dsp408controller.core.protocol.DspProtocol;
import de.drremote.dsp408controller.core.state.CrossoverFilterState;
import de.drremote.dsp408controller.core.state.DspState;

/** Owns high-pass and low-pass crossover readback and writes. */
final class DspCrossoverCommands {
    private static final int FIR_RECORD_BYTES = 8;
    private static final int FIR_FREQUENCY_MAX = 300;
    private static final int FIR_MODE_MAX = 20;
    private static final int FIR_EDITOR_Q_MAX = 36;

    private final DspState state;
    private final Supplier<DspParameterSession> sessionSupplier;

    DspCrossoverCommands(DspState state, Supplier<DspParameterSession> sessionSupplier) {
        this.state = state;
        this.sessionSupplier = sessionSupplier;
    }

    synchronized CompactCrossoverRecord readDsp408(DspChannel channel) throws IOException {
        var session = sessionSupplier.get();
        var catalog = session.catalog();
        if (catalog.firmwareRecognized() && catalog.library().hasFirFeatures()) {
            int address = firRecordOffset(catalog.library(), channel);
            return CompactCrossoverRecord.read(session.readFreshFirCrossoverRecord(address, FIR_RECORD_BYTES), 0);
        }
        var record = session.readDsp408Crossover(channel);
        if (ClassicMeterOnlyProfile.forScalarVersion(session.catalog().deviceVersion()) != null) {
            session.publishIfCurrent(() -> CrossoverBlockDecoder.publishCompact(state, channel, record,
                    "compact crossover readback"));
        }
        return record;
    }

    synchronized byte[] write(DspChannel channel, boolean highPass, Double frequencyHz,
                              CrossoverSlope slope, Boolean bypass) throws IOException {
        if (channel == null) {
            throw new IllegalArgumentException("Channel required: InA..InD or Out1..Out8");
        }
        if (frequencyHz == null && slope == null && bypass == null) {
            throw new IllegalArgumentException("A crossover change is required");
        }
        if (frequencyHz != null && !Double.isFinite(frequencyHz)) {
            throw new IllegalArgumentException("Crossover frequency must be finite");
        }
        String label = highPass ? "High-pass crossover" : "Low-pass crossover";
        Operation operation = highPass ? Operation.CROSSOVER_HIGH_PASS : Operation.CROSSOVER_LOW_PASS;
        DspParameterSession session = sessionSupplier.get();
        var catalog = session.catalog();
        var profile = ClassicMeterOnlyProfile.forVersion(catalog.deviceVersion());
        if (profile != null && !profile.crossoverBlocks().isEmpty()) {
            if (!profile.channels().contains(channel) || catalog.requiresWriteVerification()) {
                throw new UnsupportedDspOperationException("Compact crossover writes require a supported LAN channel");
            }
            return writeCompact(session, channel, highPass, frequencyHz, slope, bypass);
        }
        if (!catalog.library().writeCapabilities().supports(operation, channel)) {
            throw new UnsupportedDspOperationException(label + " write is not verified for "
                    + channel.displayName() + " in " + catalog.libraryType());
        }
        if (!catalog.connected()) {
            throw new DspNotConnectedException("Not connected. Run 'connect' first.");
        }
        String firmware = catalog.deviceVersion();
        if (catalog.library().hasFirFeatures() || (firmware != null && firmware.startsWith("FIR408"))) {
            if (!catalog.firmwareRecognized()) {
                throw new UnsupportedDspOperationException(label + " requires the verified FIR408 firmware and library");
            }
            return writeFir(session, channel, highPass, frequencyHz, slope, bypass);
        }
        if ("DSP408 V0104".equals(firmware)) {
            return writeV0104(session, channel, highPass, frequencyHz, slope, bypass);
        }
        if ("DSP408 V0104P".equals(firmware)) {
            throw new UnsupportedDspOperationException("DSP408 V0104P crossover settings are read-only");
        }
        return writeClassic(session, channel, highPass, frequencyHz, slope, bypass);
    }

    private byte[] writeCompact(DspParameterSession session, DspChannel channel, boolean highPass,
                                Double frequencyHz, CrossoverSlope slope, Boolean bypass) throws IOException {
        var codec = DspCodecRegistry.v0104CrossoverFrequency();
        if (frequencyHz != null && (frequencyHz < codec.rawToDouble(0) || frequencyHz > 20160.0)) {
            throw new IllegalArgumentException("Crossover frequency is outside the editor range");
        }
        CompactCrossoverRecord expected;
        synchronized (state) {
            expected = new CompactCrossoverRecord(
                    confirmedCompactFilter(filterState(channel, true)), confirmedCompactFilter(filterState(channel, false)));
        }
        var previous = expected.filter(highPass);
        boolean targetBypass = bypass == null ? previous.mode() == 0 : bypass;
        int mode = targetBypass ? 0 : slope != null ? slope.rawValue() : previous.mode();
        if ((!targetBypass && mode == 0) || (bypass == null && targetBypass && slope != null)) {
            throw new IllegalArgumentException("Select an active slope and clear bypass in the same crossover edit");
        }
        int frequency = frequencyHz == null ? previous.frequency() : codec.doubleToRaw(frequencyHz);
        var target = new CompactCrossoverRecord.Filter(frequency, mode);
        byte[] payload = session.writeVerifiedCompactCrossover(channel, highPass, expected, target);
        session.publishIfCurrent(() -> CrossoverBlockDecoder.publishCompact(state, channel,
                expected.withFilter(highPass, target), "verified compact crossover readback"));
        return payload;
    }

    private static CompactCrossoverRecord.Filter confirmedCompactFilter(CrossoverFilterState filter) {
        Double frequency = filter.frequencyHz();
        Boolean bypass = filter.bypass();
        CrossoverSlope slope = filter.slope();
        if (frequency == null || bypass == null || (!bypass && slope == null)
                || !filter.frequencyConfirmedFromDevice() || !filter.bypassConfirmedFromDevice()) {
            throw new IllegalStateException("Both compact crossover filters must have confirmed settings before editing");
        }
        return new CompactCrossoverRecord.Filter(DspCodecRegistry.v0104CrossoverFrequency().doubleToRaw(frequency),
                bypass ? 0 : slope.rawValue());
    }

    private byte[] writeV0104(DspParameterSession session, DspChannel channel, boolean highPass,
                               Double frequencyHz, CrossoverSlope slope, Boolean bypass) throws IOException {
        if (frequencyHz != null && Boolean.FALSE.equals(bypass) && slope == null) {
            throw new IllegalArgumentException("Crossover slope is required when bypass is off");
        }
        var codec = DspCodecRegistry.v0104CrossoverFrequency();
        var result = session.writeVerifiedDsp408V0104Crossover(channel, highPass, previous -> {
            int frequency = frequencyHz == null ? previous.frequency() : codec.doubleToRaw(frequencyHz);
            boolean targetBypass = bypass == null ? previous.mode() == 0 : bypass;
            if (targetBypass) return new CompactCrossoverRecord.Filter(frequency, 0);
            if (slope != null) return new CompactCrossoverRecord.Filter(frequency, slope.rawValue());
            if (previous.mode() != 0) return new CompactCrossoverRecord.Filter(frequency, previous.mode());
            CrossoverSlope remembered = filterState(channel, highPass).slope();
            return new CompactCrossoverRecord.Filter(frequency,
                    (remembered == null ? CrossoverSlope.LR_48 : remembered).rawValue());
        });
        session.publishIfCurrent(() -> {
            String source = "verified DSP408 V0104 crossover readback";
            var hp = result.after().highPass();
            var lp = result.after().lowPass();
            state.markCrossoverHighPassFromDevice(channel, codec.rawToDouble(hp.frequency()),
                    hp.mode() == 0 ? null : CrossoverSlope.fromRaw(hp.mode()), hp.mode() == 0, source);
            state.markCrossoverLowPassFromDevice(channel, codec.rawToDouble(lp.frequency()),
                    lp.mode() == 0 ? null : CrossoverSlope.fromRaw(lp.mode()), lp.mode() == 0, source);
            if (result.after().filter(highPass).mode() == 0) {
                int previousMode = result.before().filter(highPass).mode();
                CrossoverSlope preferred = slope != null ? slope
                        : previousMode == 0 ? null : CrossoverSlope.fromRaw(previousMode);
                if (preferred != null) {
                    filterState(channel, highPass).updateSlope(preferred, "remembered while bypassed", false);
                }
            }
        });
        return result.payload();
    }

    private byte[] writeClassic(DspParameterSession session, DspChannel channel, boolean highPass,
                                Double frequencyHz, CrossoverSlope slope, Boolean bypass) throws IOException {
        if (frequencyHz == null || bypass == null) {
            CrossoverFilterState existing = filterState(channel, highPass);
            if (frequencyHz == null) frequencyHz = existing.frequencyHz();
            if (bypass == null) bypass = existing.bypass();
            if (Boolean.FALSE.equals(bypass) && slope == null) {
                slope = existing.slope();
                if (slope == null && Boolean.TRUE.equals(existing.bypass())) slope = CrossoverSlope.LR_48;
            }
            if (frequencyHz == null || bypass == null || (!bypass && slope == null)) {
                throw new IllegalStateException("Crossover state incomplete. Run scanblocks or set the complete filter first.");
            }
        }
        var catalog = session.catalog();
        var frequencyCodec = catalog.library().filterCodecs(catalog.deviceVersion()).frequency();
        int frequencyRaw = frequencyCodec.doubleToRaw(frequencyHz);
        double frequency = frequencyCodec.rawToDouble(frequencyRaw);
        CrossoverSlope targetSlope = slope;
        boolean targetBypass = bypass;
        byte[] payload = DspProtocol.buildCrossoverRaw(channel, highPass, frequencyRaw, targetSlope, targetBypass);
        session.sendAcknowledged(payload);
        session.publishIfCurrent(() -> {
            if (highPass) state.markCrossoverHighPass(channel, frequency, targetSlope, targetBypass, "tx");
            else state.markCrossoverLowPass(channel, frequency, targetSlope, targetBypass, "tx");
        });
        return payload;
    }

    private byte[] writeFir(DspParameterSession session, DspChannel channel, boolean highPass,
                            Double frequencyHz, CrossoverSlope slope, Boolean bypass) throws IOException {
        if (frequencyHz != null && Boolean.FALSE.equals(bypass) && slope == null) {
            throw new IllegalArgumentException("Crossover slope is required when bypass is off");
        }
        var catalog = session.catalog();
        int start = firRecordOffset(catalog.library(), channel);
        // Both frequencies and active modes precede the two Q bytes in the V0113P record.
        byte[] expected = session.readFreshFirCrossoverRecord(start, FIR_RECORD_BYTES);
        int pass = highPass ? 0 : 1;
        validateFirRecord(expected, pass, channel);
        var beforeLinks = session.readFir408CrossoverLinks();
        var channelLink = beforeLinks.get(channel.index() - DspChannel.OUT_1.index());
        if (!channelLink.members().equals(List.of(channel))) {
            throw new UnsupportedDspOperationException(
                    "FIR408 V0113P crossover edits require an independent channel and valid output bank links");
        }
        int frequencyOffset = pass * 2;
        int modeOffset = 4 + pass;
        if (frequencyHz != null) {
            int frequencyRaw = catalog.library().filterCodecs(catalog.deviceVersion()).frequency().doubleToRaw(frequencyHz);
            expected[frequencyOffset] = (byte) frequencyRaw;
            expected[frequencyOffset + 1] = (byte) (frequencyRaw >>> 8);
        }
        int previousMode = Byte.toUnsignedInt(expected[modeOffset]);
        boolean targetBypass = bypass != null ? bypass : previousMode == 0;
        if (targetBypass) {
            expected[modeOffset] = 0;
        } else if (slope != null) {
            expected[modeOffset] = (byte) slope.rawValue();
        } else if (previousMode == 0) {
            CrossoverSlope preferred = filterState(channel, highPass).slope();
            expected[modeOffset] = (byte) (preferred == null ? CrossoverSlope.LR_48 : preferred).rawValue();
        }
        byte[] payload = {0, 1, 6, (byte) (highPass ? 0x32 : 0x31), (byte) channel.index(),
                expected[frequencyOffset], expected[frequencyOffset + 1], expected[modeOffset], expected[6 + pass]};
        session.sendAcknowledged(payload);
        var afterLinks = session.readFir408CrossoverLinks();
        if (!Arrays.equals(expected, session.readFreshFirCrossoverRecord(start, FIR_RECORD_BYTES))) {
            throw new IOException("DSP acknowledged the crossover write but its FIR408 readback differs for "
                    + channel.displayName());
        }
        if (!beforeLinks.equals(afterLinks)) {
            throw new IOException("DSP acknowledged the crossover write but its FIR408 link bank changed");
        }
        if (targetBypass && slope != null) {
            session.publishIfCurrent(() -> filterState(channel, highPass).updateSlope(slope, "tx preference", false));
        }
        return payload;
    }

    private static void validateFirRecord(byte[] record, int selectedPass, DspChannel channel) {
        for (int pass = 0; pass < 2; pass++) {
            String filter = pass == 0 ? "high-pass" : "low-pass";
            int frequencyOffset = pass * 2;
            int frequency = Byte.toUnsignedInt(record[frequencyOffset])
                    | (Byte.toUnsignedInt(record[frequencyOffset + 1]) << 8);
            requireFirSelector(channel, filter + " frequency", frequency, FIR_FREQUENCY_MAX);
            requireFirSelector(channel, filter + " mode", Byte.toUnsignedInt(record[4 + pass]), FIR_MODE_MAX);
        }
        // The v1.12 editor's hidden crossover Q control spans positions 0–36.
        requireFirSelector(channel, selectedPass == 0 ? "high-pass Q" : "low-pass Q",
                Byte.toUnsignedInt(record[6 + selectedPass]), FIR_EDITOR_Q_MAX);
    }

    private static void requireFirSelector(DspChannel channel, String field, int raw, int maximum) {
        if (raw > maximum) {
            throw new UnsupportedDspOperationException("FIR408 " + channel.displayName() + " stored " + field
                    + " selector " + raw + " is outside the verified range 0–" + maximum);
        }
    }

    private CrossoverFilterState filterState(DspChannel channel, boolean highPass) {
        var crossover = state.crossover(channel);
        return highPass ? crossover.highPass() : crossover.lowPass();
    }

    private static int firRecordOffset(DspLibrary library, DspChannel channel) {
        for (int block = 0; block <= library.maxParameterBlockIndex(); block++) {
            for (var filters : library.crossoverLocationsForBlock(block)) {
                if (filters.channel() == channel && filters.highPassFrequency() != null) {
                    var start = filters.highPassFrequency();
                    return start.blockIndex() * DspParameterSession.BLOCK_DATA_BYTES + start.dataOffset();
                }
            }
        }
        throw new UnsupportedDspOperationException("FIR408 crossover mapping is unavailable for " + channel.displayName());
    }

}
