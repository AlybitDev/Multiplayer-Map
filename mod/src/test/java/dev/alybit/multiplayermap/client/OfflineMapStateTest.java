package dev.alybit.multiplayermap.client;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OfflineMapStateTest {
    @TempDir
    Path tempDir;

    @Test
    void offlineStateTracksReachabilityAndOnlyAppliesWhenConfigured() {
        MapConfig configured = new MapConfig();
        configured.password = "test-pass!";
        MapClient client = new MapClient(configured, tempDir.resolve("multiplayermap.json"));
        assertNotNull(client.diskCache());
        assertFalse(client.isMapServerOffline());

        client.updateServerReachability(false);
        assertTrue(client.isMapServerOffline(), "a failed contact must mark cached map data stale");
        client.updateServerReachability(true);
        assertFalse(client.isMapServerOffline(), "a later successful contact clears the offline state");

        MapClient unconfigured = new MapClient(new MapConfig(), tempDir.resolve("unconfigured.json"));
        unconfigured.updateServerReachability(false);
        assertFalse(unconfigured.isMapServerOffline(),
                "an unconfigured client shows the setup notice, not the offline cache notice");
    }

    @Test
    void offlineNoticesTellThePlayerDataIsCachedAndNotUpToDate() {
        assertTrue(MapScreen.OFFLINE_NOTICE.toLowerCase().contains("offline"));
        assertTrue(MapScreen.OFFLINE_NOTICE.contains("cached"));
        assertTrue(MapScreen.OFFLINE_NOTICE.contains("not up to date"));
        assertTrue(MinimapRenderer.CACHED_NOTICE.contains("cached"));
        assertTrue(MinimapRenderer.CACHED_NOTICE.contains("not up to date"));
    }
}
