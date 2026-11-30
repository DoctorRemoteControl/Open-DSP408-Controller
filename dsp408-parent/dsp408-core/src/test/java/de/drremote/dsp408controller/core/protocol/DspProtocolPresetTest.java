package de.drremote.dsp408controller.core.protocol;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

class DspProtocolPresetTest {
    @Test
    void buildsObservedFir408StoreSequencePayloads() {
        assertArrayEquals(
                new byte[]{0x00, 0x01, 0x02, 0x21, 0x13},
                DspProtocol.storePreset("U19")
        );

        byte[] expectedName = new byte[]{
                0x00, 0x01, 0x0F, 0x26,
                'L', 'i', 'v', 'e', ' ', 'A',
                0x20, 0x20, 0x20, 0x20, 0x20, 0x20, 0x20, 0x20
        };
        assertArrayEquals(expectedName, DspProtocol.buildPresetName("Live A"));
        assertArrayEquals(" Live A       ".getBytes(StandardCharsets.US_ASCII),
                java.util.Arrays.copyOfRange(DspProtocol.buildPresetName(" Live A  "), 4, 18));
    }

    @Test
    void theUnprofiledPresetCommandsStayWithinTheCommonSlotRange() {
        assertThrows(IllegalArgumentException.class, () -> DspProtocol.storePreset("F00"));
        assertThrows(IllegalArgumentException.class, () -> DspProtocol.storePreset("U20"));
        assertThrows(IllegalArgumentException.class, () -> DspProtocol.loadPreset("U20"));
        assertThrows(IllegalArgumentException.class, () -> DspProtocol.loadPreset(20, "DSP408 V0104P"));
        assertThrows(IllegalArgumentException.class, () -> DspProtocol.storePreset(0, "DSP408 V0104"));
        assertThrows(IllegalArgumentException.class, () -> DspProtocol.storePreset(21, "DSP408 V0104"));
        assertThrows(IllegalArgumentException.class, () -> DspProtocol.parsePresetSlot("U21", "DSP408 V0104"));
    }

    @Test
    void decodesPresetNameReply() {
        byte[] name = "Live A        ".getBytes(StandardCharsets.US_ASCII);
        byte[] payload = new byte[5 + name.length];
        payload[0] = 0x01;
        payload[1] = 0x00;
        payload[2] = 0x10;
        payload[3] = 0x29;
        payload[4] = 0x03;
        System.arraycopy(name, 0, payload, 5, name.length);

        assertTrue(DspProtocol.isPresetNameResponse(payload));
        assertEquals(3, DspProtocol.presetNameResponseIndex(payload));
        assertEquals("Live A", DspProtocol.presetNameResponseName(payload));
    }

    @Test
    void rejectsMalformedPresetDirectoryRepliesBeforeTheyReachState() {
        assertFalse(DspProtocol.isPresetNameResponse(new byte[]{1, 0, 2, 0x29, 19}));
        assertFalse(DspProtocol.isPresetNameResponse(new byte[]{1, 0, 0x10, 0x29, 19}));
        byte[] reply = {1, 0, 0x10, 0x29, 19, 'D', 'e', 'f', 'a', 'u', 'l', 't', ' ',
                'P', 'r', 'e', 's', 'e', 't'};
        assertEquals("Default Preset", DspProtocol.presetNameResponseName(reply));
        reply[4] = 21;
        assertFalse(DspProtocol.isPresetNameResponse(reply));
    }

    @Test
    void validatesPresetNameForHardwareField() {
        assertThrows(IllegalArgumentException.class, () -> DspProtocol.buildPresetName(""));
        assertThrows(IllegalArgumentException.class, () -> DspProtocol.buildPresetName("123456789012345"));
        assertThrows(IllegalArgumentException.class, () -> DspProtocol.buildPresetName("Ümlaut"));
        assertThrows(IllegalArgumentException.class, () -> DspProtocol.buildPresetName(" A1234567890123"));
        assertThrows(IllegalArgumentException.class, () -> DspProtocol.buildPresetName("Room\t"));
    }
}
