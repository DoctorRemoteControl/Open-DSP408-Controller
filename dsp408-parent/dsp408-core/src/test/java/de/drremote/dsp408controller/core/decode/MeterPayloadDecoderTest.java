package de.drremote.dsp408controller.core.decode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import de.drremote.dsp408controller.core.library.DspLibrary;
import de.drremote.dsp408controller.core.library.DspLibraryLoader;
import de.drremote.dsp408controller.core.protocol.DspChannel;
import de.drremote.dsp408controller.core.state.DspState;

class MeterPayloadDecoderTest {

    @Test
    void decodesPhysicalFir408FortySixByteResponse() {
        DspLibrary library = DspLibraryLoader.loadFir408();
        DspState state = new DspState();
        MeterPayloadDecoder decoder = new MeterPayloadDecoder(state, null, library);

        byte[] payload = new byte[46];
        payload[0] = 0x01;
        payload[2] = 0x2B;
        payload[3] = 0x40;

        putMeter(payload, 0, 0x3C26, 0x91);
        putMeter(payload, 4, 0x3BA4, 0x76);
        putMeter(payload, 11, 0x3D22, 0xDD);
        payload[40] = 0x0B;
        payload[41] = (byte) 0x81;
        payload[42] = 0x11;
        payload[43] = 0x22;
        payload[44] = 0x33;
        payload[45] = 0x44;

        decoder.decode(payload);

        assertEquals(46, library.meterLayout().responseLengthBytes());
        assertEquals(0x3C26, state.meterState().channel(DspChannel.IN_A).rawValue());
        assertEquals(0x91, state.meterState().channel(DspChannel.IN_A).slotByte2());
        assertEquals(0x3BA4, state.meterState().channel(DspChannel.OUT_1).rawValue());
        assertEquals(0x3D22, state.meterState().channel(DspChannel.OUT_8).rawValue());
        assertEquals(0x0B, state.meterState().statusByteRaw());
        assertEquals(46, state.meterState().lastRuntimePayload().length);
        assertEquals(0x11, state.meterState().lastRuntimePayload()[42] & 0xFF);
        assertEquals("cmd40", state.meterState().lastRuntimePayloadUpdateSource());
        assertTrue(state.meterState().runtimePayloadConfirmedFromDevice());
        assertFalse(state.meterState().channel(DspChannel.IN_A).clipActive());
        assertTrue(state.meterState().channel(DspChannel.IN_A).clipDerivedFromDeviceMeter());
        assertTrue(state.limiter(DspChannel.OUT_1).runtimeActive());
        assertFalse(state.limiter(DspChannel.OUT_2).runtimeActive());
        assertTrue(state.limiter(DspChannel.OUT_8).runtimeActive());
    }

    @Test
    void usesTheLegacyInputClipEstimateUntilFirmwareIsIdentified() {
        DspLibrary library = DspLibraryLoader.loadFir408();
        DspState state = new DspState();
        var version = new AtomicReference<String>();
        var router = new DspPayloadRouter(state, null, version::set, null, library, version::get);

        byte[] payload = new byte[46];
        payload[0] = 0x01;
        payload[2] = 0x2B;
        payload[3] = 0x40;
        putMeter(payload, 0, 0x3F2F, 0xFF);
        putMeter(payload, 1, 0x3F30, 0x00);
        putMeter(payload, 4, 0x3F31, 0x00);

        router.onPayload(payload);

        assertFalse(state.meterState().channel(DspChannel.IN_A).clipActive());
        assertTrue(state.meterState().channel(DspChannel.IN_B).clipActive());
        assertTrue(state.meterState().channel(DspChannel.IN_A).clipDerivedFromDeviceMeter());
        assertTrue(state.meterState().channel(DspChannel.IN_B).clipDerivedFromDeviceMeter());
        assertNull(state.meterState().channel(DspChannel.IN_C).clipActive());
        assertNull(state.meterState().channel(DspChannel.OUT_1).clipActive());
        assertFalse(state.meterState().channel(DspChannel.OUT_1).clipDerivedFromDeviceMeter());

        router.onPayload(HexFormat.of().parseHex("01000d13464952343038205630313135")); // FIR408 V0115
        router.onPayload(payload);
        for (DspChannel input : new DspChannel[]{DspChannel.IN_A, DspChannel.IN_B, DspChannel.IN_C, DspChannel.IN_D}) {
            assertNull(state.meterState().channel(input).clipActive());
            assertFalse(state.meterState().channel(input).clipDerivedFromDeviceMeter());
        }
    }

