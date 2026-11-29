package de.drremote.dsp408.api;

import java.util.List;

/** The intent and readback evidence needed to apply or resume one channel link edit. */
public record ChannelLinkEditPlanDto(
        String operation,
        List<String> channels,
        String firmware,
        String endpoint,
        List<Integer> beforeMasks,
        String configHash,
        String presetSignature,
        int activeSlot,
        List<String> memberIds
) { }
