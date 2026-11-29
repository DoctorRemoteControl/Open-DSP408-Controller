package de.drremote.dsp408controller.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeSet;
import java.util.stream.Collectors;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

class ConsoleBundleTest {
    private record Manifest(String revision, Map<String, String> sha256) {}

    @Test
    void sharedFilesMatchTheExportManifest() throws Exception {
        Path directory = Path.of("src/main/resources/web/console");
        Manifest manifest = new ObjectMapper().readValue(directory.resolve("console-ui.json").toFile(), Manifest.class);
        assertTrue(manifest.revision().matches("[0-9a-f]{40}"), "Expected the shared UI commit");

        try (var files = Files.walk(directory)) {
            var names = files.filter(Files::isRegularFile)
                    .map(path -> directory.relativize(path).toString().replace(File.separatorChar, '/'))
                    .collect(Collectors.toCollection(TreeSet::new));
            names.remove("console-ui.json");
            assertTrue(names.remove("console-adapter.js"), "Missing Java host adapter");
            assertEquals(manifest.sha256().keySet(), names, "Shared UI files differ from console-ui.json");
        }

        var sha256 = MessageDigest.getInstance("SHA-256");
        for (var entry : manifest.sha256().entrySet()) {
            byte[] bytes = Files.readAllBytes(directory.resolve(entry.getKey()));
            assertEquals(entry.getValue(), HexFormat.of().formatHex(sha256.digest(bytes)), entry.getKey());
        }
    }
}
