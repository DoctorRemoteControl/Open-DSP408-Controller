package de.drremote.dsp408controller.core.service;

import java.io.IOException;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import de.drremote.dsp408controller.core.codec.DspCodecRegistry;
import de.drremote.dsp408controller.core.codec.DspCodecRegistry.FilterCodecs;
import de.drremote.dsp408controller.core.library.*;
import de.drremote.dsp408controller.core.library.DspWriteCapabilities.Operation;
import de.drremote.dsp408controller.core.net.DspClient;
import de.drremote.dsp408controller.core.protocol.DspChannel;

/** A reviewed PEQ band or dynamics record on a captured USB session. All reads use addressed 0x27 replies. */
public final class UsbProcessingSettings {
    public record Row(int band, String revision, boolean writable, Map<String, Double> values) {}
    private record Field(String name, PeqFieldLocation location, int width, int bit, int maxRaw) {}
    private record Layout(int command, int band, List<Field> fields) {}

    private final DspLibrary library;
    private final FilterCodecs codecs;
    private final DspClient client;
    private final BooleanSupplier current;

    UsbProcessingSettings(DspLibrary library, String firmware, DspClient client, BooleanSupplier current) {
        this.library = library;
        this.codecs = library.filterCodecs(firmware);
        this.client = client;
        this.current = current;
    }

    public List<Row> read(DspChannel channel, String operation) throws IOException {
        var layouts = layouts(channel, operation);
        var blocks = load(layouts);
        List<DspClient.StoredChannelLink> links = "fir-generator".equals(operation) ? List.of() : client.readDsp408ChannelLinks(current);
        var rows = new ArrayList<Row>();
        for (Layout layout : layouts) rows.add(row(channel, layout, layouts, blocks, links));
        requireCurrent();
        return List.copyOf(rows);
    }

    public Row write(DspChannel channel, String operation, int band, String expectedRevision,
                     Map<String, Double> values, Runnable beforeSend) throws IOException {
        List<Layout> layouts = layouts(channel, operation);
        Layout layout = layouts.stream().filter(item -> item.band() == band).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Invalid processing band"));
        boolean activatingFir = "fir-mode".equals(operation) && Double.valueOf(1).equals(values.get("mode"));
        var blocks = activatingFir ? client.readUsbProcessingBlocks(new TreeSet<>(blockIndices().toList()), current) : load(layouts);
        var links = client.readDsp408ChannelLinks(current);
        Row selected = row(channel, layout, layouts, blocks, links);
        if (!selected.writable() || !selected.revision().equals(expectedRevision)) {
            throw new IllegalStateException("Settings or channel links changed. Read the selected row again.");
        }
        if (!selected.values().keySet().equals(values.keySet())) {
            throw new IllegalArgumentException("Provide every editable field of the selected processing record");
        }
        for (Field field : layout.fields()) {
            if (field.name().equals("context")) continue;
            int raw = encode(field, values.get(field.name()), "gate".equals(operation));
            // Preserve the selected raw value when two codec positions display identically.
            if (!selected.values().get(field.name()).equals(values.get(field.name()))) put(blocks, field, raw);
        }
        if (activatingFir) DspClient.verifyFirModeBudget(blocks, links);
        byte[] payload = payload(channel, layout, blocks);
        requireCurrent();
        beforeSend.run();
        client.writeUsbProcessingForReadback(payload, current);
        var after = client.readUsbProcessingBlocks(new TreeSet<>(blocks.keySet()), current);
        var confirmedLinks = client.readDsp408ChannelLinks(current);
        if (!links.equals(confirmedLinks)) throw new IOException("Channel link readback changed after the USB edit");
        for (var entry : blocks.entrySet()) {
            if (!Arrays.equals(entry.getValue(), after.get(entry.getKey()))) {
                throw new IOException("USB processing readback mismatch in block " + entry.getKey());
            }
        }
        requireCurrent();
        return row(channel, layout, layouts, after, confirmedLinks);
    }

