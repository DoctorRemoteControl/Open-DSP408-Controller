package de.drremote.dsp408controller.core.library;

import static de.drremote.dsp408controller.core.library.CompactDynamics.Field.ATTACK;
import static de.drremote.dsp408controller.core.library.CompactDynamics.Field.HOLD;
import static de.drremote.dsp408controller.core.library.CompactDynamics.Field.KNEE;
import static de.drremote.dsp408controller.core.library.CompactDynamics.Field.RATIO;
import static de.drremote.dsp408controller.core.library.CompactDynamics.Field.RELEASE;
import static de.drremote.dsp408controller.core.library.CompactDynamics.Field.THRESHOLD;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

import de.drremote.dsp408controller.core.codec.DspCodecRegistry;
import de.drremote.dsp408controller.core.protocol.DspChannel;

/** Native gate and output dynamics records for the DSP204 and DSP206. */
public final class CompactDynamics {
    private static final List<Control> OUTPUT = List.of(Control.COMPRESSOR, Control.LIMITER);

    private CompactDynamics() {}

    public enum Field {
        ATTACK(0, 998), RELEASE(9, 2999), HOLD(9, 998), RATIO(0, 15), KNEE(0, 12), THRESHOLD(0, 220);

        final int minimum;
        final int maximum;

        Field(int minimum, int maximum) {
            this.minimum = minimum;
            this.maximum = maximum;
        }
    }

    public enum Control {
        GATE(0x3E, 0, List.of(ATTACK, RELEASE, HOLD, THRESHOLD)),
        COMPRESSOR(0x30, 0, List.of(RATIO, ATTACK, RELEASE, KNEE, THRESHOLD)),
        LIMITER(0x3F, 5, List.of(ATTACK, RELEASE, KNEE, THRESHOLD));

        private final int opcode;
        private final int start;
        private final List<Field> fields;

        Control(int opcode, int start, List<Field> fields) {
            this.opcode = opcode;
            this.start = start;
            this.fields = fields;
        }

        public boolean input() {
            return this == GATE;
        }

        public boolean valid(Field field, int raw) {
            int maximum = this == GATE && field == THRESHOLD ? 180 : field.maximum;
            return fields.contains(field) && raw >= field.minimum && raw <= maximum;
        }

        public int raw(Field field, double value) {
            double min = field.minimum;
            double max = field.maximum;
            switch (field) {
                case THRESHOLD -> { min = -90; max = this == GATE ? 0 : 20; }
                case ATTACK, RELEASE, HOLD -> { min++; max++; }
                default -> { }
            }
            if (!Double.isFinite(value) || value < min || value > max) {
                throw new IllegalArgumentException("Compact dynamics " + field.name().toLowerCase(java.util.Locale.ROOT)
                        + " must be within " + min + ".." + max);
            }
            return switch (field) {
                case THRESHOLD -> DspCodecRegistry.dynamicsThresholdDbToRaw(value, min, max);
                case KNEE -> this == LIMITER ? (int) value : DspCodecRegistry.wholeDbKnee(value);
                case ATTACK, RELEASE, HOLD -> DspCodecRegistry.dynamicsTimeMsToRaw(value, min, max);
                default -> (int) Math.round(value);
            };
        }

        public static Control forOpcode(int opcode) {
            return switch (opcode) {
                case 0x3E -> GATE;
                case 0x30 -> COMPRESSOR;
                case 0x3F -> LIMITER;
                default -> null;
            };
        }
    }

    public static int address(ClassicMeterOnlyProfile profile, DspChannel channel) {
        return channel.index() < DspChannel.OUT_1.index() ? 24 + 140 * channel.index() : profile.ratioAddress(channel);
    }

    public static Snapshot read(byte[] data, int offset, boolean input, boolean independent) {
        var words = new ArrayList<Integer>();
        for (int i = 0; i < (input ? 4 : 9); i++) {
            words.add(CompactCrossoverRecord.readWord(data, offset + i * 2));
        }
        return new Snapshot(words, input, independent);
    }

    public static boolean validWrite(ClassicMeterOnlyProfile profile, Control control, byte[] payload) {
        if (!profile.supportsCompactDynamics() || payload.length != 5 + 2 * control.fields.size()) return false;
        int selector = Byte.toUnsignedInt(payload[4]);
        if (selector >= profile.channels().size() || (selector < 2) != control.input()) return false;
        for (int index = 0; index < control.fields.size(); index++) {
            if (!control.valid(control.fields.get(index), CompactCrossoverRecord.readWord(payload, 5 + 2 * index))) {
                return false;
            }
        }
        return true;
    }

    public record Snapshot(List<Integer> words, boolean input, boolean independent) {
        public Snapshot {
            words = List.copyOf(words);
        }

        public Integer raw(Control control, Field field) {
            int index = control.fields.indexOf(field);
            if (index < 0 || control.input() != input) return null;
            return words.get(control.start + index);
        }

        public Integer known(Control control, Field field) {
            Integer word = raw(control, field);
            return word != null && control.valid(field, word) ? word : null;
        }

        public boolean valid() {
            for (var control : input ? List.of(Control.GATE) : OUTPUT) {
                for (var field : control.fields) {
                    if (known(control, field) == null) return false;
                }
            }
            return true;
        }

        public boolean writable() {
            return independent && valid();
        }
    }

    public record Edit(Control control, Map<Field, Integer> values) {
        public Edit {
            values = Map.copyOf(values);
            if (values.isEmpty() || values.entrySet().stream().anyMatch(e -> !control.valid(e.getKey(), e.getValue()))) {
                throw new IllegalArgumentException("Compact dynamics edit is outside the supported editor range");
            }
        }

        public static Edit full(Control control, int... words) {
            if (words.length != control.fields.size()) {
                throw new IllegalArgumentException("Wrong word count for compact " + control.name());
            }
            var values = new EnumMap<Field, Integer>(Field.class);
            for (int i = 0; i < words.length; i++) values.put(control.fields.get(i), words[i]);
            return new Edit(control, values);
        }

        public Snapshot apply(Snapshot before) {
            var words = new ArrayList<>(before.words());
            for (var field : values.keySet()) words.set(control.start + control.fields.indexOf(field), values.get(field));
            return new Snapshot(words, before.input(), before.independent());
        }

        public byte[] payload(int selector, Snapshot target) {
            int size = 2 * control.fields.size();
            var buffer = ByteBuffer.allocate(5 + size).order(ByteOrder.LITTLE_ENDIAN);
            buffer.put((byte) 0).put((byte) 1).put((byte) (size + 2)).put((byte) control.opcode).put((byte) selector);
            for (int i = 0; i < control.fields.size(); i++) {
                buffer.putShort(target.words().get(control.start + i).shortValue());
            }
            return buffer.array();
        }
    }
}
