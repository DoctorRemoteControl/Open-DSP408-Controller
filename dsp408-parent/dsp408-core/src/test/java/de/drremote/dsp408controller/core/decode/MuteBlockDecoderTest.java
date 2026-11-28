package de.drremote.dsp408controller.core.decode;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;

import org.junit.jupiter.api.Test;

import de.drremote.dsp408controller.core.library.DspLibraryLoader;
import de.drremote.dsp408controller.core.protocol.DspChannel;
import de.drremote.dsp408controller.core.state.ChannelState;
import de.drremote.dsp408controller.core.state.DspState;

class MuteBlockDecoderTest {
    @Test
    void v0104MuteReadRequiresCompleteWordsAndUsesOnlyChannelBits() {
        var state = new DspState();
        var log = new ArrayList<String>();
        var decoder = new MuteBlockDecoder(state, log::add, DspLibraryLoader.loadDefault());
        byte[] block = new byte[12];
        block[8] = 2;
        block[9] = 0x20;
        block[10] = (byte) 0x80;
        block[11] = 0x40;

        decoder.decode(0x1C, java.util.Arrays.copyOf(block, 11));
        assertNull(state.channel(DspChannel.OUT_8).muted());

        decoder.decode(0x1C, block);
        for (DspChannel channel : DspChannel.values()) {
            assertTrue(state.channel(channel).muteConfirmedFromDevice());
            if (channel == DspChannel.IN_B || channel == DspChannel.OUT_8) {
                assertTrue(state.channel(channel).muted());
            } else {
                assertFalse(state.channel(channel).muted());
            }
        }
        assertTrue(log.stream().anyMatch(line -> line.contains("inputs=0x2002 outputs=0x4080")));
    }

    @Test
    void inferredFirMuteBitsCannotConfirmOrOverwritePendingWrites() {
        DspState state = new DspState();
        state.markMuted(DspChannel.IN_A, true, "tx");
        state.markMuted(DspChannel.OUT_1, true, "tx");

        new MuteBlockDecoder(state, null, DspLibraryLoader.loadFir408()).decode(0x1C, new byte[50]);

        for (DspChannel channel : new DspChannel[]{DspChannel.IN_A, DspChannel.OUT_1}) {
            assertTrue(state.channel(channel).muted());
            assertTrue(state.channel(channel).muteDirty());
            assertFalse(state.channel(channel).muteConfirmedFromDevice());
        }
    }

    @Test
    void observedFir408ReadbackUpdatesInputAndOutputMuteState() {
        DspState state = new DspState();
        byte[] block = new byte[50];
        block[32] = 0x08;
        block[34] = (byte) 0x80;

        MuteBlockDecoder decoder = new MuteBlockDecoder(state, null, DspLibraryLoader.loadFir408());
        decoder.decode(0x1C, block);

        ChannelState inA = state.channel(DspChannel.IN_A);
        ChannelState inD = state.channel(DspChannel.IN_D);
        ChannelState out1 = state.channel(DspChannel.OUT_1);
        ChannelState out8 = state.channel(DspChannel.OUT_8);

        assertNull(inA.muted());
        assertTrue(inD.muted());
        assertNull(out1.muted());
        assertFalse(inA.muteConfirmedFromDevice());
        assertFalse(out1.muteConfirmedFromDevice());
        assertTrue(out8.muted());
        assertFalse(inD.muteDirty());
        assertFalse(out8.muteDirty());
        assertTrue(inD.muteConfirmedFromDevice());
        assertTrue(out8.muteConfirmedFromDevice());
    }

    @Test
    void observedDsp408ReadbackStillUpdatesMuteState() {
        DspState state = new DspState();
        state.markMuted(DspChannel.IN_A, true, "tx");

        MuteBlockDecoder decoder = new MuteBlockDecoder(state, null, DspLibraryLoader.loadDefault());
        decoder.decode(0x1C, new byte[32]);

        ChannelState channel = state.channel(DspChannel.IN_A);
        assertFalse(channel.muted());
        assertFalse(channel.muteDirty());
        assertTrue(channel.muteConfirmedFromDevice());
    }
}