    private List<Layout> layouts(DspChannel channel, String operation) {
        boolean input = channel.index() < 4;
        boolean fir = library.hasFirFeatures();
        if (fir && !input) {
            if ("fir-mode".equals(operation) && library.writeCapabilities().supports(Operation.FIR_PROCESSING_MODE, channel)) {
                int modeAddress = library.channelNameAddress(channel) + 18;
                return List.of(new Layout(0x4c, 0, List.of(octet("mode", at(modeAddress), 1))));
            }
            if ("fir-generator".equals(operation)) {
                int start = library.channelNameAddress(channel) + 28;
                return List.of(new Layout(0x4b, 0, List.of(octet("type", at(start), 4),
                        octet("window", at(start + 1), 10), word("highPassHz", at(start + 2), 300),
                        word("lowPassHz", at(start + 4), 300), word("tapIndex", at(start + 6), 0xffff))));
            }
            if ("crossover".equals(operation) && library.writeCapabilities().supports(Operation.CROSSOVER_HIGH_PASS, channel)
                    && library.writeCapabilities().supports(Operation.CROSSOVER_LOW_PASS, channel)) {
                int start = DspCrossoverCommands.firRecordOffset(library, channel);
                var passes = new ArrayList<Layout>();
                for (int pass = 0; pass < 2; pass++) {
                    passes.add(new Layout(pass == 0 ? 0x32 : 0x31, pass + 1,
                            List.of(word("frequencyHz", at(start + pass * 2), 300), octet("mode", at(start + 4 + pass), 20),
                                    octet("context", at(start + 6 + pass), 36))));
                }
                return passes;
            }
        }
        if ("peq".equals(operation) && library.writeCapabilities().supports(input ? Operation.INPUT_PEQ : Operation.OUTPUT_PEQ, channel)) {
            var byBand = new TreeMap<Integer, Layout>();
            if (input) {
                var bypass = library.inputPeqBypassLocations(channel);
                for (var band : blockIndices().flatMap(i -> library.inputPeqLocationsForBlock(i).stream())
                        .filter(row -> row.channel() == channel).distinct().toList()) {
                    var bit = bypass.stream().filter(pos -> pos.bitIndex() == band.bandIndex() - 1).findFirst().orElseThrow();
                    byBand.put(band.bandIndex(), peq(band.bandIndex(), band.gain(), band.frequency(), band.q(), band.filterType(),
                            new PeqFieldLocation(bit.blockIndex(), bit.dataOffset()), bit.bitIndex()));
                }
            } else {
                for (var band : blockIndices().flatMap(i -> library.outputPeqLocationsForBlock(i).stream())
                        .filter(row -> row.channel() == channel).distinct().toList()) {
                    byBand.put(band.bandIndex(), peq(band.bandIndex(), band.gain(), band.frequency(), band.q(), band.filterType(),
                            band.bypassMask(), band.bypassBitIndex()));
                }
            }
            if (byBand.size() == (input ? 8 : 9)) return List.copyOf(byBand.values());
        }
        if ("gate".equals(operation) && input && library.writeCapabilities().supports(Operation.INPUT_GATE, channel)) {
            var gate = blockIndices().flatMap(i -> library.inputGateLocationsForBlock(i).stream())
                    .filter(row -> row.channel() == channel).findFirst().orElseThrow();
            return List.of(new Layout(0x3e, 0, List.of(word("attackMs", gate.attack(), 998),
                    word("releaseMs", gate.release(), 2999), word("holdMs", gate.hold(), 998), word("thresholdDb", gate.threshold(), 180))));
        }
        if ("limiter".equals(operation) && !input) {
            var limiter = library.limiterReadLocation(channel);
            if (limiter != null) {
                var fields = new ArrayList<Field>();
                if (fir) fields.add(word("ratio", limiter.ratio(), 15));
                fields.addAll(dynamics(limiter.attack(), limiter.release(), limiter.knee(), limiter.threshold()));
                return List.of(new Layout(0x3f, 0, fields));
            }
        }
        if (("input-compressor".equals(operation) && fir && input && library.writeCapabilities().supports(Operation.INPUT_COMPRESSOR, channel))
                || ("output-compressor".equals(operation) && !fir && !input)) {
            var comp = library.compressorReadLocation(channel);
            if (comp != null) {
                var fields = new ArrayList<Field>();
                fields.add(word("ratio", comp.ratio(), 15));
                fields.addAll(dynamics(comp.attack(), comp.release(), comp.knee(), comp.threshold()));
                if (input) {
                    fields.add(word("frequencyHz", comp.frequency(), 300));
                    fields.add(octet("context", comp.typeContext(), 255));
                    fields.add(octet("type", comp.type(), 9));
                }
                return List.of(new Layout(0x30, 0, fields));
            }
        }
        throw new UnsupportedDspOperationException("No checked USB " + operation + " mapping for " + channel.displayName());
    }

