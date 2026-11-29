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
            assertFalse(catalog.channelLinksWritable());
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

    @ParameterizedTest
    @ValueSource(strings = {"4x4MINI V010", "4x4MINIPRO V010"})
    void appliesCheckedLinkWritesAndPublishesTheConfirmedMiniConfiguration(String firmware) throws Exception {
        byte[] config = standalone();
        config[178] = (byte) 220;
        config[400] = (byte) 250;
        config[342] = 5;
        config[334] = 'R';
        var device = new MiniUsbFixture(firmware, config, 30, "usb:mini-1");
        var controller = new DspController();
        try {
            controller.connect(device.newClient(), null);
            assertTrue(controller.parameterCatalog().channelLinksWritable());
            assertEquals(8, controller.readDsp408ChannelLinks().size());
            var session = controller.openParameterSession();
            assertThrows(UnsupportedDspOperationException.class,
                    () -> controller.sendRaw(new byte[]{0, 1, 3, 0x3B, 4, 9}));
            assertThrows(UnsupportedDspOperationException.class,
                    () -> controller.sendRaw(new byte[]{0, 1, 1, 0x12}));
            var plan = session.planChannelLinkEdit("create", List.of("out4", "out1"));
            assertEquals("usb:mini-1", plan.endpoint());
            assertEquals(30, plan.activeSlot());
            assertEquals(List.of("out1", "out4"), plan.memberIds());
            assertEquals(List.of(), device.linkWrites());
            var result = session.applyChannelLinkEdit(plan);
            assertEquals(List.of(List.of(0x3B, 4, 9), List.of(0x3B, 7, 0), List.of(0x12)), device.linkWrites());
            assertEquals(DspChannel.OUT_1, result.get(7).owner());
            assertEquals(-6.0, controller.state().channel(DspChannel.OUT_4).gainDb());
            assertEquals("R", session.readChannelName(DspChannel.OUT_4));
            assertEquals(5, device.configuration()[342]);
            var dissolve = session.planChannelLinkEdit("dissolve", List.of("out4"));
            assertEquals(DspChannel.OUT_4, session.applyChannelLinkEdit(dissolve).get(7).owner());
            assertEquals(List.of(List.of(0x3B, 4, 1), List.of(0x3B, 7, 8), List.of(0x12)),
                    device.linkWrites().subList(3, 6));
            assertEquals(-6.0, controller.state().channel(DspChannel.OUT_4).gainDb());
        } finally {
            controller.close();
        }
    }

    @Test
    void interruptedMiniLinkEditResumesOnlyAtTheMatchingUsbEndpoint() throws Exception {
        var first = new MiniUsbFixture("4x4MINI V010", standalone(), 30, "usb:mini-1");
        var controller = new DspController();
        try {
            controller.connect(first.newClient(), null);
            var session = controller.openParameterSession();
            var plan = session.planChannelLinkEdit("create", List.of("ina", "ind"));
            first.loseNextLinkAck();
            assertThrows(IOException.class, () -> session.applyChannelLinkEdit(plan));
            assertEquals(List.of(List.of(0x3B, 0, 9)), first.linkWrites());
            var other = new MiniUsbFixture("4x4MINI V010", first.configuration(), 30, "usb:mini-2");
            controller.connect(other.newClient(), null);
            assertThrows(IllegalStateException.class, () -> controller.openParameterSession().applyChannelLinkEdit(plan));
            assertEquals(List.of(), other.linkWrites());
            controller.close();

            var reconnected = new MiniUsbFixture("4x4MINI V010", first.configuration(), 30, "usb:mini-1");
            controller.connect(reconnected.newClient(), null);
            assertEquals(List.of(), reconnected.linkWrites());
            assertNull(controller.readDsp408ChannelLinks().get(0).owner());
            assertEquals(DspChannel.IN_A, controller.openParameterSession().applyChannelLinkEdit(plan).get(3).owner());
            assertEquals(List.of(List.of(0x3B, 3, 0), List.of(0x12)), reconnected.linkWrites());
        } finally {
            controller.close();
        }
    }

    private static byte[] standalone() {
        byte[] config = new byte[480];
        for (int index = 0; index < 4; index++) {
            config[38 + 24 * index] = (byte) (1 << index);
            config[184 + 74 * index] = (byte) (1 << index);
        }
        return config;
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
