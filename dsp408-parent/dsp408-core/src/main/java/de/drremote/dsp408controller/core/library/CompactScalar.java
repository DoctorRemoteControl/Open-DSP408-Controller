package de.drremote.dsp408controller.core.library;

import de.drremote.dsp408controller.core.codec.DspCodecRegistry;
import de.drremote.dsp408controller.core.protocol.DspChannel;

/** Native settings and selector ranges for checked compact LAN scalar edits. */
public enum CompactScalar {
    GAIN(0x34, 2, 400),
    MUTE(0x35, 1, 1),
    DELAY(0x38, 2, 65280);

    private final int opcode;
    private final int width;
    private final int maximum;

    CompactScalar(int opcode, int width, int maximum) {
        this.opcode = opcode;
        this.width = width;
        this.maximum = maximum;
    }

    public static CompactScalar forOpcode(int opcode) {
        return switch (opcode) {
            case 0x34 -> GAIN;
            case 0x35 -> MUTE;
            case 0x38 -> DELAY;
            default -> null;
        };
    }

    public int address(ClassicMeterOnlyProfile profile, DspChannel channel) {
        return switch (this) {
            case GAIN -> profile.gainAddress(channel);
            case MUTE -> profile.muteAddress(channel);
            case DELAY -> profile.gainAddress(channel) + 4;
        };
    }

    public boolean valid(int value) {
        return value >= 0 && value <= maximum;
    }

    public boolean validPayload(byte[] payload) {
        return payload.length == 5 + width && valid(width == 1 ? Byte.toUnsignedInt(payload[5])
                : CompactCrossoverRecord.readWord(payload, 5));
    }

    public int encode(Object normalized, Object requested) {
        return switch (this) {
            case GAIN -> DspCodecRegistry.gain().doubleToRaw((Double) normalized);
            case MUTE -> (Boolean) normalized ? 1 : 0;
            case DELAY -> DspCodecRegistry.delayMs().doubleToRaw(((Number) requested).doubleValue());
        };
    }

    public Object decode(int raw) {
        return switch (this) {
            case GAIN -> DspCodecRegistry.gain().rawToDouble(raw);
            case MUTE -> raw != 0;
            case DELAY -> DspCodecRegistry.delayMs().rawToDouble(raw);
        };
    }

    public byte[] buildWrite(int selector, int value) {
        if (width == 1) return new byte[] {0, 1, 3, (byte) opcode, (byte) selector, (byte) value};
        return new byte[] {0, 1, 4, (byte) opcode, (byte) selector, (byte) value, (byte) (value >>> 8)};
    }
}
