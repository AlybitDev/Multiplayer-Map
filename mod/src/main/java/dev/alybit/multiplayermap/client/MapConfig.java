package dev.alybit.multiplayermap.client;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import dev.alybit.multiplayermap.common.Hashing;
import dev.alybit.multiplayermap.common.Validation;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;

/**
 * User-editable client configuration, stored as JSON in {@code config/multiplayermap.json}.
 * Public fields are read by Gson. Mutations go through {@link MapClient#updateConfig}.
 */
public final class MapConfig {
    private static final Logger LOGGER = LoggerFactory.getLogger("multiplayermap");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private static final Set<PosixFilePermission> OWNER_ONLY = PosixFilePermissions.fromString("rw-------");

    public String serverUrl = "http://localhost:8787";
    /** Shared map-server password. Stored locally in plain text; never commit this file. */
    public String password = "";
    /** Allow sending the bearer password over plain HTTP to a non-loopback host. */
    public boolean allowInsecureHttp = false;
    /** Optional advanced override; empty means derive from the Minecraft server address. */
    public String worldIdOverride = "";
    /** Supported minimap zoom range in pixels per block. */
    public static final double MINIMAP_ZOOM_MIN = 0.25;
    public static final double MINIMAP_ZOOM_MAX = 4.0;
    /** Supported minimap edge length range in GUI pixels. */
    public static final int MINIMAP_SIZE_MIN = 64;
    public static final int MINIMAP_SIZE_MAX = 512;

    public boolean uploadEnabled = true;
    public boolean minimapEnabled = true;
    /** Minimap pixels per block, clamped to 0.25..4.0. */
    public double minimapZoom = 1.0;
    /** Normalised top-left position: 0 = left/top, 1 = right/bottom. */
    public double minimapAnchorX = 1.0;
    public double minimapAnchorY = 0.0;
    /** Minimap edge length in GUI pixels, clamped to 64..512. */
    public int minimapSize = 128;
    /** Maximum age before a visited region is uploaded again. */
    public int refreshIntervalMinutes = 360;
    /** How often already-loaded chunks are re-scanned for terrain changes. */
    public int rescanIntervalSeconds = 300;

    public MapConfig() {
    }

    public static Path defaultPath() {
        return FabricLoader.getInstance().getConfigDir().resolve("multiplayermap.json");
    }

    public MapConfig copy() {
        MapConfig copy = new MapConfig();
        copy.serverUrl = serverUrl;
        copy.password = password;
        copy.allowInsecureHttp = allowInsecureHttp;
        copy.worldIdOverride = worldIdOverride;
        copy.uploadEnabled = uploadEnabled;
        copy.minimapEnabled = minimapEnabled;
        copy.minimapZoom = minimapZoom;
        copy.minimapAnchorX = minimapAnchorX;
        copy.minimapAnchorY = minimapAnchorY;
        copy.minimapSize = minimapSize;
        copy.refreshIntervalMinutes = refreshIntervalMinutes;
        copy.rescanIntervalSeconds = rescanIntervalSeconds;
        return copy;
    }

    /** Normalises values loaded from disk or entered in the settings screen. */
    public void sanitize() {
        serverUrl = serverUrl == null ? "" : serverUrl.trim();
        while (serverUrl.endsWith("/")) {
            serverUrl = serverUrl.substring(0, serverUrl.length() - 1);
        }
        password = password == null ? "" : password;
        worldIdOverride = worldIdOverride == null ? "" : worldIdOverride.trim();
        if (!worldIdOverride.isEmpty() && !Validation.isValidWorldId(worldIdOverride)) {
            worldIdOverride = sanitizeWorldId(worldIdOverride, "");
        }
        minimapZoom = clamp(minimapZoom, MINIMAP_ZOOM_MIN, MINIMAP_ZOOM_MAX, 1.0);
        minimapAnchorX = clamp(minimapAnchorX, 0.0, 1.0, 1.0);
        minimapAnchorY = clamp(minimapAnchorY, 0.0, 1.0, 0.0);
        minimapSize = (int) Math.round(clamp(minimapSize, MINIMAP_SIZE_MIN, MINIMAP_SIZE_MAX, 128));
        refreshIntervalMinutes = (int) Math.round(clamp(refreshIntervalMinutes, 1, 10_080, 360));
        rescanIntervalSeconds = (int) Math.round(clamp(rescanIntervalSeconds, 30, 86_400, 300));
    }

    /** Trimmed URL without trailing slashes; empty when unset. */
    public String normalizedServerUrl() {
        String url = serverUrl == null ? "" : serverUrl.trim();
        while (url.endsWith("/")) {
            url = url.substring(0, url.length() - 1);
        }
        return url;
    }

    public boolean hasCredentials() {
        return !normalizedServerUrl().isEmpty() && password != null && !password.isEmpty();
    }

