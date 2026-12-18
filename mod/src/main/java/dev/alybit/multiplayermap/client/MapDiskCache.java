package dev.alybit.multiplayermap.client;

import dev.alybit.multiplayermap.common.Hashing;
import dev.alybit.multiplayermap.common.Protocol;
import dev.alybit.multiplayermap.common.Validation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

/**
 * Persistent on-disk cache for map tiles and overview images. Entries are scoped by a hash of
 * the configured map server URL so changing servers never mixes cached maps, and every write
 * is atomic. The cache is best-effort: read/write failures are logged at debug level and
 * treated as cache misses, never breaking the live map.
 *
 * <p>All file I/O runs on background executor threads, never on the client render thread.
 * Corrupt or truncated entries are deleted on load; total cache size is bounded and the
 * oldest files are pruned periodically.</p>
 */
final class MapDiskCache {
    private static final Logger LOGGER = LoggerFactory.getLogger("multiplayermap");
    private static final int TILE_MAGIC = 0x4d505431; // "MPT1"
    private static final int OVERVIEW_MAGIC = 0x4d504f31; // "MPO1"
    private static final int MAX_ETAG_BYTES = 512;
    private static final int TILE_HEADER_BYTES = 4 + 4;
    private static final int OVERVIEW_HEADER_BYTES = 4 + 4 + 4 + 4 + 8 * 4;
    private static final int MAX_TILE_FILE_BYTES = Protocol.MAX_TILE_BYTES + TILE_HEADER_BYTES + MAX_ETAG_BYTES;
    private static final int MAX_OVERVIEW_FILE_BYTES =
            Protocol.MAX_TILE_BYTES + OVERVIEW_HEADER_BYTES + MAX_ETAG_BYTES;
    private static final int MAX_OVERVIEW_DIMENSION = 512;
    private static final int MAX_CACHED_FILES = 4096;
    private static final long MAX_CACHE_BYTES = 256L * 1024 * 1024;
    private static final int PRUNE_EVERY_STORES = 64;

    record CachedTile(byte[] png, String etag) {
    }

    record CachedOverview(byte[] png, String etag, int width, int height,
                          long minX, long minZ, long maxX, long maxZ) {
    }

    private record FileEntry(Path path, long size, long lastModified) {
    }

    private final Path root;
    private final int maxFiles;
    private final long maxBytes;
    private final int pruneEveryStores;
    private final AtomicLong storeCount = new AtomicLong();
    private final Object writeLock = new Object();

    MapDiskCache(Path root) {
        this(root, MAX_CACHED_FILES, MAX_CACHE_BYTES, PRUNE_EVERY_STORES);
    }

    MapDiskCache(Path root, int maxFiles, long maxBytes, int pruneEveryStores) {
        if (root == null) {
            throw new IllegalArgumentException("Cache root is required");
        }
        if (maxFiles < 1 || maxBytes < 1) {
            throw new IllegalArgumentException("Cache limits must be positive");
        }
        this.root = root;
        this.maxFiles = maxFiles;
        this.maxBytes = maxBytes;
        this.pruneEveryStores = Math.max(0, pruneEveryStores);
    }

    /**
     * Stable filesystem namespace binding cached terrain to the map server URL and credential
     * that obtained it. The password itself is never stored; only its one-way digest scope is
     * used, so changing either the server or the password cannot read another cache.
     */
    static String serverScope(String normalizedServerUrl, String password) {
        String url = normalizedServerUrl == null ? "" : normalizedServerUrl;
        String credential = password == null ? "" : password;
        return Hashing.sha256Hex(url + "\u0000" + credential);
    }

    CachedTile loadTile(String serverScope, TileTextureManager.TileKey key) {
        Path path = tilePath(serverScope, key);
        if (path == null) {
            return null;
        }
        byte[] data = readFile(path, MAX_TILE_FILE_BYTES);
        if (data == null) {
            return null;
        }
        try {
            ByteBuffer buffer = ByteBuffer.wrap(data);
            if (buffer.getInt() != TILE_MAGIC) {
                throw new IOException("bad tile cache magic");
            }
            String etag = readEtag(buffer);
            int pngLength = buffer.remaining();
            if (pngLength <= 0 || pngLength > Protocol.MAX_TILE_BYTES) {
                throw new IOException("bad cached tile payload length");
            }
            byte[] png = new byte[pngLength];
            buffer.get(png);
            touch(path);
            return new CachedTile(png, etag);
        } catch (RuntimeException | IOException e) {
            LOGGER.debug("Ignoring corrupt cached tile {}: {}", path, e.getMessage());
            deleteIfUnchanged(path, data);
            return null;
        }
    }

