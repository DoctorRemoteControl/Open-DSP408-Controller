package de.drremote.dsp408controller.core.service;

import static org.junit.jupiter.api.Assertions.*;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.List;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import de.drremote.dsp408controller.core.library.DspLibraryLoader;
import de.drremote.dsp408controller.core.protocol.DspChannel;

class DspParameterCatalogTest {
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void usbOffersOnlyMappedFirGainOnSupportedHosts(boolean gainWritesSupported) {
        var usb = new DspParameterCatalog(DspLibraryLoader.loadFir408(), "FIR408 V0113P", true, true,
                gainWritesSupported);
        var out8Gain = usb.capability(DspChannel.OUT_8, DspParameter.GAIN);
        assertEquals(gainWritesSupported, out8Gain.writable());
        assertEquals(gainWritesSupported ? "observed" : "unavailable", out8Gain.writeEvidence());
        assertTrue(out8Gain.readbackSupported());
        int[] addresses = {146,284,422,560,668,776,884,992,1100,1208,1316,1424};
        for (var channel : DspChannel.values()) {
            assertEquals(gainWritesSupported, usb.capability(channel, DspParameter.GAIN).writable(), channel.toString());
            var location = usb.readLocation(channel, DspParameter.GAIN);
            assertEquals(addresses[channel.index()], 50 * location.blockIndex() + location.dataOffset());
            assertFalse(usb.capability(channel, DspParameter.MUTE).writable());
        }
        assertFalse(usb.capability(DspChannel.OUT_8, DspParameter.MUTE).writable());
        var classic = new DspParameterCatalog(DspLibraryLoader.loadDefault(), "DSP408 V0104", true, true,
                gainWritesSupported);
        assertFalse(classic.capability(DspChannel.OUT_8, DspParameter.GAIN).writable());
        var tcp = new DspParameterCatalog(DspLibraryLoader.loadFir408(), "FIR408 V0113P", true, false,
                gainWritesSupported);
        assertTrue(tcp.capability(DspChannel.OUT_8, DspParameter.GAIN).writable());
    }

    @Test
    void dsp408PredictedInputDelayLocationsCannotAuthorizeVerifiedReadback() {
        DspParameterCatalog catalog = new DspParameterCatalog(DspLibraryLoader.loadDefault(), "DSP408 V0104", true);
        int confirmed = 0;
        for (DspChannel channel : DspChannel.values()) {
            DspParameterCapability delay = catalog.capability(channel, DspParameter.DELAY);
            boolean predicted = channel == DspChannel.IN_B || channel == DspChannel.IN_C;
            assertTrue(delay.writable());
            assertEquals(!predicted, delay.readbackSupported(), channel.toString());
            assertEquals(predicted ? "inferred" : "observed", delay.readEvidence(), channel.toString());
            if (delay.readbackSupported()) confirmed++;
        }
        assertEquals(10, confirmed);
    }

    @Test
    void onlyExactKnownFirmwareWithMatchingLibraryCanWrite() {
        for (String version : new String[]{"DSP408", "DSP408 V0105", "FIR408 V0113P extra", "", "FIR408 (inferred from 46-byte cmd40)"}) {
            DspParameterCatalog catalog = new DspParameterCatalog(DspLibraryLoader.loadDefault(), version, true);
            assertFalse(catalog.firmwareRecognized(), version);
            assertEquals(48, catalog.parameters().size());
            assertTrue(catalog.parameters().stream().noneMatch(DspParameterCapability::writable));
        }
        assertFalse(new DspParameterCatalog(DspLibraryLoader.loadDefault(), "FIR408 V0113P", true).firmwareRecognized());
        DspParameterCatalog known = new DspParameterCatalog(DspLibraryLoader.loadDefault(), "DSP408 V0104", true);
        assertTrue(known.firmwareRecognized());
        assertTrue(known.parameters().stream().allMatch(DspParameterCapability::writable));
        DspParameterCatalog offline = new DspParameterCatalog(DspLibraryLoader.loadFir408(), "FIR408 V0113P", false);
        assertTrue(offline.firmwareRecognized());
        assertTrue(offline.parameters().stream().noneMatch(DspParameterCapability::writable));
    }

    @Test
    void exactFirFirmwareReportsObservedMuteReadbackForEveryChannel() {
        DspParameterCatalog catalog = new DspParameterCatalog(DspLibraryLoader.loadFir408(), "FIR408 V0113P", true);
        DspParameterCatalog unknown = new DspParameterCatalog(DspLibraryLoader.loadFir408(), "FIR408 V9999", true);
        for (DspChannel channel : DspChannel.values()) {
            DspParameterCapability mute = catalog.capability(channel, DspParameter.MUTE);
            assertTrue(mute.readbackSupported(), channel.toString());
            assertTrue(mute.writable());
            assertEquals("observed", mute.readEvidence());
            assertFalse(unknown.capability(channel, DspParameter.MUTE).readbackSupported());
            assertFalse(unknown.capability(channel, DspParameter.MUTE).writable());
            for (DspParameter parameter : List.of(DspParameter.GAIN, DspParameter.PHASE, DspParameter.DELAY)) {
                assertTrue(catalog.capability(channel, parameter).readbackSupported());
            }
        }
        assertThrows(UnsupportedOperationException.class, () -> catalog.parameters().clear());
        assertThrows(UnsupportedOperationException.class,
                () -> catalog.capability(DspChannel.IN_A, DspParameter.GAIN).resolution().clear());
    }