    /**
     * Makes an arbitrary Minecraft server address or world name safe for use as a map
     * world ID. Returns {@code fallback} when nothing usable remains.
     */
    public static String sanitizeWorldId(String raw, String fallback) {
        if (raw == null) {
            return fallback;
        }
        String lower = raw.trim().toLowerCase(java.util.Locale.ROOT);
        StringBuilder builder = new StringBuilder(lower.length());
        boolean lastWasUnderscore = false;
        for (int i = 0; i < lower.length() && builder.length() < 64; i++) {
            char c = lower.charAt(i);
            boolean allowed = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '-' || c == '.';
            if (allowed) {
                if (c == '.' && builder.length() > 0 && builder.charAt(builder.length() - 1) == '.') {
                    continue;
                }
                builder.append(c);
                lastWasUnderscore = false;
            } else if (!lastWasUnderscore && builder.length() > 0) {
                builder.append('_');
                lastWasUnderscore = true;
            }
        }
        String result = builder.toString();
        // A world ID must start with an alphanumeric character.
        int start = 0;
        while (start < result.length() && !Character.isLetterOrDigit(result.charAt(start))) {
            start++;
        }
        result = result.substring(start);
        while (result.endsWith(".") || result.endsWith("-") || result.endsWith("_")) {
            result = result.substring(0, result.length() - 1);
        }
        if (result.length() > 64) {
            result = result.substring(0, 64);
        }
        return Validation.isValidWorldId(result) ? result : fallback;
    }

    /**
     * Derives a stable, collision-resistant map world ID: a readable sanitized prefix plus a
     * hash of the full identity. This prevents distinct servers, singleplayer saves or names
     * that sanitize/truncate to the same prefix from merging into one shared map.
     */
    public static String derivedWorldId(String readableSource, String identityKey, String fallback) {
        String readable = sanitizeWorldId(readableSource, fallback);
        if (readable.length() > 40) {
            readable = readable.substring(0, 40);
            int end = readable.length();
            while (end > 0 && "._-".indexOf(readable.charAt(end - 1)) >= 0) {
                end--;
            }
            readable = end > 0 ? readable.substring(0, end) : fallback;
        }
        String hash = Hashing.sha256Hex(identityKey == null ? "" : identityKey).substring(0, 16);
        String derived = readable + "-" + hash;
        return Validation.isValidWorldId(derived) ? derived : fallback;
    }

    /** Stable singleplayer world ID from the profile UUID and the save directory's own name. */
    public static String singleplayerWorldId(java.util.UUID profileId, String saveDirectoryName) {
        String folder = saveDirectoryName == null ? "" : saveDirectoryName;
        String identity = "singleplayer|" + (profileId == null ? "" : profileId) + "|" + folder;
        return derivedWorldId(folder, identity, "singleplayer-world");
    }

    public static MapConfig load(Path path) {
        MapConfig config = null;
        boolean writeFreshConfig = !Files.isRegularFile(path);
        if (Files.isRegularFile(path)) {
            try {
                config = GSON.fromJson(Files.readString(path, StandardCharsets.UTF_8), MapConfig.class);
                if (config == null) {
                    writeFreshConfig = true;
                }
            } catch (Exception e) {
                LOGGER.warn("Could not parse {}; using defaults", path, e);
                if (backupCorrupt(path)) {
                    writeFreshConfig = true;
                } else {
                    // Never destroy the only copy of an unreadable file just because the backup
                    // failed (for example due to permissions or a full disk).
                    LOGGER.warn("Could not back up unreadable config {}; leaving it untouched and using defaults in memory", path);
                    writeFreshConfig = false;
                }
            }
        }
        if (config == null) {
            config = new MapConfig();
        }
        config.sanitize();
        if (writeFreshConfig) {
            try {
                config.save(path);
            } catch (RuntimeException e) {
                LOGGER.error("Could not write default config {}", path, e);
            }
        }
        return config;
    }

    private static boolean backupCorrupt(Path path) {
        try {
            Path backup = path.resolveSibling(path.getFileName() + ".corrupt.bak");
            Files.copy(path, backup, StandardCopyOption.REPLACE_EXISTING);
            return true;
        } catch (IOException e) {
            LOGGER.warn("Could not back up unreadable config {}", path, e);
            return false;
        }
    }

    /**
     * Writes the config atomically. Failures are propagated as {@link UncheckedIOException} so
     * callers keep the previous settings active and can show an error instead of pretending the
     * save succeeded.
     */
    public void save(Path path) {
        try {
            Path parent = path.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path temp = Files.createTempFile(parent, "multiplayermap-", ".json.tmp");
            try {
                Files.writeString(temp, GSON.toJson(this) + System.lineSeparator(), StandardCharsets.UTF_8);
                restrictPermissions(temp);
                try {
                    Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(temp);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Could not write config file " + path + ": " + e.getMessage(), e);
        }
    }

    private static void restrictPermissions(Path path) {
        try {
            Files.setPosixFilePermissions(path, OWNER_ONLY);
        } catch (UnsupportedOperationException | IOException ignored) {
            // Non-POSIX filesystems (Windows) do not support these permissions.
        }
    }

    private static double clamp(double value, double min, double max, double fallback) {
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            return fallback;
        }
        return Math.max(min, Math.min(max, value));
    }
}
