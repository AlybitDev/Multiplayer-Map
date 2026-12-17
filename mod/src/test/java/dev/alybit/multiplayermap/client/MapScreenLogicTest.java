package dev.alybit.multiplayermap.client;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MapScreenLogicTest {
    @Test
    void defaultDimensionIsThePlayersCurrentDimension() {
        assertEquals("minecraft:the_nether", MapScreen.defaultDimension("minecraft:the_nether"));
        assertEquals("minecraft:the_end", MapScreen.defaultDimension("minecraft:the_end"));
        assertEquals("mymod:custom", MapScreen.defaultDimension("mymod:custom"));
        assertEquals("minecraft:overworld", MapScreen.defaultDimension(""));
        assertEquals("minecraft:overworld", MapScreen.defaultDimension(null));
    }

    @Test
    void currentWorldKeepsCurrentDimensionEvenBeforeAnyChunksAreUploaded() {
        assertEquals("minecraft:the_nether", MapScreen.chooseDimension(true, "minecraft:the_nether",
                "minecraft:the_nether", List.of()));
        assertEquals("minecraft:the_nether", MapScreen.chooseDimension(true, "minecraft:the_nether",
                "minecraft:the_nether", List.of("minecraft:overworld")));
        assertEquals("minecraft:the_nether", MapScreen.chooseDimension(true, "minecraft:the_nether",
                "", List.of("minecraft:overworld")));
    }

    @Test
    void currentWorldPreservesAnExplicitlySelectedUploadedDimension() {
        assertEquals("minecraft:the_end", MapScreen.chooseDimension(true, "minecraft:overworld",
                "minecraft:the_end", List.of("minecraft:overworld", "minecraft:the_end")));
    }

    @Test
    void otherWorldsFallBackToOverworldOrFirstAvailableDimension() {
        assertEquals("minecraft:overworld", MapScreen.chooseDimension(false, "minecraft:the_nether",
                "minecraft:the_nether", List.of("minecraft:overworld")));
        assertEquals("minecraft:the_nether", MapScreen.chooseDimension(false, "minecraft:the_nether",
                "minecraft:the_nether", List.of("minecraft:overworld", "minecraft:the_nether")));
        assertEquals("mymod:custom", MapScreen.chooseDimension(false, "minecraft:the_nether",
                "minecraft:the_nether", List.of("mymod:custom")));
        // A world with no uploaded dimensions yet keeps the preferred dimension until data arrives.
        assertEquals("minecraft:the_nether", MapScreen.chooseDimension(false, "minecraft:the_nether",
                "minecraft:the_nether", List.of()));
    }

    @Test
    void supersededDimensionResponseCannotUndoNewerSelection() {
        List<String> uploaded = List.of("minecraft:overworld", "minecraft:the_end");
        // R2 completes and the user selects End. Then the older R1 response arrives: it must be
        // rejected and must not replace metadata or revert the selection to Overworld.
        MapScreen.DimensionSelection current = MapScreen.acceptDimensionResponse(2, 2, "w", "w",
                true, "minecraft:overworld", "minecraft:the_end", uploaded);
        assertTrue(current != null);
        assertEquals("minecraft:the_end", current.dimension());
        assertTrue(MapScreen.acceptDimensionResponse(1, 2, "w", "w",
                true, "minecraft:overworld", "minecraft:the_end", List.of("minecraft:overworld")) == null);
        // A response for another world is also rejected.
        assertTrue(MapScreen.acceptDimensionResponse(2, 2, "other", "w",
                true, "minecraft:overworld", "minecraft:the_end", uploaded) == null);
    }

    @Test
    void generationChangeResetsSelectionToCurrentWorld() {
        assertEquals("server-b", MapScreen.initialWorldSelection(true, "server-b", "server-a-0123456789abcdef"));
        assertEquals("server-a-0123456789abcdef",
                MapScreen.initialWorldSelection(false, "server-b", "server-a-0123456789abcdef"));
        assertEquals("server-b", MapScreen.initialWorldSelection(false, "server-b", ""));
        assertTrue(MapScreen.isCurrentWorldsResponse(2, 2));
        assertFalse(MapScreen.isCurrentWorldsResponse(1, 2));
    }

    @Test
    void zoomLabelHandlesDeepZoomOutValues() {
        assertEquals("8.00x", MapScreen.formatZoom(8.0));
        assertEquals("0.25x", MapScreen.formatZoom(0.25));
        assertEquals("0.050x", MapScreen.formatZoom(0.05));
        assertEquals("0.0025x", MapScreen.formatZoom(0.0025));
    }

    @Test
    void worldButtonShowsReadablePartOfDerivedWorldId() {
        assertEquals("play.example.org_25565", MapScreen.friendlyWorldName("play.example.org_25565-0123456789abcdef"));
        assertEquals("new_world", MapScreen.friendlyWorldName("new_world-abcdef0123456789"));
        assertEquals("custom-world", MapScreen.friendlyWorldName("custom-world"));
        assertEquals("", MapScreen.friendlyWorldName(null));
    }
}
