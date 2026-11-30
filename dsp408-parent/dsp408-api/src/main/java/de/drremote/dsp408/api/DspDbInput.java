package de.drremote.dsp408.api;

import java.math.BigDecimal;
import java.math.RoundingMode;

/** Decimal text controls retain their original position relative to a DSP step. */
public enum DspDbInput {
    CHANNEL(-60, 12), MATRIX(-60, 0), PEQ(-12, 12), GEQ(-12, 12),
    GATE(-90, 0), THRESHOLD(-90, 20), KNEE(0, 12), LIMITER_KNEE(0, 12);

    private final BigDecimal minimum, maximum;

    DspDbInput(int minimum, int maximum) {
        this.minimum = BigDecimal.valueOf(minimum);
        this.maximum = BigDecimal.valueOf(maximum);
    }

    public double parse(String text) {
        return forService(new BigDecimal(text.trim()));
    }

    /** Keep the requested value when its double selects the same wire step. */
    public double forService(BigDecimal db) {
        if (db.compareTo(minimum) < 0 || db.compareTo(maximum) > 0)
            throw new IllegalArgumentException(name() + " must be within " + minimum + ".." + maximum + " dB");
        if (this == KNEE) {
            if (db.stripTrailingZeros().scale() > 0) throw new IllegalArgumentException("Knee must be a whole dB");
            return db.intValueExact();
        }

        double binary = db.doubleValue();
        double selected = selected(db);
        // The numeric PEQ writer truncates a binary64 product. Its text field cuts
        // the original decimal first, including values just below an exact tenth.
        double encoded = this == PEQ ? (int) (binary * 10) / 10.0 : selected(BigDecimal.valueOf(binary));
        return selected == encoded ? binary : selected;
    }

    private double selected(BigDecimal db) {
        // Bound work even for inputs such as 1e-2000000000.
        if (db.abs().compareTo(BigDecimal.valueOf(1, 2)) < 0) return 0;
        int stepsPerDb = switch (this) {
            case CHANNEL, MATRIX -> db.compareTo(BigDecimal.valueOf(-20)) < 0 ? 2 : 10;
            case GATE, THRESHOLD -> 2;
            case KNEE, LIMITER_KNEE -> 1;
            default -> 10;
        };
        var mode = this == CHANNEL || this == GEQ
                ? (db.signum() < 0 ? RoundingMode.HALF_DOWN : RoundingMode.HALF_UP) : RoundingMode.DOWN;
        BigDecimal scale = BigDecimal.valueOf(stepsPerDb);
        return db.multiply(scale).setScale(0, mode).intValueExact() / (double) stepsPerDb;
    }
}
