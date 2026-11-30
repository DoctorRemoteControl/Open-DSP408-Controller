package de.drremote.dsp408.api;

import java.math.BigDecimal;

/** Keeps parameter values immutable and JSON-representable at the API boundary. */
final class ParameterValues {
    private ParameterValues() { }
    static Object snapshot(Object value) {
        if (value == null || value instanceof Boolean) return value;
        if (value instanceof Number number) {
            double numeric = number.doubleValue();
            if (Double.isFinite(numeric)) {
                if (number.getClass() == BigDecimal.class) {
                    BigDecimal exact = (BigDecimal) number;
                    if (exact.compareTo(BigDecimal.valueOf(numeric)) != 0) return exact.stripTrailingZeros();
                }
                return numeric;
            }
        }
        throw new IllegalArgumentException("Parameter values must be finite numbers or booleans.");
    }
}
