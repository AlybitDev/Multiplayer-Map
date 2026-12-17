package dev.alybit.multiplayermap.common;

import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CommonTest {
    @Test
    void negativeCoordinatesFloorCorrectly() {
        assertEquals(-1, MapMath.blockToChunk(-1));
        assertEquals(-2, MapMath.blockToChunk(-17));
        assertEquals(-1, MapMath.blockToChunk(-16));
        assertEquals(0, MapMath.blockToChunk(0));
        assertEquals(15, MapMath.blockIndexInChunk(-1));
        assertEquals(-1, MapMath.chunkToRegion(-1));
        assertEquals(15, MapMath.chunkIndexInRegion(-1));
        assertEquals(255, MapMath.blockIndexInRegion(-1));
        assertEquals(-1, MapMath.chunkToRegion(-16));
        assertEquals(0, MapMath.chunkIndexInRegion(-16));
    }

    @Test
    void worldBorderBoundsAreEnforced() {
        assertTrue(MapMath.isValidChunk(Protocol.MIN_CHUNK_COORD, Protocol.MAX_CHUNK_COORD));
        assertFalse(MapMath.isValidChunk(Protocol.MIN_CHUNK_COORD - 1, 0));
        assertFalse(MapMath.isValidChunk(0, Protocol.MAX_CHUNK_COORD + 1));
        assertTrue(MapMath.isValidRegion(Protocol.MIN_REGION_COORD, Protocol.MAX_REGION_COORD));
        assertFalse(MapMath.isValidRegion(Protocol.MIN_REGION_COORD - 1, 0));
        assertFalse(MapMath.isValidRegion(0, Protocol.MAX_REGION_COORD + 1));
        // Region bounds are asymmetric: -117188 is valid, +117188 is not.
        assertEquals(-117_188, Protocol.MIN_REGION_COORD);
        assertEquals(117_187, Protocol.MAX_REGION_COORD);
        assertTrue(MapMath.isValidRegion(-117_188, 117_187));
        assertFalse(MapMath.isValidRegion(117_188, 0));
        assertFalse(MapMath.isValidRegion(0, -117_189));
    }

    @Test
    void passwordFormatBoundariesAreEnforced() {
        assertTrue(AuthToken.isValidPassword("!"));
        assertTrue(AuthToken.isValidPassword("~"));
        assertTrue(AuthToken.isValidPassword("!".repeat(AuthToken.MAX_PASSWORD_LENGTH)));
        assertFalse(AuthToken.isValidPassword("!".repeat(AuthToken.MAX_PASSWORD_LENGTH + 1)));
        assertFalse(AuthToken.isValidPassword(""));
        assertFalse(AuthToken.isValidPassword(null));
        assertFalse(AuthToken.isValidPassword("has space"));
        assertFalse(AuthToken.isValidPassword("tab\tinside"));
        assertFalse(AuthToken.isValidPassword("line\nbreak"));
        assertFalse(AuthToken.isValidPassword("delete\u007f"));
        assertFalse(AuthToken.isValidPassword("null\u0000char"));
        assertFalse(AuthToken.isValidPassword("unit\u001fseparator"));
        assertFalse(AuthToken.isValidPassword("pässwörd"));
    }

    @Test
    void dimensionLengthBoundaryIsEnforced() {
        String maxDimension = "a:" + "b".repeat(126);
        assertEquals(128, maxDimension.length());
        assertTrue(Validation.isValidDimensionId(maxDimension));
        assertFalse(Validation.isValidDimensionId(maxDimension + "b"));
        assertFalse(Validation.isValidDimensionId("a:" + "b".repeat(128)));
    }

    @Test
    void chunkKeysRoundTrip() {
        assertEquals(MapMath.chunkKey(-12, 34), MapMath.chunkKey(-12, 34));
        assertFalse(MapMath.chunkKey(1, 2) == MapMath.chunkKey(2, 1));
        assertFalse(MapMath.chunkKey(-1, 0) == MapMath.chunkKey(0, -1));
    }

    @Test
    void validatesIdentifiers() {
        assertTrue(Validation.isValidWorldId("mc.example.org"));
        assertTrue(Validation.isValidWorldId("singleplayer-My_World-1"));
        assertFalse(Validation.isValidWorldId("../etc"));
        assertFalse(Validation.isValidWorldId(".hidden"));
        assertFalse(Validation.isValidWorldId("has space"));
        assertFalse(Validation.isValidWorldId("a/b"));
        assertFalse(Validation.isValidWorldId(""));
        assertFalse(Validation.isValidWorldId("a".repeat(65)));

        assertTrue(Validation.isValidDimensionId("minecraft:overworld"));
        assertTrue(Validation.isValidDimensionId("minecraft:the_nether"));
        assertTrue(Validation.isValidDimensionId("mymod:custom/dim"));
        assertFalse(Validation.isValidDimensionId("minecraft:../overworld"));
        assertFalse(Validation.isValidDimensionId("overworld"));
        assertFalse(Validation.isValidDimensionId("Minecraft:Overworld"));
        assertFalse(Validation.isValidDimensionId("minecraft:overworld/"));
        assertFalse(Validation.isValidDimensionId(null));
    }

    @Test
    void rgbaAndArgbRoundTrip() {
        int[] argb = new int[Protocol.PIXELS_PER_CHUNK];
        for (int i = 0; i < argb.length; i++) {
            argb[i] = 0xff000000 | (i << 16) | ((i * 3) << 8) | (255 - i);
        }
        byte[] rgba = ChunkPixels.fromArgb(argb);
        assertEquals(1024, rgba.length);
        assertEquals((byte) 0x00, rgba[0]);
        assertEquals((byte) 0xff, rgba[3]);
        assertArrayEquals(argb, ChunkPixels.toArgb(rgba));
        assertThrows(IllegalArgumentException.class, () -> ChunkPixels.fromArgb(new int[10]));
        assertThrows(IllegalArgumentException.class, () -> ChunkPixels.toArgb(new byte[10]));
    }

    @Test
    void chunkHashIsStable() {
        byte[] pixels = new byte[Protocol.CHUNK_PIXEL_BYTES];
        Arrays.fill(pixels, (byte) 0x7f);
        String hash = Hashing.chunkHashHex(pixels);
        assertEquals(16, hash.length());
        assertEquals(hash, Hashing.chunkHashHex(pixels.clone()));
        pixels[100] ^= 1;
        assertFalse(hash.equals(Hashing.chunkHashHex(pixels)));
        assertTrue(Validation.isValidHashHex(hash));
    }

    @Test
    void viewportMathRoundTrips() {
        double screenX = ViewportMath.blockToScreenX(1234.5, 640, 1000, 2.0);
        double screenZ = ViewportMath.blockToScreenZ(-987.25, 360, -500, 2.0);
        assertEquals(1234.5, ViewportMath.screenToBlockX(screenX, 640, 1000, 2.0), 1e-9);
        assertEquals(-987.25, ViewportMath.screenToBlockZ(screenZ, 360, -500, 2.0), 1e-9);
        assertEquals(ViewportMath.MIN_ZOOM, ViewportMath.clampZoom(0.0001));
        assertEquals(0.0025, ViewportMath.clampZoom(0.0025));
        assertEquals(0.01, ViewportMath.clampZoom(0.01));
        assertEquals(ViewportMath.MAX_ZOOM, ViewportMath.clampZoom(1e9));
        assertEquals(1.0, ViewportMath.clampZoom(Double.NaN));
    }

    @Test
    void overviewModeStartsWhenTileCountWouldExceedTheBudget() {
        // 1280px / (256 px per tile * 12 tiles per axis) = 0.4167 px/block.
        assertEquals(false, ViewportMath.shouldUseOverview(1.0, 1280, 720));
        assertEquals(false, ViewportMath.shouldUseOverview(0.42, 1280, 720));
        assertEquals(true, ViewportMath.shouldUseOverview(0.41, 1280, 720));
        assertEquals(true, ViewportMath.shouldUseOverview(0.25, 1280, 720));
        assertEquals(true, ViewportMath.shouldUseOverview(0.01, 1280, 720));
        assertEquals(true, ViewportMath.shouldUseOverview(0.0025, 1920, 1080));
        // A small viewport with the same zoom needs fewer tiles.
        assertEquals(false, ViewportMath.shouldUseOverview(0.3, 600, 400));
    }

    @Test
    void regionLookupCoversPartiallyVisibleTiles() {
        assertEquals(-1, ViewportMath.minRegionForBlock(-0.1));
        assertEquals(0, ViewportMath.minRegionForBlock(0.0));
        assertEquals(0, ViewportMath.maxRegionForBlock(255.9));
        assertEquals(1, ViewportMath.maxRegionForBlock(256.0));
        assertEquals(-1, ViewportMath.maxRegionForBlock(-256.0));
    }
}