    @Test
    void firSilenceMarkerClearsClipWithoutLosingTheRawBytes() {
        DspState state = new DspState();
        MeterPayloadDecoder decoder = new MeterPayloadDecoder(state, null, DspLibraryLoader.loadFir408());
        byte[] payload = new byte[46];
        payload[0] = 1;
        payload[2] = 0x2B;
        payload[3] = 0x40;
        putMeter(payload, 0, 0x3F35, 0);
        decoder.decode(payload);
        assertTrue(state.meterState().channel(DspChannel.IN_A).clipActive());

        putMeter(payload, 0, 0xFF7F, 0x22);
        putMeter(payload, 1, 0x3F35, 0);
        payload[41] = 1;
        decoder.decode(payload);

        var input = state.meterState().channel(DspChannel.IN_A);
        assertFalse(input.clipActive());
        assertEquals(0xFF7F, input.rawValue());
        assertEquals(0x22, input.slotByte2());
        assertTrue(state.meterState().channel(DspChannel.IN_B).clipActive());
        assertTrue(state.limiter(DspChannel.OUT_1).runtimeActive());
    }

    @Test
    void decodesTheObservedFir408Out8ClipAndLimitIndependently() {
        DspState state = new DspState();
        var version = new AtomicReference<String>();
        var router = new DspPayloadRouter(state, null, version::set, null,
                DspLibraryLoader.loadFir408(), version::get);
        var hex = HexFormat.of();
        // The near_high payload in fir408-led-and-test-tone-20261128/camera-trial.hex.
        byte[] payload = HexFormat.ofDelimiter(" ").parseHex("01 00 2B 40 26 3C 39 26 3C 39 26 3C FE 26 3D 33 "
                + "26 3C FD 26 3C FD 26 3C FD 26 3D 33 26 3C FD 26 3C FD 26 3C FD BC 3F 92 00 00 EA 08 00 00");
        var out8 = state.meterState().channel(DspChannel.OUT_8);

        router.onPayload(payload);
        assertNull(out8.clipActive());
        router.onPayload(hex.parseHex("01000d13464952343038205630313135")); // FIR408 V0115
        router.onPayload(payload);
        assertNull(out8.clipActive());

        router.onPayload(hex.parseHex("01000e1346495234303820563031313350")); // FIR408 V0113P
        router.onPayload(payload);
        assertEquals(Boolean.TRUE, out8.clipActive());
        assertTrue(out8.clipDerivedFromDeviceMeter());
        assertFalse(state.limiter(DspChannel.OUT_8).runtimeActive());

        putMeter(payload, 11, 0x3FB0, 0x54);
        payload[41] = (byte) 0x80;
        router.onPayload(payload);
        assertEquals(Boolean.FALSE, out8.clipActive());
        assertTrue(out8.clipDerivedFromDeviceMeter());
        assertTrue(state.limiter(DspChannel.OUT_8).runtimeActive());

        putMeter(payload, 11, 0x3FBC, 0x92);
        router.onPayload(payload);
        assertEquals(Boolean.TRUE, out8.clipActive());
        assertTrue(state.limiter(DspChannel.OUT_8).runtimeActive());

        for (int invalid : new int[] {0x80000000, 0xBF800000, 0x7FC00000, 0x7F800000}) {
            putPackedMeter(payload, 11, 0x3FBC9200);
            router.onPayload(payload);
            assertEquals(Boolean.TRUE, out8.clipActive());
            putPackedMeter(payload, 11, invalid);
            router.onPayload(payload);
            assertNull(out8.clipActive());
            assertFalse(out8.clipDerivedFromDeviceMeter());
            assertTrue(state.limiter(DspChannel.OUT_8).runtimeActive());
        }

        putMeter(payload, 11, 0xFF7F, 0x22);
        router.onPayload(payload);
        assertEquals(Boolean.FALSE, out8.clipActive());
        assertTrue(out8.clipDerivedFromDeviceMeter());
        assertEquals(0xFF7F, out8.rawValue());

        putMeter(payload, 11, 0x3FBC, 0x92);
        router.onPayload(payload);
        assertEquals(Boolean.TRUE, out8.clipActive());
        router.onPayload(hex.parseHex("01000d13464952343038205630313135"));
        router.onPayload(payload);
        assertNull(out8.clipActive());
        assertFalse(out8.clipDerivedFromDeviceMeter());
        assertTrue(state.limiter(DspChannel.OUT_8).runtimeActive());
    }

