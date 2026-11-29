package de.drremote.dsp408controller.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.fasterxml.jackson.databind.ObjectMapper;
import de.drremote.dsp408.api.ChannelDto;
import de.drremote.dsp408.api.MeterDto;
import de.drremote.dsp408.api.ParameterWriteRequestDto;
import de.drremote.dsp408.api.ParameterWriteStatus;
import de.drremote.dsp408controller.core.decode.MiniUsbReadback;
import de.drremote.dsp408controller.core.net.DspClient;
import de.drremote.dsp408controller.core.net.DspConnectionConfig;
import de.drremote.dsp408controller.core.protocol.CrossoverSlope;
import de.drremote.dsp408controller.core.protocol.DspChannel;
import de.drremote.dsp408controller.core.service.UnsupportedDspOperationException;

class DspRuntimeMiniUsbTest {
    private static final List<String> CHANNEL_IDS = List.of("ina", "inb", "inc", "ind", "out1", "out2", "out3", "out4");
    private static final byte[] METER = HexFormat.ofDelimiter(" ").parseHex(
            "01 00 1C 40 10 00 00 00 02 00 02 00 00 00 00 00 00 08 00 00 01 00 00 04 00 FF FF FF AF 01 01");

    @ParameterizedTest
    @ValueSource(strings = {"4x4MINI V010", "4x4MINIPRO V010"})
    void projectsOnlyPhysicalReadOnlyCapabilities(String version) throws Exception {
        var runtime = miniRuntime(version);
        try {
            var capabilities = runtime.getCapabilities();
            assertTrue(capabilities.connected());
            assertTrue(capabilities.firmwareRecognized());
            assertEquals(version, capabilities.deviceVersion());
            assertEquals(CHANNEL_IDS, capabilities.channels().stream().map(channel -> channel.id()).toList());
            assertEquals(CHANNEL_IDS, runtime.getChannels().stream().map(ChannelDto::id).toList());
            assertFalse(capabilities.presetExportSupported());
            assertFalse(capabilities.nativePresetWritable());
            assertFalse(capabilities.usbProcessingWritable());
            assertFalse(capabilities.channelNameWritable());
            for (var channel : capabilities.channels()) {
                for (var parameter : channel.parameters()) {
                    assertFalse(parameter.writable());
                    assertEquals(!"delay".equals(parameter.name()) || channel.id().startsWith("out"),
                            parameter.readbackSupported());
                }
            }
            assertEquals(ParameterWriteStatus.REJECTED,
                    runtime.writeParameter(new ParameterWriteRequestDto("out1", "gain", 0.0)).status());
            assertThrows(IllegalArgumentException.class, () -> runtime.getChannel("out5"));
        } finally {
            runtime.deactivate();
        }
    }

    @Test
    void exposesConfirmedReadbackWithoutOpeningAClassicSettingsCache() throws Exception {
        var runtime = miniRuntime("4x4MINI V010");
        try {
            runtime.withController(controller -> {
                var state = controller.state();
                byte[] snapshot = new byte[50];
                System.arraycopy(" Front L".getBytes(java.nio.charset.StandardCharsets.US_ASCII), 0,
                        snapshot, 16, 8);
                state.storeBlock(0, snapshot);
                state.markGainFromDevice(DspChannel.IN_A, -60.0, "Mini USB settings");
                state.markMutedFromDevice(DspChannel.IN_A, true, "Mini USB settings");
                state.markPhaseFromDevice(DspChannel.OUT_2, true, "Mini USB settings");
                state.markDelayFromDevice(DspChannel.OUT_2, 1.0 / 48.0, "Mini USB settings");
                state.crossover(DspChannel.OUT_2).highPass()
                        .updateFromReadback(80.0, CrossoverSlope.LR_24, false, "Mini USB settings");
                return null;
            });
            var input = runtime.getChannel("ina");
            assertEquals(" Front L", new ObjectMapper().valueToTree(input).path("storedName").asText());
            assertEquals(-60.0, input.gainDb());
            assertTrue(input.gainConfirmedFromDevice());
            assertTrue(input.muted());
            assertTrue(input.muteConfirmedFromDevice());
            assertNull(input.delayMs());
            var output = runtime.getChannel("out2");
            assertTrue(output.phaseInverted());
            assertTrue(output.phaseConfirmedFromDevice());
            assertEquals(1.0 / 48.0, output.delayMs());
            assertTrue(output.delayConfirmedFromDevice());
            assertEquals(output.crossover(), runtime.getCrossover("out2"));
            assertEquals(80.0, output.crossover().highPass().frequencyHz());
            assertNull(output.crossover().lowPass());
            assertFalse(output.crossover().lanWriteSupported());
            assertThrows(UnsupportedDspOperationException.class, () -> runtime.getCrossover("ina"));

            var cacheField = DspRuntimeComponent.class.getDeclaredField("settingsCache");
            cacheField.setAccessible(true);
            var cache = (DspSettingsCache) cacheField.get(runtime);
            cache.initializeConnected(() -> true);
            assertEquals("READ_ONLY", runtime.getSettingsCacheStatus().phase());
            assertFalse(runtime.getSettingsCacheStatus().ready());
            assertEquals(0, runtime.getSettingsCacheStatus().expectedBlockCount());
            assertEquals(0, runtime.getSettingsCacheStatus().cachedBlockCount());
            assertTrue(runtime.getCachedBlockIndices().isEmpty());
            assertFalse(runtime.getCachedBlock("00").present());
            assertTrue(runtime.requestRuntimeMeters().cachedBlockIndices().isEmpty());
            assertThrows(UnsupportedDspOperationException.class, runtime::scanBlocks);
            assertThrows(UnsupportedDspOperationException.class, runtime::exportPresetSnapshot);
            assertThrows(UnsupportedDspOperationException.class, () -> runtime.loadPreset("U01"));
            assertThrows(UnsupportedDspOperationException.class, () -> runtime.readBlock("00"));
            assertThrows(UnsupportedDspOperationException.class, () -> runtime.sendRawHex("00 01 01 40"));
            assertEquals("READ_ONLY", runtime.getSettingsCacheStatus().phase());
            assertTrue(runtime.isConnected());
            runtime.disconnect();
            assertEquals(0, runtime.getSettingsCacheStatus().cachedBlockCount());
            assertTrue(runtime.getCachedBlockIndices().isEmpty());
            assertEquals(CHANNEL_IDS, runtime.getChannels().stream().map(ChannelDto::id).toList());
        } finally {
            runtime.deactivate();
        }
    }

