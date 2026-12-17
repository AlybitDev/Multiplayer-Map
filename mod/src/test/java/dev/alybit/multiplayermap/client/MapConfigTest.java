package dev.alybit.multiplayermap.client;

import com.google.gson.Gson;
import dev.alybit.multiplayermap.common.Validation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
        assertFalse(config.allowInsecureHttp);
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
        assertEquals(4.0, config.minimapZoom);
        assertEquals(0.0, config.minimapAnchorX);
        assertEquals(1.0, config.minimapAnchorY);
        assertEquals(512, config.minimapSize);
        assertEquals(1, config.refreshIntervalMinutes);
        assertEquals(30, config.rescanIntervalSeconds);

        config.minimapZoom = Double.NaN;
        config.minimapSize = -10;
        config.refreshIntervalMinutes = 999_999;
        config.rescanIntervalSeconds = 100_000;
        config.sanitize();
        assertEquals(1.0, config.minimapZoom);
        assertEquals(64, config.minimapSize);
        assertEquals(10_080, config.refreshIntervalMinutes);
        assertEquals(86_400, config.rescanIntervalSeconds);

        config.refreshIntervalMinutes = Integer.MAX_VALUE;
        config.rescanIntervalSeconds = Integer.MAX_VALUE;
        config.sanitize();
        assertEquals(10_080, config.refreshIntervalMinutes);
        assertEquals(86_400, config.rescanIntervalSeconds);
    }

    @Test
    void minimapRangesPreserveTheirLimitsAndClampOutsideValues() {
        MapConfig config = new MapConfig();
        config.minimapZoom = 0.25;
        config.minimapSize = 64;
        config.sanitize();
        assertEquals(0.25, config.minimapZoom);
        assertEquals(64, config.minimapSize);

        config.minimapZoom = 0.1;
        config.minimapSize = 63;
        config.sanitize();
        assertEquals(0.25, config.minimapZoom);
        assertEquals(64, config.minimapSize);

        config.minimapZoom = 4.0;
        config.minimapSize = 512;
        config.sanitize();
        assertEquals(4.0, config.minimapZoom);
        assertEquals(512, config.minimapSize);

        config.minimapZoom = 4.1;
        config.minimapSize = 513;
        config.sanitize();
        assertEquals(4.0, config.minimapZoom);
        assertEquals(512, config.minimapSize);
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
    void derivedWorldIdsAreStableAndCollisionResistant() {
        String server = MapConfig.derivedWorldId("play.example.org:25565",
                "server|play.example.org:25565", "minecraft-server");
        assertEquals(server, MapConfig.derivedWorldId("play.example.org:25565",
                "server|play.example.org:25565", "minecraft-server"));
        assertTrue(Validation.isValidWorldId(server));
        assertTrue(server.length() <= 64);
        assertTrue(server.startsWith("play.example.org_25565-"));

        // Same display name for independent players' singleplayer saves must not merge.
        String playerOne = MapConfig.derivedWorldId("New World", "singleplayer|uuid-1|New World", "singleplayer-world");
        String playerTwo = MapConfig.derivedWorldId("New World", "singleplayer|uuid-2|New World", "singleplayer-world");
        assertNotEquals(playerOne, playerTwo);

        // Two saves under the same game directory and profile have distinct save directory names
        // and must receive distinct world IDs; the same save stays stable.
        java.util.UUID profile = java.util.UUID.fromString("00000000-0000-0000-0000-000000000001");
        String saveA = MapConfig.singleplayerWorldId(profile, "New World");
        String saveB = MapConfig.singleplayerWorldId(profile, "New World (1)");
        assertEquals(saveA, MapConfig.singleplayerWorldId(profile, "New World"));
        assertNotEquals(saveA, saveB);

        // Long sources that sanitize/truncate to the same prefix still get distinct IDs.
        String longOne = "a".repeat(70) + "1";
        String longTwo = "a".repeat(70) + "2";
        assertNotEquals(
                MapConfig.derivedWorldId(longOne, longOne, "world"),
                MapConfig.derivedWorldId(longTwo, longTwo, "world"));
    }

    @Test
    void connectionTestResultInvalidatesWhenPolicyOrFieldsChange() {
        assertTrue(MapConfigScreen.connectionTestStillMatches("https://map.example.com/", "pw", true,
                "https://map.example.com", "pw", true));
        assertFalse(MapConfigScreen.connectionTestStillMatches("https://map.example.com/", "pw", false,
                "https://map.example.com", "pw", true), "changing the HTTP policy must invalidate the result");
        assertFalse(MapConfigScreen.connectionTestStillMatches("https://map.example.com/", "pw2", true,
                "https://map.example.com", "pw", true));
        assertFalse(MapConfigScreen.connectionTestStillMatches("https://other.example.com/", "pw", true,
                "https://map.example.com", "pw", true));
    }

    @Test
    void metadataErrorsForWorldsAndDimensionsAreIndependent() {
        MapConfig config = new MapConfig();
        config.serverUrl = "http://127.0.0.1:8787";
        config.password = "test-pass!";
        MapClient client = new MapClient(config, tempDir.resolve("errors-config.json"));
        client.reportDimensionError("dimension refresh failed");
        client.clearWorldsError();
        assertTrue(client.lastError().contains("dimension refresh failed"));
        client.reportWorldsError("world catalog failed");
        client.clearDimensionError();
        assertTrue(client.lastError().contains("world catalog failed"),
                "a successful dimension refresh must not clear a worlds error");
        client.clearWorldsError();
        assertEquals("", client.lastError());
    }

    @Test
    void loadAndSaveRoundTrip() {
        Path file = tempDir.resolve("config").resolve("multiplayermap.json");
        MapConfig config = new MapConfig();
        config.serverUrl = "https://map.example.com";
        config.password = "s3cret!";
        config.allowInsecureHttp = true;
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
        assertEquals(config.allowInsecureHttp, loaded.allowInsecureHttp);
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
        // Read and parse the repaired file directly: a second load() could return defaults even if
        // the corrupt file had never been replaced on disk.
        String repairedText = Files.readString(corrupt);
        assertFalse(repairedText.contains("this is not json"));
        MapConfig repairedOnDisk = new Gson().fromJson(repairedText, MapConfig.class);
        repairedOnDisk.sanitize();
        assertEquals("http://localhost:8787", repairedOnDisk.normalizedServerUrl());
    }

    @Test
    void failedBackupLeavesCorruptFileUntouchedAndUsesDefaultsInMemory() throws Exception {
        Path corrupt = tempDir.resolve("unbackupable.json");
        String original = "{ definitely not json";
        Files.writeString(corrupt, original);
        // Make the backup destination impossible to create as a file.
        Path backup = tempDir.resolve("unbackupable.json.corrupt.bak");
        Files.createDirectory(backup);
        Files.writeString(backup.resolve("keep"), "x");

        MapConfig loaded = MapConfig.load(corrupt);
        assertEquals("http://localhost:8787", loaded.normalizedServerUrl());
        assertEquals(original, Files.readString(corrupt), "the unreadable original must not be overwritten");
        assertTrue(Files.isDirectory(backup));
    }

    @Test
    void saveFailureIsPropagatedAndUpdateConfigKeepsOldSettings() throws Exception {
        // Make the target path an unwritable non-empty directory so the atomic move fails.
        Path unwritable = tempDir.resolve("config-is-a-directory");
        Files.createDirectory(unwritable);
        Files.writeString(unwritable.resolve("blocker"), "x");
        MapConfig candidate = new MapConfig();
        candidate.password = "pw";
        assertThrows(UncheckedIOException.class, () -> candidate.save(unwritable));

        MapConfig initial = new MapConfig();
        initial.serverUrl = "http://127.0.0.1:1";
        initial.password = "initial-password";
        initial.minimapAnchorX = 1.0;
        initial.minimapAnchorY = 0.0;
        MapClient client = new MapClient(initial, unwritable);

        MapConfig changed = initial.copy();
        changed.serverUrl = "http://127.0.0.1:2";
        assertThrows(UncheckedIOException.class, () -> client.updateConfig(changed));
        assertEquals("http://127.0.0.1:1", client.config().serverUrl, "failed save must not activate new settings");
        assertEquals("initial-password", client.config().password);

        assertThrows(UncheckedIOException.class, () -> client.updateMinimapLayout(0.25, 0.75));
        assertEquals(1.0, client.config().minimapAnchorX);
        assertEquals(0.0, client.config().minimapAnchorY);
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
