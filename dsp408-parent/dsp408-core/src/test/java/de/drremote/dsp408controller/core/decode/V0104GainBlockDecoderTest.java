package de.drremote.dsp408controller.core.decode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import de.drremote.dsp408controller.core.library.DspLibraryLoader;
import de.drremote.dsp408controller.core.protocol.DspChannel;
import de.drremote.dsp408controller.core.state.DspState;

class V0104GainBlockDecoderTest {
    @Test
    void outOfRangeGainReadbackInvalidatesThePreviousConfirmedValue() {
        var state = new DspState();
        var decoder = new GainBlockDecoder(state, null, DspLibraryLoader.loadDefault());
        var channel = state.channel(DspChannel.OUT_8);

        decoder.decode(0x1C, new byte[]{(byte) 0x90, 1}); // 400, +12 dB
        assertEquals(12.0, channel.gainDb());
        assertTrue(channel.gainConfirmedFromDevice());

        decoder.decode(0x1C, new byte[]{(byte) 0x91}); // incomplete word
        assertEquals(12.0, channel.gainDb());
        assertTrue(channel.gainConfirmedFromDevice());

        decoder.decode(0x1C, new byte[]{(byte) 0x91, 1}); // 401, outside the gain range
        assertNull(channel.gainDb());
        assertFalse(channel.gainConfirmedFromDevice());
        assertFalse(channel.gainDirty());
        assertTrue(channel.lastGainUpdateSource().contains("raw=401"));

        decoder.decode(0x1C, new byte[]{(byte) 0xB4, 0}); // 180, -10 dB
        assertEquals(-10.0, channel.gainDb());
        assertTrue(channel.gainConfirmedFromDevice());
    }
}
