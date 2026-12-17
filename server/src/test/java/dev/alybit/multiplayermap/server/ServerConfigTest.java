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
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ServerConfigTest {
    @TempDir
    Path tempDir;

    /** Explicit empty config file: tests must never pick up an operator's ./config.json. */
    private Path emptyConfig() throws IOException {
        Path file = tempDir.resolve("empty-config.json");
        if (!Files.exists(file)) {
            Files.writeString(file, "{}");
        }
        return file;
    }

    private Map<String, String> passwordEnv(String password) {
        Map<String, String> env = new HashMap<>();
        env.put("MPMAP_PASSWORD", password);
        return env;
    }

    @Test
    void defaultsWithEnvPassword() throws IOException {
        ServerConfig config = ServerConfig.load(emptyConfig(), null, null, null, Map.of("MPMAP_PASSWORD", "s3cret"));
        assertEquals("0.0.0.0", config.host());
        assertEquals(8787, config.port());
        assertEquals(Path.of("./data"), config.dataDir());
        assertEquals(360, config.staleAfterMinutes());
        assertEquals(21_600, config.staleAfterSeconds());
        assertTrue(config.passwordWasPlaintext());
        assertArrayEquals(Hashing.sha256("s3cret"), config.tokenHash());
    }

    @Test
    void hashEnvTakesPrecedenceAndReportedAsHashed() throws IOException {
        String hash = Hashing.sha256Hex("hashed-secret");
        ServerConfig config = ServerConfig.load(emptyConfig(), "127.0.0.1", 9000, tempDir,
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
                  "tileCacheSize": 12,
                  "regionCacheSize": 8,
                  "threads": 2
                }
                """.formatted(Hashing.sha256Hex("file-password")));
        Map<String, String> env = new HashMap<>();
        env.put("MPMAP_PORT", "2345");
        env.put("MPMAP_PASSWORD", "env-password");
        ServerConfig config = ServerConfig.load(file, "127.0.0.1", null, tempDir, env);
        assertEquals("127.0.0.1", config.host());
        assertEquals(2345, config.port());
        assertEquals(tempDir, config.dataDir());
        assertEquals(30, config.staleAfterMinutes());
        assertEquals(12, config.tileCacheSize());
        assertEquals(8, config.regionCacheSize());
        assertEquals(2, config.threads());
        assertTrue(config.passwordWasPlaintext());
        assertArrayEquals(Hashing.sha256("env-password"), config.tokenHash());
    }

    @Test
    void legacyRateLimitAndTrustProxySettingsAreIgnored() throws IOException {
        Path file = tempDir.resolve("legacy-config.json");
        Files.writeString(file, """
                {
                  "password": "legacy-password",
                  "port": 1234,
                  "rateLimitPerMinute": 0,
                  "trustProxy": "not-a-boolean"
                }
                """);
        ServerConfig fromFile = ServerConfig.load(file, null, null, null, Map.of());
        assertEquals(1234, fromFile.port());
        assertEquals(360, fromFile.staleAfterMinutes());
        assertArrayEquals(Hashing.sha256("legacy-password"), fromFile.tokenHash());

        Map<String, String> env = new HashMap<>();
        env.put("MPMAP_PASSWORD", "env-legacy-password");
        env.put("MPMAP_RATE_LIMIT_PER_MINUTE", "0");
        env.put("MPMAP_TRUST_PROXY", "maybe");
        ServerConfig fromEnv = ServerConfig.load(emptyConfig(), null, null, null, env);
        assertEquals(8787, fromEnv.port());
        assertEquals(360, fromEnv.staleAfterMinutes());
        assertArrayEquals(Hashing.sha256("env-legacy-password"), fromEnv.tokenHash());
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
        Path file = tempDir.resolve("no-password.json");
        Files.writeString(file, "{\"port\": 8787}");
        assertThrows(ConfigException.class, () -> ServerConfig.load(file, null, null, null, Map.of()));

        Map<String, String> bothEnv = Map.of("MPMAP_PASSWORD", "a", "MPMAP_PASSWORD_SHA256", Hashing.sha256Hex("b"));
        assertThrows(ConfigException.class, () -> ServerConfig.load(emptyConfig(), null, null, null, bothEnv));

        Path bothFile = tempDir.resolve("both.json");
        Files.writeString(bothFile, "{\"password\":\"a\",\"passwordSha256\":\"" + Hashing.sha256Hex("b") + "\"}");
        assertThrows(ConfigException.class, () -> ServerConfig.load(bothFile, null, null, null, Map.of()));
    }

    @Test
    void rejectsBadValues() throws IOException {
        Path empty = emptyConfig();
        assertThrows(ConfigException.class, () -> ServerConfig.load(empty, null, null, null, Map.of("MPMAP_PASSWORD", "")));
        assertThrows(ConfigException.class, () -> ServerConfig.load(empty, null, null, null, Map.of("MPMAP_PASSWORD", "has spaces")));
        assertThrows(ConfigException.class, () -> ServerConfig.load(empty, null, null, null, Map.of("MPMAP_PASSWORD", "pässwörd")));
        assertThrows(ConfigException.class, () -> ServerConfig.load(empty, null, null, null, Map.of("MPMAP_PASSWORD", "a".repeat(257))));
        assertThrows(ConfigException.class, () -> ServerConfig.load(empty, null, null, null,
                Map.of("MPMAP_PASSWORD_SHA256", "not-hex")));
        assertThrows(ConfigException.class, () -> ServerConfig.load(empty, null, null, null,
                Map.of("MPMAP_PASSWORD", "x", "MPMAP_STALE_AFTER_MINUTES", "0")));
        assertThrows(ConfigException.class, () -> ServerConfig.load(empty, null, null, null,
                Map.of("MPMAP_PASSWORD", "x", "MPMAP_THREADS", "999")));

        Path explicitMissing = tempDir.resolve("missing.json");
        assertThrows(ConfigException.class, () -> ServerConfig.load(explicitMissing, null, null, null,
                passwordEnv("x")));

        Path badJson = tempDir.resolve("bad.json");
        Files.writeString(badJson, "{not json");
        assertThrows(ConfigException.class, () -> ServerConfig.load(badJson, null, null, null, passwordEnv("x")));

        Path wrongType = tempDir.resolve("wrong-type.json");
        Files.writeString(wrongType, "{\"port\":\"8787\"}");
        assertThrows(ConfigException.class, () -> ServerConfig.load(wrongType, null, null, null, passwordEnv("x")));
    }

    @Test
    void validatesTheEffectiveDataDirectory() throws IOException {
        // A blank value in the file/env is fine when the CLI override is non-blank.
        Path blankFileValue = tempDir.resolve("blank-datadir.json");
        Files.writeString(blankFileValue, "{\"dataDir\":\"\"}");
        ServerConfig overridden = ServerConfig.load(blankFileValue, null, null, tempDir, passwordEnv("x"));
        assertEquals(tempDir, overridden.dataDir());

        Map<String, String> blankEnv = new HashMap<>(passwordEnv("x"));
        blankEnv.put("MPMAP_DATA_DIR", "   ");
        ServerConfig envOverridden = ServerConfig.load(emptyConfig(), null, null, tempDir, blankEnv);
        assertEquals(tempDir, envOverridden.dataDir());

        // Without an override, a blank effective value is rejected.
        assertThrows(ConfigException.class, () -> ServerConfig.load(blankFileValue, null, null, null, passwordEnv("x")));
        assertThrows(ConfigException.class, () -> ServerConfig.load(emptyConfig(), null, null, null, blankEnv));
        assertThrows(ConfigException.class, () -> ServerConfig.load(emptyConfig(), null, null, Path.of(""), passwordEnv("x")));
    }

    @Test
    void constructorEnforcesConfigurationBounds() {
        byte[] hash = Hashing.sha256("x");
        int maxBody = 16 * 1024 * 1024;

        assertDoesNotThrow(() -> config(hash, 1024, 1, 1, 1));
        assertDoesNotThrow(() -> config(hash, maxBody, 1, 1, 64));
        assertThrows(ConfigException.class, () -> config(hash, 1023, 1, 1, 1));
        assertThrows(ConfigException.class, () -> config(hash, maxBody + 1, 1, 1, 1));
        assertThrows(ConfigException.class, () -> config(hash, 1024, 0, 1, 1));
        assertThrows(ConfigException.class, () -> config(hash, 1024, 1, 0, 1));
        assertThrows(ConfigException.class, () -> config(hash, 1024, 1, 1, 0));
        assertThrows(ConfigException.class, () -> config(hash, 1024, 1, 1, 65));
        assertThrows(ConfigException.class, () -> new ServerConfig("127.0.0.1", 8787, tempDir, hash, true,
                0, 1024, 1, 1, 1));
        assertThrows(ConfigException.class, () -> new ServerConfig("127.0.0.1", 65_536, tempDir, hash, true,
                1, 1024, 1, 1, 1));
        assertThrows(ConfigException.class, () -> new ServerConfig("127.0.0.1", 8787, tempDir, new byte[31], true,
                1, 1024, 1, 1, 1));
    }

    private ServerConfig config(byte[] hash, int maxBodyBytes, int tileCacheSize, int regionCacheSize, int threads) {
        return new ServerConfig("127.0.0.1", 8787, tempDir, hash, true, 60,
                maxBodyBytes, tileCacheSize, regionCacheSize, threads);
    }

    @Test
    void tokenHashIsDefensivelyCopied() throws IOException {
        ServerConfig config = ServerConfig.load(emptyConfig(), null, null, null, passwordEnv("pw"));
        byte[] first = config.tokenHash();
        first[0] ^= 0x7f;
        assertArrayEquals(Hashing.sha256("pw"), config.tokenHash());
    }
}
