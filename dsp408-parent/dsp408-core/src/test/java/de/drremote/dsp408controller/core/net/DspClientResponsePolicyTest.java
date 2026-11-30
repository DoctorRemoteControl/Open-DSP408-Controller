package de.drremote.dsp408controller.core.net;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;

import org.junit.jupiter.api.Test;

import de.drremote.dsp408controller.core.protocol.DspProtocol;

class DspClientResponsePolicyTest {
    @Test
    void rawRequestsToAnotherUnitUseItsOwnAckAndCannotSupersedeManagedWrites() {
        byte[] mute = DspProtocol.buildMute(0, true);
        mute[1] = (byte) 254;
        assertFalse(DspCommandPolicy.responseMatches(mute, DspProtocol.ACK));
        assertTrue(DspCommandPolicy.responseMatches(mute, new byte[]{(byte) 254, 0, 1, 1}));
        assertNull(DspCommandPolicy.coalesceKey(mute));
        assertFalse(DspProtocol.isKeepAliveRequest(new byte[]{0, (byte) 254, 1, 0x12}));
    }

    @Test
    void unrelatedIndividualSourcesAndEchoesCannotCompleteAnAddressedReadOrWrite() {
        for (int command : new int[]{0x10, 0x13, 0x14, 0x22, 0x2C, 0x40, 0x27, 0x35}) {
            byte[] request = {0, 1, 2, (byte) command, 4};
            int responseCommand = command == 0x27 ? 0x24 : command == 0x35 ? 1 : command;
            byte[] reply = {(byte) 254, 0, 2, (byte) responseCommand, 4};
            assertFalse(DspCommandPolicy.responseMatches(request, reply), "foreign reply for " + command);
            reply[0] = 0;
            reply[1] = 1;
            assertFalse(DspCommandPolicy.responseMatches(request, reply), "echo for " + command);
        }
    }

    @Test
    void acceptsAckForMuteAndRejectsAnUnrelatedMeterReply() {
        byte[] mute = DspProtocol.buildMute(3, true);

        assertTrue(DspCommandPolicy.responseMatches(mute, DspProtocol.ACK));
        assertFalse(DspCommandPolicy.responseMatches(
                mute,
                new byte[]{0x01, 0x00, 0x02, 0x40, 0x00}
        ));
    }

    @Test
    void matchesParameterBlockReplyByCommandAndBlockIndex() {
        byte[] request = DspProtocol.readParameterBlock(0x1C);

        assertTrue(DspCommandPolicy.responseMatches(
                request,
                new byte[]{0x01, 0x00, 0x02, 0x24, 0x1C}
        ));
        assertFalse(DspCommandPolicy.responseMatches(
                request,
                new byte[]{0x01, 0x00, 0x02, 0x24, 0x1B}
        ));
    }

    @Test
    void matchesOnlyCompleteAddressedPresetNameReplies() {
        byte[] request = {0, 1, 2, 0x29, 19};
        byte[] reply = {1, 0, 0x10, 0x29, 19, 'D', 'e', 'f', 'a', 'u', 'l', 't', ' ',
                'P', 'r', 'e', 's', 'e', 't'};
        assertTrue(DspCommandPolicy.responseMatches(request, reply));
        assertFalse(DspCommandPolicy.responseMatches(request, new byte[]{1, 0, 2, 0x29, 19}));
        reply[1] = 1;
        assertFalse(DspCommandPolicy.responseMatches(request, reply));
    }

    @Test
    void matchesOnlyCompleteFirWindowRepliesWithTheEchoedSelectorAndIndex() {
        byte[] request = DspProtocol.readFirStartupWindow(1181);
        byte[] reply = Arrays.copyOf(new byte[]{1, 0, 0x38, 0x56, 0, 4, (byte) 0x9D}, 59);
        assertTrue(DspCommandPolicy.responseMatches(request, reply));

        byte[] otherWindow = reply.clone();
        otherWindow[6]--;
        assertFalse(DspCommandPolicy.responseMatches(request, otherWindow));
        byte[] otherSelector = reply.clone();
        otherSelector[4] = 1;
        assertFalse(DspCommandPolicy.responseMatches(request, otherSelector));
        assertFalse(DspCommandPolicy.responseMatches(request, Arrays.copyOf(reply, 58)));
        byte[] wrongInnerLength = reply.clone();
        wrongInnerLength[2]--;
        assertFalse(DspCommandPolicy.responseMatches(request, wrongInnerLength));
    }

    @Test
    void allowsObservedLongRunningCommandsEnoughTime() {
        assertEquals(6_000L, DspCommandPolicy.responseTimeoutMs(DspProtocol.loadPreset(0)));
        assertEquals(10_000L, DspCommandPolicy.responseTimeoutMs(DspProtocol.loadPreset(0), true));
        assertEquals(3_000L, DspCommandPolicy.responseTimeoutMs(
                new byte[]{0x00, 0x01, 0x01, 0x4B}
        ));
        assertEquals(1_000L, DspCommandPolicy.responseTimeoutMs(
                new byte[]{0x00, 0x01, 0x01, 0x4E}
        ));
        assertEquals(500L, DspCommandPolicy.responseTimeoutMs(DspProtocol.buildMute(0, true)));
        assertEquals(150L, DspCommandPolicy.responseTimeoutMs(DspProtocol.runtimeMeterRequest()));
    }

    @Test
    void prioritizesSafetyWritesAheadOfBackgroundTraffic() {
        assertEquals(
                DspCommandQueue.Priority.SAFETY,
                DspCommandPolicy.priorityOf(DspProtocol.buildMute(3, true))
        );
        assertEquals(
                DspCommandQueue.Priority.KEEPALIVE,
                DspCommandPolicy.priorityOf(DspProtocol.keepAlive())
        );
        assertEquals(
                DspCommandQueue.Priority.READ,
                DspCommandPolicy.priorityOf(DspProtocol.readParameterBlock(0x1C))
        );
        assertEquals(
                DspCommandQueue.Priority.METER,
                DspCommandPolicy.priorityOf(DspProtocol.runtimeMeterRequest())
        );
    }

    @Test
    void coalescesOnlyCommandsWhoseNewerValueSupersedesThePendingOne() {
        assertEquals("meter", DspCommandPolicy.coalesceKey(DspProtocol.runtimeMeterRequest()));
        assertEquals("keepalive", DspCommandPolicy.coalesceKey(DspProtocol.keepAlive()));
        assertEquals("block:28", DspCommandPolicy.coalesceKey(DspProtocol.readParameterBlock(0x1C)));
        assertEquals(
                "command:53:channel:3",
                DspCommandPolicy.coalesceKey(DspProtocol.buildMute(3, true))
        );
        assertNull(DspCommandPolicy.coalesceKey(DspProtocol.loadPreset(0)));
    }

    @Test
    void distinguishesReadResponsesFromAckWrites() {
        byte[] blockRead = DspProtocol.readParameterBlock(0x1C);
        byte[] mute = DspProtocol.buildMute(3, true);

        assertTrue(DspCommandPolicy.isIdempotentReadRequest(blockRead));
        assertFalse(DspCommandPolicy.expectsAck(blockRead));
        assertFalse(DspCommandPolicy.isIdempotentReadRequest(mute));
        assertTrue(DspCommandPolicy.expectsAck(mute));
    }

}