    @Test
    void earlierFirCatalogWithoutAllChannelEvidenceKeepsItsObservedEndpoints(@TempDir Path directory)
            throws Exception {
        var mapper = new ObjectMapper();
        var profile = directory.resolve("fir-profile.json");
        try (var input = DspLibraryLoader.class.getResourceAsStream("/dsp/DspLib-408-fir.json")) {
            var root = mapper.readTree(input);
            ((ObjectNode) root.at("/parameters/mute/read")).remove("all_channels_verified");
            mapper.writeValue(profile.toFile(), root);
        }
        DspParameterCatalog catalog = new DspParameterCatalog(DspLibraryLoader.load(profile), "FIR408 V0113P", true);
        for (DspChannel channel : DspChannel.values()) {
            boolean endpoint = channel == DspChannel.IN_D || channel == DspChannel.OUT_8;
            var mute = catalog.capability(channel, DspParameter.MUTE);
            assertEquals(endpoint, mute.readbackSupported(), channel.toString());
            assertEquals(endpoint ? "observed" : "inferred", mute.readEvidence());
        }
    }

    @Test
    void normalizationRejectsInvalidTypesAndRangesInsteadOfClamping() {
        DspParameterCatalog catalog = new DspParameterCatalog(DspLibraryLoader.loadDefault(), "DSP408 V0104", true);
        for (Object invalid : List.of("0", true, Double.NaN, Double.POSITIVE_INFINITY, -60.001, 12.001,
                new BigDecimal("12.000000000000000001"))) {
            assertThrows(IllegalArgumentException.class, () -> catalog.normalize(DspParameter.GAIN, invalid));
        }
        for (Object invalid : List.of("0", false, Double.NEGATIVE_INFINITY, -0.001, 680.001)) {
            assertThrows(IllegalArgumentException.class, () -> catalog.normalize(DspParameter.DELAY, invalid));
        }
        for (DspParameter parameter : List.of(DspParameter.MUTE, DspParameter.PHASE)) {
            assertThrows(IllegalArgumentException.class, () -> catalog.normalize(parameter, "true"));
            assertThrows(IllegalArgumentException.class, () -> catalog.normalize(parameter, 1));
            assertThrows(IllegalArgumentException.class, () -> catalog.normalize(parameter, null));
            assertEquals(true, catalog.normalize(parameter, true));
        }
    }

    @Test
    void usesPiecewiseGainAndTruncatesV0104DelayToWholeTicks() {
        DspParameterCatalog catalog = new DspParameterCatalog(DspLibraryLoader.loadDefault(), "DSP408 V0104", true);
        assertEquals(-60.0, (Double) catalog.normalize(DspParameter.GAIN, -60.0), 1e-10);
        assertEquals(-20.5, (Double) catalog.normalize(DspParameter.GAIN, -20.26), 1e-10);
        assertEquals(-20.0, (Double) catalog.normalize(DspParameter.GAIN, -20.24), 1e-10);
        assertEquals(-20.0, (Double) catalog.normalize(DspParameter.GAIN, -20.0), 1e-10);
        assertEquals(-19.9, (Double) catalog.normalize(DspParameter.GAIN, -19.86), 1e-10);
        assertEquals(-19.9, catalog.normalize(DspParameter.GAIN, new BigDecimal("-19.850000000000000001")));
        assertEquals(-19.8, catalog.normalize(DspParameter.GAIN, new BigDecimal("-19.85")));
        assertEquals(12.0, (Double) catalog.normalize(DspParameter.GAIN, 12), 1e-10);
        assertEquals(0.0, (Double) catalog.normalize(DspParameter.DELAY, 0.01), 1e-14);
        assertEquals(1.0 / 96.0, (Double) catalog.normalize(DspParameter.DELAY, 1.0 / 96.0), 1e-14);
        assertEquals(680.0, (Double) catalog.normalize(DspParameter.DELAY, 680), 1e-10);
        assertEquals(List.of(new DspParameterStep(-60, -20, .5), new DspParameterStep(-20, 12, .1)),
                catalog.capability(DspChannel.IN_A, DspParameter.GAIN).resolution());
        assertEquals(DspParameter.GAIN, DspParameter.parse("gain"));
        assertThrows(IllegalArgumentException.class, () -> DspParameter.parse("gainDb"));
    }
}