    private static PeqFieldLocation at(int address) { return new PeqFieldLocation(address / 50, address % 50); }

    private Stream<Integer> blockIndices() { return IntStream.rangeClosed(0, library.maxParameterBlockIndex()).boxed(); }

    private static List<Field> dynamics(PeqFieldLocation attack, PeqFieldLocation release, PeqFieldLocation knee, PeqFieldLocation threshold) {
        return List.of(word("attackMs", attack, 998), word("releaseMs", release, 2999), word("kneeDb", knee, 12), word("thresholdDb", threshold, 220));
    }
    private static Layout peq(int band, PeqFieldLocation gain, PeqFieldLocation frequency, PeqFieldLocation q,
                              PeqFieldLocation type, PeqFieldLocation bypass, int bit) {
        return new Layout(0x33, band, List.of(word("gainDb", gain, 240), word("frequencyHz", frequency, 300),
                octet("q", q, 100), octet("type", type, 8), new Field("bypass", bypass, 1, bit, 1)));
    }
    private static Field word(String name, PeqFieldLocation loc, int max) { return new Field(name, loc, 2, -1, max); }
    private static Field octet(String name, PeqFieldLocation loc, int max) { return new Field(name, loc, 1, -1, max); }

    private Map<Integer, byte[]> load(List<Layout> layouts) throws IOException {
        var indices = new TreeSet<Integer>();
        for (Layout layout : layouts) for (Field field : layout.fields()) {
            int address = address(field);
            indices.add(address / 50);
            indices.add((address + field.width() - 1) / 50);
        }
        return client.readUsbProcessingBlocks(indices, current);
    }

    private Row row(DspChannel channel, Layout layout, List<Layout> layouts, Map<Integer, byte[]> blocks, List<DspClient.StoredChannelLink> links) {
        var values = new LinkedHashMap<String, Double>();
        boolean writable = layout.command() != 0x4b && links.stream().anyMatch(link -> link.channel() == channel && link.owner() == channel && link.members().equals(List.of(channel)));
        for (Field field : layout.fields()) {
            int raw = get(blocks, field);
            if (raw > field.maxRaw()) writable = false;
            else if (!field.name().equals("context")) values.put(field.name(), decode(field.name(), raw));
        }
        // Both passes share one eight-byte crossover record, including their stored Q selectors.
        boolean crossover = layout.command() == 0x31 || layout.command() == 0x32;
        var reviewed = crossover ? layouts : List.of(layout);
        if (crossover && reviewed.stream().flatMap(pass -> pass.fields().stream()).anyMatch(f -> get(blocks, f) > f.maxRaw())) {
            writable = false;
        }
        String revision = reviewed.stream().map(pass -> HexFormat.of().formatHex(payload(channel, pass, blocks)))
                .collect(java.util.stream.Collectors.joining(".")) + "." + links.stream()
                .filter(link -> (link.channel().index() < 4) == (channel.index() < 4))
                .map(link -> Integer.toHexString(link.storedMask())).collect(java.util.stream.Collectors.joining("-"));
        return new Row(layout.band(), revision, writable, Map.copyOf(values));
    }

