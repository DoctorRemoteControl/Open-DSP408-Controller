package de.drremote.dsp408controller.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;

import de.drremote.dsp408controller.core.library.DspFieldLocation;
import de.drremote.dsp408controller.core.library.PeqFieldLocation;
import de.drremote.dsp408controller.core.protocol.DspChannel;
import de.drremote.dsp408controller.core.service.DspController;

class DspWriteLocationTest {
    private final DspController fir = new DspController(
            Path.of("..", "dsp408-core", "src", "main", "resources", "dsp", "DspLib-408-fir.json"));

    @Test
    void activeFirLibraryMatchesThePreviousGainCacheLocations() {
        assertGain(DspChannel.IN_A, 0x02, 46);
        assertGain(DspChannel.IN_B, 0x05, 34);
        assertGain(DspChannel.IN_C, 0x08, 22);
        assertGain(DspChannel.IN_D, 0x0B, 10);
        assertGain(DspChannel.OUT_1, 0x0D, 18);
        assertGain(DspChannel.OUT_2, 0x0F, 26);
        assertGain(DspChannel.OUT_3, 0x11, 34);
        assertGain(DspChannel.OUT_4, 0x13, 42);
        assertGain(DspChannel.OUT_5, 0x16, 0);
        assertGain(DspChannel.OUT_6, 0x18, 8);
        assertGain(DspChannel.OUT_7, 0x1A, 16);
        assertGain(DspChannel.OUT_8, 0x1C, 24);
    }

    @Test
    void activeFirLibraryMatchesThePreviousLimiterCacheLocations() {
        assertLimiter(DspChannel.OUT_1, 0x0D, 10);
        assertLimiter(DspChannel.OUT_2, 0x0F, 18);
        assertLimiter(DspChannel.OUT_3, 0x11, 26);
        assertLimiter(DspChannel.OUT_4, 0x13, 34);
        assertLimiter(DspChannel.OUT_5, 0x15, 42);
        assertLimiter(DspChannel.OUT_6, 0x18, 0);
        assertLimiter(DspChannel.OUT_7, 0x1A, 8);
        assertLimiter(DspChannel.OUT_8, 0x1C, 16);
    }

    private void assertGain(DspChannel channel, int block, int offset) {
        assertEquals(new DspFieldLocation(channel, block, offset), fir.gainReadLocation(channel));
    }

    private void assertLimiter(DspChannel channel, int block, int attackOffset) {
        var location = fir.limiterReadLocation(channel);
        assertEquals(List.of(
                new PeqFieldLocation(block, attackOffset),
                new PeqFieldLocation(block, attackOffset + 2),
                new PeqFieldLocation(block, attackOffset + 4),
                new PeqFieldLocation(block, attackOffset + 6)),
                List.of(location.attack(), location.release(), location.knee(), location.threshold()));
    }
}
