package dev.alybit.multiplayermap.server;

import dev.alybit.multiplayermap.common.Hashing;
import dev.alybit.multiplayermap.common.MapMath;
import dev.alybit.multiplayermap.common.Protocol;
import dev.alybit.multiplayermap.common.Validation;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;

/**
 * Durable chunk-pixel storage.
 *
 * <p>Data lives under {@code dataDir/worlds/<base64url(world)>/<base64url(dimension)>/}.
 * One region file stores 16x16 chunks (256 blocks squared). Entries are fixed size, so a
 * chunk update rewrites only its region file, which is atomically replaced on disk.</p>
 *
 * <p>File format (all integers big-endian):</p>
 * <pre>
 *   header: 4 bytes magic "MPM1" (0x4D504D31)
 *   256 entries, row-major (z outer, x inner), 1041 bytes each:
 *     present  1 byte (0 or 1)
 *     updatedAt 8 bytes (epoch millis, server clock)
 *     hash     8 bytes (first 8 bytes of SHA-256 of the 1024 pixel bytes)
 *     pixels   1024 bytes RGBA, 16x16 row-major, north to south / west to east
 * </pre>
 */
public final class RegionStore {
    public static final int MAGIC = 0x4D504D31;
    public static final int CHUNKS_PER_REGION = Protocol.CHUNKS_PER_TILE * Protocol.CHUNKS_PER_TILE;
    public static final int ENTRY_HEADER_BYTES = 1 + 8 + Protocol.HASH_BYTES;
    public static final int ENTRY_BYTES = ENTRY_HEADER_BYTES + Protocol.CHUNK_PIXEL_BYTES;
    public static final int REGION_HEADER_BYTES = 4;
    public static final int REGION_FILE_BYTES = REGION_HEADER_BYTES + CHUNKS_PER_REGION * ENTRY_BYTES;

    private static final HexFormat HEX = HexFormat.of();

    public record ChunkUpdate(int x, int z, byte[] pixels) {
        public ChunkUpdate {
            pixels = pixels.clone();
        }

        @Override
        public byte[] pixels() {
            return pixels.clone();
        }
    }

    public record ChunkMeta(int x, int z, long updatedAt, String hash) {
    }

    public record RegionKey(int rx, int rz) {
    }

    public record DimStats(int chunks, int regions, long lastUpdatedAt,
                           int minChunkX, int minChunkZ, int maxChunkX, int maxChunkZ) {
        public static final DimStats EMPTY = new DimStats(0, 0, 0, 0, 0, 0, 0);

        public boolean hasChunks() {
            return chunks > 0;
        }

        /** Block coordinate at the centre of the explored bounding box. */
        public long centerBlockX() {
            return ((long) minChunkX + (long) maxChunkX + 1L) * Protocol.CHUNK_BLOCKS / 2L;
        }

        public long centerBlockZ() {
            return ((long) minChunkZ + (long) maxChunkZ + 1L) * Protocol.CHUNK_BLOCKS / 2L;
        }
    }

    private record DimKey(String world, String dimension) {
    }

    /**
     * Thrown when a batch wrote some regions and then failed on a later one. The regions in
     * {@link #writtenRegions()} were committed and must still have their derived caches
     * invalidated by the caller; the dimension's stats cache is dropped so it rescans disk.
     */
    public static final class PartialWriteException extends UncheckedIOException {
        private final Set<RegionKey> writtenRegions;

        PartialWriteException(String message, IOException cause, Set<RegionKey> writtenRegions) {
            super(message, cause);
            this.writtenRegions = Set.copyOf(writtenRegions);
        }

        public Set<RegionKey> writtenRegions() {
            return writtenRegions;
        }
    }

    private static final int LOCK_STRIPES = 64;

    private final Path dataDir;
    private final Map<Path, byte[]> cache;
    /**
     * Fixed-size lock striping for region file access. Paths hashing to the same stripe simply
     * serialize with each other; the registry never grows with request history.
     */
    private final ReentrantLock[] regionLocks = new ReentrantLock[LOCK_STRIPES];

    private final Map<DimKey, DimStats> statsCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<DimKey, Object> dimLocks = new ConcurrentHashMap<>();

