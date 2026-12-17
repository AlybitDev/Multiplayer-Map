package dev.alybit.multiplayermap.client;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.util.FormattedCharSequence;

import java.math.BigDecimal;
import java.util.List;

/**
 * Settings screen for the map server URL, shared password, upload toggle, minimap toggle,
 * minimap zoom/size sliders and refresh interval. Changes only take effect when Save is clicked.
 */
public final class MapConfigScreen extends Screen {
    private static final int PANEL_HEIGHT = 255;

    private final Screen parent;
    private final MapClient mapClient;
    private final MapConfig working;

    private EditBox serverField;
    private EditBox passwordField;
    private EditBox refreshField;
    private Button uploadButton;
    private Button minimapButton;
    private Button testButton;
    private Button insecureButton;

    private int layoutLeft;
    private int layoutWidth;
    private int layoutTop;
    private String statusMessage = "";
    private boolean statusOk = true;
    private boolean testing;
    private int testSerial;

    public MapConfigScreen(Screen parent, MapClient mapClient) {
        super(Component.literal("Multiplayer Map Settings"));
        this.parent = parent;
        this.mapClient = mapClient;
        this.working = mapClient.config().copy();
    }

    @Override
    protected void init() {
        // Keep unsaved edits if the window is resized and init() runs again.
        if (serverField != null) {
            working.serverUrl = serverField.getValue();
            working.password = passwordField.getValue();
            Integer resizedRefresh = parseRefreshField(false);
            if (resizedRefresh != null) {
                working.refreshIntervalMinutes = resizedRefresh;
            }
        }

        layoutWidth = Math.min(360, Math.max(200, width - 20));
        layoutLeft = (width - layoutWidth) / 2;
        layoutTop = Math.max(4, (height - PANEL_HEIGHT) / 2);

        serverField = new EditBox(font, layoutLeft, layoutTop + 25, layoutWidth, 20, Component.literal("Map server URL"));
        serverField.setMaxLength(256);
        serverField.setValue(working.serverUrl);
        serverField.setHint(Component.literal("https://map.example.com"));
        addRenderableWidget(serverField);

        passwordField = new EditBox(font, layoutLeft, layoutTop + 59, layoutWidth, 20, Component.literal("Server password")) {
            @Override
            protected MutableComponent createNarrationMessage() {
                // Never read the secret aloud when narrator/screen-reader narration is active.
                return Component.translatable("gui.narrate.editBox", this.getMessage(), Component.literal("hidden"));
            }
        };
        passwordField.setMaxLength(256);
        passwordField.setValue(working.password);
        passwordField.setHint(Component.literal("Server password"));
        passwordField.addFormatter((text, cursor) -> Component.literal("*".repeat(text.length())).getVisualOrderText());
        addRenderableWidget(passwordField);

        refreshField = new EditBox(font, layoutLeft, layoutTop + 93, 90, 20, Component.literal("Refresh interval in minutes"));
        refreshField.setMaxLength(5);
        refreshField.setValue(Integer.toString(working.refreshIntervalMinutes));
        refreshField.setHint(Component.literal("360"));
        addRenderableWidget(refreshField);

        int gap = 4;
        int halfRow = (layoutWidth - gap) / 2;
        uploadButton = addRenderableWidget(Button.builder(Component.literal(uploadLabel()), button -> {
                    working.uploadEnabled = !working.uploadEnabled;
                    button.setMessage(Component.literal(uploadLabel()));
                })
                .bounds(layoutLeft, layoutTop + 117, halfRow, 20)
                .tooltip(Component.literal("When OFF, you can view the shared map but your explored chunks are not uploaded"))
                .build());
        minimapButton = addRenderableWidget(Button.builder(Component.literal(minimapLabel()), button -> {
                    working.minimapEnabled = !working.minimapEnabled;
                    button.setMessage(Component.literal(minimapLabel()));
                })
                .bounds(layoutLeft + halfRow + gap, layoutTop + 117, layoutWidth - halfRow - gap, 20)
                .tooltip(Component.literal("Show or hide the minimap on the HUD"))
                .build());

        testButton = addRenderableWidget(Button.builder(Component.literal(testing ? "Testing..." : "Test Connection"), button -> testConnection())
                .bounds(layoutLeft, layoutTop + 140, halfRow, 20)
                .tooltip(Component.literal("Check the URL and password above without saving"))
                .build());
        testButton.active = !testing;
        insecureButton = addRenderableWidget(Button.builder(Component.literal(insecureHttpLabel()), button -> {
                    working.allowInsecureHttp = !working.allowInsecureHttp;
                    button.setMessage(Component.literal(insecureHttpLabel()));
                })
                .bounds(layoutLeft + halfRow + gap, layoutTop + 140, layoutWidth - halfRow - gap, 20)
                .tooltip(Component.literal("Allow plain HTTP to non-localhost servers (not recommended; sends the password unencrypted)"))
                .build());

        MinimapZoomSlider zoomSlider = addRenderableWidget(new MinimapZoomSlider(
                layoutLeft, layoutTop + 163, halfRow, 20, zoomToSlider(working.minimapZoom)));
        zoomSlider.setTooltip(Tooltip.create(Component.literal(
                "Minimap zoom level (0.25x-4x); the world map has its own zoom")));
        MinimapSizeSlider sizeSlider = addRenderableWidget(new MinimapSizeSlider(
                layoutLeft + halfRow + gap, layoutTop + 163, layoutWidth - halfRow - gap, 20,
                sizeToSlider(working.minimapSize)));
        sizeSlider.setTooltip(Tooltip.create(Component.literal(
                "Minimap edge length (64-512 pixels); drag the minimap with N to reposition it")));

        addRenderableWidget(Button.builder(Component.literal("Save"), button -> save())
                .bounds(layoutLeft, layoutTop + 209, halfRow, 20)
                .build());
        addRenderableWidget(Button.builder(Component.literal("Cancel"), button -> closeToParent())
                .bounds(layoutLeft + halfRow + gap, layoutTop + 209, layoutWidth - halfRow - gap, 20)
                .build());

        setInitialFocus(serverField);
    }