    @Test
    void appliesTheInclusiveMeasuredClipBoundsForEveryFir408Input() {
        DspState state = new DspState();
        var decoder = new MeterPayloadDecoder(state, null, DspLibraryLoader.loadFir408(), () -> "FIR408 V0113P");
        int[][] bounds = {
                {0x3F34F100, 0x3F35A000}, {0x3F34F100, 0x3F364300},
                {0x3F343100, 0x3F35A000}, {0x3F343100, 0x3F35A000}
        };
        byte[] payload = new byte[46];
        payload[0] = 1;
        payload[2] = 0x2B;
        payload[3] = 0x40;
        payload[40] = 0x0F;
        payload[41] = 0x40;

        for (int i = 0; i < bounds.length; i++) {
            var channel = DspChannel.values()[i];
            var meter = state.meterState().channel(channel);
            int off = bounds[i][0];
            int on = bounds[i][1];

            putPackedMeter(payload, i, off);
            decoder.decode(payload);
            assertEquals(Boolean.FALSE, meter.clipActive(), channel.displayName());
            assertTrue(meter.clipDerivedFromDeviceMeter(), channel.displayName());

            putPackedMeter(payload, i, on);
            decoder.decode(payload);
            assertEquals(Boolean.TRUE, meter.clipActive(), channel.displayName());

            for (int unknown : new int[]{off + 0x100, on - 0x100, 0x80000000, 0x7F800000}) {
                putPackedMeter(payload, i, unknown);
                decoder.decode(payload);
                assertNull(meter.clipActive(), channel.displayName());
                assertFalse(meter.clipDerivedFromDeviceMeter(), channel.displayName());
            }

            putMeter(payload, i, 0xFF7F, 0x22);
            decoder.decode(payload);
            assertEquals(Boolean.FALSE, meter.clipActive(), channel.displayName());
            assertEquals(0xFF7F, meter.rawValue());
            assertEquals(0x22, meter.slotByte2());
        }
        assertTrue(state.limiter(DspChannel.OUT_7).runtimeActive());
        assertFalse(state.limiter(DspChannel.OUT_8).runtimeActive());
    }

