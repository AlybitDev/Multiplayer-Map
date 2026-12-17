package dev.alybit.multiplayermap.client;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

/**
 * Cross-world picker for the in-game map. Lists every world on the map server (with uploaded
 * chunk counts) plus the player's current world and lets the player switch the map view.
 */
public final class WorldPickerScreen extends Screen {
    private static final int TOP = 34;
    private static final int ROW_HEIGHT = 22;
    private static final int RESERVED_BOTTOM = 76;

    private final MapScreen parent;
    private final MapClient mapClient;
    private final String selectedWorld;
    private List<MapApiClient.WorldSummary> worlds;
    private int page;
    private boolean initialRequestStarted;
    private boolean loading = true;
    private String worldError = "";

    public WorldPickerScreen(MapScreen parent, MapClient mapClient,
                             List<MapApiClient.WorldSummary> initialWorlds, String selectedWorld) {
        super(Component.literal("Choose World"));
        this.parent = parent;
        this.mapClient = mapClient;
        this.selectedWorld = selectedWorld == null ? "" : selectedWorld;
        this.worlds = mergeWorlds(initialWorlds);
    }

    @Override
    protected void init() {
        if (!mapClient.isConfigured()) {
            loading = false;
            worldError = "Map server is not configured.";
        }
        int panelWidth = panelWidth();
        int x = (width - panelWidth) / 2;
        int maxRows = maxRows();
        int totalPages = Math.max(1, (worlds.size() + maxRows - 1) / maxRows);
        page = Math.max(0, Math.min(page, totalPages - 1));
        int start = page * maxRows;
        int y = TOP + 4;
        for (int i = start; i < Math.min(worlds.size(), start + maxRows); i++) {
            MapApiClient.WorldSummary summary = worlds.get(i);
            String world = summary.world();
            if (world == null || world.isEmpty()) {
                continue;
            }
            String prefix = world.equals(selectedWorld) ? "> " : "  ";
            long chunks = 0;
            for (MapApiClient.MetaDimension dim : summary.dimensions()) {
                chunks += Math.max(0, dim.chunks());
            }
            String label = prefix + MapScreen.friendlyWorldName(world) + "  ·  " + chunks + " chunks";
            if (world.equals(mapClient.currentWorldKey())) {
                label += "  ·  current server";
            }
            addRenderableWidget(Button.builder(
                            Component.literal(MapRenderUtil.fitText(font, label, panelWidth - 16)),
                            button -> choose(world))
                    .bounds(x, y, panelWidth, 20)
                    .tooltip(Component.literal(world))
                    .build());
            y += ROW_HEIGHT;
        }

        int bottomY = height - 26;
        if (!worldError.isEmpty()) {
            int half = Math.max(60, (panelWidth - 8) / 2);
            addRenderableWidget(Button.builder(Component.literal("Retry"), button -> retryWorlds())
                    .bounds(x, bottomY, half, 20)
                    .build());
            addRenderableWidget(Button.builder(Component.literal("Back"), button -> closeToParent())
                    .bounds(x + half + 8, bottomY, panelWidth - half - 8, 20)
                    .build());
        } else {
            int backWidth = Math.min(120, panelWidth);
            addRenderableWidget(Button.builder(Component.literal("Back"), button -> closeToParent())
                    .bounds((width - backWidth) / 2, bottomY, backWidth, 20)
                    .build());
        }
        if (totalPages > 1) {
            int navY = bottomY - 24;
            int navWidth = Math.min(90, (panelWidth - 8) / 2);
            addRenderableWidget(Button.builder(Component.literal("Previous"), button -> {
                        page = Math.max(0, page - 1);
                        rebuildWidgets();
                    })
                    .bounds(x, navY, navWidth, 20)
                    .build()).active = page > 0;
            addRenderableWidget(Button.builder(Component.literal("Next"), button -> {
                        page++;
                        rebuildWidgets();
                    })
                    .bounds(x + panelWidth - navWidth, navY, navWidth, 20)
                    .build()).active = page < totalPages - 1;
        }

        if (mapClient.isConfigured() && !initialRequestStarted && worldError.isEmpty()) {
            initialRequestStarted = true;
            startWorldsRequest();
        }
    }

    private void retryWorlds() {
        loading = true;
        worldError = "";
        rebuildWidgets();
        if (mapClient.isConfigured()) {
            startWorldsRequest();
        }
    }

    private void startWorldsRequest() {
        loading = true;
        mapClient.requestWorlds(result -> {
            if (minecraft.gui.screen() != this) {
                return;
            }
            worlds = mergeWorlds(result);
            loading = false;
            worldError = "";
            rebuildWidgets();
        }, message -> {
            if (minecraft.gui.screen() != this) {
                return;
            }
            loading = false;
            worldError = message == null || message.isBlank() ? "Could not load map worlds." : message;
            rebuildWidgets();
        });
    }

    private int panelWidth() {
        return Math.min(420, Math.max(180, width - 24));
    }

    private int maxRows() {
        return Math.max(1, (height - TOP - RESERVED_BOTTOM - 4) / ROW_HEIGHT);
    }

    private List<MapApiClient.WorldSummary> mergeWorlds(List<MapApiClient.WorldSummary> fromServer) {
        LinkedHashMap<String, MapApiClient.WorldSummary> byWorld = new LinkedHashMap<>();
        String currentWorld = mapClient.currentWorldKey();
        if (!currentWorld.isEmpty()) {
            byWorld.put(currentWorld, new MapApiClient.WorldSummary(currentWorld, List.of()));
        }
        if (fromServer != null) {
            for (MapApiClient.WorldSummary summary : fromServer) {
                if (summary != null && summary.world() != null && !summary.world().isEmpty()) {
                    byWorld.put(summary.world(), summary);
                }
            }
        }
        if (!selectedWorld.isEmpty() && !byWorld.containsKey(selectedWorld)) {
            byWorld.put(selectedWorld, new MapApiClient.WorldSummary(selectedWorld, List.of()));
        }
        return new ArrayList<>(byWorld.values());
    }

    private void choose(String world) {
        parent.selectWorld(world);
        closeToParent();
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
        graphics.fill(0, 0, width, height, 0xE60B1016);
        graphics.fill(0, 0, width, 30, 0xE6121820);
        graphics.fill(0, 29, width, 30, 0x33FFFFFF);
        graphics.centeredText(font, Component.literal("Choose a world on this map server"),
                width / 2, 10, 0xFFFFFFFF);
        if (worlds.isEmpty()) {
            graphics.centeredText(font, Component.literal("No worlds available yet"),
                    width / 2, TOP + 24, 0xFFAAB4BE);
        }
        int panelWidth = panelWidth();
        int maxRows = maxRows();
        int totalPages = Math.max(1, (worlds.size() + maxRows - 1) / maxRows);
        if (!worldError.isEmpty()) {
            String message = MapRenderUtil.fitText(font, "Could not load worlds: " + worldError, width - 16);
            graphics.centeredText(font, Component.literal(message), width / 2, height - 44, 0xFFFF9C9C);
        } else if (loading) {
            graphics.centeredText(font, Component.literal("Loading worlds..."),
                    width / 2, height - 44, 0xFF8FD1FF);
        } else if (totalPages > 1) {
            graphics.centeredText(font, Component.literal("Page " + (page + 1) + " / " + totalPages),
                    width / 2, height - 44, 0xFFAAB4BE);
        }
        super.extractRenderState(graphics);
    }
}
