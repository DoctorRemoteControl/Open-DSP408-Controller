package de.drremote.dsp408controller.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HexFormat;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import de.drremote.dsp408.api.MeterDto;
import de.drremote.dsp408.api.MeterStateDto;
import de.drremote.dsp408controller.core.decode.MeterPayloadDecoder;
import de.drremote.dsp408controller.core.library.DspLibraryLoader;
import de.drremote.dsp408controller.core.protocol.DspChannel;
import de.drremote.dsp408controller.core.state.MeterLevelDecoder;

class DspRuntimeMeterDtoTest {

    @Test
    void rendersTheFirSilenceMarkerAtTheMeterFloor() throws Exception {
        DspRuntimeComponent runtime = new DspRuntimeComponent();
        runtime.withController(controller -> {
            controller.setPreferredLibraryType("fir408");
            controller.state().markMeterFromDevice(DspChannel.IN_A, 0x7F, 0xFF, 0x22, "test-cmd40");
            return null;
        });

        MeterDto meter = runtime.getMeter("ina");
        assertEquals(-60.0, meter.levelDb());
        assertFalse(meter.channelMappingConfirmed());
        assertTrue(meter.editorChannelMappingConfirmed());
        assertNull(meter.editorLevelDb());
        assertEquals(0xFF7F, meter.rawValue());
        assertEquals(0x22, meter.aux());
    }

    @Test
    void exposesInvalidFirAmplitudesAsUnknownWithoutClearingLimiterBits() throws Exception {
        DspRuntimeComponent runtime = new DspRuntimeComponent();
        var state = runtime.withController(controller -> {
            controller.setPreferredLibraryType("fir408");
            return controller.state();
        });
        var decoder = new MeterPayloadDecoder(state, null, DspLibraryLoader.loadFir408());
        byte[] frame = HexFormat.ofDelimiter(" ").parseHex("01 00 2B 40 35 3F 69 BC BF 92 C0 7F 01 A6 36 5A "
                + "BC BF 92 A5 36 90 A4 36 E9 A6 36 59 A0 36 A7 A5 36 90 A4 36 E9 A5 36 DA 00 81 2E 09 00 00");
        decoder.decode(frame);
        assertTrue(runtime.getMeter("ina").clipActive());

        frame[4] = (byte) 0x80;
        frame[5] = 0x7F;
        frame[6] = 0;
        decoder.decode(frame);
        for (String id : new String[] {"ina", "inb", "inc", "out1"}) {
            MeterDto meter = runtime.getMeter(id);
            assertNull(meter.levelDb(), id);
            assertNull(meter.clipActive(), id);
            assertFalse(meter.levelConfirmedFromDevice(), id);
        }
        assertEquals(0x7F80, runtime.getMeter("ina").rawValue());
        assertNull(runtime.getMeter("ina").limiterActive());
        assertTrue(runtime.getMeter("out1").limiterActive());
        assertTrue(runtime.getMeter("out8").limiterActive());
        assertEquals(-60.0, runtime.getMeter("out8").levelDb());
    }

    @Test
    void suppressesFirLimiterBitsAfterTheEditorControlsDisableTheChannel() throws Exception {
        DspRuntimeComponent runtime = new DspRuntimeComponent();
        var library = DspLibraryLoader.loadFir408();
        var state = runtime.withController(controller -> {
            controller.setPreferredLibraryType("fir408");
            var dsp = controller.state();
            for (DspChannel channel : new DspChannel[] {DspChannel.OUT_2, DspChannel.OUT_3, DspChannel.OUT_4}) {
                var field = library.limiterReadLocation(channel).ratio();
                byte[] block = new byte[50];
                block[field.dataOffset()] = (byte) (channel == DspChannel.OUT_2 ? 0 : 15);
                dsp.storeBlock(field.blockIndex(), block);
                dsp.markLimiterFromDevice(channel, 50, 500, 0, channel == DspChannel.OUT_3 ? 20 : -70, "limit block");
            }
            return dsp;
        });
        byte[] payload = new byte[46];
        payload[0] = 1;
        payload[2] = 0x2B;
        payload[3] = 0x40;
        payload[41] = 0x0E;
        new MeterPayloadDecoder(state, null, library).decode(payload);

        for (String id : new String[] {"out2", "out3"}) {
            assertFalse(runtime.getMeter(id).limiterActive(), id);
            assertFalse(runtime.getLimiter(id).runtimeActive(), id);
        }
        assertTrue(runtime.getMeter("out4").limiterActive());
        assertTrue(runtime.getLimiter("out4").runtimeActive());
        assertEquals("0E", runtime.getMeters().rawPayloadHex().substring(41 * 3, 41 * 3 + 2));
    }

