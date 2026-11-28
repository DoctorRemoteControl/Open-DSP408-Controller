package de.drremote.dsp408controller.core.library;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import de.drremote.dsp408controller.core.protocol.DspChannel;
import de.drremote.dsp408controller.core.state.OutputDynamicsFlags;

public final class MeterLayout {
    static final String FIR408_CLIP_FIRMWARE = "FIR408 V0113P";
    static final String FIR408_V0115P_METER_FIRMWARE = "FIR408 V0115P";

    private final List<MeterSlotLocation> slots;
    private final Map<DspChannel, MeterSlotLocation> slotsByChannel;
    private final int responseLengthBytes;
    private final int statusByteOffset;
    private final int limiterMaskOffset;
    private final Double clipThresholdRaw;
    private final Set<DspChannel> confirmedClipThresholdChannels;
    private final boolean channelMappingConfirmed;
    private final boolean levelCalibrationConfirmed;
    private final boolean limiterMappingConfirmed;
    private final Map<DspChannel, Integer> outputCompressorMaskBits;
    private final Map<DspChannel, ClipBracket> clipBrackets;
    private final Map<DspChannel, ClipBracket> v0115pClipBrackets;
    private final Map<String, Map<DspChannel, ClipBracket>> classicClipBrackets;

    public MeterLayout(List<MeterSlotLocation> slots,
                       int responseLengthBytes,
                       int statusByteOffset,
                       int limiterMaskOffset,
                       Double clipThresholdRaw,
                       Set<DspChannel> confirmedClipThresholdChannels,
                       boolean channelMappingConfirmed,
                       boolean levelCalibrationConfirmed,
                       boolean limiterMappingConfirmed) {
        this(slots, responseLengthBytes, statusByteOffset, limiterMaskOffset, clipThresholdRaw,
                confirmedClipThresholdChannels, channelMappingConfirmed, levelCalibrationConfirmed,
                limiterMappingConfirmed, Map.of(), Map.of(), Map.of(), Map.of());
    }

    MeterLayout(List<MeterSlotLocation> slots,
                int responseLengthBytes,
                int statusByteOffset,
                int limiterMaskOffset,
                Double clipThresholdRaw,
                Set<DspChannel> confirmedClipThresholdChannels,
                boolean channelMappingConfirmed,
                boolean levelCalibrationConfirmed,
                boolean limiterMappingConfirmed,
                Map<DspChannel, Integer> outputCompressorMaskBits,
                Map<DspChannel, ClipBracket> clipBrackets,
                Map<DspChannel, ClipBracket> v0115pClipBrackets,
                Map<String, Map<DspChannel, ClipBracket>> classicClipBrackets) {
        this.slots = List.copyOf(new ArrayList<>(slots));

        Map<DspChannel, MeterSlotLocation> byChannel = new EnumMap<>(DspChannel.class);
        for (MeterSlotLocation slot : this.slots) {
            byChannel.put(slot.channel(), slot);
        }
        this.slotsByChannel = Map.copyOf(byChannel);
        this.responseLengthBytes = responseLengthBytes;
        this.statusByteOffset = statusByteOffset;
        this.limiterMaskOffset = limiterMaskOffset;
        this.clipThresholdRaw = clipThresholdRaw;
        this.confirmedClipThresholdChannels =
                Set.copyOf(new HashSet<>(confirmedClipThresholdChannels));
        this.channelMappingConfirmed = channelMappingConfirmed;
        this.levelCalibrationConfirmed = levelCalibrationConfirmed;
        this.limiterMappingConfirmed = limiterMappingConfirmed;
        this.outputCompressorMaskBits = Map.copyOf(outputCompressorMaskBits);
        this.clipBrackets = Map.copyOf(clipBrackets);
        this.v0115pClipBrackets = Map.copyOf(v0115pClipBrackets);
        this.classicClipBrackets = Map.copyOf(classicClipBrackets);
    }

