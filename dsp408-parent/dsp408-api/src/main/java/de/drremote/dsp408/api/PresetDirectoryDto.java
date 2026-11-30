package de.drremote.dsp408.api;

import java.util.List;

/** Native user slots plus the separately verified active selection and name. */
public record PresetDirectoryDto(String firmware, String activeSlot, String activeName, List<Slot> slots) {
    public record Slot(String slot, String name, boolean available) { }

    public PresetDirectoryDto {
        slots = List.copyOf(slots);
    }
}
