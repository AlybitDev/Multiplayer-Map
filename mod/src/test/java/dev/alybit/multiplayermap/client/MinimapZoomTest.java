package dev.alybit.multiplayermap.client;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class MinimapZoomTest {
    @Test
    void subUnitZoomStepsRemainSelectable() {
        assertEquals(0.5, MinimapRenderer.minimapPixelsPerBlock(0.5));
        assertEquals(0.75, MinimapRenderer.minimapPixelsPerBlock(0.75));
        assertEquals(1.0, MinimapRenderer.minimapPixelsPerBlock(1.0));
        assertEquals(1.5, MinimapRenderer.minimapPixelsPerBlock(1.5));
        assertEquals(2.0, MinimapRenderer.minimapPixelsPerBlock(2.0));
    }

    @Test
    void zoomIsClampedToSupportedRange() {
        assertEquals(0.5, MinimapRenderer.minimapPixelsPerBlock(0.1));
        assertEquals(2.0, MinimapRenderer.minimapPixelsPerBlock(99.0));
        assertEquals(1.0, MinimapRenderer.minimapPixelsPerBlock(Double.NaN));
    }
}