    private String uploadLabel() {
        return "Uploads: " + (working.uploadEnabled ? "ON" : "OFF");
    }

    private String minimapLabel() {
        return "Minimap: " + (working.minimapEnabled ? "ON" : "OFF");
    }

    private String insecureHttpLabel() {
        return "Insecure HTTP: " + (working.allowInsecureHttp ? "ALLOW" : "BLOCK");
    }

    private static String formatZoom(double zoom) {
        return BigDecimal.valueOf(zoom).stripTrailingZeros().toPlainString();
    }

    static double zoomToSlider(double zoom) {
        if (!Double.isFinite(zoom)) {
            zoom = 1.0;
        }
        double clamped = Math.max(MapConfig.MINIMAP_ZOOM_MIN, Math.min(MapConfig.MINIMAP_ZOOM_MAX, zoom));
        return Math.log(clamped / MapConfig.MINIMAP_ZOOM_MIN)
                / Math.log(MapConfig.MINIMAP_ZOOM_MAX / MapConfig.MINIMAP_ZOOM_MIN);
    }

    static double sliderToZoom(double sliderValue) {
        double value = Math.max(0.0, Math.min(1.0, sliderValue));
        double ratio = MapConfig.MINIMAP_ZOOM_MAX / MapConfig.MINIMAP_ZOOM_MIN;
        double raw = MapConfig.MINIMAP_ZOOM_MIN * Math.pow(ratio, value);
        double rounded = Math.round(raw * 100.0) / 100.0;
        return Math.max(MapConfig.MINIMAP_ZOOM_MIN, Math.min(MapConfig.MINIMAP_ZOOM_MAX, rounded));
    }

