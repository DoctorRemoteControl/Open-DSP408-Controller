package de.drremote.dsp408controller.core.net;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;

import de.drremote.dsp408controller.core.protocol.DspChannel;

/** The addressed rows and observable intermediate link banks of one edit. */
record DspChannelLinkEdit(boolean create, List<DspChannel> members, List<Integer> before,
                          List<Row> rows, DspChannelLinkLayout layout) {

    record Row(DspChannel channel, int mask) { }

    static DspChannelLinkEdit plan(String operation, List<DspChannel> selected, List<Integer> before,
                                    DspChannelLinkLayout layout) {
        var channels = layout.channels();
        int inputs = layout.inputCount();
        if (!channels.containsAll(selected)) {
            throw new IllegalArgumentException("Choose physical channels present on this DSP");
        }
        if (before.size() != channels.size() || !validBank(before.subList(0, inputs))
                || !validBank(before.subList(inputs, channels.size()))) {
            throw new IllegalArgumentException("Both channel link banks must be complete and valid");
        }
        if ("create".equals(operation)) {
            return create(selected, before, layout);
        }
        if ("dissolve".equals(operation)) {
            return dissolve(selected, before, layout);
        }
        throw new IllegalArgumentException("Choose create or dissolve");
    }

    private static DspChannelLinkEdit create(List<DspChannel> selected, List<Integer> before,
                                             DspChannelLinkLayout layout) {
        if (selected.size() < 2 || selected.stream().distinct().count() != selected.size()) {
            throw new IllegalArgumentException("Choose at least two distinct channels");
        }
        var members = selected.stream().sorted().toList();
        int first = bankStart(members.getFirst());
        int mask = 0;
        for (DspChannel channel : members) {
            if (bankStart(channel) != first || before.get(layout.selector(channel)) != layout.bit(channel)) {
                throw new IllegalArgumentException("Choose independent channels in the same bank");
            }
            mask |= layout.bit(channel);
        }
        var rows = new ArrayList<Row>(members.size());
        // The native copy resolves the follower's old link owner. Retain its
        // self bit until the leader has copied the newly added channels.
        rows.add(new Row(members.getFirst(), mask));
        members.subList(1, members.size()).forEach(channel -> rows.add(new Row(channel, 0)));
        return new DspChannelLinkEdit(true, members, List.copyOf(before), List.copyOf(rows), layout);
    }

    private static DspChannelLinkEdit dissolve(List<DspChannel> selected, List<Integer> before,
                                             DspChannelLinkLayout layout) {
        if (selected.size() != 1) throw new IllegalArgumentException("Choose one member of the group to dissolve");
        var channel = selected.getFirst();
        int first = bankStart(channel);
        var channels = layout.channels();
        var bank = first == 0 ? channels.subList(0, layout.inputCount())
                : channels.subList(layout.inputCount(), channels.size());
        int group = bank.stream().mapToInt(owner -> before.get(layout.selector(owner)))
                .filter(mask -> (mask & layout.bit(channel)) != 0).findFirst().orElseThrow();
        if (Integer.bitCount(group) < 2) throw new IllegalArgumentException("The selected channel is independent");
        var members = bank.stream().filter(member -> (group & layout.bit(member)) != 0).toList();
        return new DspChannelLinkEdit(false, members, List.copyOf(before),
                members.stream().map(member -> new Row(member, layout.bit(member))).toList(), layout);
    }

    List<Integer> masksAfter(int steps) {
        var masks = new ArrayList<>(before);
        for (Row row : rows.subList(0, steps)) masks.set(layout.selector(row.channel()), row.mask());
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

    static List<Integer> masks(byte[] configuration, DspChannelLinkLayout layout) {
        return layout.channels().stream().map(channel -> word(configuration, layout.address.applyAsInt(channel))).toList();
    }

    String recoverySignature(byte[] configuration) {
        return recoverySignature(configuration, false);
    }

    boolean matchesLegacySignature(byte[] configuration, String expected) {
        return (layout == DspChannelLinkLayout.CLASSIC || layout == DspChannelLinkLayout.FIR)
                && recoverySignature(configuration, true).equals(expected);
    }

    private String recoverySignature(byte[] configuration, boolean legacy) {
        byte[] stable = configuration.clone();
        for (Row row : rows) {
            int at = layout.address.applyAsInt(row.channel());
            Arrays.fill(stable, at, at + 2, (byte) 0);
        }
        if (create) {
            members.subList(1, members.size()).forEach(follower -> layout.ignoreCopyFields(stable, follower, legacy));
        }
        return hash(stable);
    }

    void verifyFirBudget(byte[] configuration) {
        verifyFirBudget(configuration, masksAfter(rows.size()));
    }

    static void verifyFirBudget(byte[] configuration, List<Integer> target) {
        var layout = DspChannelLinkLayout.FIR;
        if (!validBank(target.subList(0, 4)) || !validBank(target.subList(4, 12))) {
            throw new IllegalStateException("Both channel link banks must be valid before allocating FIR taps");
        }
        int total = 0;
        for (DspChannel channel : layout.channels()) {
            int count = Integer.bitCount(target.get(layout.selector(channel)));
            if (count != 0) total += count * consumedFirTaps(channel, configuration);
        }
        if (total > 4096) {
            throw new IllegalStateException("The proposed settings exceed 4096 FIR taps");
        }
    }

    private static int consumedFirTaps(DspChannel channel, byte[] configuration) {
        int index = channel.index();
        if (index < DspChannelLinkLayout.FIRST_OUTPUT) {
            int taps = 142 + 138 * index;
            return word(configuration, taps + 2) == 0 ? word(configuration, taps) : 0;
        }
        int record = 568 + 108 * (index - DspChannelLinkLayout.FIRST_OUTPUT);
        int type = Byte.toUnsignedInt(configuration[record + 28]);
        if (word(configuration, record + 18) == 0 || type == 0) return 0;
        int taps = word(configuration, record + 34);
        return type == 4 ? taps : 256 + 32 * taps;
    }

    private static int word(byte[] configuration, int at) {
        return Byte.toUnsignedInt(configuration[at]) | (Byte.toUnsignedInt(configuration[at + 1]) << 8);
    }

    private static int bankStart(DspChannel channel) {
        return channel.index() < DspChannelLinkLayout.FIRST_OUTPUT ? 0 : DspChannelLinkLayout.FIRST_OUTPUT;
    }

    static String hash(byte[] configuration) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(configuration));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 is unavailable", error);
        }
    }
}
