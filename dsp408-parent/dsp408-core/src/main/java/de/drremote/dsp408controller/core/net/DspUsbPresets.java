package de.drremote.dsp408controller.core.net;

import de.drremote.dsp408controller.core.library.MiniUsbProfile;
import de.drremote.dsp408controller.core.protocol.DspProtocol;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

/** Addressed preset exchanges for a matched USB identity. */
final class DspUsbPresets {
    private static final int NAME_LENGTH = 14;
    private static final Charset MINI_NAME_CHARSET = Charset.forName("windows-1252");

    private final DspCommandDispatcher dispatcher;
    private final String firmware;
    private final DspChannelLinkLayout layout;
    private final int slots;
    private final BooleanSupplier current;

    DspUsbPresets(DspCommandDispatcher dispatcher, String firmware, BooleanSupplier current) {
        this.dispatcher = dispatcher;
        this.firmware = firmware;
        this.layout = DspChannelLinkLayout.forVersion(firmware);
        this.slots = layout.maximumPresetSlot();
        this.current = current;
    }

    static int slotsFor(String firmware) {
        var layout = DspChannelLinkLayout.forVersion(firmware);
        return layout == null ? 0 : layout.maximumPresetSlot();
    }

    static boolean validRequest(byte[] payload, String firmware, BooleanSupplier writable) {
        if (payload == null || payload.length < 4 || payload[0] != 0 || payload[1] != 1
                || Byte.toUnsignedInt(payload[2]) != payload.length - 3) return false;
        var layout = DspChannelLinkLayout.forVersion(firmware);
        if (layout == null) return false;
        int slots = layout.maximumPresetSlot();
        return switch (payload[3]) {
            case 0x14, 0x22 -> payload.length == 4;
            case 0x27 -> payload.length == 5 && Byte.toUnsignedInt(payload[4]) <= layout.finalBlock;
            case 0x29 -> payload.length == 5 && Byte.toUnsignedInt(payload[4]) < slots;
            case 0x12 -> payload.length == 4 && writable.getAsBoolean();
            case 0x20 -> payload.length == 5 && Byte.toUnsignedInt(payload[4]) <= slots && writable.getAsBoolean();
            case 0x21 -> payload.length == 5 && payload[4] != 0 && Byte.toUnsignedInt(payload[4]) <= slots
                    && writable.getAsBoolean();
            case 0x26 -> payload.length == 18 && writable.getAsBoolean();
            default -> false;
        };
    }

    DspClient.UsbPresetDirectory directory() throws IOException {
        int active = activeSlot();
        byte[] availability = availability();
        var rows = new ArrayList<DspClient.UsbPresetSlot>(slots);
        for (int slot = 1; slot <= slots; slot++) {
            rows.add(new DspClient.UsbPresetSlot(slot, directoryName(slot), occupied(availability, slot)));
        }
        String name = liveName(readBlockZero());
        if (active != activeSlot() || !Arrays.equals(availability, availability())) {
            throw new IOException("Preset selection or availability changed during the directory read");
        }
        return new DspClient.UsbPresetDirectory(firmware, active, name, List.copyOf(rows));
    }

    DspClient.UsbPresetReadback recall(int slot, String previousName, Runnable beforeMutation) throws IOException {
        byte[] request = DspProtocol.loadPreset(slot, slots);
        if (slot != 0 && !occupied(availability(), slot)) {
            throw new IllegalStateException("The selected preset slot is empty");
        }
        String expectedName = "Default Preset";
        if (slot != 0) {
            byte[] directory = readDirectoryName(slot);
            checkReviewedName(previousName, decodeName(directory, 5, false, firmware));
            expectedName = decodeName(directory, 5, true, firmware);
        }
        beforeMutation.run();
        exchange(request);
        Map<Integer, byte[]> blocks = readConfiguration();
        exchange(DspProtocol.keepAlive());
        return confirmLiveSelection(slot, expectedName, blocks);
    }

    DspClient.UsbPresetReadback store(int slot, String name, String previousName, Runnable beforeMutation) throws IOException {
        byte[] selection = DspProtocol.storePreset(slot, slots);
        byte[] naming = nameRequest(name, firmware);
        String expectedName = decodeName(naming, 4, false, firmware);
        if (previousName != null) checkReviewedName(previousName, directoryName(slot));
        int previous = activeSlot();
        beforeMutation.run();
        byte[] reply = exchange(naming);
        if (reply.length == 19 ? Byte.toUnsignedInt(reply[4]) != previous : !"FIR408 V0113P".equals(firmware)) {
            throw new IOException("Preset name acknowledgement identified a different active slot");
        }
        if (!expectedName.equals(liveName(readBlockZero())) || previous != activeSlot()) {
            throw new IOException("The working name or active slot changed before preset storage");
        }
        if (previousName != null) checkReviewedName(previousName, directoryName(slot));
        exchange(selection);
        exchange(DspProtocol.keepAlive());
        if (!occupied(availability(), slot) || !expectedName.equals(directoryName(slot))) {
            throw new IOException("Preset store could not be confirmed in the directory");
        }
        return confirmLiveSelection(slot, expectedName, readConfiguration());
    }