    static double sizeToSlider(int size) {
        int clamped = Math.max(MapConfig.MINIMAP_SIZE_MIN, Math.min(MapConfig.MINIMAP_SIZE_MAX, size));
        return (clamped - MapConfig.MINIMAP_SIZE_MIN)
                / (double) (MapConfig.MINIMAP_SIZE_MAX - MapConfig.MINIMAP_SIZE_MIN);
    }

    static int sliderToSize(double sliderValue) {
        double value = Math.max(0.0, Math.min(1.0, sliderValue));
        double raw = MapConfig.MINIMAP_SIZE_MIN
                + value * (MapConfig.MINIMAP_SIZE_MAX - MapConfig.MINIMAP_SIZE_MIN);
        int rounded = (int) Math.round(raw / 16.0) * 16;
        return Math.max(MapConfig.MINIMAP_SIZE_MIN, Math.min(MapConfig.MINIMAP_SIZE_MAX, rounded));
    }

    private final class MinimapZoomSlider extends AbstractSliderButton {
        MinimapZoomSlider(int x, int y, int width, int height, double initialValue) {
            super(x, y, width, height, Component.empty(), initialValue);
            updateMessage();
        }

        @Override
        protected void updateMessage() {
            setMessage(Component.literal("Minimap zoom: " + formatZoom(sliderToZoom(value)) + "x"));
        }

        @Override
        protected void applyValue() {
            working.minimapZoom = sliderToZoom(value);
        }
    }

    private final class MinimapSizeSlider extends AbstractSliderButton {
        MinimapSizeSlider(int x, int y, int width, int height, double initialValue) {
            super(x, y, width, height, Component.empty(), initialValue);
            updateMessage();
        }

        @Override
        protected void updateMessage() {
            setMessage(Component.literal("Minimap size: " + sliderToSize(value) + " px"));
        }

        @Override
        protected void applyValue() {
            working.minimapSize = sliderToSize(value);
        }
    }

    private Integer parseRefreshField(boolean reportError) {
        String raw = refreshField == null ? Integer.toString(working.refreshIntervalMinutes) : refreshField.getValue().trim();
        try {
            int value = Integer.parseInt(raw);
            if (value < 1 || value > 10_080) {
                throw new NumberFormatException("out of range");
            }
            return value;
        } catch (NumberFormatException e) {
            if (reportError) {
                setStatus(false, "Refresh interval must be a whole number between 1 and 10080 minutes.");
            }
            return null;
        }
    }

    private boolean applyFields() {
        Integer refresh = parseRefreshField(true);
        if (refresh == null) {
            return false;
        }
        working.serverUrl = serverField.getValue();
        working.password = passwordField.getValue();
        working.refreshIntervalMinutes = refresh;
        working.sanitize();
        return true;
    }

    private void testConnection() {
        if (!applyFields()) {
            return;
        }
        testing = true;
        final int requestId = ++testSerial;
        final String testedUrl = working.serverUrl;
        final String testedPassword = working.password;
        final boolean testedInsecureHttp = working.allowInsecureHttp;
        testButton.active = false;
        testButton.setMessage(Component.literal("Testing..."));
        setStatus(true, "Testing connection...");
        MapConfig candidate = working.copy();
        mapClient.testConnection(candidate, (success, message) -> {
            if (minecraft.gui.screen() != this || requestId != testSerial) {
                return;
            }
            testing = false;
            if (testButton != null) {
                testButton.active = true;
                testButton.setMessage(Component.literal("Test Connection"));
            }
            boolean stillMatches = connectionTestStillMatches(serverField.getValue(), passwordField.getValue(),
                    working.allowInsecureHttp, testedUrl, testedPassword, testedInsecureHttp);
            if (!stillMatches) {
                // The URL or password was edited while the request was in flight; the result
                // describes values that are no longer in the fields.
                setStatus(true, "");
                return;
            }
            setStatus(success, message);
        });
    }

