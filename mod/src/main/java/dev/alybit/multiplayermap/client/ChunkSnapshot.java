package dev.alybit.multiplayermap.client;

/** Immutable-like snapshot of one 16x16 chunk as RGBA pixels plus its content hash. */
public record ChunkSnapshot(int chunkX, int chunkZ, byte[] pixels, String hash) {
}
