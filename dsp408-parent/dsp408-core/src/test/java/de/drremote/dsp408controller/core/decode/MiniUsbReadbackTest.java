package de.drremote.dsp408controller.core.decode;

import static de.drremote.dsp408controller.core.protocol.DspChannel.*;
import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import de.drremote.dsp408controller.core.library.MiniUsbProfile;
import de.drremote.dsp408controller.core.protocol.CrossoverSlope;
import de.drremote.dsp408controller.core.state.DspState;

class MiniUsbReadbackTest {
    private static final HexFormat HEX = HexFormat.of();
    private static final String METER_REPLY = "01001c40230145000800400000000000100000ffffff009000201030050001";

    @ParameterizedTest
    @ValueSource(strings = {"4x4MINI V010", "4x4MINIPRO V010"})
    void identifiesOnlyExactUsbIdentityReplies(String firmware) {
        byte[] name = firmware.getBytes(StandardCharsets.US_ASCII);
        byte[] reply = new byte[name.length + 4];
        reply[0] = 1;
        reply[2] = (byte) (name.length + 1);
        reply[3] = 0x13;
        System.arraycopy(name, 0, reply, 4, name.length);
        assertTrue(MiniUsbProfile.matches(firmware));
        assertTrue(MiniUsbProfile.matchesIdentity(reply));
        assertFalse(MiniUsbProfile.matches(firmware + " "));
        assertFalse(MiniUsbProfile.matches(firmware.toLowerCase(Locale.ROOT)));
        assertFalse(MiniUsbProfile.matchesIdentity(Arrays.copyOf(reply, reply.length + 1)));
        assertFalse(MiniUsbProfile.matchesIdentity(Arrays.copyOf(reply, reply.length - 1)));
        byte[] wrongDest = reply.clone();
        wrongDest[0] = 0;
        assertFalse(MiniUsbProfile.matchesIdentity(wrongDest));
        byte[] wrongSource = reply.clone();
        wrongSource[1] = 1;
        assertFalse(MiniUsbProfile.matchesIdentity(wrongSource));
        byte[] wrongLength = reply.clone();
        wrongLength[2]--;
        assertFalse(MiniUsbProfile.matchesIdentity(wrongLength));
        byte[] wrongCommand = reply.clone();
        wrongCommand[3] = 0x2c;
        assertFalse(MiniUsbProfile.matchesIdentity(wrongCommand));
        reply[6] = 0;
        assertFalse(MiniUsbProfile.matchesIdentity(reply));
    }

    @Test
    void publishesOnlyEightPhysicalChannelsWithTheirOwnSettings() {
        byte[] config = new byte[480];
        int[] gains = {0, 80, 81, 400, 243, 282, 120, 333};
        int[] gainOffsets = {34, 58, 82, 106, 178, 252, 326, 400};
        for (int index = 0; index < gainOffsets.length; index++) {
            word(config, gainOffsets[index], gains[index]);
        }
        word(config, 60, 2);
        word(config, 108, 4);
        word(config, 180, 1);
        word(config, 254, 0);
        word(config, 328, 1);
        word(config, 256, 1);
        word(config, 330, 144);
        word(config, 404, 32640);
        word(config, 408, 5);
        word(config, 410, 10);
        DspState state = new DspState();
        assertTrue(MiniUsbReadback.publishConfiguration(state, blocks(config)));

        assertEquals(List.of(IN_A, IN_B, IN_C, IN_D, OUT_1, OUT_2, OUT_3, OUT_4), MiniUsbProfile.channels());
        double[] expectedGains = {-60, -20, -19.9, 12, -3.7, 0.2, -16, 5.3};
        boolean[] expectedMuted = {true, false, true, false, false, true, false, true};
        boolean[] expectedInverted = {false, true, false, true, true, false, true, false};
        double[] expectedOutputDelays = {0, 0.02083333333333333, 3, 680};
        for (var channel : MiniUsbProfile.channels()) {
            int index = channel.index();
            var actual = state.channel(channel);
            assertEquals(expectedGains[index], actual.gainDb(), 1e-9);
            assertEquals(expectedMuted[index], actual.muted());
            assertEquals(expectedInverted[index], actual.phaseInverted());
            assertTrue(actual.gainConfirmedFromDevice());
            if (index < 4) {
                assertNull(actual.delayMs());
            } else {
                assertEquals(expectedOutputDelays[index - 4], actual.delayMs(), 1e-9);
            }
        }
        assertFalse(state.channel(OUT_5).gainConfirmedFromDevice());
    }

    @Test
    void requiresAllTenConfigurationBlocksWithTheExactDataSizes() {
        assertEquals(10, MiniUsbProfile.BLOCK_COUNT);
        assertEquals(50, MiniUsbProfile.blockSize(0));
        assertEquals(50, MiniUsbProfile.blockSize(8));
        assertEquals(30, MiniUsbProfile.blockSize(9));
        DspState state = new DspState();
        state.markGainFromDevice(IN_A, -12, "previous");
        Map<Integer, byte[]> blocks = blocks(new byte[480]);
        blocks.remove(8);
        assertFalse(MiniUsbReadback.publishConfiguration(state, blocks));
        blocks.put(8, new byte[50]);
        blocks.put(9, new byte[50]);
        assertFalse(MiniUsbReadback.publishConfiguration(state, blocks));
        assertEquals(-12.0, state.channel(IN_A).gainDb());
        assertNull(state.channel(IN_B).gainDb());
    }

