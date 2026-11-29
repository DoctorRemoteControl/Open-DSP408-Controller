package de.drremote.dsp408controller.core.net;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;

import de.drremote.dsp408controller.core.library.Dsp408V0104pSettings;
import de.drremote.dsp408controller.core.protocol.DspChannel;

/** The addressed rows and observable intermediate link banks of one DSP408 edit. */
record DspChannelLinkEdit(boolean create, List<DspChannel> members, List<Integer> before, List<Row> rows) {
    static final int FIRST_OUTPUT = DspChannel.OUT_1.index();
    private static final List<DspChannel> CHANNELS = List.of(DspChannel.values());

    record Row(DspChannel channel, int mask) { }

    static DspChannelLinkEdit plan(String operation, List<DspChannel> selected, List<Integer> before) {
        if (before.size() != CHANNELS.size() || !validBank(before.subList(0, FIRST_OUTPUT))
                || !validBank(before.subList(FIRST_OUTPUT, CHANNELS.size()))) {
            throw new IllegalArgumentException("Both channel link banks must be complete and valid");
        }
        if ("create".equals(operation)) {
            return create(selected, before);
        }
        if ("dissolve".equals(operation)) {
            return dissolve(selected, before);
        }
        throw new IllegalArgumentException("Choose create or dissolve");
    }

    private static DspChannelLinkEdit create(List<DspChannel> selected, List<Integer> before) {
        if (selected.size() < 2 || selected.stream().distinct().count() != selected.size()) {
            throw new IllegalArgumentException("Choose at least two distinct channels");
        }
        var members = selected.stream().sorted().toList();
        int first = bankStart(members.getFirst());
        int mask = 0;
        for (DspChannel channel : members) {
            if (bankStart(channel) != first || before.get(channel.index()) != bit(channel)) {
                throw new IllegalArgumentException("Choose independent channels in the same bank");
            }
            mask |= bit(channel);
        }
        var rows = new ArrayList<Row>(members.size());
        // The native copy resolves the follower's old link owner. Retain its
        // self bit until the leader has copied the newly added channels.
        rows.add(new Row(members.getFirst(), mask));
        members.subList(1, members.size()).forEach(channel -> rows.add(new Row(channel, 0)));
        return new DspChannelLinkEdit(true, members, List.copyOf(before), List.copyOf(rows));
    }

    private static DspChannelLinkEdit dissolve(List<DspChannel> selected, List<Integer> before) {
        if (selected.size() != 1) throw new IllegalArgumentException("Choose one member of the group to dissolve");
        var channel = selected.getFirst();
        int first = bankStart(channel);
        var bank = first == 0 ? CHANNELS.subList(0, FIRST_OUTPUT) : CHANNELS.subList(FIRST_OUTPUT, CHANNELS.size());
        int group = bank.stream().mapToInt(owner -> before.get(owner.index()))
                .filter(mask -> (mask & bit(channel)) != 0).findFirst().orElseThrow();
        if (Integer.bitCount(group) < 2) throw new IllegalArgumentException("The selected channel is independent");
        var members = bank.stream().filter(member -> (group & bit(member)) != 0).toList();
        return new DspChannelLinkEdit(false, members, List.copyOf(before),
                members.stream().map(member -> new Row(member, bit(member))).toList());
    }

    List<Integer> masksAfter(int steps) {
        var masks = new ArrayList<>(before);
        for (Row row : rows.subList(0, steps)) masks.set(row.channel().index(), row.mask());
        return List.copyOf(masks);
    }

    int progress(List<Integer> observed) {
        for (int i = 0; i <= rows.size(); i++) {
            if (masksAfter(i).equals(observed)) return i;
        }
        throw new IllegalStateException("Channel link masks no longer match this plan or an interrupted step");
    }

    static boolean validBank(List<Integer> masks) {
        int assigned = 0;
        for (int index = 0; index < masks.size(); index++) {
            int mask = masks.get(index);
            if (mask == 0) continue;
            int bit = 1 << index;
            if ((mask & bit) == 0 || (mask & (bit - 1)) != 0 || (mask & assigned) != 0) return false;
            assigned |= mask;
        }
        return assigned == (1 << masks.size()) - 1;
    }

    static List<Integer> masks(byte[] configuration, boolean fir) {
        return CHANNELS.stream().map(channel -> word(configuration, address(channel, fir))).toList();
    }

    static int address(DspChannel channel, boolean fir) {
        if (!fir) return Dsp408V0104pSettings.linkAddress(channel);
        int index = channel.index();
        return index < FIRST_OUTPUT ? 152 + 138 * index : 674 + 108 * (index - FIRST_OUTPUT);
    }

    String recoverySignature(byte[] configuration, boolean fir) {
        byte[] stable = configuration.clone();
        for (Row row : rows) {
            int at = address(row.channel(), fir);
            Arrays.fill(stable, at, at + 2, (byte) 0);
        }
        if (create) {
            for (DspChannel follower : members.subList(1, members.size())) {
                int at = address(follower, fir);
                int size = bankStart(follower) == 0 ? (fir ? 136 : 138) : (fir ? 106 : 102);
                Arrays.fill(stable, at - size, at, (byte) 0);
                if (fir) {
                    int name = 1460 + 8 * follower.index();
                    Arrays.fill(stable, name, name + 8, (byte) 0);
                }
            }
            // The copy handler can update the channel's shared bypass and mute fields.
            Arrays.fill(stable, fir ? 1432 : 1408, fir ? 1460 : 1436, (byte) 0);
        }
        return hash(stable);
    }

    void verifyFirBudget(byte[] configuration) {
        var target = masksAfter(rows.size());
        int total = 0;
        for (DspChannel channel : CHANNELS) {
            int count = Integer.bitCount(target.get(channel.index()));
            if (count != 0) total += count * consumedFirTaps(channel, configuration);
        }
        if (total > 4096) {
            throw new IllegalStateException("The proposed groups exceed 4096 FIR taps");
        }
    }

    private static int consumedFirTaps(DspChannel channel, byte[] configuration) {
        int index = channel.index();
        if (index < FIRST_OUTPUT) {
            int taps = 142 + 138 * index;
            return word(configuration, taps + 2) == 0 ? word(configuration, taps) : 0;
        }
        int record = 568 + 108 * (index - FIRST_OUTPUT);
        int type = Byte.toUnsignedInt(configuration[record + 28]);
        if (word(configuration, record + 18) == 0 || type == 0) return 0;
        int taps = word(configuration, record + 34);
        return type == 4 ? taps : 256 + 32 * taps;
    }

    private static int word(byte[] configuration, int at) {
        return Byte.toUnsignedInt(configuration[at]) | (Byte.toUnsignedInt(configuration[at + 1]) << 8);
    }

    private static int bankStart(DspChannel channel) {
        return channel.index() < FIRST_OUTPUT ? 0 : FIRST_OUTPUT;
    }

    private static int bit(DspChannel channel) {
        return 1 << (channel.index() - bankStart(channel));
    }

    static String hash(byte[] configuration) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(configuration));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 is unavailable", error);
        }
    }
}
