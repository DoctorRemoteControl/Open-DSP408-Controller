package de.drremote.dsp408controller.core.library;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

import de.drremote.dsp408controller.core.protocol.DspChannel;

/** Readback layout shared by the observed 4x4 Mini and Mini Pro USB firmware. */
public final class MiniUsbProfile {
    private static final String MINI = "4x4MINI V010";
    private static final String MINI_PRO = "4x4MINIPRO V010";
    private static final byte[] MINI_IDENTITY = identityReply(MINI);
    private static final byte[] MINI_PRO_IDENTITY = identityReply(MINI_PRO);

    private static final List<DspChannel> CHANNELS = List.of(
            DspChannel.IN_A, DspChannel.IN_B, DspChannel.IN_C, DspChannel.IN_D,
            DspChannel.OUT_1, DspChannel.OUT_2, DspChannel.OUT_3, DspChannel.OUT_4);

    public static final int BLOCK_COUNT = 10;
    public static final int BLOCK_DATA_SIZE = 50;
    public static final int OUTPUT_STRIDE = 74;
    private static final int LAST_BLOCK_SIZE = 30;
    private static final int METER_REPLY_SIZE = 31;
    public static final int METER_STATUS_OFFSET = 28;
    private static final int INPUT_SIGNAL_OFFSET = 29;
    private static final int INPUT_CLIP_OFFSET = 30;

    private MiniUsbProfile() {
    }

    public static boolean matches(String version) {
        return MINI.equals(version) || MINI_PRO.equals(version);
    }

    /** Recognizes unsupported or malformed family replies so they cannot select another profile. */
    public static boolean belongsToFamily(String version) {
        return version != null && version.replace("\0", "").regionMatches(true, 0, "4x4MINI", 0, 7);
    }

    public static boolean matchesIdentity(byte[] payload) {
        return Arrays.equals(payload, MINI_IDENTITY) || Arrays.equals(payload, MINI_PRO_IDENTITY);
    }

    private static byte[] identityReply(String version) {
        byte[] identity = version.getBytes(StandardCharsets.US_ASCII);
        byte[] payload = new byte[4 + identity.length];
        payload[0] = 0x01;
        payload[2] = (byte) (1 + identity.length);
        payload[3] = 0x13;
        System.arraycopy(identity, 0, payload, 4, identity.length);
        return payload;
    }

    public static List<DspChannel> channels() {
        return CHANNELS;
    }

    public static int gainAddress(DspChannel channel) {
        int index = channel.index();
        return index < 4 ? 34 + 24 * index : 178 + OUTPUT_STRIDE * (index - 4);
    }

    public static int muteWordAddress(DspChannel channel) {
        return channel.index() < 4 ? 408 : 410;
    }

    public static int nameAddress(DspChannel channel) {
        int index = channel.index();
        return index < 4 ? 16 + 24 * index : 112 + OUTPUT_STRIDE * (index - 4);
    }

    public static int blockSize(int block) {
        Objects.checkIndex(block, BLOCK_COUNT);
        return block == BLOCK_COUNT - 1 ? LAST_BLOCK_SIZE : BLOCK_DATA_SIZE;
    }

    public static boolean matchesMeter(byte[] payload) {
        return payload != null && payload.length == METER_REPLY_SIZE
                && payload[0] == 0x01 && payload[1] == 0x00 && payload[2] == 0x1C && payload[3] == 0x40;
    }

    public static boolean matchesSystemInfo(byte[] payload) {
        return payload != null && payload.length == 11
                && payload[0] == 1 && payload[1] == 0 && payload[2] == 8 && payload[3] == 0x2C;
    }

    /** Converts the stored slot bytes to the original editor's unsigned Q27 digital scale. */
    public static double decodeMeterDb(int rawValue, int slotByte2) {
        long packed = ((rawValue & 0xFFFFL) << 16) | ((slotByte2 & 0xFFL) << 8);
        long amplitude = packed == 0xFFFFFF00L ? 0 : packed;
        return 20.0 * Math.log10((amplitude + 1e-6) / 0x1p27);
    }

    public static Boolean inputSignal(byte[] payload) {
        return inputIndicator(payload, INPUT_SIGNAL_OFFSET);
    }

    public static Boolean inputClip(byte[] payload) {
        return inputIndicator(payload, INPUT_CLIP_OFFSET);
    }

    private static Boolean inputIndicator(byte[] payload, int offset) {
        if (!matchesMeter(payload)) {
            return null;
        }
        return switch (payload[offset]) {
            case 0 -> false;
            case 1 -> true;
            default -> null;
        };
    }

    public static Boolean compressorFlag(byte[] payload, DspChannel channel) {
        if (!matchesMeter(payload) || channel == null
                || channel.index() < DspChannel.OUT_1.index() || channel.index() > DspChannel.OUT_4.index()) {
            return null;
        }
        int output = channel.index() - DspChannel.OUT_1.index();
        return (payload[METER_STATUS_OFFSET] & (1 << output)) != 0;
    }

    /** Returns the editor's output activity indicator given the stored unsigned ratio code. */
    public static Boolean compressorActive(byte[] payload, DspChannel channel, Integer ratioRaw) {
        Boolean flag = compressorFlag(payload, channel);
        if (!Boolean.TRUE.equals(flag)) {
            return flag;
        }
        return ratioRaw == null ? null : ratioRaw != 0;
    }
}
