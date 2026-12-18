package dev.alybit.multiplayermap.client;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OfflineMapStateTest {
    @TempDir
    Path tempDir;

    private MapClient configuredClient(String pathName) {
        MapConfig config = new MapConfig();
        config.password = "test-pass!";
        return new MapClient(config, tempDir.resolve(pathName));
    }

    @Test
    void offlineStateTracksReachabilityAndOnlyAppliesWhenConfigured() {
        MapClient client = configuredClient("multiplayermap.json");
        assertNotNull(client.diskCache());
        assertFalse(client.isMapServerOffline());

        long generation = client.generation();
        client.applyServerStatus(generation, 0);
        assertTrue(client.isMapServerOffline(), "a failed contact must mark cached map data stale");
        client.applyServerStatus(generation, 503);
        assertTrue(client.isMapServerOffline(), "5xx responses also keep the offline notice");
        client.applyServerStatus(generation, 200);
        assertFalse(client.isMapServerOffline(), "a later successful contact clears the offline state");

        MapClient unconfigured = new MapClient(new MapConfig(), tempDir.resolve("unconfigured.json"));
        unconfigured.applyServerStatus(unconfigured.generation(), 0);
        assertFalse(unconfigured.isMapServerOffline(),
                "an unconfigured client shows the setup notice, not the offline cache notice");
    }

    @Test
    void staleReachabilityFromAnOldConfigurationGenerationIsIgnored() {
        MapClient client = configuredClient("generation.json");
        long oldGeneration = client.generation();
        MapConfig updated = client.config().copy();
        updated.minimapZoom = 2.0;
        client.updateConfig(updated);
        assertNotEquals(oldGeneration, client.generation());

        client.applyServerStatus(oldGeneration, 0);
        assertFalse(client.isMapServerOffline(),
                "an old server request finishing after settings changed must not alter the new config state");
        client.applyServerStatus(client.generation(), 0);
        assertTrue(client.isMapServerOffline());
    }

    @Test
    void cacheScopeChangesWithPasswordAndAuthDenialClearsCachedState() {
        MapClient client = configuredClient("auth.json");
        String firstScope = client.cacheScope();
        MapConfig updated = client.config().copy();
        updated.password = "different-password!";
        client.updateConfig(updated);
        assertNotEquals(firstScope, client.cacheScope(),
                "replacing the password must select a different offline cache namespace");

        long generation = client.generation();
        String scope = client.cacheScope();
        TileTextureManager.TileKey key = new TileTextureManager.TileKey("w", "d:dim", 0, 0);
        client.diskCache().storeTile(scope, key, new byte[]{1}, "\"etag\"");
        assertNotNull(client.diskCache().loadTile(scope, key));

        client.applyServerStatus(generation, 401);
        assertTrue(client.isAuthDenied());
        assertFalse(client.isMapServerOffline(), "401 is an online denial, not an offline server");
        assertTrue(client.lastError().contains("password"), client.lastError());
        assertEquals(0, client.tiles().cachedEntryCount());
        assertEquals(0, client.overviews().cachedEntryCount());

        client.applyServerStatus(generation, 200);
        assertFalse(client.isAuthDenied());
    }

    @Test
    void offlineNoticesTellThePlayerDataIsCachedAndNotUpToDate() {
        assertTrue(MapScreen.OFFLINE_NOTICE.toLowerCase().contains("offline"));
        assertTrue(MapScreen.OFFLINE_NOTICE.contains("cached"));
        assertTrue(MapScreen.OFFLINE_NOTICE.contains("not up to date"));
        assertTrue(MapScreen.STALE_NOTICE.contains("cached"));
        assertTrue(MapScreen.STALE_NOTICE.contains("not up to date"));
        assertTrue(MinimapRenderer.CACHED_NOTICE.contains("cached"));
        assertTrue(MinimapRenderer.CACHED_NOTICE.contains("not up to date"));
    }
}