    static boolean connectionTestStillMatches(String currentUrl, String currentPassword,
                                               boolean currentAllowInsecureHttp, String testedUrl,
                                               String testedPassword, boolean testedAllowInsecureHttp) {
        boolean urlMatches = normalizeUrlForCompare(currentUrl).equals(normalizeUrlForCompare(testedUrl));
        boolean passwordMatches = currentPassword == null
                ? testedPassword == null
                : currentPassword.equals(testedPassword);
        return urlMatches && passwordMatches && currentAllowInsecureHttp == testedAllowInsecureHttp;
    }

    private static String normalizeUrlForCompare(String value) {
        String normalized = value == null ? "" : value.trim();
        while (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized;
    }

    private void save() {
        if (!applyFields()) {
            return;
        }
        try {
            new MapApiClient(working);
        } catch (IllegalArgumentException e) {
            setStatus(false, e.getMessage());
            return;
        }
        try {
            mapClient.updateConfig(working);
        } catch (RuntimeException e) {
            // Keep the old settings active and the screen open so the player can fix permissions
            // or disk space and retry instead of silently losing changes on restart.
            setStatus(false, e.getMessage() == null ? "Could not save configuration." : e.getMessage());
            return;
        }
        closeToParent();
    }

    private void setStatus(boolean ok, String message) {
        statusOk = ok;
        statusMessage = message == null ? "" : message;
    }

    private void closeToParent() {
        minecraft.gui.setScreen(parent);
    }

    @Override
    public void onClose() {
        closeToParent();
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics) {
        Font font = minecraft.font;
        int panelLeft = layoutLeft - 10;
        int panelTop = layoutTop - 6;
        int panelRight = layoutLeft + layoutWidth + 10;
        int panelBottom = layoutTop + PANEL_HEIGHT;
        graphics.fill(panelLeft + 3, panelTop + 3, panelRight + 3, panelBottom + 3, 0x55000000);
        graphics.fill(panelLeft, panelTop, panelRight, panelBottom, 0xEE121820);
        graphics.outline(panelLeft, panelTop, panelRight - panelLeft, panelBottom - panelTop, 0xFF3A4A5E);

        int labelColor = 0xFFE8EDF2;
        int hintColor = 0xFF9EABB8;
        graphics.centeredText(font, Component.literal("Multiplayer Map Settings"), layoutLeft + layoutWidth / 2, layoutTop, 0xFFFFFFFF);
        graphics.text(font, "Map server URL", layoutLeft + 2, layoutTop + 14, labelColor, false);
        graphics.text(font, "Server password", layoutLeft + 2, layoutTop + 48, labelColor, false);
        graphics.text(font, "Refresh visited regions after (minutes)", layoutLeft + 2, layoutTop + 82, labelColor, false);
        String refreshHint = "1-10080; server stale limit may shorten";
        graphics.text(font, MapRenderUtil.fitText(font, refreshHint, layoutWidth - 98),
                layoutLeft + 98, layoutTop + 98, hintColor, false);

        if (!statusMessage.isEmpty()) {
            int color = statusOk ? 0xFF8FE39A : 0xFFFF9C9C;
            List<FormattedCharSequence> lines = font.split(Component.literal(statusMessage), layoutWidth);
            int y = layoutTop + 187;
            for (int i = 0; i < Math.min(2, lines.size()); i++) {
                graphics.text(font, lines.get(i), layoutLeft, y, color, false);
                y += font.lineHeight + 1;
            }
        }

        String hint1 = "Use HTTPS on the internet. Uploads and reads use your password.";
        String hint2 = "Saved in config/multiplayermap.json; never share that file.";
        graphics.text(font, MapRenderUtil.fitText(font, hint1, layoutWidth), layoutLeft, layoutTop + 232, hintColor, false);
        graphics.text(font, MapRenderUtil.fitText(font, hint2, layoutWidth), layoutLeft, layoutTop + 242, hintColor, false);

        super.extractRenderState(graphics);
    }
}