    void storeTile(String serverScope, TileTextureManager.TileKey key, byte[] png, String etag) {
        if (png == null || png.length == 0 || png.length > Protocol.MAX_TILE_BYTES) {
            return;
        }
        Path path = tilePath(serverScope, key);
        if (path == null) {
            return;
        }
        byte[] etagBytes = encodeEtag(etag);
        ByteBuffer buffer = ByteBuffer.allocate(TILE_HEADER_BYTES + etagBytes.length + png.length)
                .putInt(TILE_MAGIC)
                .putInt(etagBytes.length)
                .put(etagBytes)
                .put(png);
        try {
            synchronized (writeLock) {
                writeAtomically(path, buffer.array());
                maybePruneLocked();
            }
        } catch (RuntimeException e) {
            // The disk cache is strictly best-effort; a cache fault must never fail the live map.
            LOGGER.debug("Could not store cached tile {}: {}", path, e.getMessage());
        }
    }

    CachedOverview loadOverview(String serverScope, OverviewTextureManager.OverviewKey key) {
        Path path = overviewPath(serverScope, key);
        if (path == null) {
            return null;
        }
        byte[] data = readFile(path, MAX_OVERVIEW_FILE_BYTES);
        if (data == null) {
            return null;
        }
        try {
            ByteBuffer buffer = ByteBuffer.wrap(data);
            if (buffer.getInt() != OVERVIEW_MAGIC) {
                throw new IOException("bad overview cache magic");
            }
            String etag = readEtag(buffer);
            int width = buffer.getInt();
            int height = buffer.getInt();
            long minX = buffer.getLong();
            long minZ = buffer.getLong();
            long maxX = buffer.getLong();
            long maxZ = buffer.getLong();
            if (width < 1 || height < 1
                    || width > MAX_OVERVIEW_DIMENSION || height > MAX_OVERVIEW_DIMENSION
                    || minX >= maxX || minZ >= maxZ) {
                throw new IOException("bad cached overview dimensions or bounds");
            }
            int pngLength = buffer.remaining();
            if (pngLength <= 0 || pngLength > Protocol.MAX_TILE_BYTES) {
                throw new IOException("bad cached overview payload length");
            }
            byte[] png = new byte[pngLength];
            buffer.get(png);
            touch(path);
            return new CachedOverview(png, etag, width, height, minX, minZ, maxX, maxZ);
        } catch (RuntimeException | IOException e) {
            LOGGER.debug("Ignoring corrupt cached overview {}: {}", path, e.getMessage());
            deleteIfUnchanged(path, data);
            return null;
        }
    }

    void storeOverview(String serverScope, OverviewTextureManager.OverviewKey key, byte[] png, String etag,
                       int width, int height, long minX, long minZ, long maxX, long maxZ) {
        if (png == null || png.length == 0 || png.length > Protocol.MAX_TILE_BYTES
                || width < 1 || height < 1
                || width > MAX_OVERVIEW_DIMENSION || height > MAX_OVERVIEW_DIMENSION
                || minX >= maxX || minZ >= maxZ) {
            return;
        }
        Path path = overviewPath(serverScope, key);
        if (path == null) {
            return;
        }
        byte[] etagBytes = encodeEtag(etag);
        ByteBuffer buffer = ByteBuffer.allocate(OVERVIEW_HEADER_BYTES + etagBytes.length + png.length)
                .putInt(OVERVIEW_MAGIC)
                .putInt(etagBytes.length)
                .put(etagBytes)
                .putInt(width)
                .putInt(height)
                .putLong(minX)
                .putLong(minZ)
                .putLong(maxX)
                .putLong(maxZ)
                .put(png);
        try {
            synchronized (writeLock) {
                writeAtomically(path, buffer.array());
                maybePruneLocked();
            }
        } catch (RuntimeException e) {
            LOGGER.debug("Could not store cached overview {}: {}", path, e.getMessage());
        }
    }

    /** Removes every cached tile and overview for one server/credential scope. */
    void removeScope(String serverScope) {
        if (!validScope(serverScope)) {
            return;
        }
        Path directory = root.resolve("servers").resolve(serverScope);
        synchronized (writeLock) {
            try (Stream<Path> walk = Files.walk(directory)) {
                walk.sorted(Comparator.reverseOrder()).forEach(MapDiskCache::deleteQuietly);
            } catch (IOException | RuntimeException e) {
                LOGGER.debug("Could not clear cached map data {}: {}", directory, e.getMessage());
            }
        }
    }

    private Path tilePath(String serverScope, TileTextureManager.TileKey key) {
        if (key == null || !validScope(serverScope)
                || !Validation.isValidWorldId(key.world())
                || !Validation.isValidDimensionId(key.dimension())) {
            return null;
        }
        return root.resolve("servers").resolve(serverScope).resolve("tiles")
                .resolve(encodeSegment(key.world()))
                .resolve(encodeSegment(key.dimension()))
                .resolve(key.rx() + "_" + key.rz() + ".tile");
    }

    private Path overviewPath(String serverScope, OverviewTextureManager.OverviewKey key) {
        if (key == null || !validScope(serverScope)
                || !Validation.isValidWorldId(key.world())
                || !Validation.isValidDimensionId(key.dimension())) {
            return null;
        }
        return root.resolve("servers").resolve(serverScope).resolve("overviews")
                .resolve(encodeSegment(key.world()))
                .resolve(encodeSegment(key.dimension()) + ".overview");
    }