    public List<MeterSlotLocation> slots() {
        return slots;
    }

    public MeterSlotLocation slot(DspChannel channel) {
        return slotsByChannel.get(channel);
    }

    public int responseLengthBytes() {
        return responseLengthBytes;
    }

    public int statusByteOffset() {
        return statusByteOffset;
    }

    public int limiterMaskOffset() {
        return limiterMaskOffset;
    }

    public OutputDynamicsFlags outputDynamicsFlags(DspChannel channel, byte[] payload) {
        Integer compressorBit = outputCompressorMaskBits.get(channel);
        if (compressorBit == null || payload == null || payload.length != responseLengthBytes
                || statusByteOffset < 0 || statusByteOffset >= payload.length
                || limiterMaskOffset < 0 || limiterMaskOffset >= payload.length) {
            return null;
        }
        int limiterBit = channel.index() - DspChannel.OUT_1.index();
        return new OutputDynamicsFlags(
                (payload[statusByteOffset] & (1 << compressorBit)) != 0,
                (payload[limiterMaskOffset] & (1 << limiterBit)) != 0
        );
    }

    public Double clipThresholdRaw() {
        return clipThresholdRaw;
    }

    public boolean clipThresholdConfirmed(DspChannel channel) {
        return confirmedClipThresholdChannels.contains(channel);
    }

    /** The historical estimate applies while the reported firmware is unavailable. */
    public Double legacyClipThresholdRaw(DspChannel channel, String deviceVersion) {
        return (deviceVersion == null || deviceVersion.isBlank()) && clipThresholdConfirmed(channel)
                ? clipThresholdRaw : null;
    }

    public ClipBracket clipBracket(DspChannel channel, String deviceVersion) {
        if (usesFir408V0115pMeterProfile(deviceVersion)) {
            return v0115pClipBrackets.get(channel);
        }
        if (usesClassicMeterProfile(deviceVersion)) {
            return classicClipBrackets.get(classicClipProfile(deviceVersion)).get(channel);
        }
        return measuredClipBracket(channel, deviceVersion);
    }

    public ClipBracket measuredClipBracket(DspChannel channel, String deviceVersion) {
        return FIR408_CLIP_FIRMWARE.equals(deviceVersion) ? clipBrackets.get(channel) : null;
    }

    public boolean usesClassicMeterProfile(String deviceVersion) {
        return deviceVersion != null && classicClipBrackets.containsKey(classicClipProfile(deviceVersion));
    }

    private static String classicClipProfile(String deviceVersion) {
        var profile = ClassicMeterOnlyProfile.forVersion(deviceVersion);
        return profile == ClassicMeterOnlyProfile.DSP204 || profile == ClassicMeterOnlyProfile.DSP206
                ? "DSP408 V0104" : deviceVersion;
    }

    public boolean usesFir408V0115pMeterProfile(String deviceVersion) {
        return FIR408_V0115P_METER_FIRMWARE.equals(deviceVersion) && !v0115pClipBrackets.isEmpty();
    }

    public record ClipBracket(int offUpperBits, int onLowerBits) {
    }

    public OutputClipBracket outputClipBracket(DspChannel channel, String deviceVersion) {
        ClipBracket bracket = clipBracket(channel, deviceVersion);
        return bracket == null || channel.index() < DspChannel.OUT_1.index()
                ? null : new OutputClipBracket(bracket.offUpperBits(), bracket.onLowerBits());
    }

    public record OutputClipBracket(int offUpperBits, int onLowerBits) {
    }

    public boolean channelMappingConfirmed() {
        return channelMappingConfirmed;
    }

    public boolean levelCalibrationConfirmed() {
        return levelCalibrationConfirmed;
    }

    public boolean limiterMappingConfirmed() {
        return limiterMappingConfirmed;
    }

    public boolean hasSlots() {
        return !slots.isEmpty();
    }
}
