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
    void worldButtonShowsReadablePartOfDerivedWorldId() {
        assertEquals("play.example.org_25565", MapScreen.friendlyWorldName("play.example.org_25565-0123456789abcdef"));
        assertEquals("new_world", MapScreen.friendlyWorldName("new_world-abcdef0123456789"));
        assertEquals("custom-world", MapScreen.friendlyWorldName("custom-world"));
        assertEquals("", MapScreen.friendlyWorldName(null));
    }
}
