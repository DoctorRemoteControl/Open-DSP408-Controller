package de.drremote.dsp408controller.core.state;

/** Converts runtime meter samples to their profile's level scale. */
public final class MeterLevelDecoder {
    private static final double ZERO_DB_RAW = 15397.5257354183;
    private static final double RAW_VALUES_PER_DB = 21.1860578791;
    private static final double MINIMUM_DB = -60.0;

    private MeterLevelDecoder() {
    }

    /**
     * Reconstructs the v1.05 editor's Float32 amplitude from slot bytes [a, b, c].
     * The resulting editor level has no confirmed physical calibration.
     */
    public static Double decodeDsp408V0104Db(int rawValue, int lowMantissaByte) {
        return decodeEditorDb(packedFloat32Bits(rawValue, lowMantissaByte));
    }

    /** Converts a packed amplitude on the original FIR408 editor scale. */
    public static Double decodeFir408EditorDb(int rawValue, int lowMantissaByte) {
        if (!isFir408AmplitudeValid(rawValue)) {
            return null;
        }
        int bits = isFir408Silence(rawValue) ? 0 : packedFloat32Bits(rawValue, lowMantissaByte);
        return decodeEditorDb(bits);
    }

    private static Double decodeEditorDb(int bits) {
        float amplitude = Float.intBitsToFloat(bits);
        if (!Float.isFinite(amplitude) || amplitude < 0.0f) {
            return null;
        }
        return 20.0 * Math.log10(amplitude == 0.0f ? 1e-7 : amplitude);
    }

    public static int packedFloat32Bits(int rawValue, int lowMantissaByte) {
        return ((rawValue & 0xFFFF) << 16) | ((lowMantissaByte & 0xFF) << 8);
    }

    public static double decodeDb(int rawValue) {
        return decodeDb(rawValue, 0);
    }

    public static double decodeDb(int rawValue, int fractionByte) {
        double preciseRawValue = rawValue + ((fractionByte & 0xFF) / 256.0);
        double db = (preciseRawValue - ZERO_DB_RAW) / RAW_VALUES_PER_DB;
        double limited = Math.max(MINIMUM_DB, db);
        return Math.round(limited * 100.0) / 100.0;
    }

    public static double decodeFir408Db(int rawValue, int fractionByte) {
        if (isFir408Silence(rawValue)) {
            return MINIMUM_DB;
        }
        return isFir408AmplitudeValid(rawValue) ? decodeDb(rawValue, fractionByte) : Double.NaN;
    }

    public static boolean isFir408Silence(int rawValue) {
        // Slot byte 1 supplies the high byte of the editor's packed Float32.
        return (rawValue & 0xFF00) == 0xFF00;
    }

    public static boolean isFir408AmplitudeValid(int rawValue) {
        // The top 16 bits are enough to reject negative and nonfinite encodings.
        return isFir408Silence(rawValue) || (rawValue & 0xFFFF) < 0x7F80;
    }
}
