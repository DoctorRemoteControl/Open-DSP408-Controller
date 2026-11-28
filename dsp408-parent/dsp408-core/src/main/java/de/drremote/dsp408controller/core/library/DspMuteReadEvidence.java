package de.drremote.dsp408controller.core.library;

import de.drremote.dsp408controller.core.protocol.DspChannel;

/** Per-channel evidence for the mute masks of a selected library and firmware. */
public final class DspMuteReadEvidence {
    private DspMuteReadEvidence() { }

    public static boolean supports(DspLibrary library, DspChannel channel) {
        return supports(library, channel, null);
    }

    public static boolean supports(DspLibrary library, DspChannel channel, String deviceVersion) {
        MuteReadSpec spec = library.muteReadSpec();
        return channel != null && spec != null && spec.confirmedFromDevice()
                && (!library.hasFirFeatures() || channel == DspChannel.IN_D || channel == DspChannel.OUT_8
                    || (deviceVersion != null && deviceVersion.equals(spec.allChannelsVerifiedFirmware())));
    }
}
