package de.drremote.dsp408controller.runtime;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.function.Supplier;

import de.drremote.dsp408.api.BlockDto;
import de.drremote.dsp408.api.PresetSnapshotDto;
import de.drremote.dsp408.api.PresetStoreResultDto;
import de.drremote.dsp408.api.RawTxDto;
import de.drremote.dsp408controller.core.protocol.DspProtocol;
import de.drremote.dsp408controller.core.service.DspController;
import de.drremote.dsp408controller.util.Hex;

/** Owns preset export, recall, store and readback confirmation. */
final class DspPresetManager {
    private static final long RECALL_SETTLE_MS = 1_500L;
    private static final long STORE_SETTLE_MS = 8_000L;

    private final DspController controller;
    private final DspRuntimeDtoMapper dtoMapper;
    private final DspTransactionCoordinator transactions;
    private final DspSettingsCache settingsCache;
    private final Supplier<String> dspId;
    private final Runnable invalidateAutoLimitUndo;
    private final Consumer<String> log;

    DspPresetManager(
            DspController controller,
            DspRuntimeDtoMapper dtoMapper,
            DspTransactionCoordinator transactions,
            DspSettingsCache settingsCache,
            Supplier<String> dspId,
            Runnable invalidateAutoLimitUndo,
            Consumer<String> log
    ) {
        this.controller = controller;
        this.dtoMapper = dtoMapper;
        this.transactions = transactions;
        this.settingsCache = settingsCache;
        this.dspId = dspId;
        this.invalidateAutoLimitUndo = invalidateAutoLimitUndo;
        this.log = log;
    }

    PresetSnapshotDto exportSnapshot() throws Exception {
        var cache = settingsCache.synchronize("preset JSON export");
        if (!cache.ready()) throw new IOException(cache.message());

        List<BlockDto> blocks = new ArrayList<>();
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        for (int index = 0; index <= controller.maxParameterBlockIndex(); index++) {
            byte[] data = controller.state().getBlock(index);
            if (data == null) {
                throw new IllegalStateException(
                        "Preset export is incomplete: parameter block "
                                + DspRuntimeDtoMapper.formatIndexHex(index) + " is missing."
                );
            }
            digest.update((byte) index);
            digest.update((byte) (data.length & 0xFF));
            digest.update(data);
            blocks.add(dtoMapper.block(index, data));
        }

        byte[] blockZero = controller.state().getBlock(0);
        return new PresetSnapshotDto(
                "fir408-preset-snapshot/1",
                dspId.get(),
                controller.libraryType(),
                System.currentTimeMillis(),
                decodeCurrentName(blockZero),
                Hex.format(digest.digest()).replace(" ", "").toLowerCase(Locale.ROOT),
                dtoMapper.state(),
                blocks
        );
    }

    RawTxDto load(String slotLabel) throws Exception {
        return load(DspProtocol.parsePresetSlot(slotLabel, controller.deviceVersion()));
    }

    RawTxDto load(int presetIndex) throws Exception {
        return load(presetIndex, () -> { });
    }

    RawTxDto load(int presetIndex, Runnable preflight) throws Exception {
        settingsCache.requireClassicSettings();
        byte[] payload = DspProtocol.loadPreset(presetIndex, controller.deviceVersion());
        // Auto-Limit can hold its monitor while entering the settings transaction.
        if (controller.isConnected()) {
            invalidateAutoLimitUndo.run();
        }
        return transactions.withMetersPaused(() -> {
            settingsCache.requireClassicSettings();
            preflight.run();
            if (controller.isConnected()) {
                settingsCache.markStale("Preset recall may change the active settings.");
            }
            controller.loadPreset(presetIndex);
            Thread.sleep(RECALL_SETTLE_MS);
            var cache = settingsCache.synchronize("preset recall " + presetIndex);
            if (!cache.ready()) {
                throw new IOException(cache.message());
            }
            return dtoMapper.rawTx(payload);
        });
    }

    PresetStoreResultDto store(String slotLabel, String name) throws Exception {
        return store(slotLabel, name, () -> { });
    }

    PresetStoreResultDto store(String slotLabel, String name, Runnable preflight) throws Exception {
        settingsCache.requireClassicSettings();
        int presetIndex = DspProtocol.parsePresetSlot(slotLabel, controller.deviceVersion());
        byte[] namePayload = DspProtocol.buildPresetName(name);
        byte[] storePayload = DspProtocol.storePreset(presetIndex, controller.deviceVersion());
        String normalizedName = decodeNamePayload(namePayload);

        String confirmedName = transactions.withMetersPaused(() -> {
            settingsCache.requireClassicSettings();
            preflight.run();
            String version = controller.deviceVersion();
            if ("DSP408 V0104".equals(version)) {
                if (controller.isConnected()) {
                    settingsCache.markStale("Preset store may change the active preset name in block 0.");
                }
                return controller.storeDsp408PresetAndReadName(presetIndex, normalizedName);
            }
            if ("FIR408 V0113P".equals(version)) {
                return storeFir408(presetIndex, normalizedName);
            }
            String readbackName = null;
            for (int attempt = 1; attempt <= 2; attempt++) {
                controller.setPresetName(normalizedName);
                controller.storePreset(presetIndex);
                controller.sendRaw(DspProtocol.keepAlive());
                // Wait for the flash write before the legacy block-0 readback.
                Thread.sleep(STORE_SETTLE_MS);
                byte[] blockZero = transactions.readFreshParameterBlock(0);
                readbackName = decodeCurrentName(blockZero);
                if (normalizedName.equals(readbackName)) {
                    return readbackName;
                }
                log.accept("Preset store block-0 readback mismatch for " + slotLabel
                        + " attempt " + attempt + ": expected=" + normalizedName
                        + " actual=" + readbackName);
            }
            return readbackName;
        });

        if (!normalizedName.equals(confirmedName)) {
            throw new IllegalStateException(
                    "Preset " + slotLabel
                            + " could not be confirmed after storing; read back name was "
                            + (confirmedName == null ? "missing" : confirmedName) + "."
            );
        }

        return new PresetStoreResultDto(
                String.format(Locale.ROOT, "U%02d", presetIndex),
                presetIndex,
                normalizedName,
                System.currentTimeMillis(),
                true,
                confirmedName,
                List.of(dtoMapper.rawTx(namePayload), dtoMapper.rawTx(storePayload))
        );
    }

    private String storeFir408(int presetIndex, String normalizedName) throws IOException {
        var session = controller.openParameterSession();
        boolean confirmed = false;
        try {
            String readback = session.storeFir408PresetAndReadName(presetIndex, normalizedName);
            confirmed = normalizedName.equals(readback);
            return readback;
        } finally {
            if (!confirmed && session.isCurrent()) {
                settingsCache.markStale("Preset store may have changed the active preset name in block 0.");
            }
        }
    }

    RawTxDto readName(int presetIndex) throws Exception {
        settingsCache.requireClassicSettings();
        controller.readPresetName(presetIndex);
        return dtoMapper.rawTx(DspProtocol.readPresetName(presetIndex, controller.deviceVersion()));
    }

    static String decodeCurrentName(byte[] blockZero) {
        return DspProtocol.activePresetName(blockZero);
    }

    static String decodeNamePayload(byte[] payload) {
        int end = payload.length;
        while (end > 4 && payload[end - 1] == 0x20) {
            end--;
        }
        return new String(payload, 4, end - 4, StandardCharsets.US_ASCII);
    }
}
