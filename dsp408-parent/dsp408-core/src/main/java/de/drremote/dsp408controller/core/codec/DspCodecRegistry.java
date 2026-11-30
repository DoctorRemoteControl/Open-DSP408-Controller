package de.drremote.dsp408controller.core.codec;

import java.math.BigDecimal;
import java.util.Locale;

public final class DspCodecRegistry {
    private DspCodecRegistry() {
    }

    public static final ValueCodec GAIN = new ValueCodec() {
        @Override
        public double rawToDouble(int raw) {
            int clamped = Math.max(0, Math.min(400, raw));
            return clamped <= 80
                    ? ((clamped - 120) / 2.0)
                    : ((clamped - 280) / 10.0);
        }

        @Override
        public int doubleToRaw(double value) {
            double db = clampDb(value, -60.0, 12.0);
            return db <= -20.0 ? nearestStep(db, 2) + 120 : nearestStep(db, 10) + 280;
        }
    };

    public static final ValueCodec PEQ_FREQUENCY = new ValueCodec() {
        private static final double MIN_HZ = 19.6875;
        private static final double MAX_HZ = 20160.0;

        @Override
        public double rawToDouble(int raw) {
            int clamped = Math.max(0, Math.min(300, raw));
            return MIN_HZ * Math.pow(2.0, clamped / 30.0);
        }

        @Override
        public int doubleToRaw(double value) {
            double hz = clamp(value, MIN_HZ, MAX_HZ);
            double raw = 30.0 * Math.log(hz / MIN_HZ) / Math.log(2.0);
            int rounded = (int) Math.round(raw);
            return Math.max(0, Math.min(300, rounded));
        }
    };

    public static final ValueCodec PEQ_Q = new ValueCodec() {
        private static final double MIN_Q = 0.4;
        private static final double MAX_Q = 128.0;
        private static final double RAW_MAX = 100.0;

        @Override
        public double rawToDouble(int raw) {
            int clamped = Math.max(0, Math.min(100, raw));
            if (clamped == 100) {
                return MAX_Q;
            }
            return MIN_Q * Math.pow(10.0, clamped / 40.0);
        }

        @Override
        public int doubleToRaw(double value) {
            double q = clamp(value, MIN_Q, MAX_Q);
            if (q >= MAX_Q) {
                return 100;
            }
            double raw = 40.0 * Math.log10(q / MIN_Q);
            int rounded = (int) Math.round(raw);
            return Math.max(0, Math.min(100, rounded));
        }
    };

    public static final ValueCodec PEQ_GAIN = new ValueCodec() {
        @Override
        public double rawToDouble(int raw) {
            int clamped = Math.max(0, Math.min(240, raw));
            return (clamped - 120) / 10.0;
        }

        @Override
        public int doubleToRaw(double value) {
            double gainDb = clampDb(value, -12.0, 12.0);
            return (int) (gainDb * 10.0) + 120;
        }
    };

    public static final ValueCodec DELAY_MS = new ValueCodec() {
        private static final double MAX_MS = 680.0;
        private static final int RAW_MAX = 65280;

        @Override
        public double rawToDouble(int raw) {
            int clamped = Math.max(0, Math.min(RAW_MAX, raw));
            return clamped / 96.0;
        }

        @Override
        public int doubleToRaw(double value) {
            double ms = clamp(value, 0.0, MAX_MS);
            int raw = (int) (ms * 96.0);
            // Multiplication can round a sub-tick value up to the next integer.
            return ms < raw / 96.0 ? raw - 1 : raw;
        }
    };

    public static ValueCodec gain() {
        return GAIN;
    }

    public static ValueCodec peqFrequency() {
        return PEQ_FREQUENCY;
    }

    public static ValueCodec peqQ() {
        return PEQ_Q;
    }

    public record FilterCodecs(ValueCodec frequency, ValueCodec q) {}

    private static final FilterCodecs EDITOR_FILTERS = v0104Filters(170, 1000, 1.023373891996775, 0.4, 100, 128.0, 1.0596);
    private static final FilterCodecs LEGACY_FILTERS = new FilterCodecs(PEQ_FREQUENCY, PEQ_Q);

    public static FilterCodecs legacyFilters() {
        return LEGACY_FILTERS;
    }

    public static FilterCodecs editorFilters() {
        return EDITOR_FILTERS;
    }

    public static ValueCodec editorFrequency() {
        return EDITOR_FILTERS.frequency();
    }

    public static ValueCodec v0104CrossoverFrequency() {
        return EDITOR_FILTERS.frequency();
    }