    private static void checkReviewedName(String previousName, String actualName) {
        if (previousName != null && !previousName.equals(actualName)) {
            throw new IllegalStateException("The preset name changed. Read the preset directory again");
        }
    }

    static byte[] nameRequest(String name, String firmware) {
        if (!MiniUsbProfile.matches(firmware)) return DspProtocol.buildPresetName(name);
        if (name == null || name.length() > NAME_LENGTH || name.chars().anyMatch(Character::isISOControl)
                || !MINI_NAME_CHARSET.newEncoder().canEncode(name)) {
            throw new IllegalArgumentException("Use up to 14 printable Windows-1252 characters for a Mini preset name");
        }
        byte[] payload = new byte[4 + NAME_LENGTH];
        System.arraycopy(new byte[]{0, 1, 15, 0x26}, 0, payload, 0, 4);
        Arrays.fill(payload, 4, payload.length, (byte) ' ');
        byte[] encoded = name.getBytes(MINI_NAME_CHARSET);
        System.arraycopy(encoded, 0, payload, 4, encoded.length);
        return payload;
    }

    private DspClient.UsbPresetReadback confirmLiveSelection(int slot, String expectedName,
                                                             Map<Integer, byte[]> blocks) throws IOException {
        String name = liveName(blocks.get(0));
        if (slot != activeSlot() || !name.equals(expectedName)
                || !Arrays.equals(blocks.get(0), readBlockZero()) || slot != activeSlot()) {
            throw new IOException("The active slot and configuration did not confirm the preset operation");
        }
        return new DspClient.UsbPresetReadback(name, blocks);
    }

    private Map<Integer, byte[]> readConfiguration() throws IOException {
        var blocks = new HashMap<Integer, byte[]>();
        for (int index = 0; index <= layout.finalBlock; index++) {
            blocks.put(index, readBlock(index, index == layout.finalBlock ? layout.finalBlockSize : 50));
        }
        return Map.copyOf(blocks);
    }

    private byte[] readBlockZero() throws IOException {
        return readBlock(0, 50);
    }

    private byte[] readBlock(int index, int size) throws IOException {
        byte[] request = DspProtocol.readParameterBlock(index);
        byte[] reply = exchange(request);
        if (!DspCommandPolicy.fullParameterBlockReplyMatches(request, reply, size)) {
            throw new IOException("Unexpected USB preset configuration block length for block " + index);
        }
        return DspProtocol.blockResponseData(reply);
    }

    private int activeSlot() throws IOException {
        return Byte.toUnsignedInt(exchange(DspProtocol.startupStatusRequest())[4]);
    }

    private byte[] availability() throws IOException {
        return exchange(DspProtocol.startupZeroBlockRequest());
    }

    private static boolean occupied(byte[] availability, int slot) {
        return availability[slot + 3] == (byte) 0xff;
    }

    private String directoryName(int slot) throws IOException {
        return decodeName(readDirectoryName(slot), 5, false, firmware);
    }

    private byte[] readDirectoryName(int slot) throws IOException {
        return exchange(DspProtocol.readPresetName(slot - 1, slots));
    }

    private String liveName(byte[] blockZero) {
        return decodeName(blockZero, 2, true, firmware);
    }

    static String decodeName(byte[] payload, int offset, boolean live, String firmware) {
        byte[] name = Arrays.copyOfRange(payload, offset, offset + NAME_LENGTH);
        int end = name.length;
        Charset charset = StandardCharsets.US_ASCII;
        if (MiniUsbProfile.matches(firmware)) {
            charset = MINI_NAME_CHARSET;
            for (int i = 0; i < end; i++) {
                if (name[i] != 0) continue;
                if (live) {
                    end = i;
                    break;
                }
                name[i] = ' ';
            }
        }
        while (end > 0 && (name[end - 1] == ' ' || name[end - 1] == 0)) end--;
        return new String(name, 0, end, charset);
    }

    private byte[] exchange(byte[] payload) throws IOException {
        return dispatcher.requestUsbPreset(payload, slots, current);
    }
}
