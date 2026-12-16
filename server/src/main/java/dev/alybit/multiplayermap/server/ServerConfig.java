package dev.alybit.multiplayermap.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.alybit.multiplayermap.common.AuthToken;
import dev.alybit.multiplayermap.common.Hashing;
import dev.alybit.multiplayermap.common.Protocol;
import dev.alybit.multiplayermap.common.Validation;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;

/**
 * Immutable server configuration. The plaintext password is never kept: only its SHA-256
 * digest is stored and used for constant-time bearer token checks.
 */
public record ServerConfig(
        String host,
        int port,
        Path dataDir,
        byte[] tokenHash,
        boolean passwordWasPlaintext,
        int staleAfterMinutes,
        int rateLimitPerMinute,
        boolean trustProxy,
        int maxBodyBytes,
        int tileCacheSize,
        int regionCacheSize,
        int threads) {

    public static final String DEFAULT_CONFIG_FILE = "config.json";

    public ServerConfig {
        if (host == null || host.isBlank()) {
            throw new ConfigException("host must not be blank");
        }
        if (port < 0 || port > 65535) {
            throw new ConfigException("port must be between 0 and 65535");
        }
        if (dataDir == null) {
            throw new ConfigException("dataDir must not be null");
        }
        if (tokenHash == null || tokenHash.length != 32) {
            throw new ConfigException("tokenHash must be a SHA-256 digest");
        }
        tokenHash = tokenHash.clone();
        if (staleAfterMinutes < 1) {
            throw new ConfigException("staleAfterMinutes must be at least 1");
        }
        if (rateLimitPerMinute < 1) {
            throw new ConfigException("rateLimitPerMinute must be at least 1");
        }
        if (maxBodyBytes < 1024 || maxBodyBytes > 16 * 1024 * 1024) {
            throw new ConfigException("maxBodyBytes must be between 1024 and 16777216");
        }
        if (tileCacheSize < 1) {
            throw new ConfigException("tileCacheSize must be at least 1");
        }
        if (regionCacheSize < 1) {
            throw new ConfigException("regionCacheSize must be at least 1");
        }
        if (threads < 1 || threads > 64) {
            throw new ConfigException("threads must be between 1 and 64");
        }
    }

    @Override
    public byte[] tokenHash() {
        return tokenHash.clone();
    }

    public long staleAfterSeconds() {
        return staleAfterMinutes * 60L;
    }

    public ServerConfig withEndpoint(String newHost, Integer newPort, Path newDataDir) {
        return new ServerConfig(
                newHost != null ? newHost : host,
                newPort != null ? newPort : port,
                newDataDir != null ? newDataDir : dataDir,
                tokenHash,
                passwordWasPlaintext,
                staleAfterMinutes,
                rateLimitPerMinute,
                trustProxy,
                maxBodyBytes,
                tileCacheSize,
                regionCacheSize,
                threads);
    }

    /**
     * Loads configuration with precedence: CLI overrides &gt; environment &gt; JSON file &gt; defaults.
     *
     * @param explicitConfig path from {@code --config}, or {@code null} to auto-detect ./config.json
     * @param env            environment map (injected for tests)
     */
    public static ServerConfig load(
            Path explicitConfig,
            String hostOverride,
            Integer portOverride,
            Path dataDirOverride,
            Map<String, String> env) {
        Raw raw = new Raw();

        Path configPath = explicitConfig;
        boolean configWasExplicit = configPath != null;
        if (configPath == null) {
            configPath = Path.of(DEFAULT_CONFIG_FILE);
        }
        if (Files.exists(configPath)) {
            readFile(configPath, raw);
        } else if (configWasExplicit) {
            throw new ConfigException("Config file does not exist: " + configPath);
        }

        applyEnv(env, raw);

        String host = hostOverride != null ? hostOverride : raw.host;
        int port = portOverride != null ? portOverride : raw.port;
        String dataDirText = dataDirOverride != null ? dataDirOverride.toString() : raw.dataDir;
        if (dataDirText == null || dataDirText.isBlank()) {
            throw new ConfigException("dataDir must not be blank");
        }
        Path dataDir = Path.of(dataDirText);

        boolean plainPasswordPresent = raw.password != null;
        boolean hashPasswordPresent = raw.passwordSha256 != null;
        if (plainPasswordPresent && hashPasswordPresent) {
            throw new ConfigException("Configure only one of 'password' and 'passwordSha256'");
        }

        byte[] tokenHash;
        boolean plaintext;
        if (plainPasswordPresent) {
            if (!AuthToken.isValidPassword(raw.password)) {
                throw new ConfigException(
                        "password must be 1-" + AuthToken.MAX_PASSWORD_LENGTH
                                + " printable ASCII characters without spaces");
            }
            tokenHash = Hashing.sha256(raw.password);
            plaintext = true;
        } else if (hashPasswordPresent) {
            String hash = raw.passwordSha256.trim().toLowerCase();
            if (hash.length() != 64 || !hash.matches("[0-9a-f]{64}")) {
                throw new ConfigException("passwordSha256 must be a 64-character hex SHA-256 digest");
            }
            tokenHash = Hashing.unhex(hash);
            plaintext = false;
        } else {
            throw new ConfigException(
                    "No server password configured. Set MPMAP_PASSWORD, or 'passwordSha256' in config.json.");
        }

        return new ServerConfig(
                host,
                port,
                dataDir,
                tokenHash,
                plaintext,
                raw.staleAfterMinutes,
                raw.rateLimitPerMinute,
                raw.trustProxy,
                raw.maxBodyBytes,
                raw.tileCacheSize,
                raw.regionCacheSize,
                raw.threads);
    }

    private static void readFile(Path path, Raw raw) {
        JsonNode root;
        try {
            root = new ObjectMapper().readTree(Files.readString(path));
        } catch (IOException e) {
            throw new ConfigException("Could not read config " + path + ": " + e.getMessage());
        }
        if (root == null || !root.isObject()) {
            throw new ConfigException("Config " + path + " must contain a JSON object");
        }
        if (root.has("host")) {
            raw.host = requireText(root, "host");
        }
        if (root.has("port")) {
            raw.port = requireInt(root, "port");
        }
        if (root.has("dataDir")) {
            raw.dataDir = requireText(root, "dataDir");
        }
        if (root.has("password")) {
            raw.password = requireText(root, "password");
        }
        if (root.has("passwordSha256")) {
            raw.passwordSha256 = requireText(root, "passwordSha256");
        }
        if (root.has("staleAfterMinutes")) {
            raw.staleAfterMinutes = requireInt(root, "staleAfterMinutes");
        }
        if (root.has("rateLimitPerMinute")) {
            raw.rateLimitPerMinute = requireInt(root, "rateLimitPerMinute");
        }
        if (root.has("trustProxy")) {
            raw.trustProxy = requireBoolean(root, "trustProxy");
        }
        if (root.has("maxBodyBytes")) {
            raw.maxBodyBytes = requireInt(root, "maxBodyBytes");
        }
        if (root.has("tileCacheSize")) {
            raw.tileCacheSize = requireInt(root, "tileCacheSize");
        }
        if (root.has("regionCacheSize")) {
            raw.regionCacheSize = requireInt(root, "regionCacheSize");
        }
        if (root.has("threads")) {
            raw.threads = requireInt(root, "threads");
        }
    }

    private static void applyEnv(Map<String, String> env, Raw raw) {
        if (env.containsKey("MPMAP_HOST")) {
            raw.host = env.get("MPMAP_HOST");
        }
        if (env.containsKey("MPMAP_PORT")) {
            raw.port = parseIntEnv(env, "MPMAP_PORT");
        }
        if (env.containsKey("MPMAP_DATA_DIR")) {
            raw.dataDir = env.get("MPMAP_DATA_DIR");
        }
        boolean envPlain = env.containsKey("MPMAP_PASSWORD");
        boolean envHash = env.containsKey("MPMAP_PASSWORD_SHA256");
        if (envPlain && envHash) {
            throw new ConfigException("Set only one of MPMAP_PASSWORD and MPMAP_PASSWORD_SHA256");
        }
        if (envPlain) {
            raw.password = env.get("MPMAP_PASSWORD");
            raw.passwordSha256 = null;
        } else if (envHash) {
            raw.passwordSha256 = env.get("MPMAP_PASSWORD_SHA256");
            raw.password = null;
        }
        if (env.containsKey("MPMAP_STALE_AFTER_MINUTES")) {
            raw.staleAfterMinutes = parseIntEnv(env, "MPMAP_STALE_AFTER_MINUTES");
        }
        if (env.containsKey("MPMAP_RATE_LIMIT_PER_MINUTE")) {
            raw.rateLimitPerMinute = parseIntEnv(env, "MPMAP_RATE_LIMIT_PER_MINUTE");
        }
        if (env.containsKey("MPMAP_TRUST_PROXY")) {
            raw.trustProxy = parseBooleanEnv(env, "MPMAP_TRUST_PROXY");
        }
        if (env.containsKey("MPMAP_TILE_CACHE_SIZE")) {
            raw.tileCacheSize = parseIntEnv(env, "MPMAP_TILE_CACHE_SIZE");
        }
        if (env.containsKey("MPMAP_REGION_CACHE_SIZE")) {
            raw.regionCacheSize = parseIntEnv(env, "MPMAP_REGION_CACHE_SIZE");
        }
        if (env.containsKey("MPMAP_THREADS")) {
            raw.threads = parseIntEnv(env, "MPMAP_THREADS");
        }
    }

    private static String requireText(JsonNode root, String field) {
        JsonNode node = root.get(field);
        if (!node.isTextual()) {
            throw new ConfigException("'" + field + "' must be a string");
        }
        return node.asText();
    }

    private static int requireInt(JsonNode root, String field) {
        JsonNode node = root.get(field);
        if (!node.isIntegralNumber() || !node.canConvertToInt()) {
            throw new ConfigException("'" + field + "' must be an integer");
        }
        return node.asInt();
    }

    private static boolean requireBoolean(JsonNode root, String field) {
        JsonNode node = root.get(field);
        if (!node.isBoolean()) {
            throw new ConfigException("'" + field + "' must be true or false");
        }
        return node.asBoolean();
    }

    private static int parseIntEnv(Map<String, String> env, String key) {
        try {
            return Integer.parseInt(env.get(key).trim());
        } catch (RuntimeException e) {
            throw new ConfigException(key + " must be an integer");
        }
    }

    private static boolean parseBooleanEnv(Map<String, String> env, String key) {
        String value = env.get(key).trim();
        if (value.equalsIgnoreCase("true")) {
            return true;
        }
        if (value.equalsIgnoreCase("false")) {
            return false;
        }
        throw new ConfigException(key + " must be true or false");
    }

    private static final class Raw {
        String host = "0.0.0.0";
        int port = 8787;
        String dataDir = "./data";
        String password;
        String passwordSha256;
        int staleAfterMinutes = 360;
        int rateLimitPerMinute = 600;
        boolean trustProxy = false;
        int maxBodyBytes = Protocol.MAX_BODY_BYTES;
        int tileCacheSize = 128;
        int regionCacheSize = 64;
        int threads = 8;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof ServerConfig that)) {
            return false;
        }
        return port == that.port
                && passwordWasPlaintext == that.passwordWasPlaintext
                && staleAfterMinutes == that.staleAfterMinutes
                && rateLimitPerMinute == that.rateLimitPerMinute
                && trustProxy == that.trustProxy
                && maxBodyBytes == that.maxBodyBytes
                && tileCacheSize == that.tileCacheSize
                && regionCacheSize == that.regionCacheSize
                && threads == that.threads
                && host.equals(that.host)
                && dataDir.equals(that.dataDir)
                && Arrays.equals(tokenHash, that.tokenHash);
    }

    @Override
    public int hashCode() {
        int result = host.hashCode();
        result = 31 * result + port;
        result = 31 * result + dataDir.hashCode();
        result = 31 * result + Arrays.hashCode(tokenHash);
        return result;
    }
}