    private static ValueCodec editorFrequencyCodec(int frequencyReferenceRaw, double frequencyReferenceHz,
                                                   double frequencyBase) {
        return new ValueCodec() {
            private final double logBase = Math.log(frequencyBase);

            @Override
            public double rawToDouble(int raw) {
                int position = Math.clamp(raw, 0, 300);
                return frequencyReferenceHz * Math.pow(frequencyBase, position - frequencyReferenceRaw);
            }

            @Override
            public int doubleToRaw(double value) {
                double hz = clamp(value, rawToDouble(0), rawToDouble(300));
                double position = frequencyReferenceRaw + Math.log(hz / frequencyReferenceHz) / logBase;
                int truncated = (int) position;
                return Math.clamp(truncated + (position - truncated > 0.5 ? 1 : 0), 0, 300);
            }
        };
    }

    public static FilterCodecs v0104Filters(int frequencyReferenceRaw, double frequencyReferenceHz,
                                           double frequencyBase, double minimumQ, int qReferenceRaw,
                                           double referenceQ, double qBase) {
        var frequencies = editorFrequencyCodec(frequencyReferenceRaw, frequencyReferenceHz, frequencyBase);
        var qualityFactors = new ValueCodec() {
            private static final int MAX_RAW = 100;
            private final double logBase = Math.log(qBase);

            @Override
            public double rawToDouble(int raw) {
                int selector = Math.clamp(raw, 0, MAX_RAW);
                int scale = selector <= 20 ? 100 : selector <= 61 ? 10 : 1;
                double q = Math.pow(2.0, (selector - 16) / 12.0);
                return Math.round(q * scale) / (double) scale;
            }

            @Override
            public int doubleToRaw(double value) {
                if (Double.isNaN(value)) return 0;
                double q = clamp(value, minimumQ, referenceQ);
                double position = Math.log(referenceQ / q) / logBase;
                // The v1.05 editor checks the first fractional digit of a ten-place rendering.
                String formatted = String.format(Locale.ROOT, "%.10f", position);
                boolean increment = formatted.charAt(formatted.length() - 10) >= '5';
                int rounded = (int) (position + (increment ? 1.0 : 0.0));
                return Math.clamp(qReferenceRaw - rounded, 0, MAX_RAW);
            }
        };
        return new FilterCodecs(frequencies, qualityFactors);
    }

    public static ValueCodec peqGain() {
        return PEQ_GAIN;
    }

    /** The GEQ uses an integer fader. Its numeric API selects the nearest tenth. */
    public static int geqGainToRaw(double db) {
        return nearestStep(clampDb(db, -12, 12), 10) + 120;
    }

    private static int nearestStep(double db, int stepsPerDb) {
        int lower = (int) Math.floor(db * stepsPerDb);
        return db >= (lower + 0.5) / stepsPerDb ? lower + 1 : lower;
    }

    public static int wholeDbKnee(double db) {
        if (!(db >= 0 && db <= 12 && db == Math.rint(db))) {
            throw new IllegalArgumentException("Knee must be a whole number from 0 to 12 dB");
        }
        return (int) db;
    }

    public static ValueCodec delayMs() {
        return DELAY_MS;
    }

    public static double clampDelayMs(double value) {
        return clamp(value, 0.0, 680.0);
    }

    /** Matrix faders in both editors truncate tenths and use half-decibel steps below -20 dB. */
    public static int matrixGainToRaw(double db) {
        int tenths = BigDecimal.valueOf(clampDb(db, -60, 0)).movePointRight(1).intValue();
        int position = tenths < -200 ? (tenths + 200) / 5 - 200 : tenths;
        return position + 280;
    }

    public static double rawToDynamicsTimeMs(int raw) {
        return Math.max(0, raw) + 1.0;
    }

    public static int dynamicsTimeMsToRaw(double value, double minMs, double maxMs) {
        double ms = clamp(value, minMs, maxMs);
        return Math.max(0, (int) Math.round(ms - 1.0));
    }

    public static double rawToDynamicsThresholdDb(int raw) {
        return (Math.max(0, raw) / 2.0) - 90.0;
    }

    public static int dynamicsThresholdDbToRaw(double value, double minDb, double maxDb) {
        double db = clampDb(value, minDb, maxDb);
        return 180 + (int) (db * 2.0);
    }

    private static double clampDb(double db, double min, double max) {
        if (!Double.isFinite(db)) {
            throw new IllegalArgumentException("dB value must be finite");
        }
        return clamp(db, min, max);
    }

    private static double clamp(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }
}
