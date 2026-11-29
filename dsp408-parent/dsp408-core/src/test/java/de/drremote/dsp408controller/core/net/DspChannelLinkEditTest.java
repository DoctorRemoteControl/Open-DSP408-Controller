package de.drremote.dsp408controller.core.net;

import static de.drremote.dsp408controller.core.protocol.DspChannel.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.List;

import org.junit.jupiter.api.Test;

class DspChannelLinkEditTest {
    private static final List<Integer> SOLO = List.of(1, 2, 4, 8, 1, 2, 4, 8, 16, 32, 64, 128);

    @Test
    void createsFromTheFirstPhysicalMemberAndRecognizesEveryInterruptedState() {
        var create = DspChannelLinkEdit.plan("create", List.of(OUT_8, OUT_2, OUT_4), SOLO, DspChannelLinkLayout.CLASSIC);
        assertEquals(List.of(OUT_2, OUT_4, OUT_8), create.members());
        assertEquals(List.of(new DspChannelLinkEdit.Row(OUT_2, 138), new DspChannelLinkEdit.Row(OUT_4, 0),
                new DspChannelLinkEdit.Row(OUT_8, 0)), create.rows());
        for (int step = 0; step <= create.rows().size(); step++) {
            assertEquals(step, create.progress(create.masksAfter(step)));
        }
        assertThrows(IllegalStateException.class,
                () -> create.progress(List.of(3, 0, 4, 8, 1, 138, 4, 8, 16, 32, 64, 128)));
    }

    @Test
    void dissolvingByFollowerIdentifiesTheEntireGroupAndKeepsOtherLinks() {
        var groups = List.of(9, 2, 4, 0, 1, 130, 4, 8, 16, 32, 64, 0);
        var dissolve = DspChannelLinkEdit.plan("dissolve", List.of(IN_D), groups, DspChannelLinkLayout.CLASSIC);
        assertEquals(List.of(IN_A, IN_D), dissolve.members());
        assertEquals(List.of(new DspChannelLinkEdit.Row(IN_A, 1), new DspChannelLinkEdit.Row(IN_D, 8)),
                dissolve.rows());
        assertEquals(List.of(1, 2, 4, 8, 1, 130, 4, 8, 16, 32, 64, 0), dissolve.masksAfter(2));
        assertThrows(IllegalArgumentException.class, () -> DspChannelLinkEdit.plan("create", List.of(IN_A, IN_B), groups, DspChannelLinkLayout.CLASSIC));
        assertThrows(IllegalArgumentException.class, () -> DspChannelLinkEdit.plan("create", List.of(IN_A, OUT_1), SOLO, DspChannelLinkLayout.CLASSIC));
        assertThrows(IllegalArgumentException.class, () -> DspChannelLinkEdit.plan("create", List.of(IN_A, IN_A), SOLO, DspChannelLinkLayout.CLASSIC));
    }

    @Test
    void firBudgetUsesFinalMembershipIncludingChannelsOutsideTheEdit() {
        byte[] settings = new byte[1556];
        word(settings, 142, 1024);
        word(settings, 568 + 18, 1);
        settings[568 + 28] = 4;
        word(settings, 568 + 34, 1024);
        word(settings, 676 + 18, 1);
        settings[676 + 28] = 3;
        word(settings, 676 + 34, 24);
        var edit = DspChannelLinkEdit.plan("create", List.of(IN_A, IN_D), SOLO, DspChannelLinkLayout.FIR);
        edit.verifyFirBudget(settings); // 2 * 1024 plus two independent 1024-tap outputs.
        word(settings, 568 + 34, 1025);
        assertThrows(IllegalStateException.class, () -> edit.verifyFirBudget(settings));
        word(settings, 144, 1); // Bypassed input FIR contributes zero.
        word(settings, 568 + 34, 1024);
        edit.verifyFirBudget(settings);
    }

    @Test
    void recoverySignatureAllowsOnlyPossibleCopyRegionsAndLinkRows() {
        byte[] settings = new byte[1448];
        var edit = DspChannelLinkEdit.plan("create", List.of(OUT_2, OUT_8), SOLO, DspChannelLinkLayout.CLASSIC);
        String signature = edit.recoverySignature(settings);
        settings[1322] = 85; // Out8 processing copied by the leader write.
        settings[1406] = 1; // Raw masks are compared separately at every phase.
        assertEquals(signature, edit.recoverySignature(settings));
        settings[750] = 3; // Out2 source processing has changed.
        assertNotEquals(signature, edit.recoverySignature(settings));
    }

    @Test
    void compactPlanUsesDenseWireSelectorsAndRejectsAbsentChannels() {
        var layout = DspChannelLinkLayout.DSP206;
        var solo = List.of(1, 2, 1, 2, 4, 8, 16, 32);
        var edit = DspChannelLinkEdit.plan("create", List.of(OUT_2, OUT_6), solo, layout);
        assertEquals(3, layout.selector(OUT_2));
        assertEquals(7, layout.selector(OUT_6));
        assertEquals(List.of(1, 2, 1, 34, 4, 8, 16, 0), edit.masksAfter(2));
        assertThrows(IllegalArgumentException.class,
                () -> DspChannelLinkEdit.plan("create", List.of(IN_A, IN_D), solo, layout));
        assertThrows(IllegalArgumentException.class,
                () -> DspChannelLinkEdit.plan("create", List.of(OUT_2, OUT_8), solo, layout));
    }

    @Test
    void compactRecoveryPreservesUnrelatedTailFieldsAndLeaderValues() {
        var layout = DspChannelLinkLayout.DSP204;
        var edit = DspChannelLinkEdit.plan("create", List.of(IN_A, IN_B), List.of(1, 2, 1, 2, 4, 8), layout);
        byte[] settings = new byte[724];
        String signature = edit.recoverySignature(settings);
        word(settings, 696, 2);
        word(settings, 702, 42);
        word(settings, 718, 2);
        word(settings, 722, 2);
        assertEquals(signature, edit.recoverySignature(settings));
        word(settings, 696, 3);
        assertNotEquals(signature, edit.recoverySignature(settings));
        word(settings, 696, 2);
        word(settings, 698, 2);
        assertNotEquals(signature, edit.recoverySignature(settings));
    }

    @Test
    void recoveryChecksTheDestinationNameAndRoutingThatFirmwareDoesNotCopy() {
        byte[] settings = new byte[1448];
        var edit = DspChannelLinkEdit.plan("create", List.of(OUT_2, OUT_8), SOLO, DspChannelLinkLayout.CLASSIC);
        String signature = edit.recoverySignature(settings);
        settings[1444] = (byte) 0x80;
        assertEquals(signature, edit.recoverySignature(settings));
        settings[1312] = 1;
        assertNotEquals(signature, edit.recoverySignature(settings));
    }

    private static void word(byte[] record, int offset, int value) {
        record[offset] = (byte) value;
        record[offset + 1] = (byte) (value >>> 8);
    }
}
