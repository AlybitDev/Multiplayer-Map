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
    void previewCoverageMatchesHudCoverageAtSubUnitZoom() {
        // 128 px HUD at 0.5 px/block covers 256 blocks. The layout preview scales both the size
        // and the pixel factor by the same frame scale, so coverage stays 256 blocks.
        double frameScale = 0.85;
        int hudSize = 128;
        int previewSize = (int) Math.round(hudSize * frameScale);
        double previewScale = MinimapRenderer.previewPixelsPerBlock(0.5, frameScale);
        assertEquals(256.0, previewSize / previewScale, 1.0);
        assertEquals(0.5 * frameScale, previewScale, 1e-9);
        // Config clamp still applies before scaling.
        assertEquals(2.0 * frameScale, MinimapRenderer.previewPixelsPerBlock(99.0, frameScale), 1e-9);
    }

    @Test
    void zoomIsClampedToSupportedRange() {
        assertEquals(0.5, MinimapRenderer.minimapPixelsPerBlock(0.1));
        assertEquals(2.0, MinimapRenderer.minimapPixelsPerBlock(99.0));
        assertEquals(1.0, MinimapRenderer.minimapPixelsPerBlock(Double.NaN));
    }
}
