package de.drremote.dsp408controller.core.decode;

import java.util.Locale;
import java.util.function.Consumer;
import java.util.function.Supplier;

import de.drremote.dsp408controller.core.library.DspLibrary;
import de.drremote.dsp408controller.core.library.DspMuteReadEvidence;
import de.drremote.dsp408controller.core.library.MuteReadSpec;
import de.drremote.dsp408controller.core.protocol.DspChannel;
import de.drremote.dsp408controller.core.state.DspState;

public final class MuteBlockDecoder implements BlockDecoder {
    private final DspState state;
    private final Consumer<String> log;
    private final MuteReadSpec spec;
    private final DspLibrary library;
    private final Supplier<String> deviceVersion;

    public MuteBlockDecoder(DspState state, Consumer<String> log, DspLibrary library) {
        this(state, log, library, () -> null);
    }

    MuteBlockDecoder(DspState state, Consumer<String> log, DspLibrary library, Supplier<String> deviceVersion) {
        this.state = state;
        this.log = log;
        this.spec = library.muteReadSpec();
        this.library = library;
        this.deviceVersion = deviceVersion;
    }

    @Override
    public void decode(int blockIndex, byte[] data) {
        if (spec == null
                || !spec.confirmedFromDevice()
                || data == null
                || blockIndex != spec.blockIndex()) {
            return;
        }

        int lastOffset = Math.max(spec.inputDataOffset(), spec.outputDataOffset());
        if (data.length < lastOffset + spec.maskByteWidth()) {
            return;
        }

        int inputMask = readMask(data, spec.inputDataOffset());
        int outputMask = readMask(data, spec.outputDataOffset());
        String firmware = deviceVersion.get();

        for (DspChannel channel : DspChannel.values()) {
            if (!DspMuteReadEvidence.supports(library, channel, firmware)) {
                continue;
            }
            boolean input = channel.index() < 4;
            int bit = input ? channel.index() : channel.index() - 4;
            int mask = input ? inputMask : outputMask;
            state.markMutedFromDevice(channel, (mask & (1 << bit)) != 0,
                    maskSource(input ? spec.inputDataOffset() : spec.outputDataOffset()));
        }

        if (log != null) {
            String format = spec.maskByteWidth() == 2
                    ? "MUTE RX inputs=0x%04X outputs=0x%04X"
                    : "MUTE RX inputs=0x%02X outputs=0x%02X";
            log.accept(String.format(
                    Locale.ROOT,
                    format,
                    inputMask,
                    outputMask
            ));
        }
    }

    private String maskSource(int dataOffset) {
        return String.format(Locale.ROOT, "block:%02X@%02X", spec.blockIndex(), dataOffset);
    }

    private int readMask(byte[] data, int offset) {
        int low = data[offset] & 0xFF;
        return spec.maskByteWidth() == 2 ? low | ((data[offset + 1] & 0xFF) << 8) : low;
    }
}
