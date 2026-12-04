package de.drremote.dsp408.api;

import java.util.List;

/** Typed device mutations and explicit DSP reads. */
public interface DspControlApi {
    ChannelDto setGain(String channelId, double db) throws Exception;

    ChannelDto mute(String channelId) throws Exception;

    ChannelDto unmute(String channelId) throws Exception;

    BlockDto readBlock(String blockIndexHex) throws Exception;

    StateDto scanBlocks() throws Exception;

    PresetSnapshotDto exportPresetSnapshot() throws Exception;

    default PresetDirectoryDto readPresetDirectory() throws Exception {
        throw new UnsupportedOperationException("Preset directory unavailable");
    }

    RawTxDto sendRawHex(String payloadHex) throws Exception;

    void loginPin(String pin) throws Exception;

    RawTxDto loadPreset(String slotLabel) throws Exception;

    RawTxDto loadPreset(int presetIndex) throws Exception;

    PresetStoreResultDto storePreset(String slotLabel, String name) throws Exception;

    RawTxDto readPresetName(int presetIndex) throws Exception;

    RawTxDto setDelayUnit(String unit) throws Exception;

    RawTxDto setChannelName(String channelId, String name) throws Exception;

    default ChannelLinkEditPlanDto planChannelLinkEdit(String operation, List<String> channels) throws Exception {
        throw new UnsupportedOperationException("Checked channel link editing is unavailable");
    }

    default List<ChannelLinkDto> applyChannelLinkEdit(ChannelLinkEditPlanDto plan) throws Exception {
        throw new UnsupportedOperationException("Checked channel link editing is unavailable");
    }

    default String readChannelName(String channelId) throws Exception {
        throw new UnsupportedOperationException("Channel name readback unavailable");
    }

    default RawTxDto renameChannel(String channelId, String name, String previousName, String etag) throws Exception {
        throw new UnsupportedOperationException("Checked channel rename unavailable");
    }

    default RawTxDto loadPresetConditional(String slot, String etag) throws Exception {
        throw new UnsupportedOperationException("Checked preset load unavailable");
    }

    default RawTxDto loadPresetConditional(String slot, String etag, String previousName) throws Exception {
        return loadPresetConditional(slot, etag);
    }

    default PresetStoreResultDto storePresetConditional(String slot, String name, String etag) throws Exception {
        throw new UnsupportedOperationException("Checked preset store unavailable");
    }

    default PresetStoreResultDto storePresetConditional(String slot, String name, String etag, String previousName) throws Exception {
        return storePresetConditional(slot, name, etag);
    }

    ChannelDto setPhase(String channelId, boolean inverted) throws Exception;

    ChannelDto setDelay(String channelId, double ms) throws Exception;

    RawTxDto setMatrixRoute(String outputId, String inputId) throws Exception;

    RawTxDto setMatrixRoutes(String outputId, List<String> inputIds) throws Exception;

    RawTxDto setMatrixCrosspointGain(String outputId, String inputId, double db) throws Exception;

    RawTxDto setCrossoverHighPass(String channelId, double frequencyHz, String slope, boolean bypass) throws Exception;

    RawTxDto setCrossoverHighPassFrequency(String channelId, double frequencyHz) throws Exception;

    RawTxDto setCrossoverHighPassSlope(String channelId, String slope) throws Exception;

    RawTxDto setCrossoverHighPassBypass(String channelId, boolean bypass) throws Exception;

    RawTxDto setCrossoverLowPass(String channelId, double frequencyHz, String slope, boolean bypass) throws Exception;

    RawTxDto setCrossoverLowPassFrequency(String channelId, double frequencyHz) throws Exception;

    RawTxDto setCrossoverLowPassSlope(String channelId, String slope) throws Exception;

    RawTxDto setCrossoverLowPassBypass(String channelId, boolean bypass) throws Exception;

    RawTxDto setFirProcessingMode(String outputId, String mode) throws Exception;

    RawTxDto setFirGenerator(String outputId, String type, String window, double highPassFrequencyHz,
                             double lowPassFrequencyHz, int taps) throws Exception;