    @Test
    void readsOneCompleteFirMeterReplyWhileTheReceiverIsStillLogging() throws Exception {
        DspRuntimeComponent runtime = new DspRuntimeComponent();
        var state = runtime.withController(controller -> {
            controller.setPreferredLibraryType("fir408");
            return controller.state();
        });
        var library = DspLibraryLoader.loadFir408();
        var hex = HexFormat.ofDelimiter(" ").withUpperCase();
        byte[] idle = hex.parseHex("01 00 2B 40 A0 36 A7 A5 36 91 A3 36 66 A6 36 5A A0 36 A7 A5 36 90 "
                + "A4 36 E9 A6 36 59 A0 36 A7 A5 36 90 A4 36 E9 A5 36 DA 00 00 2E 09 00 00");
        byte[] active = idle.clone();
        active[4] = 0x35;
        active[5] = 0x3F;
        active[16] = 0x47;
        active[17] = 0x3C;
        active[18] = (byte) 0xDC;
        active[40] = 0x01;
        active[41] = 0x01;
        new MeterPayloadDecoder(state, null, library).decode(idle);

        var firstLog = new CountDownLatch(1);
        var resumeLogging = new CountDownLatch(1);
        var receiver = Executors.newSingleThreadExecutor();
        try {
            var decode = receiver.submit(() -> new MeterPayloadDecoder(state, message -> {
                firstLog.countDown();
                try {
                    assertTrue(resumeLogging.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(error);
                }
            }, library).decode(active));

            assertTrue(firstLog.await(5, TimeUnit.SECONDS));
            MeterStateDto snapshot = runtime.getMeters();
            assertEquals(hex.formatHex(active), snapshot.rawPayloadHex());
            MeterDto output = snapshot.channels().get(DspChannel.OUT_1.index());
            assertEquals(0x3C47, output.rawValue());
            assertEquals(0xDC, output.aux());
            assertEquals(MeterLevelDecoder.decodeFir408Db(0x3C47, 0xDC), output.levelDb());
            assertTrue(output.limiterActive());
            assertTrue(snapshot.channels().get(DspChannel.IN_A.index()).clipActive());
            assertEquals(1, snapshot.statusByteRaw());
            assertEquals(output, runtime.getMeter("out1"));
            var runtimeState = runtime.requestRuntimeMeters();
            assertEquals(snapshot, runtimeState.meters());
            assertTrue(runtimeState.limiters().getFirst().runtimeActive());

            resumeLogging.countDown();
            decode.get(5, TimeUnit.SECONDS);
        } finally {
            resumeLogging.countDown();
            receiver.shutdownNow();
        }
    }

    @Test
    void exposesLevelAuxAndLimiterStateThroughPublicDtos() throws Exception {
        DspRuntimeComponent runtime = new DspRuntimeComponent();
        runtime.withController(controller -> {
            controller.state().markMeterFromDevice(
                    DspChannel.IN_A,
                    0x26,
                    0x3C,
                    0x91,
                    "test-meter"
            );
            controller.state().markMeterFromDevice(
                    DspChannel.OUT_1,
                    0xA4,
                    0x3B,
                    0x76,
                    "test-meter"
            );
            controller.state().markLimiterRuntimeActive(
                    DspChannel.OUT_1,
                    true,
                    "test-limiter"
            );
            controller.state().markMeterClipFromDevice(
                    DspChannel.IN_A,
                    true,
                    "test-meter-threshold"
            );
            byte[] payload = new byte[46];
            payload[3] = 0x40;
            payload[40] = 0x01;
            payload[41] = 0x02;
            payload[42] = 0x03;
            payload[43] = 0x04;
            payload[44] = 0x05;
            payload[45] = 0x06;
            controller.state().markMeterRuntimePayloadFromDevice(payload, "test-cmd40");
            return null;
        });

        MeterStateDto meters = runtime.getMeters();
        MeterDto input = runtime.getMeter("ina");
        MeterDto output = runtime.getMeter("out1");

        assertEquals(12, meters.channels().size());
        assertEquals(0x3C26, input.rawValue());
        assertEquals(0x91, input.aux());
        assertEquals(0.05, input.levelDb(), 0.01);
        assertNull(input.limiterActive());
        assertTrue(input.clipActive());
        assertTrue(input.clipDerivedFromDeviceMeter());
        assertFalse(input.clipThresholdConfirmed());
        assertEquals("test-meter-threshold", input.lastClipUpdateSource());
        assertEquals(0x3BA4, output.rawValue());
        assertEquals(0x76, output.aux());
        assertTrue(output.limiterActive());
        assertTrue(output.limiterConfirmedFromDevice());
        assertTrue(output.limiterMappingConfirmed());
        assertNull(output.clipActive());
        assertEquals("00 00 00 40 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 01 02 03 04 05 06",
                meters.rawPayloadHex());
        assertEquals(java.util.List.of(1, 2, 3, 4, 5, 6), meters.tailBytesRaw());
        assertEquals("test-cmd40", meters.lastRawPayloadUpdateSource());
        assertTrue(meters.rawPayloadConfirmedFromDevice());
    }
}
