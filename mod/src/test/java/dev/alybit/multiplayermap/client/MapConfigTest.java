package dev.alybit.multiplayermap.client;

import dev.alybit.multiplayermap.common.Validation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MapConfigTest {
    @TempDir
    Path tempDir;

    @Test
    void defaultsAreUsableAndSanitized() {
        MapConfig config = new MapConfig();
        config.sanitize();
        assertEquals("http://localhost:8787", config.normalizedServerUrl());
        assertEquals(1.0, config.minimapAnchorX);
        assertEquals(0.0, config.minimapAnchorY);
        assertEquals(128, config.minimapSize);
        assertEquals(360, config.refreshIntervalMinutes);
        assertFalse(config.hasCredentials());
        config.password = "secret";
        assertTrue(config.hasCredentials());
    }

    @Test
    void sanitizeClampsNumericRangesAndStripsTrailingSlashes() {
        MapConfig config = new MapConfig();
        config.serverUrl = "  https://map.example.com/base///  ";
        config.minimapZoom = 99.0;
        config.minimapAnchorX = -5.0;
        config.minimapAnchorY = 3.0;
        config.minimapSize = 5000;
        config.refreshIntervalMinutes = 0;
        config.rescanIntervalSeconds = 0;
        config.sanitize();
        assertEquals("https://map.example.com/base", config.normalizedServerUrl());
        assertEquals(2.0, config.minimapZoom);
        assertEquals(0.0, config.minimapAnchorX);
        assertEquals(1.0, config.minimapAnchorY);
        assertEquals(256, config.minimapSize);
        assertEquals(1, config.refreshIntervalMinutes);
        assertEquals(30, config.rescanIntervalSeconds);

        config.minimapZoom = Double.NaN;
        config.minimapSize = -10;
        config.refreshIntervalMinutes = 999_999;
        config.sanitize();
        assertEquals(1.0, config.minimapZoom);
        assertEquals(64, config.minimapSize);
        assertEquals(10_080, config.refreshIntervalMinutes);
    }

    @Test
    void worldIdSanitizationProducesValidIds() {
        assertEquals("play.example.org_25565", MapConfig.sanitizeWorldId("Play.Example.org:25565", "fallback"));
        assertEquals("my_server", MapConfig.sanitizeWorldId("  My Server!  ", "fallback"));
        assertEquals("a.b", MapConfig.sanitizeWorldId("a...b", "fallback"));
        assertEquals("evil", MapConfig.sanitizeWorldId("../evil", "fallback"));
        assertEquals("fallback", MapConfig.sanitizeWorldId("...", "fallback"));
        assertEquals("fallback", MapConfig.sanitizeWorldId("", "fallback"));
        assertEquals("fallback", MapConfig.sanitizeWorldId(null, "fallback"));
        assertEquals("singleplayer-my_world", MapConfig.sanitizeWorldId("singleplayer-My World", "fallback"));
        String longId = MapConfig.sanitizeWorldId("a".repeat(200), "fallback");
        assertEquals(64, longId.length());
        assertTrue(Validation.isValidWorldId(longId));
        for (String raw : new String[]{"-leading", "_leading", ".leading", "a/b", "über", "a  b", "a..b"}) {
            String id = MapConfig.sanitizeWorldId(raw, "fallback");
            assertTrue(Validation.isValidWorldId(id), "not valid: " + raw + " -> " + id);
        }
    }

    @Test
    void loadAndSaveRoundTrip() {
        Path file = tempDir.resolve("config").resolve("multiplayermap.json");
        MapConfig config = new MapConfig();
        config.serverUrl = "https://map.example.com";
        config.password = "s3cret!";
        config.worldIdOverride = "custom-world";
        config.uploadEnabled = false;
        config.minimapEnabled = false;
        config.minimapZoom = 1.5;
        config.minimapAnchorX = 0.25;
        config.minimapAnchorY = 0.75;
        config.minimapSize = 192;
        config.refreshIntervalMinutes = 45;
        config.rescanIntervalSeconds = 120;
        config.save(file);

        assertTrue(Files.isRegularFile(file));
        MapConfig loaded = MapConfig.load(file);
        assertEquals(config.serverUrl, loaded.serverUrl);
        assertEquals(config.password, loaded.password);
        assertEquals(config.worldIdOverride, loaded.worldIdOverride);
        assertEquals(config.uploadEnabled, loaded.uploadEnabled);
        assertEquals(config.minimapEnabled, loaded.minimapEnabled);
        assertEquals(config.minimapZoom, loaded.minimapZoom);
        assertEquals(config.minimapAnchorX, loaded.minimapAnchorX);
        assertEquals(config.minimapAnchorY, loaded.minimapAnchorY);
        assertEquals(config.minimapSize, loaded.minimapSize);
        assertEquals(config.refreshIntervalMinutes, loaded.refreshIntervalMinutes);
        assertEquals(config.rescanIntervalSeconds, loaded.rescanIntervalSeconds);
    }

    @Test
    void savesOwnerOnlyPermissionsWhenSupported() throws Exception {
        Path file = tempDir.resolve("config.json");
        new MapConfig().save(file);
        try {
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
        } catch (UnsupportedOperationException ignored) {
            // Non-POSIX test hosts.
        }
    }

    @Test
    void missingFileGetsDefaultConfigAndCorruptFileIsBackedUp() throws Exception {
        Path missing = tempDir.resolve("missing.json");
        MapConfig created = MapConfig.load(missing);
        assertEquals("http://localhost:8787", created.normalizedServerUrl());
        assertTrue(Files.isRegularFile(missing));

        Path corrupt = tempDir.resolve("corrupt.json");
        Files.writeString(corrupt, "{ this is not json");
        MapConfig recovered = MapConfig.load(corrupt);
        assertEquals("http://localhost:8787", recovered.normalizedServerUrl());
        assertTrue(Files.isRegularFile(tempDir.resolve("corrupt.json.corrupt.bak")));
        assertEquals("{ this is not json", Files.readString(tempDir.resolve("corrupt.json.corrupt.bak")));
        // The corrupt original is replaced with a fresh, valid config.
        assertEquals("http://localhost:8787", MapConfig.load(corrupt).normalizedServerUrl());
    }

    @Test
    void unknownFieldsAndMissingFieldsUseDefaults() throws Exception {
        Path file = tempDir.resolve("partial.json");
        Files.writeString(file, "{\"password\":\"pw\",\"unknownField\":123}");
        MapConfig loaded = MapConfig.load(file);
        assertEquals("pw", loaded.password);
        assertEquals(360, loaded.refreshIntervalMinutes);
        assertEquals(128, loaded.minimapSize);
        assertEquals(1.0, loaded.minimapAnchorX);
    }
}