    public RegionStore(Path dataDir, int regionCacheSize) {
        if (dataDir == null) {
            throw new IllegalArgumentException("dataDir must not be null");
        }
        if (regionCacheSize < 1) {
            throw new IllegalArgumentException("regionCacheSize must be at least 1");
        }
        this.dataDir = dataDir;
        for (int i = 0; i < regionLocks.length; i++) {
            regionLocks[i] = new ReentrantLock();
        }
        this.cache = new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Path, byte[]> eldest) {
                return size() > regionCacheSize;
            }
        };
    }

    /**
     * Stores or refreshes chunks. The server clock timestamps every update; client-supplied
     * timestamps are never trusted. Returns the regions whose files changed.
     */
    public Set<RegionKey> applyUpdates(String world, String dimension, List<ChunkUpdate> updates, long nowMillis) {
        requireValidWorldAndDimension(world, dimension);
        if (updates == null || updates.isEmpty()) {
            throw new IllegalArgumentException("updates must not be empty");
        }
        if (updates.size() > Protocol.MAX_CHUNKS_PER_UPLOAD) {
            throw new IllegalArgumentException("Too many chunks in one upload");
        }

        Map<RegionKey, Map<Integer, ChunkUpdate>> grouped = new LinkedHashMap<>();
        for (ChunkUpdate update : updates) {
            if (!MapMath.isValidChunk(update.x(), update.z())) {
                throw new IllegalArgumentException("Chunk coordinate outside world bounds: " + update.x() + "," + update.z());
            }
            Validation.requireValidPixels(update.pixels());
            RegionKey region = new RegionKey(MapMath.chunkToRegion(update.x()), MapMath.chunkToRegion(update.z()));
            int index = MapMath.chunkIndexInRegion(update.z()) * Protocol.CHUNKS_PER_TILE
                    + MapMath.chunkIndexInRegion(update.x());
            grouped.computeIfAbsent(region, ignored -> new LinkedHashMap<>()).put(index, update);
        }

        DimKey dimKey = new DimKey(world, dimension);
        Object dimLock = dimensionLockFor(dimKey);
        Set<RegionKey> changed = new HashSet<>();
        int addedChunks = 0;
        int newRegions = 0;
        int batchMinChunkX = Integer.MAX_VALUE;
        int batchMinChunkZ = Integer.MAX_VALUE;
        int batchMaxChunkX = Integer.MIN_VALUE;
        int batchMaxChunkZ = Integer.MIN_VALUE;
        for (ChunkUpdate update : updates) {
            batchMinChunkX = Math.min(batchMinChunkX, update.x());
            batchMinChunkZ = Math.min(batchMinChunkZ, update.z());
            batchMaxChunkX = Math.max(batchMaxChunkX, update.x());
            batchMaxChunkZ = Math.max(batchMaxChunkZ, update.z());
        }

        synchronized (dimLock) {
            for (Map.Entry<RegionKey, Map<Integer, ChunkUpdate>> group : grouped.entrySet()) {
                RegionKey region = group.getKey();
                Path path = regionPath(world, dimension, region.rx(), region.rz());
                ReentrantLock lock = lockFor(path);
                lock.lock();
                try {
                    byte[] data = loadOrCreateForWrite(path);
                    boolean hadChunks = countPresent(data) > 0;
                    int addedHere = 0;
                    for (Map.Entry<Integer, ChunkUpdate> entry : group.getValue().entrySet()) {
                        int offset = entryOffset(entry.getKey());
                        ChunkUpdate update = entry.getValue();
                        byte[] pixels = update.pixels();
                        if (data[offset] == 0) {
                            addedHere++;
                        }
                        encodeEntry(data, offset, nowMillis, pixels);
                    }
                    writeAtomic(path, data);
                    cachePut(path, data);
                    changed.add(region);
                    addedChunks += addedHere;
                    if (!hadChunks) {
                        newRegions++;
                    }
                } catch (IOException e) {
                    cacheRemove(path);
                    // Partial writes may have reached disk. Drop cached stats so the next read
                    // rescans, and tell the caller which regions were already committed.
                    statsCache.remove(dimKey);
                    throw new PartialWriteException(
                            "Failed to store region " + region.rx() + "," + region.rz(), e, changed);
                } finally {
                    lock.unlock();
                }
            }

            DimStats existingStats = statsCache.get(dimKey);
            if (existingStats != null) {
                int minX = existingStats.hasChunks() ? Math.min(existingStats.minChunkX(), batchMinChunkX) : batchMinChunkX;
                int minZ = existingStats.hasChunks() ? Math.min(existingStats.minChunkZ(), batchMinChunkZ) : batchMinChunkZ;
                int maxX = existingStats.hasChunks() ? Math.max(existingStats.maxChunkX(), batchMaxChunkX) : batchMaxChunkX;
                int maxZ = existingStats.hasChunks() ? Math.max(existingStats.maxChunkZ(), batchMaxChunkZ) : batchMaxChunkZ;
                statsCache.put(dimKey, new DimStats(
                        existingStats.chunks() + addedChunks,
                        existingStats.regions() + newRegions,
                        Math.max(existingStats.lastUpdatedAt(), nowMillis),
                        minX, minZ, maxX, maxZ));
            }
        }
        return changed;
    }

    /**
     * Returns metadata for every stored chunk in a region. Missing regions produce an empty
     * list. Pixel data is intentionally omitted.
     */
    public List<ChunkMeta> listPresentChunks(String world, String dimension, int rx, int rz) {
        requireValidRegion(world, dimension, rx, rz);
        Path path = regionPath(world, dimension, rx, rz);
        ReentrantLock lock = lockFor(path);
        lock.lock();
        try {
            byte[] data = loadForRead(path);
            if (data == null) {
                return List.of();
            }
            List<ChunkMeta> result = new ArrayList<>();
            int baseChunkX = MapMath.regionToChunk(rx);
            int baseChunkZ = MapMath.regionToChunk(rz);
            for (int index = 0; index < CHUNKS_PER_REGION; index++) {
                int offset = entryOffset(index);
                if (data[offset] == 0) {
                    continue;
                }
                int chunkX = baseChunkX + index % Protocol.CHUNKS_PER_TILE;
                int chunkZ = baseChunkZ + index / Protocol.CHUNKS_PER_TILE;
                long updatedAt = getLong(data, offset + 1);
                String hash = HEX.formatHex(data, offset + 9, offset + 9 + Protocol.HASH_BYTES);
                result.add(new ChunkMeta(chunkX, chunkZ, updatedAt, hash));
            }
            return result;
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read region " + rx + "," + rz, e);
        } finally {
            lock.unlock();
        }
    }

    /** Returns a defensive copy of the fixed-size region file, or {@code null} if absent. */
    public byte[] readRegionCopy(String world, String dimension, int rx, int rz) {
        requireValidRegion(world, dimension, rx, rz);
        Path path = regionPath(world, dimension, rx, rz);
        ReentrantLock lock = lockFor(path);
        lock.lock();
        try {
            byte[] data = loadForRead(path);
            return data == null ? null : data.clone();
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read region " + rx + "," + rz, e);
        } finally {
            lock.unlock();
        }
    }

    /** Worlds that currently have a data directory, sorted by name. */
    public List<String> listWorlds() {
        Path worldsDir = dataDir.resolve("worlds");
        if (!Files.isDirectory(worldsDir)) {
            return List.of();
        }
        List<String> worlds = new ArrayList<>();
        try (Stream<Path> entries = Files.list(worldsDir)) {
            entries.filter(Files::isDirectory).forEach(path -> {
                String decoded = decodeName(path.getFileName().toString());
                if (decoded != null && Validation.isValidWorldId(decoded)) {
                    worlds.add(decoded);
                }
            });
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to list worlds", e);
        }
        worlds.sort(String::compareTo);
        return worlds;
    }

    /**
     * Region coordinates that have a region file for this dimension. Used to build the
     * low-resolution overview image without loading every file into memory at once.
     */
    List<int[]> listStoredRegions(String world, String dimension) {
        requireValidWorldAndDimension(world, dimension);
        Path dimDir = dimDir(world, dimension);
        if (!Files.isDirectory(dimDir)) {
            return List.of();
        }
        List<int[]> regions = new ArrayList<>();
        try (Stream<Path> files = Files.list(dimDir)) {
            files.filter(Files::isRegularFile).forEach(path -> {
                int[] coords = parseRegionFileCoords(path.getFileName().toString());
                if (coords != null) {
                    regions.add(coords);
                }
            });
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to list regions", e);
        }
        return regions;
    }

    /** Dimensions that currently have stored chunks for a world, sorted by name. */
    public List<String> listDimensions(String world) {
        if (!Validation.isValidWorldId(world)) {
            throw new IllegalArgumentException("Invalid world id");
        }
        Path worldDir = worldDir(world);
        if (!Files.isDirectory(worldDir)) {
            return List.of();
        }
        List<String> dimensions = new ArrayList<>();
        try (Stream<Path> entries = Files.list(worldDir)) {
            entries.filter(Files::isDirectory).forEach(path -> {
                String decoded = decodeName(path.getFileName().toString());
                if (decoded != null && Validation.isValidDimensionId(decoded)) {
                    dimensions.add(decoded);
                }
            });
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to list dimensions", e);
        }
        dimensions.sort(String::compareTo);
        return dimensions;
    }

    public DimStats statsFor(String world, String dimension) {
        requireValidWorldAndDimension(world, dimension);
        DimKey dimKey = new DimKey(world, dimension);
        DimStats known = statsCache.get(dimKey);
        if (known != null) {
            return known;
        }
        // Missing dimensions are common for arbitrary valid IDs; return empty without creating
        // permanent lock/cache entries for them.
        if (!Files.isDirectory(dimDir(world, dimension))) {
            return DimStats.EMPTY;
        }
        Object dimLock = dimensionLockFor(dimKey);
        synchronized (dimLock) {
            DimStats cached = statsCache.get(dimKey);
            if (cached != null) {
                return cached;
            }
            if (!Files.isDirectory(dimDir(world, dimension))) {
                return DimStats.EMPTY;
            }
            DimStats stats = scanStats(world, dimension);
            statsCache.put(dimKey, stats);
            return stats;
        }
    }

    /** Package-private lock used to take a coherent read snapshot while uploads are applying. */
    Object dimensionLock(String world, String dimension) {
        requireValidWorldAndDimension(world, dimension);
        return dimensionLockFor(new DimKey(world, dimension));
    }

    private Object dimensionLockFor(DimKey dimKey) {
        return dimLocks.computeIfAbsent(dimKey, ignored -> new Object());
    }

    int dimensionLockCountForTest() {
        return dimLocks.size();
    }

    int statsCacheCountForTest() {
        return statsCache.size();
    }

    private DimStats scanStats(String world, String dimension) {
        Path dimDir = dimDir(world, dimension);
        if (!Files.isDirectory(dimDir)) {
            return DimStats.EMPTY;
        }
        int chunks = 0;
        int regions = 0;
        long lastUpdated = 0;
        int minChunkX = Integer.MAX_VALUE;
        int minChunkZ = Integer.MAX_VALUE;
        int maxChunkX = Integer.MIN_VALUE;
        int maxChunkZ = Integer.MIN_VALUE;
        try (Stream<Path> files = Files.list(dimDir)) {
            List<Path> regionFiles = files
                    .filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".mpmap"))
                    .toList();
            for (Path file : regionFiles) {
                int[] regionCoords = parseRegionFileCoords(file.getFileName().toString());
                if (regionCoords == null) {
                    continue;
                }
                byte[] data = readValidatedFile(file);
                int present = countPresent(data);
                if (present == 0) {
                    continue;
                }
                chunks += present;
                regions++;
                int baseChunkX = MapMath.regionToChunk(regionCoords[0]);
                int baseChunkZ = MapMath.regionToChunk(regionCoords[1]);
                for (int index = 0; index < CHUNKS_PER_REGION; index++) {
                    int offset = entryOffset(index);
                    if (data[offset] != 0) {
                        long updatedAt = getLong(data, offset + 1);
                        if (updatedAt > lastUpdated) {
                            lastUpdated = updatedAt;
                        }
                        int chunkX = baseChunkX + index % Protocol.CHUNKS_PER_TILE;
                        int chunkZ = baseChunkZ + index / Protocol.CHUNKS_PER_TILE;
                        minChunkX = Math.min(minChunkX, chunkX);
                        minChunkZ = Math.min(minChunkZ, chunkZ);
                        maxChunkX = Math.max(maxChunkX, chunkX);
                        maxChunkZ = Math.max(maxChunkZ, chunkZ);
                    }
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to scan map stats", e);
        }
        if (chunks == 0) {
            return DimStats.EMPTY;
        }
        return new DimStats(chunks, regions, lastUpdated, minChunkX, minChunkZ, maxChunkX, maxChunkZ);
    }

    private static int[] parseRegionFileCoords(String fileName) {
        if (!fileName.startsWith("r.") || !fileName.endsWith(".mpmap")) {
            return null;
        }
        String middle = fileName.substring(2, fileName.length() - ".mpmap".length());
        int dot = middle.indexOf('.');
        if (dot <= 0 || dot == middle.length() - 1) {
            return null;
        }
        try {
            return new int[]{Integer.parseInt(middle.substring(0, dot)), Integer.parseInt(middle.substring(dot + 1))};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static int countPresent(byte[] data) {
        int count = 0;
        for (int index = 0; index < CHUNKS_PER_REGION; index++) {
            if (data[entryOffset(index)] != 0) {
                count++;
            }
        }
        return count;
    }

    private static void encodeEntry(byte[] data, int offset, long updatedAt, byte[] pixels) {
        data[offset] = 1;
        putLong(data, offset + 1, updatedAt);
        byte[] hash = Hashing.chunkHash(pixels);
        System.arraycopy(hash, 0, data, offset + 9, hash.length);
        System.arraycopy(pixels, 0, data, offset + ENTRY_HEADER_BYTES, pixels.length);
    }

    private byte[] loadForRead(Path path) throws IOException {
        byte[] cached = cacheGet(path);
        if (cached != null) {
            return cached;
        }
        if (!Files.isRegularFile(path)) {
            return null;
        }
        byte[] data = readValidatedFile(path);
        cachePut(path, data);
        return data;
    }

    private byte[] loadOrCreateForWrite(Path path) throws IOException {
        byte[] cached = cacheGet(path);
        if (cached != null) {
            return cached;
        }
        if (Files.isRegularFile(path)) {
            byte[] data = readValidatedFile(path);
            cachePut(path, data);
            return data;
        }
        byte[] data = new byte[REGION_FILE_BYTES];
        ByteBuffer.wrap(data, 0, 4).putInt(MAGIC);
        return data;
    }

    private static byte[] readValidatedFile(Path path) throws IOException {
        byte[] data = Files.readAllBytes(path);
        if (data.length != REGION_FILE_BYTES) {
            throw new IOException("Region file has unexpected size " + data.length + ": " + path.getFileName());
        }
        int magic = ByteBuffer.wrap(data, 0, 4).getInt();
        if (magic != MAGIC) {
            throw new IOException("Region file has unsupported format: " + path.getFileName());
        }
        return data;
    }

    private static void writeAtomic(Path target, byte[] data) throws IOException {
        Path dir = target.getParent();
        Files.createDirectories(dir);
        Path temp = Files.createTempFile(dir, target.getFileName().toString(), ".tmp");
        boolean moved = false;
        try {
            try (FileChannel channel = FileChannel.open(temp,
                    StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                ByteBuffer buffer = ByteBuffer.wrap(data);
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
                channel.force(true);
            }
            // Crash-safe replacement requires an atomic rename; never silently fall back to a
            // non-atomic copy/delete on filesystems that cannot provide it.
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            moved = true;
        } finally {
            if (!moved) {
                Files.deleteIfExists(temp);
            }
        }
    }

    private byte[] cacheGet(Path path) {
        synchronized (cache) {
            return cache.get(path);
        }
    }

    private void cachePut(Path path, byte[] data) {
        synchronized (cache) {
            cache.put(path, data);
        }
    }

    private void cacheRemove(Path path) {
        synchronized (cache) {
            cache.remove(path);
        }
    }

    private ReentrantLock lockFor(Path path) {
        return regionLocks[(path.hashCode() & 0x7fffffff) % LOCK_STRIPES];
    }

    private Path worldDir(String world) {
        return dataDir.resolve("worlds").resolve(encodeName(world));
    }

    private Path dimDir(String world, String dimension) {
        return worldDir(world).resolve(encodeName(dimension));
    }

    private Path regionPath(String world, String dimension, int rx, int rz) {
        return dimDir(world, dimension).resolve("r." + rx + "." + rz + ".mpmap");
    }

    private static String encodeName(String value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    private static String decodeName(String encoded) {
        try {
            return new String(Base64.getUrlDecoder().decode(encoded), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static int entryOffset(int index) {
        return REGION_HEADER_BYTES + index * ENTRY_BYTES;
    }

    private static void putLong(byte[] data, int offset, long value) {
        for (int i = 7; i >= 0; i--) {
            data[offset + i] = (byte) value;
            value >>>= 8;
        }
    }

    private static long getLong(byte[] data, int offset) {
        long value = 0;
        for (int i = 0; i < 8; i++) {
            value = (value << 8) | (data[offset + i] & 0xffL);
        }
        return value;
    }

    private static void requireValidWorldAndDimension(String world, String dimension) {
        if (!Validation.isValidWorldId(world)) {
            throw new IllegalArgumentException("Invalid world id");
        }
        if (!Validation.isValidDimensionId(dimension)) {
            throw new IllegalArgumentException("Invalid dimension id");
        }
    }

    private static void requireValidRegion(String world, String dimension, int rx, int rz) {
        requireValidWorldAndDimension(world, dimension);
        if (!MapMath.isValidRegion(rx, rz)) {
            throw new IllegalArgumentException("Region coordinate outside world bounds");
        }
    }

    /** Visible for tests: whether a region file exists on disk. */
    boolean regionFileExists(String world, String dimension, int rx, int rz) {
        return Files.isRegularFile(regionPath(world, dimension, rx, rz));
    }

}
