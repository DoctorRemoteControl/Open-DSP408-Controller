package de.drremote.dsp408controller.core.decode;

import java.util.Locale;
import java.util.function.Consumer;

import de.drremote.dsp408controller.core.codec.DspCodecRegistry;
import de.drremote.dsp408controller.core.codec.DspCodecRegistry.FilterCodecs;
import de.drremote.dsp408controller.core.codec.ValueCodec;
import de.drremote.dsp408controller.core.library.DspLibrary;
import de.drremote.dsp408controller.core.library.PeqFieldLocation;
import de.drremote.dsp408controller.core.protocol.DspChannel;
import de.drremote.dsp408controller.core.protocol.PeqFilterType;
import de.drremote.dsp408controller.core.state.PeqBandState;

/** Decodes each field from the V0104 block that actually arrived. */
final class V0104PeqBlockReader {
    private static final int MAX_GAIN_RAW = 240;
    private static final int MAX_FREQUENCY_RAW = 300;
    private static final int MAX_Q_RAW = 100;
    private static final int MAX_TYPE_RAW = 8;

    private final int block;
    private final byte[] data;
    private final FilterCodecs codecs;
    private final Consumer<String> log;

    V0104PeqBlockReader(int block, byte[] data, FilterCodecs codecs, Consumer<String> log) {
        this.block = block;
        this.data = data;
        this.codecs = codecs;
        this.log = log;
    }

    static boolean supports(DspLibrary library, String firmware) {
        return "DSP408 V0104".equals(firmware) && !library.hasFirFeatures();
    }

    boolean readValues(PeqBandState band, PeqFieldLocation gain, PeqFieldLocation frequency,
                       PeqFieldLocation q, PeqFieldLocation type) {
        Integer gainRaw = read(gain, 2);
        if (gainRaw != null) {
            Double value = decode(gainRaw, MAX_GAIN_RAW, DspCodecRegistry.peqGain());
            band.updateGain(value, source(gain.dataOffset(), gainRaw), value != null);
        }

        Integer frequencyRaw = read(frequency, 2);
        if (frequencyRaw != null) {
            Double value = decode(frequencyRaw, MAX_FREQUENCY_RAW, codecs.frequency());
            band.updateFrequency(value, source(frequency.dataOffset(), frequencyRaw), value != null);
        }

        Integer qRaw = read(q, 1);
        if (qRaw != null) {
            Double value = decode(qRaw, MAX_Q_RAW, codecs.q());
            band.updateQ(value, qRaw, source(q.dataOffset(), qRaw), value != null);
        }

        Integer typeRaw = read(type, 1);
        if (typeRaw != null) {
            PeqFilterType value = typeRaw <= MAX_TYPE_RAW ? PeqFilterType.fromRaw(typeRaw) : null;
            band.updateFilterType(value, source(type.dataOffset(), typeRaw), value != null);
        }
        return gainRaw != null || frequencyRaw != null || qRaw != null || typeRaw != null;
    }

    boolean readBypass(PeqBandState band, int maskBlock, int offset, int bit) {
        Integer raw = read(maskBlock, offset, 1);
        if (raw == null) {
            return false;
        }
        band.updateBypass((raw & (1 << bit)) != 0, source(offset, raw) + " bit=" + bit, true);
        return true;
    }

    void logBand(DspChannel channel, PeqBandState band) {
        if (log != null) {
            var type = band.filterType();
            Boolean bypass = band.bypass();
            log.accept(String.format(Locale.ROOT,
                    "%s RX %s PEQ%d -> type=%s gain=%s dB freq=%s Hz q=%s bypass=%s (block %02X)",
                    channel.index() < 4 ? "IPEQ" : "OPEQ", channel.displayName(), band.bandIndex(),
                    type == null ? "unknown" : type.displayName(), band.gainDb(), band.frequencyHz(), band.q(),
                    bypass == null ? "unknown" : bypass ? "on" : "off", block));
        }
    }

    private Integer read(PeqFieldLocation location, int width) {
        return read(location.blockIndex(), location.dataOffset(), width);
    }

    private Integer read(int fieldBlock, int offset, int width) {
        if (fieldBlock != block || offset < 0 || offset > data.length - width) {
            return null;
        }
        int low = data[offset] & 0xFF;
        return width == 1 ? low : low | ((data[offset + 1] & 0xFF) << 8);
    }

    private String source(int offset, int raw) {
        return "blocks:%02X@%02X raw=%d".formatted(block, offset, raw);
    }

    private static Double decode(int raw, int maximum, ValueCodec codec) {
        return raw <= maximum ? codec.rawToDouble(raw) : null;
    }
}