    default String readExternalFirName(String channelId) throws Exception {
        throw new UnsupportedOperationException("FIR filename readback unavailable");
    }

    default FirBackupDto readExternalFir(String channelId) throws Exception {
        throw new UnsupportedOperationException("FIR coefficient readback unavailable");
    }

    default String uploadVerifiedExternalFir(String channelId, String name, List<Double> coefficients, String etag) throws Exception {
        throw new UnsupportedOperationException("Verified FIR upload unavailable");
    }

    List<RawTxDto> uploadExternalFir(String channelId, String name, List<Double> coefficients) throws Exception;

    RawTxDto setOutputPeq(String channelId, int peqIndex, String filterType, double frequencyHz, double q,
                          double gainDb) throws Exception;

    default RawTxDto setOutputPeq(String channelId, int peqIndex, String filterType, double frequencyHz, double q,
                                  double gainDb, boolean bypass) throws Exception {
        throw new UnsupportedOperationException("Setting PEQ parameters and bypass together is unavailable");
    }

    RawTxDto setOutputPeqFrequency(String channelId, int peqIndex, double hz) throws Exception;

    RawTxDto setOutputPeqQ(String channelId, int peqIndex, double q) throws Exception;

    RawTxDto setOutputPeqQRaw(String channelId, int peqIndex, int raw) throws Exception;

    RawTxDto setOutputPeqGain(String channelId, int peqIndex, double gainDb) throws Exception;

    RawTxDto setOutputPeqGainCode(String channelId, int peqIndex, int code) throws Exception;

    RawTxDto setOutputPeqType(String channelId, int peqIndex, String filterType) throws Exception;

    RawTxDto setOutputPeqBypass(String channelId, int peqIndex, boolean bypass) throws Exception;

    RawTxDto setInputPeq(String channelId, int peqIndex, String filterType, double frequencyHz, double q,
                         double gainDb, boolean bypass) throws Exception;

    RawTxDto setInputPeqFrequency(String channelId, int peqIndex, double frequencyHz) throws Exception;

    RawTxDto setInputPeqQ(String channelId, int peqIndex, double q) throws Exception;

    RawTxDto setInputPeqGain(String channelId, int peqIndex, double gainDb) throws Exception;

    RawTxDto setInputPeqType(String channelId, int peqIndex, String filterType) throws Exception;

    RawTxDto setInputPeqBypass(String channelId, int peqIndex, boolean bypass) throws Exception;

    List<RawTxDto> setAllPeqBypass(boolean bypass) throws Exception;

    RawTxDto setInputGeq(String channelId, int bandIndex, double gainDb) throws Exception;

    RawTxDto setInputGate(String channelId, double thresholdDb, double holdMs, double attackMs, double releaseMs)
            throws Exception;

    RawTxDto setInputGateThreshold(String channelId, double thresholdDb) throws Exception;

    RawTxDto setInputGateHold(String channelId, double holdMs) throws Exception;

    RawTxDto setInputGateAttack(String channelId, double attackMs) throws Exception;

    RawTxDto setInputGateRelease(String channelId, double releaseMs) throws Exception;

    RawTxDto setCompressor(String channelId, double thresholdDb, String ratioLabel, double attackMs, double releaseMs,
                           double kneeDb) throws Exception;

    RawTxDto setLimiter(String outputId, double thresholdDb, double attackMs, double releaseMs) throws Exception;

    default RawTxDto setLimiter(String outputId, double thresholdDb, double attackMs, double releaseMs, double kneeDb)
            throws Exception {
        throw new UnsupportedOperationException("Setting a limiter knee is unavailable for this DSP profile");
    }

    RawTxDto setTestToneSource(String source) throws Exception;

    RawTxDto setTestToneSineFrequency(double hz) throws Exception;

    RawTxDto setTestToneSineFrequencyRaw(int selectorRaw) throws Exception;

    RawTxDto disableTestTone() throws Exception;

    StateDto requestRuntimeMeters() throws Exception;
}