    @Test
    void projectsUnsignedQ27LevelsAndSharedIndicators() throws Exception {
        var runtime = miniRuntime("4x4MINI V010");
        try {
            runtime.withController(controller -> {
                var state = controller.state();
                state.compressor(DspChannel.OUT_1).updateRatio(0, null, "Mini USB settings", true);
                state.compressor(DspChannel.OUT_2).updateRatio(7, null, "Mini USB settings", true);
                assertTrue(MiniUsbReadback.publishMeters(state, METER));
                return null;
            });
            var meters = runtime.getMeters();
            assertEquals(CHANNEL_IDS, meters.channels().stream().map(MeterDto::id).toList());
            assertEquals(0xAF, meters.statusByteRaw());
            assertEquals(List.of(0xAF, 1, 1), meters.tailBytesRaw());
            var json = new ObjectMapper().valueToTree(meters);
            assertEquals("true", json.path("globalInputSignal").asText());
            assertEquals("true", json.path("globalInputClip").asText());

            var input = runtime.getMeter("ina");
            assertEquals(-42.144199392949, input.levelDb(), 1e-9);
            assertTrue(input.levelConfirmedFromDevice());
            assertTrue(input.channelMappingConfirmed());
            assertNull(input.clipActive());
            assertFalse(input.clipThresholdConfirmed());

            var out1 = runtime.getMeter("out1");
            assertEquals(0.0, out1.levelDb(), 1e-9);
            assertNull(out1.limiterActive());
            assertFalse(out1.limiterMappingConfirmed());
            assertTrue(out1.outputDynamics().compressorActive());
            assertFalse(out1.outputDynamics().compressorIndicatorActive());
            assertNull(out1.outputDynamics().limiterIndicatorActive());
            assertTrue(runtime.getMeter("out2").outputDynamics().compressorIndicatorActive());
            assertNull(runtime.getMeter("out4").outputDynamics().compressorIndicatorActive());
            assertEquals(-282.5561976585498, runtime.getMeter("out4").levelDb(), 1e-9);
        } finally {
            runtime.deactivate();
        }
    }

    /** Attaches controller state at the USB session boundary without opening HID. */
    private static DspRuntimeComponent miniRuntime(String version) throws Exception {
        var runtime = new DspRuntimeComponent(false, true);
        runtime.withController(controller -> {
            var sessionType = Class.forName(DspClient.class.getPackageName() + ".DspClientSession");
            Object session = Proxy.newProxyInstance(sessionType.getClassLoader(), new Class<?>[] {sessionType},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "isRunning", "isConnected" -> true;
                        case "setResponseListener", "setDisconnectHandler", "finishClose" -> null;
                        case "beginClose" -> {
                            var constructor = method.getReturnType()
                                    .getDeclaredConstructor(boolean.class, boolean.class, Runnable.class);
                            constructor.setAccessible(true);
                            yield constructor.newInstance(false, false, (Runnable) () -> { });
                        }
                        default -> throw new AssertionError("Unexpected USB session call: " + method.getName());
                    });
            var clientConstructor = DspClient.class.getDeclaredConstructor(
                    DspConnectionConfig.class, Consumer.class, sessionType);
            clientConstructor.setAccessible(true);
            var client = clientConstructor.newInstance(DspConnectionConfig.usb(Optional.empty()), null, session);
            setField(client, "handshakeReady", true);
            setField(controller, "client", client);
            setField(controller, "deviceVersion", version);
            setField(controller, "miniUsbProfile", true);
            setField(controller, "startupReady", true);
            return null;
        });
        return runtime;
    }

    private static void setField(Object owner, String name, Object value) throws ReflectiveOperationException {
        var field = owner.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(owner, value);
    }
}
