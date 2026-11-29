package de.drremote.dsp408controller.core.service;

import de.drremote.dsp408controller.core.net.MiniUsbFixture;
import de.drremote.dsp408controller.core.protocol.DspChannel;
import de.drremote.dsp408controller.util.DspTextFormatter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

class DspMiniUsbControllerTest {
    @ParameterizedTest
    @ValueSource(strings = {"4x4MINI V010", "4x4MINIPRO V010"})
    void publishesOneFullMiniSnapshotAndKeepsItsProfileWhenDisconnected(String firmware) throws Exception {
        byte[] config = new byte[480];
        config[34] = (byte) 220;
        config[36] = 1;
        config[408] = 1;
        config[182] = 96;
        byte[] name = " Main L ".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(name, 0, config, 16, name.length);
        var fixture = new MiniUsbFixture(firmware, config, 30);
        var controller = new DspController();
        controller.setPreferredLibraryType("fir408");
        try {
            controller.connect(fixture.newClient(), null);
            assertTrue(controller.isConnected());
            assertTrue(controller.isMiniUsb());
            assertEquals(firmware, controller.deviceVersion());
            assertFalse(controller.hasFirFeatures());
            assertEquals(8, controller.physicalChannels().size());
            assertEquals(30, controller.state().receivedBlock(9).data().length);
            assertEquals(-6.0, controller.state().channel(DspChannel.IN_A).gainDb());
            assertEquals(Boolean.TRUE, controller.state().channel(DspChannel.IN_A).muted());
            assertEquals(Boolean.TRUE, controller.state().channel(DspChannel.IN_A).phaseInverted());
            assertEquals(2.0, controller.state().channel(DspChannel.OUT_1).delayMs());
            assertNull(controller.state().channel(DspChannel.IN_A).delayMs());
            var catalog = controller.parameterCatalog();
            assertTrue(catalog.firmwareRecognized());
            assertTrue(catalog.capability(DspChannel.IN_A, DspParameter.GAIN).readbackSupported());
            assertFalse(catalog.capability(DspChannel.IN_A, DspParameter.GAIN).writable());
            assertFalse(catalog.capability(DspChannel.OUT_5, DspParameter.GAIN).readbackSupported());
            var session = controller.openParameterSession();
            assertEquals(" Main L ", session.readChannelName(DspChannel.IN_A));
            assertEquals(-6.0, session.readBack(DspChannel.IN_A, DspParameter.GAIN).value());
            assertEquals(8, session.readBack(DspChannel.IN_A, DspParameter.MUTE).blockIndex());
            assertFalse(DspTextFormatter.formatMiniUsbState(controller.state()).contains("Out5"));
            assertThrows(UnsupportedDspOperationException.class, controller::scanParameterBlocks);
            assertThrows(UnsupportedDspOperationException.class,
                    () -> controller.sendRaw(new byte[]{0, 1, 2, 0x20, 1}));
            assertTrue(controller.requestRuntimeMeters());
            byte[] sample = controller.state().meterState().lastRuntimePayload();
            assertNotNull(sample);
            assertEquals(31, sample.length);
            assertEquals(1, sample[30]);
            assertEquals(List.of(0x10, 0x13, 0x2c, 0x27, 0x27, 0x27, 0x27, 0x27,
                    0x27, 0x27, 0x27, 0x27, 0x27, 0x40), fixture.commands());
        } finally {
            controller.close();
        }
        assertFalse(controller.isConnected());
        assertTrue(controller.isMiniUsb());
        assertTrue(controller.parameterCatalog().miniUsbProfile());
        assertEquals(8, controller.physicalChannels().size());
    }

    @Test
    void aWrongFinalBlockLeavesNoPartialMiniSnapshot() {
        var fixture = new MiniUsbFixture("4x4MINI V010", new byte[480], 50);
        var controller = new DspController();
        try {
            assertThrows(IOException.class, () -> controller.connect(fixture.newClient(), null));
            assertFalse(controller.isConnected());
            assertNull(controller.state().receivedBlock(0));
            assertNull(controller.state().channel(DspChannel.IN_A).gainDb());
        } finally {
            controller.close();
        }
    }
}
