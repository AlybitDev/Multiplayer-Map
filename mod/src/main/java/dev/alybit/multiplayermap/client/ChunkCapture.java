package dev.alybit.multiplayermap.client;

import dev.alybit.multiplayermap.common.ChunkPixels;
import dev.alybit.multiplayermap.common.Hashing;
import dev.alybit.multiplayermap.common.MapMath;
import dev.alybit.multiplayermap.common.Protocol;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.material.MapColor;

/**
 * Samples the top visible block of each column in a client chunk and converts it to the
 * 16x16 RGBA snapshot uploaded to the map server. Runs on the client thread and reads only
 * already-loaded chunks; it never forces chunk generation.
 */
public final class ChunkCapture {
    private ChunkCapture() {
    }

    /** Returns an ARGB colour for the block at a height, or 0 when it is not map-visible. */
    @FunctionalInterface
    interface ColumnColorSource {
        int colorAt(int y);
    }

    record ColumnSample(int y, int color) {
    }

    public static ChunkSnapshot capture(ClientLevel level, int chunkX, int chunkZ) {
        if (!MapMath.isValidChunk(chunkX, chunkZ)) {
            return null;
        }
        LevelChunk chunk = level.getChunkSource().getChunk(chunkX, chunkZ, ChunkStatus.FULL, false);
        if (chunk == null || chunk.isEmpty()) {
            return null;
        }

        int minY = level.getMinY();
        int maxY = level.getMaxY();
        boolean ceilingDimension = level.dimensionType().hasCeiling();

        int[] colors = new int[Protocol.PIXELS_PER_CHUNK];
        int[] heights = new int[Protocol.PIXELS_PER_CHUNK];
        int baseX = chunkX * Protocol.CHUNK_BLOCKS;
        int baseZ = chunkZ * Protocol.CHUNK_BLOCKS;
        ColumnProbe probe = new ColumnProbe(level, chunk);

        for (int localZ = 0; localZ < Protocol.CHUNK_BLOCKS; localZ++) {
            for (int localX = 0; localX < Protocol.CHUNK_BLOCKS; localX++) {
                int worldX = baseX + localX;
                int worldZ = baseZ + localZ;
                int heightmapY = chunk.getHeight(Heightmap.Types.WORLD_SURFACE, worldX, worldZ);
                int topY = Math.max(minY, Math.min(maxY, heightmapY));
                probe.setColumn(worldX, worldZ);
                ColumnSample sample = sampleColumn(topY, minY, ceilingDimension, probe);
                int index = localZ * Protocol.CHUNK_BLOCKS + localX;
                colors[index] = sample.color();
                heights[index] = sample.y();
            }
        }

        // Subtle north-west relief shading makes terrain readable without elevation data on the wire.
        int[] shaded = new int[Protocol.PIXELS_PER_CHUNK];
        for (int localZ = 0; localZ < Protocol.CHUNK_BLOCKS; localZ++) {
            for (int localX = 0; localX < Protocol.CHUNK_BLOCKS; localX++) {
                int index = localZ * Protocol.CHUNK_BLOCKS + localX;
                int color = colors[index];
                if ((color >>> 24) == 0) {
                    shaded[index] = 0;
                    continue;
                }
                int northHeight = localZ > 0 && colors[index - Protocol.CHUNK_BLOCKS] != 0
                        ? heights[index - Protocol.CHUNK_BLOCKS] : heights[index];
                int westHeight = localX > 0 && colors[index - 1] != 0
                        ? heights[index - 1] : heights[index];
                double relief = (heights[index] - northHeight) * 0.045
                        + (heights[index] - westHeight) * 0.025;
                double factor = 1.0 + Math.max(-0.22, Math.min(0.22, relief));
                int r = clampChannel(Math.round(((color >> 16) & 0xff) * factor));
                int g = clampChannel(Math.round(((color >> 8) & 0xff) * factor));
                int b = clampChannel(Math.round((color & 0xff) * factor));
                shaded[index] = 0xff000000 | (r << 16) | (g << 8) | b;
            }
        }

        byte[] rgba = ChunkPixels.fromArgb(shaded);
        String hash = Hashing.chunkHashHex(rgba);
        return new ChunkSnapshot(chunkX, chunkZ, rgba, hash);
    }

    /**
     * Samples one vertical column. Open-sky dimensions use the topmost visible block. Ceiling
     * dimensions such as the Nether have a solid rock/bedrock roof above the playable caverns, so
     * the topmost visible block would be flat roof material: skip the roof until the first open
     * gap, then map the topmost visible block below it (cave floor, lava or structures). Falls
     * back to the topmost visible block if the column is solid or has no floor below the gap.
     */
    static ColumnSample sampleColumn(int topY, int minY, boolean ceilingDimension,
                                     ColumnColorSource colors) {
        if (!ceilingDimension) {
            for (int y = topY; y >= minY; y--) {
                int color = colors.colorAt(y);
                if (color != 0) {
                    return new ColumnSample(y, color);
                }
            }
            return new ColumnSample(minY, 0);
        }

        int fallbackY = minY;
        int fallbackColor = 0;
        boolean belowRoof = false;
        for (int y = topY; y >= minY; y--) {
            int color = colors.colorAt(y);
            if (!belowRoof) {
                if (color == 0) {
                    belowRoof = true;
                } else if (fallbackColor == 0) {
                    fallbackY = y;
                    fallbackColor = color;
                }
            } else if (color != 0) {
                return new ColumnSample(y, color);
            }
        }
        return new ColumnSample(fallbackY, fallbackColor);
    }

    private static final class ColumnProbe implements ColumnColorSource {
        private final ClientLevel level;
        private final LevelChunk chunk;
        private final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        private int worldX;
        private int worldZ;

        ColumnProbe(ClientLevel level, LevelChunk chunk) {
            this.level = level;
            this.chunk = chunk;
        }

        void setColumn(int worldX, int worldZ) {
            this.worldX = worldX;
            this.worldZ = worldZ;
        }

        @Override
        public int colorAt(int y) {
            pos.set(worldX, y, worldZ);
            BlockState state = chunk.getBlockState(pos);
            MapColor mapColor = state.getMapColor(level, pos);
            if (mapColor == null || mapColor == MapColor.NONE) {
                return 0;
            }
            int argb = mapColor.calculateARGBColor(MapColor.Brightness.NORMAL);
            return (argb >>> 24) == 0 ? 0 : argb;
        }
    }

    private static int clampChannel(long value) {
        return (int) Math.max(0L, Math.min(255L, value));
    }
}
