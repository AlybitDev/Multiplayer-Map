package dev.alybit.multiplayermap.client;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ChunkCaptureTest {
    private static final int ROOF = 0xff151515;
    private static final int NETHERRACK = 0xff600100;
    private static final int SOUL_SAND = 0xff513a2b;
    private static final int LAVA = 0xffdc0000;

    private static ChunkCapture.ColumnBlockSource columns(Map<Integer, Integer> colors) {
        return columns(colors, Set.of());
    }

    /**
     * Synthetic column: listed blocks have map colours, {@code transparentNonAir} has no map
     * colour but is not air, and every remaining height is air.
     */
    private static ChunkCapture.ColumnBlockSource columns(Map<Integer, Integer> colors,
                                                          Set<Integer> transparentNonAir) {
        return new ChunkCapture.ColumnBlockSource() {
            @Override
            public int colorAt(int y) {
                return colors.getOrDefault(y, 0);
            }

            @Override
            public boolean isAirAt(int y) {
                return !colors.containsKey(y) && !transparentNonAir.contains(y);
            }
        };
    }

    @Test
    void openSkyDimensionsStillUseTheTopVisibleBlock() {
        Map<Integer, Integer> column = new HashMap<>();
        column.put(90, SOUL_SAND);
        column.put(60, NETHERRACK);
        // Air above and between the blocks is transparent.
        ChunkCapture.ColumnSample sample = ChunkCapture.sampleColumn(
                120, 0, false, columns(column));
        assertEquals(90, sample.y());
        assertEquals(SOUL_SAND, sample.color());
    }

    @Test
    void openSkyDimensionsIncludeTheLowerHeightBound() {
        Map<Integer, Integer> column = new HashMap<>();
        column.put(-64, NETHERRACK);
        ChunkCapture.ColumnSample sample = ChunkCapture.sampleColumn(
                127, -64, false, columns(column));
        assertEquals(-64, sample.y());
        assertEquals(NETHERRACK, sample.color());
    }

    @Test
    void ceilingDimensionsSkipTheSolidRoofAndMapTheCaveFloor() {
        Map<Integer, Integer> column = new HashMap<>();
        for (int y = 123; y <= 127; y++) {
            column.put(y, ROOF);
        }
        for (int y = 90; y <= 122; y++) {
            column.put(y, NETHERRACK); // thick solid ceiling below the bedrock roof
        }
        column.put(49, SOUL_SAND); // floor below the open cavern
        for (int y = 0; y < 49; y++) {
            column.put(y, NETHERRACK);
        }
        ChunkCapture.ColumnSample sample = ChunkCapture.sampleColumn(
                127, 0, true, columns(column));
        assertEquals(49, sample.y(), "should map the cave floor, not the flat roof");
        assertEquals(SOUL_SAND, sample.color());
    }

    @Test
    void ceilingDimensionsTreatOnlyAirAsTheRoofGap() {
        Map<Integer, Integer> column = new HashMap<>();
        column.put(127, ROOF);
        for (int y = 110; y <= 126; y++) {
            column.put(y, NETHERRACK);
        }
        column.remove(120); // glass: map-invisible but not air
        column.put(49, SOUL_SAND);
        Set<Integer> glass = new HashSet<>();
        glass.add(120);
        ChunkCapture.ColumnSample sample = ChunkCapture.sampleColumn(
                127, 0, true, columns(column, glass));
        assertEquals(49, sample.y(), "transparent non-air blocks must not expose a false floor");
        assertEquals(SOUL_SAND, sample.color());
    }

    @Test
    void ceilingDimensionsMapLavaAndStructuresOnTheCaveFloor() {
        Map<Integer, Integer> column = new HashMap<>();
        column.put(127, ROOF);
        column.put(126, NETHERRACK);
        column.put(31, LAVA); // lava sea visible after the air gap
        column.put(30, NETHERRACK);
        ChunkCapture.ColumnSample sample = ChunkCapture.sampleColumn(
                127, 0, true, columns(column));
        assertEquals(31, sample.y());
        assertEquals(LAVA, sample.color());
    }

    @Test
    void ceilingDimensionsMapTheFirstVisibleFloorBelowTheRoofGap() {
        Map<Integer, Integer> column = new HashMap<>();
        column.put(127, ROOF);
        column.put(100, NETHERRACK); // upper shelf/floor
        column.put(50, SOUL_SAND); // lower cave floor
        ChunkCapture.ColumnSample sample = ChunkCapture.sampleColumn(
                127, 0, true, columns(column));
        assertEquals(100, sample.y());
        assertEquals(NETHERRACK, sample.color());
    }

    @Test
    void ceilingDimensionsIncludeTheLowerHeightBound() {
        Map<Integer, Integer> column = new HashMap<>();
        column.put(127, ROOF);
        column.put(-64, NETHERRACK);
        ChunkCapture.ColumnSample sample = ChunkCapture.sampleColumn(
                127, -64, true, columns(column));
        assertEquals(-64, sample.y());
        assertEquals(NETHERRACK, sample.color());
    }

    @Test
    void ceilingDimensionsFallBackToTheTopVisibleBlockWhenFullySolid() {
        Map<Integer, Integer> column = new HashMap<>();
        for (int y = 0; y <= 127; y++) {
            column.put(y, y == 127 ? ROOF : NETHERRACK);
        }
        ChunkCapture.ColumnSample sample = ChunkCapture.sampleColumn(
                127, 0, true, columns(column));
        assertEquals(127, sample.y());
        assertEquals(ROOF, sample.color());
    }

    @Test
    void ceilingDimensionsFallBackToTheRoofWhenThereIsNoFloor() {
        Map<Integer, Integer> column = new HashMap<>();
        column.put(127, ROOF);
        ChunkCapture.ColumnSample sample = ChunkCapture.sampleColumn(
                127, 0, true, columns(column));
        assertEquals(127, sample.y());
        assertEquals(ROOF, sample.color());
    }

    @Test
    void emptyColumnProducesNoMapColour() {
        ChunkCapture.ColumnSample sample = ChunkCapture.sampleColumn(
                127, 0, true, columns(Map.of()));
        assertEquals(0, sample.color());
    }
}
