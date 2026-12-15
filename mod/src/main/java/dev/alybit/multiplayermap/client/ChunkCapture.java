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

    /**
     * Height at which scanning starts in ceiling dimensions such as the Nether. Vanilla's
     * surface heightmap sits on the bedrock roof there; starting just below it maps the
     * cave floor instead of a flat roof.
     */
    private static final int CEILING_SCAN_OFFSET = 121;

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
        int ceilingCap = level.dimensionType().hasCeiling()
                ? Math.min(maxY, minY + CEILING_SCAN_OFFSET)
                : maxY;

        int[] colors = new int[Protocol.PIXELS_PER_CHUNK];
        int[] heights = new int[Protocol.PIXELS_PER_CHUNK];
        int baseX = chunkX * Protocol.CHUNK_BLOCKS;
        int baseZ = chunkZ * Protocol.CHUNK_BLOCKS;
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        boolean anyOpaque = false;

        for (int localZ = 0; localZ < Protocol.CHUNK_BLOCKS; localZ++) {
            for (int localX = 0; localX < Protocol.CHUNK_BLOCKS; localX++) {
                int worldX = baseX + localX;
                int worldZ = baseZ + localZ;
                int heightmapY = chunk.getHeight(Heightmap.Types.WORLD_SURFACE, worldX, worldZ);
                int y = Math.min(heightmapY, ceilingCap);
                int color = 0;
                int topY = minY;
                while (y >= minY) {
                    pos.set(worldX, y, worldZ);
                    BlockState state = chunk.getBlockState(pos);
                    MapColor mapColor = state.getMapColor(level, pos);
                    if (mapColor != null && mapColor != MapColor.NONE) {
                        int argb = mapColor.calculateARGBColor(MapColor.Brightness.NORMAL);
                        if ((argb >>> 24) != 0) {
                            color = argb;
                            topY = y;
                            break;
                        }
                    }
                    y--;
                }
                int index = localZ * Protocol.CHUNK_BLOCKS + localX;
                colors[index] = color;
                heights[index] = topY;
                if (color != 0) {
                    anyOpaque = true;
                }
            }
        }
        if (!anyOpaque) {
            return null;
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

    private static int clampChannel(long value) {
        return (int) Math.max(0L, Math.min(255L, value));
    }
}