    private static boolean validScope(String serverScope) {
        if (serverScope == null || serverScope.length() != 64) {
            return false;
        }
        for (int i = 0; i < serverScope.length(); i++) {
            char c = serverScope.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) {
                return false;
            }
        }
        return true;
    }

    private static String encodeSegment(String value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] encodeEtag(String etag) {
        if (etag == null || etag.isEmpty() || !validEtag(etag)) {
            return new byte[0];
        }
        byte[] bytes = etag.getBytes(StandardCharsets.UTF_8);
        return bytes.length <= MAX_ETAG_BYTES ? bytes : new byte[0];
    }

    private static String readEtag(ByteBuffer buffer) throws IOException {
        if (buffer.remaining() < 4) {
            throw new IOException("truncated etag length");
        }
        int etagLength = buffer.getInt();
        if (etagLength < 0 || etagLength > MAX_ETAG_BYTES || etagLength > buffer.remaining()) {
            throw new IOException("bad etag length");
        }
        if (etagLength == 0) {
            return null;
        }
        byte[] etagBytes = new byte[etagLength];
        buffer.get(etagBytes);
        String etag = new String(etagBytes, StandardCharsets.UTF_8);
        if (!validEtag(etag)) {
            throw new IOException("bad etag characters");
        }
        return etag;
    }

    private static boolean validEtag(String etag) {
        if (etag == null) {
            return true;
        }
        if (etag.isEmpty() || etag.length() > MAX_ETAG_BYTES) {
            return false;
        }
        for (int i = 0; i < etag.length(); i++) {
            char c = etag.charAt(i);
            if (c < 0x20 || c == 0x7f) {
                return false;
            }
        }
        return true;
    }

    private static byte[] readFile(Path path, int maxLength) {
        try {
            if (!Files.isRegularFile(path)) {
                return null;
            }
            long size = Files.size(path);
            if (size <= 0 || size > maxLength) {
                LOGGER.debug("Ignoring invalid cached file size {}", path);
                return null;
            }
            return Files.readAllBytes(path);
        } catch (IOException e) {
            LOGGER.debug("Could not read cached file {}: {}", path, e.getMessage());
            return null;
        }
    }

    private void deleteIfUnchanged(Path path, byte[] expected) {
        synchronized (writeLock) {
            try {
                if (Files.isRegularFile(path) && Arrays.equals(Files.readAllBytes(path), expected)) {
                    deleteQuietly(path);
                }
            } catch (IOException e) {
                LOGGER.debug("Could not remove corrupt cached file {}: {}", path, e.getMessage());
            }
        }
    }

    private static void touch(Path path) {
        try {
            Files.setLastModifiedTime(path, FileTime.fromMillis(System.currentTimeMillis()));
        } catch (IOException ignored) {
            // LRU ordering is best-effort.
        }
    }

    private void writeAtomically(Path path, byte[] data) {
        Path parent = path.getParent();
        if (parent == null) {
            return;
        }
        Path temp = null;
        try {
            Files.createDirectories(parent);
            temp = Files.createTempFile(parent, "tmp-", ".part");
            Files.write(temp, data);
            try {
                Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            LOGGER.debug("Could not write cached map data {}: {}", path, e.getMessage());
        } finally {
            if (temp != null) {
                deleteQuietly(temp);
            }
        }
    }

    private void maybePruneLocked() {
        if (pruneEveryStores <= 0) {
            return;
        }
        if (storeCount.incrementAndGet() % pruneEveryStores != 0) {
            return;
        }
        pruneLocked();
    }

    /** Deletes the oldest cache files until both file count and byte limits are satisfied. */
    private void pruneLocked() {
        if (!Files.isDirectory(root)) {
            return;
        }
        List<FileEntry> files = new ArrayList<>();
        long totalBytes = 0L;
        try (Stream<Path> walk = Files.walk(root)) {
            List<Path> paths = walk.filter(Files::isRegularFile).toList();
            for (Path path : paths) {
                try {
                    BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class);
                    files.add(new FileEntry(path, attributes.size(), attributes.lastModifiedTime().toMillis()));
                    totalBytes += attributes.size();
                } catch (IOException | RuntimeException ignored) {
                    // Entry disappeared or is unreadable; skip it.
                }
            }
        } catch (IOException | RuntimeException e) {
            LOGGER.debug("Could not scan map cache for pruning: {}", e.getMessage());
            return;
        }
        if (files.size() <= maxFiles && totalBytes <= maxBytes) {
            return;
        }
        files.sort(Comparator.comparingLong(FileEntry::lastModified)
                .thenComparing(entry -> entry.path().toString()));
        int remainingFiles = files.size();
        for (FileEntry entry : files) {
            if (remainingFiles <= maxFiles && totalBytes <= maxBytes) {
                break;
            }
            if (deleteQuietly(entry.path())) {
                remainingFiles--;
                totalBytes -= entry.size();
            }
        }
    }

    private static boolean deleteQuietly(Path path) {
        try {
            return Files.deleteIfExists(path);
        } catch (IOException e) {
            LOGGER.debug("Could not delete cached file {}: {}", path, e.getMessage());
            return false;
        }
    }
}
