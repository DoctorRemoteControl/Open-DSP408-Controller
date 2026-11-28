package de.drremote.dsp408controller.core.codec;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import org.junit.jupiter.api.Test;

import de.drremote.dsp408controller.core.library.DspLibraryLoader;

class DspCodecRegistryGuiAnchorTest {

    @Test
    void estimatesV0104QAndPreservesSelectorRounding() {
        var codecs = DspLibraryLoader.loadDefault().filterCodecs("DSP408 V0104");
        var frequency = codecs.frequency();
        assertEquals(26.583349, frequency.rawToDouble(13), 1e-6);
        assertEquals(1000.0, frequency.rawToDouble(170));
        assertEquals(2000.0, frequency.rawToDouble(200), 1e-10);
        assertEquals(170, frequency.doubleToRaw(1011.6194403019225));
        assertEquals(171, frequency.doubleToRaw(1011.61945));
        for (int raw = 0; raw <= 300; raw++) {
            assertEquals(raw, frequency.doubleToRaw(frequency.rawToDouble(raw)));
        }

        var q = codecs.q();
        assertEquals(.40, q.rawToDouble(0));
        assertEquals(128.0 / Math.pow(1.0596, 79), q.rawToDouble(21), 1e-12);
        assertEquals(128.0, q.rawToDouble(100));
        assertEquals(22, q.doubleToRaw(1.360087734441116));
        assertEquals(21, q.doubleToRaw(1.360087734436392));
        for (int raw = 0; raw <= 100; raw++) {
            assertEquals(Math.max(0.4, 128.0 / Math.pow(1.0596, 100 - raw)), q.rawToDouble(raw), 1e-12);
        }
    }

    @Test
    void estimatesFir408QAndPreservesSelectorRounding() {
        var fir = DspLibraryLoader.loadFir408();
        var codecs = fir.filterCodecs("FIR408 V0113P");
        var frequency = codecs.frequency();
        assertEquals(19.686266404607178, frequency.rawToDouble(0), 1e-10);
        assertEquals(1000.0, frequency.rawToDouble(170));
        assertEquals(20158.73679831814, frequency.rawToDouble(300), 1e-10);
        assertEquals(170, frequency.doubleToRaw(1011.6194403019225));
        assertEquals(171, frequency.doubleToRaw(1011.61945));
        for (int raw = 0; raw <= 300; raw++) {
            assertEquals(raw, frequency.doubleToRaw(frequency.rawToDouble(raw)));
        }

        var q = codecs.q();
        assertEquals(0.4, q.rawToDouble(0));
        assertEquals(128.0 / Math.pow(1.0596, 79), q.rawToDouble(21), 1e-12);
        assertEquals(128.0, q.rawToDouble(100));
        assertEquals(21, q.doubleToRaw(1.30));
        assertEquals(35, q.doubleToRaw(2.90));
        for (int raw = 0; raw <= 100; raw++) {
            assertEquals(Math.max(0.4, 128.0 / Math.pow(1.0596, 100 - raw)), q.rawToDouble(raw), 1e-12);
        }

        assertSame(DspCodecRegistry.legacyFilters(), fir.filterCodecs("FIR408 V0112P"));
        assertSame(DspCodecRegistry.legacyFilters(), fir.filterCodecs(null));
    }
}