    @Test
    void decodesOutputCrossoverAcrossBlocksAndPreservesBypassedFrequency() {
        byte[] config = new byte[480];
        word(config, 196, 170);
        word(config, 198, 200);
        config[200] = 10;
        config[201] = 0;
        DspState state = new DspState();
        assertTrue(MiniUsbReadback.publishConfiguration(state, blocks(config)));
        var crossover = state.crossover(OUT_2);

        assertEquals(1000.0, crossover.highPass().frequencyHz(), 1e-9);
        assertEquals(CrossoverSlope.LR_24, crossover.highPass().slope());
        assertEquals(false, crossover.highPass().bypass());
        assertEquals(2000.0, crossover.lowPass().frequencyHz(), 1e-9);
        assertEquals(true, crossover.lowPass().bypass());
        assertNull(crossover.lowPass().slope());
        assertFalse(state.crossover(IN_A).hasAnyValues());

        config[200] = 11;
        word(config, 198, 301);
        assertTrue(MiniUsbReadback.publishConfiguration(state, blocks(config)));
        assertNull(crossover.highPass().bypass());
        assertNull(crossover.highPass().slope());
        assertNull(crossover.lowPass().frequencyHz());
    }

    @Test
    void publishesAllEightUnsignedQ27SamplesAndSharedInputFlags() {
        byte[] payload = HEX.parseHex(METER_REPLY);
        DspState state = new DspState();
        assertTrue(MiniUsbReadback.publishMeters(state, payload));
        var meters = state.meterState();
        assertArrayEquals(payload, meters.lastRuntimePayload());
        assertEquals(5, meters.statusByteRaw());
        assertEquals(false, MiniUsbProfile.inputSignal(meters.lastRuntimePayload()));
        assertEquals(true, MiniUsbProfile.inputClip(meters.lastRuntimePayload()));
        assertEquals(0x0123, meters.channel(IN_A).rawValue());
        assertEquals(0x45, meters.channel(IN_A).slotByte2());
        assertNull(meters.channel(OUT_5).rawValue());
        double[] expectedDb = {-16.9406979084, 0.0, -30.1029995664, -282.5561976585,
                -42.1441993929, -282.5561976585, 25.1054501021, 6.0885892436};
        for (var channel : MiniUsbProfile.channels()) {
            var meter = meters.channel(channel);
            assertTrue(meter.confirmedFromDevice());
            assertNull(meter.clipActive());
            assertEquals(expectedDb[channel.index()],
                    MiniUsbProfile.decodeMeterDb(meter.rawValue(), meter.slotByte2()), 1e-8);
        }
    }

    @Test
    void rejectsMalformedMeterFramesWithoutChangingThePreviousReading() {
        byte[] valid = HEX.parseHex(METER_REPLY);
        DspState state = new DspState();
        assertTrue(MiniUsbReadback.publishMeters(state, valid));
        byte[][] invalid = {Arrays.copyOf(valid, 30), Arrays.copyOf(valid, 32),
                valid.clone(), valid.clone(), valid.clone(), valid.clone()};
        for (int i = 0; i < 4; i++) {
            invalid[i + 2][i] ^= 1;
        }
        for (byte[] payload : invalid) {
            assertFalse(MiniUsbReadback.publishMeters(state, payload));
            assertNull(MiniUsbProfile.inputSignal(payload));
            assertNull(MiniUsbProfile.inputClip(payload));
        }
        assertArrayEquals(valid, state.meterState().lastRuntimePayload());
    }

    @Test
    void combinesEachRawActivityBitWithItsOwnStoredCompressorRatio() {
        byte[] config = new byte[480];
        config[170] = 0;
        config[244] = 7;
        config[318] = (byte) 255;
        config[392] = 6;
        DspState state = new DspState();
        assertTrue(MiniUsbReadback.publishConfiguration(state, blocks(config)));
        byte[] payload = HEX.parseHex(METER_REPLY);
        assertEquals(7, state.compressor(OUT_2).ratioIndex());
        assertEquals(255, state.compressor(OUT_3).ratioIndex());
        assertEquals(6, state.compressor(OUT_4).ratioIndex());
        assertEquals(true, MiniUsbProfile.compressorFlag(payload, OUT_1));
        assertEquals(false, MiniUsbProfile.compressorFlag(payload, OUT_2));
        assertNull(MiniUsbProfile.compressorFlag(payload, OUT_5));
        assertEquals(false, MiniUsbProfile.compressorActive(payload, OUT_1, state.compressor(OUT_1).ratioIndex()));
        assertEquals(false, MiniUsbProfile.compressorActive(payload, OUT_2, null));
        assertEquals(true, MiniUsbProfile.compressorActive(payload, OUT_3, state.compressor(OUT_3).ratioIndex()));
        assertNull(MiniUsbProfile.compressorActive(payload, OUT_3, null));
        assertNull(MiniUsbProfile.compressorActive(payload, IN_A, 1));
        assertNull(MiniUsbProfile.compressorActive(payload, OUT_5, 1));
        payload[29] = 2;
        payload[30] = (byte) 255;
        assertNull(MiniUsbProfile.inputSignal(payload));
        assertNull(MiniUsbProfile.inputClip(payload));
    }

    private static Map<Integer, byte[]> blocks(byte[] config) {
        Map<Integer, byte[]> blocks = new HashMap<>();
        for (int selector = 0; selector < 10; selector++) {
            int offset = selector * 50;
            blocks.put(selector, Arrays.copyOfRange(config, offset, Math.min(offset + 50, config.length)));
        }
        return blocks;
    }

    private static void word(byte[] config, int offset, int value) {
        config[offset] = (byte) value;
        config[offset + 1] = (byte) (value >>> 8);
    }
}
