package de.drremote.dsp408controller.core.codec;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.math.BigDecimal;
import java.util.function.DoubleToIntFunction;
import java.util.function.IntToDoubleFunction;

import org.junit.jupiter.api.Test;

import de.drremote.dsp408.api.DspDbInput;
import de.drremote.dsp408controller.core.library.CompactMatrix;

class DspDecimalInputTest {
    private static final BigDecimal EPSILON = new BigDecimal("1e-20");

    @Test
    void eachTextControlSelectsItsNativeWireWordAcrossEveryBoundary() {
        checkSteps(DspDbInput.CHANNEL, 400, true,
                DspCodecRegistry.gain()::rawToDouble, DspCodecRegistry.gain()::doubleToRaw);
        checkSteps(DspDbInput.GEQ, 240, true,
                DspCodecRegistry.peqGain()::rawToDouble, DspCodecRegistry::geqGainToRaw);
        checkSteps(DspDbInput.PEQ, 240, false,
                DspCodecRegistry.peqGain()::rawToDouble, DspCodecRegistry.peqGain()::doubleToRaw);
        checkSteps(DspDbInput.MATRIX, 280, false, CompactMatrix::gainDb, DspCodecRegistry::matrixGainToRaw);
        checkSteps(DspDbInput.GATE, 180, false, DspCodecRegistry::rawToDynamicsThresholdDb,
                db -> DspCodecRegistry.dynamicsThresholdDbToRaw(db, -90, 0));
        checkSteps(DspDbInput.THRESHOLD, 220, false, DspCodecRegistry::rawToDynamicsThresholdDb,
                db -> DspCodecRegistry.dynamicsThresholdDbToRaw(db, -90, 20));
        checkSteps(DspDbInput.LIMITER_KNEE, 12, false, raw -> raw, db -> (int) db);
        for (int i = 0; i <= 12; i++) {
            BigDecimal whole = BigDecimal.valueOf(i);
            assertEquals(i, DspCodecRegistry.wholeDbKnee(DspDbInput.KNEE.forService(whole)));
            assertThrows(IllegalArgumentException.class, () -> DspDbInput.KNEE.forService(whole.subtract(EPSILON)));
            assertThrows(IllegalArgumentException.class, () -> DspDbInput.KNEE.forService(whole.add(EPSILON)));
        }
    }

    private static void checkSteps(DspDbInput control, int last, boolean nearest, IntToDoubleFunction decode,
                                   DoubleToIntFunction encode) {
        BigDecimal min = BigDecimal.valueOf(decode.applyAsDouble(0));
        BigDecimal max = BigDecimal.valueOf(decode.applyAsDouble(last));
        assertThrows(IllegalArgumentException.class, () -> control.forService(min.subtract(EPSILON)));
        assertThrows(IllegalArgumentException.class, () -> control.forService(max.add(EPSILON)));
        for (int raw = 0; raw <= last; raw++) {
            BigDecimal db = BigDecimal.valueOf(decode.applyAsDouble(raw));
            check(control, encode, db, raw);
            if (nearest && raw < last) {
                BigDecimal next = BigDecimal.valueOf(decode.applyAsDouble(raw + 1));
                BigDecimal midpoint = db.add(next).divide(BigDecimal.TWO);
                check(control, encode, midpoint.subtract(EPSILON), raw);
                check(control, encode, midpoint, raw + 1);
                check(control, encode, midpoint.add(EPSILON), raw + 1);
            } else if (!nearest) {
                if (raw > 0) check(control, encode, db.subtract(EPSILON), db.signum() > 0 ? raw - 1 : raw);
                if (raw < last) check(control, encode, db.add(EPSILON), db.signum() < 0 ? raw + 1 : raw);
            }
        }
    }

    private static void check(DspDbInput control, DoubleToIntFunction encoder, BigDecimal typed, int raw) {
        assertEquals(raw, encoder.applyAsInt(control.parse(typed.toPlainString())), () -> control + " " + typed);
    }
}
