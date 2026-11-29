package de.drremote.dsp408.api;

import java.util.List;

public record PeqChannelDto(String id,
                            String displayName,
                            int index,
                            boolean input,
                            int bandCount,
                            List<PeqBandDto> bands,
                            Boolean globalBypass,
                            Boolean compactBandWritable) {
    public PeqChannelDto(String id, String displayName, int index, boolean input, int bandCount,
                         List<PeqBandDto> bands) {
        this(id, displayName, index, input, bandCount, bands, null, null);
    }

    public PeqChannelDto {
        bands = bands == null ? List.of() : List.copyOf(bands);
    }
}