    @Test
    void appliesTheInclusiveMeasuredClipBoundsForEveryFir408Output() {
        DspState state = new DspState();
        var decoder = new MeterPayloadDecoder(state, null, DspLibraryLoader.loadFir408(), () -> "FIR408 V0113P");
        int[][] brackets = {
                {0x3FAFE800, 0x3FBB9400}, {0x3FAFE800, 0x3FBB9400}, {0x3FAFE800, 0x3FBB9400},
                {0x3FAFE800, 0x3FBB9400}, {0x3FAFE800, 0x3FBB9400}, {0x3FAFE800, 0x3FBB9400},
                {0x3FB04E00, 0x3FBC6700}, {0x3FB05400, 0x3FBC9200}
        };
        byte[] payload = new byte[46];
        payload[0] = 1;
        payload[2] = 0x2B;
        payload[3] = 0x40;

        var channels = DspChannel.values();
        for (int i = 0; i < brackets.length; i++) {
            int off = brackets[i][0];
            int on = brackets[i][1];
            var channel = channels[DspChannel.OUT_1.index() + i];
            var meter = state.meterState().channel(channel);

            putPackedMeter(payload, channel.index(), off);
            decoder.decode(payload);
            assertEquals(Boolean.FALSE, meter.clipActive(), channel.displayName());

            putPackedMeter(payload, channel.index(), off + 0x100);
            decoder.decode(payload);
            assertNull(meter.clipActive(), channel.displayName());

            putPackedMeter(payload, channel.index(), on);
            decoder.decode(payload);
            assertEquals(Boolean.TRUE, meter.clipActive(), channel.displayName());

            putPackedMeter(payload, channel.index(), on - 0x100);
            decoder.decode(payload);
            assertNull(meter.clipActive(), channel.displayName());
            assertFalse(meter.clipDerivedFromDeviceMeter(), channel.displayName());
        }
    }

    @Test
    void decodesFir408V0115pClipAroundTheAmbiguousWireValueOnEveryChannel() {
        DspState state = new DspState();
        var version = new AtomicReference<String>();
        var router = new DspPayloadRouter(state, null, version::set, null, DspLibraryLoader.loadFir408(), version::get);
        router.onPayload(HexFormat.of().parseHex("01000e1346495234303820563031313550"));
        byte[] payload = new byte[46];
        payload[0] = 1;
        payload[2] = 0x2B;
        payload[3] = 0x40;
        payload[41] = (byte) 0x81;

        for (DspChannel channel : DspChannel.values()) {
            int slot = channel.index();
            int ambiguous = slot < DspChannel.OUT_1.index() ? 0x3F353B00 : 0x3FB4CE00;
            var meter = state.meterState().channel(channel);

            putPackedMeter(payload, slot, ambiguous - 0x100);
            router.onPayload(payload);
            assertEquals(Boolean.FALSE, meter.clipActive(), channel.displayName());
            assertTrue(meter.clipDerivedFromDeviceMeter(), channel.displayName());

            putPackedMeter(payload, slot, ambiguous + 0x100);
            router.onPayload(payload);
            assertEquals(Boolean.TRUE, meter.clipActive(), channel.displayName());

            putPackedMeter(payload, slot, ambiguous);
            router.onPayload(payload);
            assertNull(meter.clipActive(), channel.displayName());
            assertFalse(meter.clipDerivedFromDeviceMeter(), channel.displayName());

            putPackedMeter(payload, slot, 0xFF7F2200);
            router.onPayload(payload);
            assertEquals(Boolean.FALSE, meter.clipActive(), channel.displayName());
            assertTrue(meter.clipDerivedFromDeviceMeter(), channel.displayName());

            for (int invalid : new int[]{0x80000000, 0xBF800000, 0x7F800000, 0x7FC00000}) {
                putPackedMeter(payload, slot, invalid);
                router.onPayload(payload);
                assertNull(meter.clipActive(), channel.displayName());
            }
        }
        assertTrue(state.limiter(DspChannel.OUT_1).runtimeActive());
        assertFalse(state.limiter(DspChannel.OUT_2).runtimeActive());
        assertTrue(state.limiter(DspChannel.OUT_8).runtimeActive());
    }

    private static void putPackedMeter(byte[] payload, int slot, int packedBits) {
        putMeter(payload, slot, packedBits >>> 16, (packedBits >>> 8) & 0xFF);
    }

    private static void putMeter(byte[] payload, int slot, int rawValue, int aux) {
        int offset = 4 + (slot * 3);
        payload[offset] = (byte) (rawValue & 0xFF);
        payload[offset + 1] = (byte) ((rawValue >>> 8) & 0xFF);
        payload[offset + 2] = (byte) aux;
    }
}
