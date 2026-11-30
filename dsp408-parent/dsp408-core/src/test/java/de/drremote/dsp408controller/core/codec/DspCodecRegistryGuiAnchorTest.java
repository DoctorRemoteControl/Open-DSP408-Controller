package de.drremote.dsp408controller.core.codec;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import de.drremote.dsp408controller.core.library.DspLibraryLoader;

class DspCodecRegistryGuiAnchorTest {

    @Test
    void rejectsNonFiniteDbValuesBeforeQuantizing() {
        for (double db : new double[]{Double.NaN, Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY}) {
            assertThrows(IllegalArgumentException.class, () -> DspCodecRegistry.gain().doubleToRaw(db));
            assertThrows(IllegalArgumentException.class, () -> DspCodecRegistry.peqGain().doubleToRaw(db));
            assertThrows(IllegalArgumentException.class, () -> DspCodecRegistry.dynamicsThresholdDbToRaw(db, -90, 20));
            assertThrows(IllegalArgumentException.class, () -> DspCodecRegistry.geqGainToRaw(db));
            assertThrows(IllegalArgumentException.class, () -> DspCodecRegistry.matrixGainToRaw(db));
        }
    }

    @Test
    void matrixDiscardsDigitsPastTenthsBeforeApplyingItsBias() {
        assertEquals(272, DspCodecRegistry.matrixGainToRaw(-0.8999999999999999));
        assertEquals(271, DspCodecRegistry.matrixGainToRaw(-0.9));
    }

    @Test
    void numericChannelGainUsesTheNearestFaderPositionWithTiesUp() {
        var gain = DspCodecRegistry.gain();
        assertEquals(78, gain.doubleToRaw(-20.9));
        for (int raw = 0; raw < 400; raw++) {
            double midpoint = raw < 80 ? (raw - 119.5) / 2 : (raw - 279.5) / 10;
            assertEquals(raw, gain.doubleToRaw(Math.nextDown(midpoint)));
            assertEquals(raw + 1, gain.doubleToRaw(midpoint));
        }
    }

    @Test
    void peqUsesSignedTenthsAndAllStoredValuesCanBeResubmitted() {
        var gain = DspCodecRegistry.peqGain();
        assertEquals(89, gain.doubleToRaw(-3.19));
        assertEquals(151, gain.doubleToRaw(3.19));
        for (int raw = 0; raw <= 240; raw++) {
            assertEquals(raw, gain.doubleToRaw(gain.rawToDouble(raw)));
        }
    }

    @Test
    void thresholdTruncatesSignedHalfDecibels() {
        assertEquals(60, DspCodecRegistry.dynamicsThresholdDbToRaw(-60.3, -90, 0));
        assertEquals(180, DspCodecRegistry.dynamicsThresholdDbToRaw(0.4, -90, 20));
    }

    @Test
    void delayTruncatesPartialTicksAndCanResubmitEveryStoredValue() {
        var delay = DspCodecRegistry.delayMs();
        assertEquals(96, delay.doubleToRaw(1.01));
        assertEquals(4, delay.doubleToRaw(0.05208333333333333));
        assertEquals(5, delay.doubleToRaw(5.0 / 96.0));
        for (int raw = 0; raw <= 65280; raw++) {
            assertEquals(raw, delay.doubleToRaw(delay.rawToDouble(raw)));
        }
    }

    @Test
    void displaysV0104QAndPreservesSelectorRounding() {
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
        assertEquals(1.3, q.rawToDouble(21));
        assertEquals(13.5, q.rawToDouble(61));
        assertEquals(14.0, q.rawToDouble(62));
        assertEquals(128.0, q.rawToDouble(100));
        assertEquals(22, q.doubleToRaw(1.360087734441116));
        assertEquals(21, q.doubleToRaw(1.360087734436392));
        for (int raw = 0; raw <= 100; raw++) {
            assertEquals(raw, q.doubleToRaw(q.rawToDouble(raw)));
        }
    }

    @Test
    void displaysFir408QAndPreservesSelectorRounding() {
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
        assertEquals(1.3, q.rawToDouble(21));
        assertEquals(13.5, q.rawToDouble(61));
        assertEquals(14.0, q.rawToDouble(62));
        assertEquals(128.0, q.rawToDouble(100));
        assertEquals(21, q.doubleToRaw(1.30));
        assertEquals(35, q.doubleToRaw(2.90));
        for (int raw = 0; raw <= 100; raw++) {
            assertEquals(raw, q.doubleToRaw(q.rawToDouble(raw)));
        }

        assertSame(DspCodecRegistry.legacyFilters(), fir.filterCodecs("FIR408 V0112P"));
        assertSame(DspCodecRegistry.legacyFilters(), fir.filterCodecs(null));
    }
}
