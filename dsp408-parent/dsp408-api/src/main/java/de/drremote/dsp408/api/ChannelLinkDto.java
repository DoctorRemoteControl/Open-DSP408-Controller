package de.drremote.dsp408.api;

import java.util.List;

/** A stored word and its resolved group. An invalid bank has no owner or members. */
public record ChannelLinkDto(String channelId, int storedMask, String ownerId, List<String> memberIds) {
    public ChannelLinkDto {
        memberIds = List.copyOf(memberIds);
    }
}
