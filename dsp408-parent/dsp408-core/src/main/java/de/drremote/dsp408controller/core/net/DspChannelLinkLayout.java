package de.drremote.dsp408controller.core.net;

import java.util.Arrays;
import java.util.List;
import java.util.function.ToIntFunction;

import de.drremote.dsp408controller.core.library.ClassicMeterOnlyProfile;
import de.drremote.dsp408controller.core.library.Dsp408V0104pSettings;
import de.drremote.dsp408controller.core.library.MiniUsbProfile;
import de.drremote.dsp408controller.core.protocol.DspChannel;

enum DspChannelLinkLayout {
    DSP204(ClassicMeterOnlyProfile.DSP204),
    DSP206(ClassicMeterOnlyProfile.DSP206),
    CLASSIC(Dsp408V0104pSettings::linkAddress, Dsp408V0104pSettings.FINAL_BLOCK,
            Dsp408V0104pSettings.FINAL_BLOCK_SIZE, List.of(DspChannel.values())),
    FIR(DspChannelLinkLayout::firLinkAddress, 0x1F, 6, List.of(DspChannel.values())),
    MINI(DspChannelLinkLayout::miniLinkAddress, MiniUsbProfile.BLOCK_COUNT - 1,
            MiniUsbProfile.blockSize(MiniUsbProfile.BLOCK_COUNT - 1), MiniUsbProfile.channels());

    static final int FIRST_OUTPUT = DspChannel.OUT_1.index();
    final ToIntFunction<DspChannel> address;
    final int finalBlock;
    final int finalBlockSize;
    private final ClassicMeterOnlyProfile compact;
    private final List<DspChannel> channels;

    DspChannelLinkLayout(ClassicMeterOnlyProfile compact) {
        this.compact = compact;
        channels = compact.channels();
        address = compact::linkAddress;
        finalBlock = compact.peqTailBlock();
        finalBlockSize = compact.peqTailSize();
    }

    DspChannelLinkLayout(ToIntFunction<DspChannel> address, int finalBlock, int finalBlockSize,
                         List<DspChannel> channels) {
        compact = null;
        this.channels = channels;
        this.address = address;
        this.finalBlock = finalBlock;
        this.finalBlockSize = finalBlockSize;
    }

    static DspChannelLinkLayout forVersion(String version) {
        return switch (version) {
            case "DSP204 V0104", "DSP204 V0104P" -> DSP204;
            case "DSP206 V0104", "DSP206 V0104P" -> DSP206;
            case "DSP408 V0104", "DSP408 V0104P" -> CLASSIC;
            case "FIR408 V0113P", "FIR408 V0115P" -> FIR;
            case "4x4MINI V010", "4x4MINIPRO V010" -> MINI;
            case null, default -> null;
        };
    }

    List<DspChannel> channels() {
        return channels;
    }

    int maximumPresetSlot() {
        return switch (this) {
            case FIR -> 19;
            case MINI -> 30;
            default -> 20;
        };
    }

    int inputCount() {
        return selector(DspChannel.OUT_1);
    }

    int selector(DspChannel channel) {
        return compact == null ? channel.index() : compact.channelSelector(channel);
    }

    int bit(DspChannel channel) {
        int index = selector(channel);
        return 1 << (isInput(channel) ? index : index - inputCount());
    }

    boolean validRow(int selector, int mask) {
        if (selector < 0 || selector >= channels.size()) return false;
        var channel = channels.get(selector);
        int bankSize = isInput(channel) ? inputCount() : channels.size() - inputCount();
        int self = bit(channel);
        return mask == 0 || (mask < 1 << bankSize && (mask & self) != 0 && (mask & (self - 1)) == 0);
    }

    private static boolean isInput(DspChannel channel) {
        return channel.index() < FIRST_OUTPUT;
    }

    void ignoreCopyFields(byte[] configuration, DspChannel follower, boolean legacy) {
        int at = address.applyAsInt(follower);
        boolean input = isInput(follower);
        int size = copiedRecordSize(input, legacy);
        Arrays.fill(configuration, at - size, at, (byte) 0);
        if (this == MINI) {
            clearBits(configuration, MiniUsbProfile.muteWordAddress(follower), bit(follower));
            if (!input) {
                int bandBypass = 412 + 2 * (selector(follower) - inputCount());
                Arrays.fill(configuration, bandBypass, bandBypass + 2, (byte) 0);
                clearBits(configuration, 428, bit(follower));
            }
        } else if (this == FIR) {
            int name = 1460 + 8 * follower.index();
            Arrays.fill(configuration, name, name + 8, (byte) 0);
            if (legacy) {
                Arrays.fill(configuration, 1432, 1460, (byte) 0);
            } else {
                maskFollowerBypass(configuration, follower, input ? 1432 : 1434, 1436 + 2 * selector(follower));
            }
        } else if (legacy) {
            Arrays.fill(configuration, 1408, 1436, (byte) 0);
        } else {
            int mute = compact == null ? (input ? 1408 : 1410) : compact.muteAddress(follower);
            int bandBypass = compact == null ? 1412 + 2 * selector(follower) : compact.peqBypassAddress(follower);
            int globalBypass = compact == null ? 1442 : compact.peqGlobalBypassAddress();
            maskFollowerBypass(configuration, follower, mute, bandBypass);
            int mask = bit(follower);
            clearBits(configuration, globalBypass + (input ? 0 : 2), mask);
            if (input) clearBits(configuration, globalBypass + 4, mask);
        }
    }

    private int copiedRecordSize(boolean input, boolean legacy) {
        if (this == MINI) return input ? 14 : 62;
        if (this == FIR) return legacy ? (input ? 136 : 106) : (input ? 128 : 88);
        if (legacy) return input ? 138 : 102;
        return input ? 130 : 84;
    }

    private void maskFollowerBypass(byte[] configuration, DspChannel follower, int mute, int bandBypass) {
        clearBits(configuration, mute, bit(follower));
        Arrays.fill(configuration, bandBypass, bandBypass + 2, (byte) 0);
    }

    private static void clearBits(byte[] configuration, int at, int mask) {
        configuration[at] &= (byte) ~mask;
    }

    private static int miniLinkAddress(DspChannel channel) {
        return MiniUsbProfile.gainAddress(channel) + (isInput(channel) ? 4 : 6);
    }

    private static int firLinkAddress(DspChannel channel) {
        int index = channel.index();
        return isInput(channel) ? 152 + 138 * index : 674 + 108 * (index - FIRST_OUTPUT);
    }
}