    private byte[] payload(DspChannel channel, Layout layout, Map<Integer, byte[]> blocks) {
        int start = layout.command() == 0x33 ? 6 : 5;
        int size = start + layout.fields().stream().mapToInt(Field::width).sum();
        var command = new byte[size];
        command[1] = 1;
        command[2] = (byte)(size - 3);
        command[3] = (byte)layout.command();
        command[4] = (byte)channel.index();
        if (layout.command() == 0x33) command[5] = (byte)(layout.band() - 1);
        int pos = start;
        for (var field : layout.fields()) {
            int value = get(blocks, field);
            command[pos++] = (byte)value;
            if (field.width() == 2) command[pos++] = (byte)(value >>> 8);
        }
        return command;
    }

    private double decode(String name, int raw) {
        return switch (name) {
            case "frequencyHz", "highPassHz", "lowPassHz" -> codecs.frequency().rawToDouble(raw);
            case "q" -> codecs.q().rawToDouble(raw);
            case "gainDb" -> DspCodecRegistry.peqGain().rawToDouble(raw);
            case "thresholdDb" -> DspCodecRegistry.rawToDynamicsThresholdDb(raw);
            case "attackMs", "releaseMs", "holdMs" -> 1 + raw;
            default -> raw;
        };
    }

    private int encode(Field field, Double value, boolean gate) {
        if (value == null || !Double.isFinite(value)) throw new IllegalArgumentException("Invalid " + field.name());
        double low = 0, high = field.maxRaw();
        boolean integer = true;
        switch (field.name()) {
            case "frequencyHz" -> {
                low = Math.min(19.686266, codecs.frequency().rawToDouble(0));
                high = Math.max(20160, codecs.frequency().rawToDouble(field.maxRaw()));
                integer = false;
            }
            case "q" -> { low = 0.4; high = 128; integer = false; }
            case "gainDb" -> { low = -12; high = 12; integer = false; }
            case "thresholdDb" -> { low = -90; high = gate ? 0 : 20; integer = false; }
            case "attackMs" -> { low = 1; high++; }
            case "releaseMs", "holdMs" -> { low = 10; high++; }
        }
        if (value < low || value > high || integer && value != Math.rint(value)) {
            throw new IllegalArgumentException("Invalid " + field.name() + " for the selected USB operation");
        }
        return switch (field.name()) {
            case "frequencyHz" -> codecs.frequency().doubleToRaw(value);
            case "q" -> codecs.q().doubleToRaw(value);
            case "gainDb" -> DspCodecRegistry.peqGain().doubleToRaw(value);
            case "thresholdDb" -> DspCodecRegistry.dynamicsThresholdDbToRaw(value, low, high);
            case "attackMs", "releaseMs", "holdMs" -> value.intValue() - 1;
            default -> value.intValue();
        };
    }

    private static int address(Field f) { return f.location().blockIndex() * 50 + f.location().dataOffset(); }

    private static int get(Map<Integer, byte[]> blocks, Field f) {
        int a = address(f);
        int low = Byte.toUnsignedInt(blocks.get(a / 50)[a % 50]);
        if (f.bit() >= 0) return low >>> f.bit() & 1;
        return f.width() == 1 ? low : low | Byte.toUnsignedInt(blocks.get((a + 1) / 50)[(a + 1) % 50]) << 8;
    }

    private static void put(Map<Integer, byte[]> blocks, Field f, int raw) {
        int a = address(f);
        byte[] low = blocks.get(a / 50);
        low[a % 50] = f.bit() < 0 ? (byte)raw : (byte)((low[a % 50] & ~(1 << f.bit())) | raw << f.bit());
        if (f.width() == 2) blocks.get((a + 1) / 50)[(a + 1) % 50] = (byte)(raw >>> 8);
    }

    private void requireCurrent() throws IOException {
        if (!current.getAsBoolean()) throw new IOException("The DSP connection changed");
    }
}
