package dev.alybit.multiplayermap.client;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class MinimapZoomTest {
    @Test
    void subUnitZoomStepsRemainSelectable() {
        assertEquals(0.25, MinimapRenderer.minimapPixelsPerBlock(0.25));
        assertEquals(0.5, MinimapRenderer.minimapPixelsPerBlock(0.5));
        assertEquals(0.75, MinimapRenderer.minimapPixelsPerBlock(0.75));
        assertEquals(1.0, MinimapRenderer.minimapPixelsPerBlock(1.0));
        assertEquals(4.0, MinimapRenderer.minimapPixelsPerBlock(4.0));
    }

    @Test
    void previewCoverageMatchesHudCoverageAtSubUnitZoom() {
        // 128 px HUD at 0.25 px/block covers 512 blocks. The layout preview scales both the size
        // and the pixel factor by the same frame scale, so coverage stays 512 blocks.
        double frameScale = 0.85;
        int hudSize = 128;
        int previewSize = (int) Math.round(hudSize * frameScale);
        double previewScale = MinimapRenderer.previewPixelsPerBlock(0.25, frameScale);
        assertEquals(512.0, previewSize / previewScale, 1.0);
        assertEquals(0.25 * frameScale, previewScale, 1e-9);
        // Config clamp still applies before scaling.
        assertEquals(4.0 * frameScale, MinimapRenderer.previewPixelsPerBlock(99.0, frameScale), 1e-9);
    }

    @Test
    void minimapCoordinateLabelIncludesAllThreeAxes() {
        assertEquals("12, 64, -34", MinimapRenderer.formatCoords(12, 64, -34));
    }

    @Test
    void minimapCoordinateLabelStaysInsideTheScreen() {
        // Centred when there is room.
        assertEquals(42, MinimapRenderer.coordinateLabelX(60, 36, 200));
        // Clamped to the right margin when the minimap hugs the edge.
        assertEquals(160, MinimapRenderer.coordinateLabelX(190, 36, 200));
        // Clamped to the left margin.
        assertEquals(4, MinimapRenderer.coordinateLabelX(0, 36, 200));
        // A label wider than the screen still starts inside it.
        assertEquals(4, MinimapRenderer.coordinateLabelX(100, 250, 200));
    }

    @Test
    void zoomIsClampedToSupportedRange() {
        assertEquals(0.25, MinimapRenderer.minimapPixelsPerBlock(0.1));
        assertEquals(4.0, MinimapRenderer.minimapPixelsPerBlock(99.0));
        assertEquals(1.0, MinimapRenderer.minimapPixelsPerBlock(Double.NaN));
    }

    @Test
    void zoomAndSizeSlidersMapTheirFullConfiguredRanges() {
        assertEquals(0.0, MapConfigScreen.zoomToSlider(MapConfig.MINIMAP_ZOOM_MIN), 1e-9);
        assertEquals(1.0, MapConfigScreen.zoomToSlider(MapConfig.MINIMAP_ZOOM_MAX), 1e-9);
        assertEquals(0.5, MapConfigScreen.zoomToSlider(1.0), 1e-9);
        assertEquals(0.25, MapConfigScreen.sliderToZoom(0.0));
        assertEquals(1.0, MapConfigScreen.sliderToZoom(0.5), 1e-9);
        assertEquals(4.0, MapConfigScreen.sliderToZoom(1.0));
        assertEquals(4.0, MapConfigScreen.sliderToZoom(99.0));
        assertEquals(0.25, MapConfigScreen.sliderToZoom(-1.0));

        assertEquals(0.0, MapConfigScreen.sizeToSlider(64), 1e-9);
        assertEquals(1.0, MapConfigScreen.sizeToSlider(512), 1e-9);
        assertEquals(64, MapConfigScreen.sliderToSize(0.0));
        assertEquals(128, MapConfigScreen.sliderToSize(MapConfigScreen.sizeToSlider(128)));
        assertEquals(100, MapConfigScreen.sliderToSize(MapConfigScreen.sizeToSlider(100)));
        assertEquals(512, MapConfigScreen.sliderToSize(1.0));
        assertEquals(512, MapConfigScreen.sliderToSize(5.0));
        assertEquals(64, MapConfigScreen.sliderToSize(-5.0));
    }
}
