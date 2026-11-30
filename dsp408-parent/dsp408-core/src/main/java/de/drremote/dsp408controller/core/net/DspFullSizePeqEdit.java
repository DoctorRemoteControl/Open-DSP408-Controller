package de.drremote.dsp408controller.core.net;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.UnaryOperator;

import de.drremote.dsp408controller.core.library.CompactPeq;
import de.drremote.dsp408controller.core.library.DspLibrary;
import de.drremote.dsp408controller.core.library.DspLibraryLoader;
import de.drremote.dsp408controller.core.library.DspWriteCapabilities.Operation;
import de.drremote.dsp408controller.core.library.FullSizePeqBand;
import de.drremote.dsp408controller.core.protocol.DspChannel;
import de.drremote.dsp408controller.core.service.UnsupportedDspOperationException;

/** Read, edit and verify one stored PEQ record on an identified TCP or USB session. */
final class DspFullSizePeqEdit {
    private static final Map<String, DspLibrary> CATALOGS = new ConcurrentHashMap<>();

    private DspFullSizePeqEdit() {}

    static void apply(DspClient client, DspCommandDispatcher dispatcher, String firmware, BooleanSupplier current,
                      DspChannel channel, int band, UnaryOperator<CompactPeq.Band> edit, Runnable invalidate)
            throws IOException {
        if (!("FIR408 V0113P".equals(firmware) || "DSP408 V0104".equals(firmware))
                || (client.usesUsb() && !client.supportsUsbProcessingWrites())) {
            throw new UnsupportedDspOperationException("PEQ edits require a confirmed readback layout and write transport");
        }
        var library = CATALOGS.computeIfAbsent(firmware, DspLibraryLoader::loadForDeviceVersion);
        var operation = CompactPeq.isInput(channel) ? Operation.INPUT_PEQ : Operation.OUTPUT_PEQ;
        if (!library.writeCapabilities().supports(operation, channel)) {
            throw new UnsupportedDspOperationException("PEQ write unavailable for " + channel);
        }
        var layout = FullSizePeqBand.forChannel(library, channel).stream().filter(row -> row.band() == band)
                .findFirst().orElseThrow(() -> new UnsupportedDspOperationException("No PEQ band readback layout"));
        var links = client.readDsp408ChannelLinks(current);
        if (links.stream().noneMatch(row -> row.channel() == channel && row.owner() == channel
                && row.members().equals(List.of(channel)))) {
            throw new UnsupportedDspOperationException("PEQ edit requires an independent target channel");
        }
        var bank = DspChannelLinkLayout.forVersion(firmware);
        var blocks = client.readDsp408SettingsBlocks(layout.blocks(), current, bank);
        var before = layout.read(blocks);
        if (!before.valid()) throw new IOException("Stored PEQ fields are outside the supported range");
        var target = edit.apply(before);
        if (!target.valid()) throw new IllegalArgumentException("PEQ value outside the editor range");
        if (target.equals(before)) return;
        layout.store(blocks, target);
        byte[] payload = target.payload(channel.index(), band - 1);
        try {
            if (client.usesUsb()) dispatcher.requestUsbProcessing(payload, current, false);
            else dispatcher.request(payload, current);
            var after = client.readDsp408SettingsBlocks(layout.blocks(), current, bank);
            for (var entry : blocks.entrySet()) {
                if (!Arrays.equals(entry.getValue(), after.get(entry.getKey()))) {
                    throw new IOException("PEQ or neighboring settings changed in block " + entry.getKey());
                }
            }
            if (!links.equals(client.readDsp408ChannelLinks(current))) throw new IOException("PEQ channel links changed");
        } catch (IOException | RuntimeException failure) {
            invalidate.run();
            throw failure;
        }
    }
}
