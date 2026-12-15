package dev.alybit.multiplayermap.server;

import dev.alybit.multiplayermap.common.Hashing;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ServerConfigTest {
    @TempDir
    Path tempDir;

    @Test
    void defaultsWithEnvPassword() {
        Map<String, String> env = Map.of("MPMAP_PASSWORD", "s3cret");
        ServerConfig config = ServerConfig.load(null, null, null, null, env);
        assertEquals("0.0.0.0", config.host());
        assertEquals(8787, config.port());
        assertEquals(Path.of("./data"), config.dataDir());
        assertEquals(360, config.staleAfterMinutes());
        assertEquals(21_600, config.staleAfterSeconds());
        assertTrue(config.passwordWasPlaintext());
        assertArrayEquals(Hashing.sha256("s3cret"), config.tokenHash());
    }

    @Test
    void hashEnvTakesPrecedenceAndReportedAsHashed() {
        String hash = Hashing.sha256Hex("hashed-secret");
        ServerConfig config = ServerConfig.load(null, "127.0.0.1", 9000, tempDir,
                Map.of("MPMAP_PASSWORD_SHA256", hash));
        assertFalse(config.passwordWasPlaintext());
        assertArrayEquals(Hashing.sha256("hashed-secret"), config.tokenHash());
        assertEquals("127.0.0.1", config.host());
        assertEquals(9000, config.port());
        assertEquals(tempDir, config.dataDir());
    }

    @Test
    void fileValuesAreOverriddenByEnvAndCli() throws IOException {
        Path file = tempDir.resolve("config.json");
        Files.writeString(file, """
                {
                  "host": "10.0.0.1",
                  "port": 1234,
                  "dataDir": "./from-file",
                  "passwordSha256": "%s",
                  "staleAfterMinutes": 30,
                  "rateLimitPerMinute": 120,
                  "trustProxy": true,
                  "tileCacheSize": 12,
                  "regionCacheSize": 8,
                  "threads": 2
                }
                """.formatted(Hashing.sha256Hex("file-password")));
        Map<String, String> env = new HashMap<>();
        env.put("MPMAP_PORT", "2345");
        env.put("MPMAP_PASSWORD", "env-password");
        env.put("MPMAP_TRUST_PROXY", "false");
        ServerConfig config = ServerConfig.load(file, "127.0.0.1", null, tempDir, env);
        assertEquals("127.0.0.1", config.host());
        assertEquals(2345, config.port());
        assertEquals(tempDir, config.dataDir());
        assertEquals(30, config.staleAfterMinutes());
        assertEquals(120, config.rateLimitPerMinute());
        assertFalse(config.trustProxy());
        assertEquals(12, config.tileCacheSize());
        assertEquals(8, config.regionCacheSize());
        assertEquals(2, config.threads());
        assertTrue(config.passwordWasPlaintext());
        assertArrayEquals(Hashing.sha256("env-password"), config.tokenHash());
    }

    @Test
    void filePasswordSha256IsAccepted() throws IOException {
        Path file = tempDir.resolve("config.json");
        Files.writeString(file, "{\"passwordSha256\":\"" + Hashing.sha256Hex("pw") + "\"}");
        ServerConfig config = ServerConfig.load(file, null, null, null, Map.of());
        assertFalse(config.passwordWasPlaintext());
        assertArrayEquals(Hashing.sha256("pw"), config.tokenHash());
    }

    @Test
    void rejectsMissingOrAmbiguousPasswords() throws IOException {
        Path file = tempDir.resolve("config.json");
        Files.writeString(file, "{\"port\": 8787}");
        assertThrows(ConfigException.class, () -> ServerConfig.load(file, null, null, null, Map.of()));

        Map<String, String> bothEnv = Map.of("MPMAP_PASSWORD", "a", "MPMAP_PASSWORD_SHA256", Hashing.sha256Hex("b"));
        assertThrows(ConfigException.class, () -> ServerConfig.load(null, null, null, null, bothEnv));

        Files.writeString(file, "{\"password\":\"a\",\"passwordSha256\":\"" + Hashing.sha256Hex("b") + "\"}");
        assertThrows(ConfigException.class, () -> ServerConfig.load(file, null, null, null, Map.of()));
    }

    @Test
    void rejectsBadValues() throws IOException {
        assertThrows(ConfigException.class, () -> ServerConfig.load(null, null, null, null, Map.of("MPMAP_PASSWORD", "")));
        assertThrows(ConfigException.class, () -> ServerConfig.load(null, null, null, null, Map.of("MPMAP_PASSWORD", "has spaces")));
        assertThrows(ConfigException.class, () -> ServerConfig.load(null, null, null, null, Map.of("MPMAP_PASSWORD", "pässwörd")));
        assertThrows(ConfigException.class, () -> ServerConfig.load(null, null, null, null,
                Map.of("MPMAP_PASSWORD_SHA256", "not-hex")));
        assertThrows(ConfigException.class, () -> ServerConfig.load(null, null, null, null,
                Map.of("MPMAP_PASSWORD", "x", "MPMAP_TRUST_PROXY", "maybe")));
        assertThrows(ConfigException.class, () -> ServerConfig.load(null, null, null, null,
                Map.of("MPMAP_PASSWORD", "x", "MPMAP_STALE_AFTER_MINUTES", "0")));
        assertThrows(ConfigException.class, () -> ServerConfig.load(null, null, null, null,
                Map.of("MPMAP_PASSWORD", "x", "MPMAP_THREADS", "999")));

        Path explicitMissing = tempDir.resolve("missing.json");
        assertThrows(ConfigException.class, () -> ServerConfig.load(explicitMissing, null, null, null,
                Map.of("MPMAP_PASSWORD", "x")));

        Path badJson = tempDir.resolve("bad.json");
        Files.writeString(badJson, "{not json");
        assertThrows(ConfigException.class, () -> ServerConfig.load(badJson, null, null, null,
                Map.of("MPMAP_PASSWORD", "x")));

        Path wrongType = tempDir.resolve("wrong-type.json");
        Files.writeString(wrongType, "{\"port\":\"8787\"}");
        assertThrows(ConfigException.class, () -> ServerConfig.load(wrongType, null, null, null,
                Map.of("MPMAP_PASSWORD", "x")));
    }

    @Test
    void tokenHashIsDefensivelyCopied() {
        ServerConfig config = ServerConfig.load(null, null, null, null, Map.of("MPMAP_PASSWORD", "pw"));
        byte[] first = config.tokenHash();
        first[0] ^= 0x7f;
        assertArrayEquals(Hashing.sha256("pw"), config.tokenHash());
    }
}
