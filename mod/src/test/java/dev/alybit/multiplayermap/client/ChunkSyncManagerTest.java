package dev.alybit.multiplayermap.client;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ChunkSyncManagerTest {
    @Test
    void http413ShrinksTheUploadBatch() {
        assertEquals(32, ChunkSyncManager.nextUploadBatchLimit(64, 64, 413));
        assertEquals(16, ChunkSyncManager.nextUploadBatchLimit(32, 32, 413));
        assertEquals(10, ChunkSyncManager.nextUploadBatchLimit(32, 20, 413));
        assertEquals(1, ChunkSyncManager.nextUploadBatchLimit(1, 1, 413));
        assertEquals(1, ChunkSyncManager.nextUploadBatchLimit(2, 1, 413));
    }

    @Test
    void successfulUploadsRestoreTheBatchGraduallyWithACap() {
        assertEquals(4, ChunkSyncManager.nextUploadBatchLimit(2, 2, 200));
        assertEquals(64, ChunkSyncManager.nextUploadBatchLimit(64, 32, 200));
        assertEquals(64, ChunkSyncManager.nextUploadBatchLimit(40, 40, 200));
        assertEquals(64, ChunkSyncManager.nextUploadBatchLimit(64, 64, 200));
    }
}
