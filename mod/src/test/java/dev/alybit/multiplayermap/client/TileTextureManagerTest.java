package dev.alybit.multiplayermap.client;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

class TileTextureManagerTest {
    @TempDir
    Path tempDir;

    @Test
    void tileAdmissionIsBoundedAndEvictsOnlySettledEntries() {
        MapConfig config = new MapConfig();
        config.password = ""; // unconfigured: requests are inert, so only cache admission is exercised
        MapClient client = new MapClient(config, tempDir.resolve("multiplayermap.json"));
        TileTextureManager tiles = client.tiles();

        for (int i = 0; i < 200; i++) {
            tiles.textureFor(new TileTextureManager.TileKey("w", "d:dim", i, 0), 1000L + i);
            assertEquals(Math.min(i + 1, 160), tiles.cachedEntryCount(), "cache must never exceed 160 entries");
        }
        // Re-requesting a retained key refreshes it in place rather than evicting extra entries.
        tiles.textureFor(new TileTextureManager.TileKey("w", "d:dim", 199, 0), 5000L);
        assertEquals(160, tiles.cachedEntryCount());
    }
}
