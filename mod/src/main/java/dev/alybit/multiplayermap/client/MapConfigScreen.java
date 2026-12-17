package dev.alybit.multiplayermap.client;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.util.FormattedCharSequence;

import java.math.BigDecimal;
import java.util.List;

/**
 * Settings screen for the map server URL, shared password, upload toggle, minimap toggle
 * and refresh interval. Changes only take effect when Save is clicked.
 */
public final class MapConfigScreen extends Screen {
    private static final double[] ZOOM_STEPS = {0.5, 0.75, 1.0, 1.5, 2.0};
    private static final int PANEL_HEIGHT = 244;

    private final Screen parent;
    private final MapClient mapClient;
    private final MapConfig working;

    private EditBox serverField;
    private EditBox passwordField;
    private EditBox refreshField;
    private Button uploadButton;
    private Button minimapButton;
    private Button zoomButton;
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

        serverField = new EditBox(font, layoutLeft, layoutTop + 26, layoutWidth, 20, Component.literal("Map server URL"));
        serverField.setMaxLength(256);
        serverField.setValue(working.serverUrl);
        serverField.setHint(Component.literal("https://map.example.com"));
        addRenderableWidget(serverField);

        passwordField = new EditBox(font, layoutLeft, layoutTop + 61, layoutWidth, 20, Component.literal("Server password")) {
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

        refreshField = new EditBox(font, layoutLeft, layoutTop + 96, 90, 20, Component.literal("Refresh interval in minutes"));
        refreshField.setMaxLength(5);
        refreshField.setValue(Integer.toString(working.refreshIntervalMinutes));
        refreshField.setHint(Component.literal("360"));
        addRenderableWidget(refreshField);

        int gap = 4;
        int thirdWidth = (layoutWidth - 2 * gap) / 3;
        uploadButton = addRenderableWidget(Button.builder(Component.literal(uploadLabel()), button -> {
                    working.uploadEnabled = !working.uploadEnabled;
                    button.setMessage(Component.literal(uploadLabel()));
                })
                .bounds(layoutLeft, layoutTop + 123, thirdWidth, 20)
                .tooltip(Component.literal("When OFF, you can view the shared map but your explored chunks are not uploaded"))
                .build());
        minimapButton = addRenderableWidget(Button.builder(Component.literal(minimapLabel()), button -> {
                    working.minimapEnabled = !working.minimapEnabled;
                    button.setMessage(Component.literal(minimapLabel()));
                })
                .bounds(layoutLeft + thirdWidth + gap, layoutTop + 123, thirdWidth, 20)
                .tooltip(Component.literal("Show or hide the minimap on the HUD"))
                .build());
        int thirdWidthLast = layoutWidth - 2 * (thirdWidth + gap);
        zoomButton = addRenderableWidget(Button.builder(Component.literal(zoomLabel()), button -> {
                    working.minimapZoom = nextZoom(working.minimapZoom);
                    button.setMessage(Component.literal(zoomLabel()));
                })
                .bounds(layoutLeft + 2 * (thirdWidth + gap), layoutTop + 123, thirdWidthLast, 20)
                .tooltip(Component.literal("Minimap zoom level; the world map has its own zoom"))
                .build());

        int halfRow = (layoutWidth - 6) / 2;
        testButton = addRenderableWidget(Button.builder(Component.literal(testing ? "Testing..." : "Test Connection"), button -> testConnection())
                .bounds(layoutLeft, layoutTop + 148, halfRow, 20)
                .tooltip(Component.literal("Check the URL and password above without saving"))
                .build());
        testButton.active = !testing;
        insecureButton = addRenderableWidget(Button.builder(Component.literal(insecureHttpLabel()), button -> {
                    working.allowInsecureHttp = !working.allowInsecureHttp;
                    button.setMessage(Component.literal(insecureHttpLabel()));
                })
                .bounds(layoutLeft + halfRow + 6, layoutTop + 148, layoutWidth - halfRow - 6, 20)
                .tooltip(Component.literal("Allow plain HTTP to non-localhost servers (not recommended; sends the password unencrypted)"))
                .build());

        int half = (layoutWidth - 6) / 2;
        addRenderableWidget(Button.builder(Component.literal("Save"), button -> save())
                .bounds(layoutLeft, layoutTop + 197, half, 20)
                .build());
        addRenderableWidget(Button.builder(Component.literal("Cancel"), button -> closeToParent())
                .bounds(layoutLeft + half + 6, layoutTop + 197, layoutWidth - half - 6, 20)
                .build());

        setInitialFocus(serverField);
    }

    private String uploadLabel() {
        return "Uploads: " + (working.uploadEnabled ? "ON" : "OFF");
    }

    private String minimapLabel() {
        return "Minimap: " + (working.minimapEnabled ? "ON" : "OFF");
    }

    private String zoomLabel() {
        return "Zoom " + formatZoom(working.minimapZoom) + "x";
    }

    private String insecureHttpLabel() {
        return "Insecure HTTP: " + (working.allowInsecureHttp ? "ALLOW" : "BLOCK");
    }

    private static String formatZoom(double zoom) {
        return BigDecimal.valueOf(zoom).stripTrailingZeros().toPlainString();
    }

    private static double nextZoom(double current) {
        double bestValue = ZOOM_STEPS[0];
        double bestDistance = Double.MAX_VALUE;
        for (double step : ZOOM_STEPS) {
            double distance = Math.abs(step - current);
            if (distance < bestDistance) {
                bestDistance = distance;
                bestValue = step;
            }
        }
        int index = 0;
        for (int i = 0; i < ZOOM_STEPS.length; i++) {
            if (ZOOM_STEPS[i] == bestValue) {
                index = i;
                break;
            }
        }
        return ZOOM_STEPS[(index + 1) % ZOOM_STEPS.length];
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
        graphics.text(font, "Map server URL", layoutLeft + 2, layoutTop + 15, labelColor, false);
        graphics.text(font, "Server password", layoutLeft + 2, layoutTop + 50, labelColor, false);
        graphics.text(font, "Refresh visited regions after (minutes)", layoutLeft + 2, layoutTop + 85, labelColor, false);
        String refreshHint = "1-10080; server stale limit may shorten";
        graphics.text(font, MapRenderUtil.fitText(font, refreshHint, layoutWidth - 98),
                layoutLeft + 98, layoutTop + 101, hintColor, false);

        if (!statusMessage.isEmpty()) {
            int color = statusOk ? 0xFF8FE39A : 0xFFFF9C9C;
            List<FormattedCharSequence> lines = font.split(Component.literal(statusMessage), layoutWidth);
            int y = layoutTop + 172;
            for (int i = 0; i < Math.min(2, lines.size()); i++) {
                graphics.text(font, lines.get(i), layoutLeft, y, color, false);
                y += font.lineHeight + 1;
            }
        }

        String hint1 = "Use HTTPS on the internet. Uploads and reads use your password.";
        String hint2 = "Saved in config/multiplayermap.json; never share that file.";
        graphics.text(font, MapRenderUtil.fitText(font, hint1, layoutWidth), layoutLeft, layoutTop + 221, hintColor, false);
        graphics.text(font, MapRenderUtil.fitText(font, hint2, layoutWidth), layoutLeft, layoutTop + 231, hintColor, false);

        super.extractRenderState(graphics);
    }
}
