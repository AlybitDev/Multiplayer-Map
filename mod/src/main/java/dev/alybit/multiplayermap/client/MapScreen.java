package dev.alybit.multiplayermap.client;

import com.mojang.blaze3d.platform.InputConstants;
import dev.alybit.multiplayermap.common.MapMath;
import dev.alybit.multiplayermap.common.Protocol;
import dev.alybit.multiplayermap.common.ViewportMath;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.renderer.texture.TextureHandle;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.util.FormattedCharSequence;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;

/**
 * Full-screen shared world map. Pan by dragging or with WASD/arrow keys, zoom with the
 * mouse wheel, switch dimensions with the dimension button, and pick another world on the
 * same map server with the world button. Opens on the player's current world and dimension.
 */
public final class MapScreen extends Screen {
    private static final double WORLD_LIMIT = 30_000_000.0;
    private static final double PAN_STEP_PIXELS = 72.0;
    private static final String DEFAULT_DIMENSION = "minecraft:overworld";
    static final String OFFLINE_NOTICE = "Map server offline - showing cached tiles (not up to date)";
    static final String STALE_NOTICE = "Showing cached map tiles (not up to date)";

    private final MapClient mapClient;

    private double centerX;
    private double centerZ;
    private double pixelsPerBlock = 1.0;
    private String selectedWorld = "";
    private String selectedDimension = "";
    private boolean centeredOnPlayer;
    private int topButtonWidth = 80;

    private boolean draggingMap;
    private double dragLastX;
    private double dragLastY;

    private final List<MapApiClient.MetaDimension> serverDimensions = new ArrayList<>();
    private final List<String> dimensionChoices = new ArrayList<>();
    private final List<MapApiClient.WorldSummary> serverWorlds = new ArrayList<>();
    private Button worldButton;
    private Button dimensionButton;
    private int metaTicks;
    private long observedGeneration = -1L;
    private long dimensionRequestSerial;
    private long worldRequestSerial;

    public MapScreen(MapClient mapClient) {
        super(Component.literal("Multiplayer Map"));
        this.mapClient = mapClient;
    }

    @Override
    protected void init() {
        long generation = mapClient.generation();
        boolean generationChanged = observedGeneration != generation;
        if (generationChanged) {
            // First open or the Settings screen changed the map server/config: drop any selected
            // world/catalog from the old server and re-establish the player's current world.
            observedGeneration = generation;
            serverWorlds.clear();
            serverDimensions.clear();
            dimensionRequestSerial++;
            worldRequestSerial++;
        }
        selectedWorld = initialWorldSelection(generationChanged, mapClient.currentWorldKey(), selectedWorld);
        if (selectedDimension.isEmpty() || generationChanged) {
            selectedDimension = defaultDimension(mapClient.currentDimensionKey());
        }
        if (!centeredOnPlayer && minecraft.player != null) {
            centerX = minecraft.player.getX();
            centerZ = minecraft.player.getZ();
            centeredOnPlayer = true;
        }

        rebuildDimensionChoices();

        int gap = 4;
        int count = 6;
        int available = Math.max(count * 44, this.width - 16);
        int buttonWidth = Math.min(112, (available - gap * (count - 1)) / count);
        int totalWidth = buttonWidth * count + gap * (count - 1);
        int startX = Math.max(4, (this.width - totalWidth) / 2);
        int y = 7;
        int x = startX;
        topButtonWidth = buttonWidth;

        addRenderableWidget(Button.builder(Component.literal("Settings"), button -> minecraft.gui.setScreen(new MapConfigScreen(this, mapClient)))
                .bounds(x, y, buttonWidth, 20)
                .tooltip(Component.literal("Map server URL, password and display options"))
                .build());
        x += buttonWidth + gap;

        addRenderableWidget(Button.builder(Component.literal("Minimap"), button -> minecraft.gui.setScreen(new MinimapLayoutScreen(mapClient, this)))
                .bounds(x, y, buttonWidth, 20)
                .tooltip(Component.literal("Drag the minimap to a new position on the HUD"))
                .build());
        x += buttonWidth + gap;

        addRenderableWidget(Button.builder(Component.literal("Center"), button -> centerOnPlayer())
                .bounds(x, y, buttonWidth, 20)
                .tooltip(Component.literal("Jump to your player in your current world and dimension"))
                .build());
        x += buttonWidth + gap;

        worldButton = Button.builder(Component.literal(worldButtonLabel()), button -> openWorldPicker())
                .bounds(x, y, buttonWidth, 20)
                .tooltip(Component.literal("Choose which world map to view on the server"))
                .build();
        addRenderableWidget(worldButton);
        x += buttonWidth + gap;

        dimensionButton = Button.builder(Component.literal(buttonDimensionLabel()), button -> cycleDimension())
                .bounds(x, y, buttonWidth, 20)
                .tooltip(Component.literal("Click to cycle through dimensions known on the map server for this world"))
                .build();
        addRenderableWidget(dimensionButton);
        x += buttonWidth + gap;

        addRenderableWidget(Button.builder(Component.literal("Refresh"), button -> {
                    mapClient.tiles().markAllForRefresh();
                    mapClient.overviews().markAllForRefresh();
                    requestDimensions();
                    requestWorlds();
                })
                .bounds(x, y, buttonWidth, 20)
                .tooltip(Component.literal("Re-check visible map tiles, worlds and dimensions on the server"))
                .build());

        // Returning from a child screen must not leave a button focused (and its tooltip
        // floating over the map).
        clearFocus();
        requestDimensions();
        requestWorlds();
    }

    static String defaultDimension(String currentDimension) {
        return currentDimension == null || currentDimension.isEmpty() ? DEFAULT_DIMENSION : currentDimension;
    }

    /**
     * Picks the dimension to show after metadata arrives. The player's current dimension is the
     * default for the current world (even before it has uploaded chunks), while an explicit
     * uploaded dimension the user cycled to is preserved. For other worlds the preferred
     * dimension is used if available, otherwise overworld/first available.
     */
    static String chooseDimension(boolean viewingCurrentWorld, String currentDimension,
                                  String selectedDimension, List<String> serverDimensions) {
        String current = currentDimension == null ? "" : currentDimension;
        String selected = selectedDimension == null ? "" : selectedDimension;
        if (viewingCurrentWorld && !current.isEmpty()
                && (selected.isEmpty() || selected.equals(current) || !serverDimensions.contains(selected))) {
            if (selected.isEmpty() || !serverDimensions.contains(selected)) {
                return current;
            }
        }
        if (!selected.isEmpty() && (serverDimensions.contains(selected)
                || (viewingCurrentWorld && selected.equals(current)))) {
            return selected;
        }
        if (!selected.isEmpty() && serverDimensions.isEmpty() && !viewingCurrentWorld) {
            return selected;
        }
        if (serverDimensions.contains(DEFAULT_DIMENSION)) {
            return DEFAULT_DIMENSION;
        }
        if (!serverDimensions.isEmpty()) {
            return serverDimensions.get(0);
        }
        if (!current.isEmpty() && viewingCurrentWorld) {
            return current;
        }
        return selected.isEmpty() ? DEFAULT_DIMENSION : selected;
    }

    record DimensionSelection(String world, String dimension) {
    }

    static String initialWorldSelection(boolean generationChanged, String currentWorld, String selectedWorld) {
        String current = currentWorld == null ? "" : currentWorld;
        if (generationChanged || selectedWorld == null || selectedWorld.isEmpty()) {
            return current;
        }
        return selectedWorld;
    }

    static boolean isCurrentDimensionResponse(long requestSerial, long latestSerial,
                                               String requestedWorld, String selectedWorld) {
        return requestSerial == latestSerial
                && requestedWorld != null && requestedWorld.equals(selectedWorld);
    }

    static boolean isCurrentWorldsResponse(long requestSerial, long latestSerial) {
        return requestSerial == latestSerial;
    }

    /**
     * Applies a dimension response only when it belongs to the latest request and current
     * selection. Returns {@code null} for superseded responses so they cannot overwrite newer
     * metadata or undo a dimension choice made after the newer response arrived.
     */
    static DimensionSelection acceptDimensionResponse(long requestSerial, long latestSerial,
                                                       String requestedWorld, String selectedWorld,
                                                       boolean viewingCurrentWorld, String currentDimension,
                                                       String selectedDimension, List<String> serverDimensions) {
        if (!isCurrentDimensionResponse(requestSerial, latestSerial, requestedWorld, selectedWorld)) {
            return null;
        }
        return new DimensionSelection(selectedWorld,
                chooseDimension(viewingCurrentWorld, currentDimension, selectedDimension, serverDimensions));
    }

    static String friendlyWorldName(String world) {
        if (world == null) {
            return "";
        }
        String value = world;
        if (value.length() > 17) {
            String suffix = value.substring(value.length() - 17);
            if (suffix.charAt(0) == '-' && suffix.substring(1).matches("[0-9a-f]{16}")) {
                value = value.substring(0, value.length() - 17);
            }
        }
        return value.isEmpty() ? world : value;
    }

    private String worldButtonLabel() {
        String name = friendlyWorldName(selectedWorld);
        if (name.isEmpty()) {
            return "World";
        }
        int maxWidth = Math.max(20, topButtonWidth - 8);
        if (font != null && font.width(name) > maxWidth) {
            String suffix = "...";
            int end = name.length();
            while (end > 1 && font.width(name.substring(0, end) + suffix) > maxWidth) {
                end--;
            }
            name = name.substring(0, end) + suffix;
        }
        return name;
    }

    private void updateWidgetLabels() {
        if (worldButton != null) {
            worldButton.setMessage(Component.literal(worldButtonLabel()));
        }
        if (dimensionButton != null) {
            dimensionButton.setMessage(Component.literal(buttonDimensionLabel()));
        }
    }

    private void openWorldPicker() {
        LinkedHashMap<String, MapApiClient.WorldSummary> byWorld = new LinkedHashMap<>();
        String currentWorld = mapClient.currentWorldKey();
        if (!currentWorld.isEmpty()) {
            byWorld.put(currentWorld, new MapApiClient.WorldSummary(currentWorld, List.of()));
        }
        for (MapApiClient.WorldSummary summary : serverWorlds) {
            if (summary.world() != null && !summary.world().isEmpty()) {
                byWorld.put(summary.world(), summary);
            }
        }
        if (!selectedWorld.isEmpty() && !byWorld.containsKey(selectedWorld)) {
            byWorld.put(selectedWorld, new MapApiClient.WorldSummary(selectedWorld, List.of()));
        }
        minecraft.gui.setScreen(new WorldPickerScreen(this, mapClient, List.copyOf(byWorld.values()), selectedWorld));
    }

    /** Called by the world picker before returning to the map screen. */
    void selectWorld(String world) {
        if (world == null || world.isEmpty() || world.equals(selectedWorld)) {
            return;
        }
        selectedWorld = world;
        String currentWorld = mapClient.currentWorldKey();
        String currentDimension = mapClient.currentDimensionKey();
        if (world.equals(currentWorld) && !currentDimension.isEmpty()) {
            selectedDimension = currentDimension;
        } else if (!currentDimension.isEmpty()) {
            // Prefer the player's current dimension if the chosen world has it uploaded; the
            // metadata callback falls back to overworld/first available otherwise.
            selectedDimension = currentDimension;
        }
        serverDimensions.clear();
        rebuildDimensionChoices();
        updateWidgetLabels();
        if (minecraft.gui.screen() == this) {
            requestDimensions();
            requestWorlds();
        }
    }

    private void requestWorlds() {
        if (!mapClient.isConfigured()) {
            return;
        }
        final long requestSerial = ++worldRequestSerial;
        mapClient.requestWorlds(worlds -> {
            if (minecraft.gui.screen() != this || !isCurrentWorldsResponse(requestSerial, worldRequestSerial)) {
                return;
            }
            serverWorlds.clear();
            serverWorlds.addAll(worlds);
            updateWidgetLabels();
        });
    }

    private void requestDimensions() {
        if (!mapClient.isConfigured() || selectedWorld.isEmpty()) {
            return;
        }
        final String requestedWorld = selectedWorld;
        final long requestSerial = ++dimensionRequestSerial;
        mapClient.requestDimensions(requestedWorld, dimensions -> {
            if (minecraft.gui.screen() != this) {
                return;
            }
            List<String> uploaded = new ArrayList<>(dimensions.size());
            for (MapApiClient.MetaDimension dimension : dimensions) {
                uploaded.add(dimension.dimension());
            }
            DimensionSelection accepted = acceptDimensionResponse(requestSerial, dimensionRequestSerial,
                    requestedWorld, selectedWorld, selectedWorld.equals(mapClient.currentWorldKey()),
                    mapClient.currentDimensionKey(), selectedDimension, uploaded);
            if (accepted == null) {
                return;
            }
            serverDimensions.clear();
            serverDimensions.addAll(dimensions);
            selectedDimension = accepted.dimension();
            rebuildDimensionChoices();
            updateWidgetLabels();
        });
    }

    private void rebuildDimensionChoices() {
        LinkedHashSet<String> choices = new LinkedHashSet<>();
        if (selectedWorld.equals(mapClient.currentWorldKey())) {
            String current = mapClient.currentDimensionKey();
            if (!current.isEmpty()) {
                choices.add(current);
            }
        }
        if (!selectedDimension.isEmpty()) {
            choices.add(selectedDimension);
        }
        for (MapApiClient.MetaDimension dimension : serverDimensions) {
            choices.add(dimension.dimension());
        }
        dimensionChoices.clear();
        dimensionChoices.addAll(choices);
    }

    private String buttonDimensionLabel() {
        return MapRenderUtil.dimensionShortName(selectedDimension);
    }

    private void cycleDimension() {
        if (dimensionChoices.isEmpty()) {
            rebuildDimensionChoices();
        }
        if (dimensionChoices.isEmpty()) {
            return;
        }
        int index = dimensionChoices.indexOf(selectedDimension);
        int next = (index + 1) % dimensionChoices.size();
        selectedDimension = dimensionChoices.get(next);
        if (dimensionButton != null) {
            dimensionButton.setMessage(Component.literal(buttonDimensionLabel()));
        }
    }

    private void centerOnPlayer() {
        if (minecraft.player == null) {
            centerX = 0.0;
            centerZ = 0.0;
            return;
        }
        centerX = minecraft.player.getX();
        centerZ = minecraft.player.getZ();
        boolean changed = false;
        String currentWorld = mapClient.currentWorldKey();
        String currentDimension = mapClient.currentDimensionKey();
        if (!currentWorld.isEmpty() && !currentWorld.equals(selectedWorld)) {
            selectedWorld = currentWorld;
            changed = true;
        }
        if (!currentDimension.isEmpty() && !currentDimension.equals(selectedDimension)) {
            selectedDimension = currentDimension;
            changed = true;
        }
        if (changed) {
            serverDimensions.clear();
        }
        rebuildDimensionChoices();
        updateWidgetLabels();
        if (changed) {
            requestDimensions();
            requestWorlds();
        }
    }

    @Override
    public void tick() {
        super.tick();
        metaTicks++;
        if (metaTicks >= 200) {
            metaTicks = 0;
            requestDimensions();
            requestWorlds();
        }
    }

    @Override
    public boolean mouseClicked(net.minecraft.client.input.MouseButtonEvent event, boolean doubleClick) {
        if (super.mouseClicked(event, doubleClick)) {
            return true;
        }
        if (event.isLeftMouse()) {
            draggingMap = true;
            dragLastX = event.x();
            dragLastY = event.y();
            return true;
        }
        return false;
    }

    @Override
    public boolean mouseDragged(net.minecraft.client.input.MouseButtonEvent event, double dragX, double dragY) {
        if (draggingMap && event.isLeftMouse()) {
            double dx = event.x() - dragLastX;
            double dy = event.y() - dragLastY;
            dragLastX = event.x();
            dragLastY = event.y();
            centerX -= dx / pixelsPerBlock;
            centerZ -= dy / pixelsPerBlock;
            clampCenter();
            return true;
        }
        return super.mouseDragged(event, dragX, dragY);
    }

    @Override
    public boolean mouseReleased(net.minecraft.client.input.MouseButtonEvent event) {
        if (draggingMap) {
            draggingMap = false;
            return true;
        }
        return super.mouseReleased(event);
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        if (super.mouseScrolled(mouseX, mouseY, scrollX, scrollY)) {
            return true;
        }
        if (scrollY != 0.0) {
            zoomAt(mouseX, mouseY, scrollY > 0.0 ? 1.25 : 1.0 / 1.25);
            return true;
        }
        return false;
    }

    private void zoomAt(double mouseX, double mouseY, double factor) {
        double blockX = ViewportMath.screenToBlockX(mouseX, width / 2.0, centerX, pixelsPerBlock);
        double blockZ = ViewportMath.screenToBlockZ(mouseY, height / 2.0, centerZ, pixelsPerBlock);
        double newZoom = ViewportMath.clampZoom(pixelsPerBlock * factor);
        if (newZoom == pixelsPerBlock) {
            return;
        }
        pixelsPerBlock = newZoom;
        centerX = blockX - (mouseX - width / 2.0) / pixelsPerBlock;
        centerZ = blockZ - (mouseY - height / 2.0) / pixelsPerBlock;
        clampCenter();
    }

    private void clampCenter() {
        centerX = Math.max(-WORLD_LIMIT, Math.min(WORLD_LIMIT, centerX));
        centerZ = Math.max(-WORLD_LIMIT, Math.min(WORLD_LIMIT, centerZ));
    }

    @Override
    public boolean keyPressed(net.minecraft.client.input.KeyEvent event) {
        if (super.keyPressed(event)) {
            return true;
        }
        double dx = 0.0;
        double dz = 0.0;
        switch (event.key()) {
            case InputConstants.KEY_W, InputConstants.KEY_UP -> dz = -1.0;
            case InputConstants.KEY_S, InputConstants.KEY_DOWN -> dz = 1.0;
            case InputConstants.KEY_A, InputConstants.KEY_LEFT -> dx = -1.0;
            case InputConstants.KEY_D, InputConstants.KEY_RIGHT -> dx = 1.0;
            case InputConstants.KEY_EQUALS, InputConstants.KEY_ADD -> {
                zoomAt(width / 2.0, height / 2.0, 1.25);
                return true;
            }
            case InputConstants.KEY_MINUS -> {
                zoomAt(width / 2.0, height / 2.0, 1.0 / 1.25);
                return true;
            }
            default -> {
                return false;
            }
        }
        centerX += dx * PAN_STEP_PIXELS / pixelsPerBlock;
        centerZ += dz * PAN_STEP_PIXELS / pixelsPerBlock;
        clampCenter();
        return true;
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics) {
        final int topBarHeight = 34;
        final int bottomBarHeight = 20;
        long now = System.currentTimeMillis();

        graphics.fill(0, 0, width, height, 0xFF0B1016);
        boolean showingStale = drawTiles(graphics, topBarHeight, bottomBarHeight, now);
        drawPlayerMarker(graphics, topBarHeight, bottomBarHeight);

        // Translucent chrome bars.
        graphics.fill(0, 0, width, topBarHeight, 0xE6121820);
        graphics.fill(0, topBarHeight - 1, width, topBarHeight, 0x33FFFFFF);
        graphics.fill(0, height - bottomBarHeight, width, height, 0xE6121820);
        graphics.fill(0, height - bottomBarHeight, width, height - bottomBarHeight + 1, 0x33FFFFFF);

        drawBottomBar(graphics, bottomBarHeight);
        drawNotices(graphics, topBarHeight, bottomBarHeight, showingStale);

        super.extractRenderState(graphics);
    }

    private boolean drawTiles(GuiGraphicsExtractor graphics, int topBarHeight, int bottomBarHeight, long now) {
        if (!mapClient.isConfigured() || selectedWorld.isEmpty() || selectedDimension.isEmpty()) {
            return false;
        }
        if (ViewportMath.shouldUseOverview(pixelsPerBlock, width, height)) {
            return drawOverview(graphics, now);
        }
        double halfWidthBlocks = width / 2.0 / pixelsPerBlock + Protocol.TILE_PIXELS;
        double halfHeightBlocks = height / 2.0 / pixelsPerBlock + Protocol.TILE_PIXELS;
        int minRx = ViewportMath.minRegionForBlock(centerX - halfWidthBlocks);
        int maxRx = ViewportMath.maxRegionForBlock(centerX + halfWidthBlocks);
        int minRz = ViewportMath.minRegionForBlock(centerZ - halfHeightBlocks);
        int maxRz = ViewportMath.maxRegionForBlock(centerZ + halfHeightBlocks);
        double tilePixels = Protocol.TILE_PIXELS * pixelsPerBlock;
        boolean showingStale = false;

        for (int rz = minRz; rz <= maxRz; rz++) {
            for (int rx = minRx; rx <= maxRx; rx++) {
                if (!MapMath.isValidRegion(rx, rz)) {
                    continue;
                }
                double x0 = ViewportMath.blockToScreenX(MapMath.regionToBlock(rx), width / 2.0, centerX, pixelsPerBlock);
                double y0 = ViewportMath.blockToScreenZ(MapMath.regionToBlock(rz), height / 2.0, centerZ, pixelsPerBlock);
                double x1 = x0 + tilePixels;
                double y1 = y0 + tilePixels;
                if (x1 < 0 || y1 < topBarHeight || x0 > width || y0 > height - bottomBarHeight) {
                    continue;
                }
                TileTextureManager.TileKey key =
                        new TileTextureManager.TileKey(selectedWorld, selectedDimension, rx, rz);
                Identifier texture = mapClient.tiles().textureFor(key, now);
                if (texture == null) {
                    continue;
                }
                showingStale |= mapClient.tiles().isStale(key);
                TextureHandle handle = minecraft.getTextureManager().getTexture(texture);
                graphics.blit(handle.textureView(), handle.sampler(),
                        (int) Math.round(x0), (int) Math.round(y0),
                        (int) Math.round(x1), (int) Math.round(y1),
                        0.0F, 1.0F, 0.0F, 1.0F);
            }
        }
        return showingStale;
    }

    private boolean drawOverview(GuiGraphicsExtractor graphics, long now) {
        OverviewTextureManager.OverviewTexture overview = mapClient.overviews().textureFor(
                selectedWorld, selectedDimension, now);
        if (overview == null) {
            return false;
        }
        double x0 = ViewportMath.blockToScreenX(overview.minX(), width / 2.0, centerX, pixelsPerBlock);
        double z0 = ViewportMath.blockToScreenZ(overview.minZ(), height / 2.0, centerZ, pixelsPerBlock);
        double x1 = ViewportMath.blockToScreenX(overview.maxX(), width / 2.0, centerX, pixelsPerBlock);
        double z1 = ViewportMath.blockToScreenZ(overview.maxZ(), height / 2.0, centerZ, pixelsPerBlock);
        if (x1 <= 0 || z1 <= 0 || x0 >= width || z0 >= height) {
            return false;
        }
        TextureHandle handle = minecraft.getTextureManager().getTexture(overview.textureId());
        graphics.blit(handle.textureView(), handle.sampler(),
                (int) Math.round(x0), (int) Math.round(z0),
                (int) Math.round(x1), (int) Math.round(z1),
                0.0F, 1.0F, 0.0F, 1.0F);
        return mapClient.overviews().isStale(selectedWorld, selectedDimension);
    }

    private void drawPlayerMarker(GuiGraphicsExtractor graphics, int topBarHeight, int bottomBarHeight) {
        if (minecraft.player == null) {
            return;
        }
        if (!selectedWorld.equals(mapClient.currentWorldKey())
                || !selectedDimension.equals(mapClient.currentDimensionKey())) {
            return;
        }
        double screenX = ViewportMath.blockToScreenX(minecraft.player.getX(), width / 2.0, centerX, pixelsPerBlock);
        double screenY = ViewportMath.blockToScreenZ(minecraft.player.getZ(), height / 2.0, centerZ, pixelsPerBlock);
        boolean clamped = false;
        float minX = 14.0F;
        float maxX = width - 14.0F;
        float minY = topBarHeight + 14.0F;
        float maxY = height - bottomBarHeight - 14.0F;
        if (screenX < minX || screenX > maxX || screenY < minY || screenY > maxY) {
            clamped = true;
        }
        float drawX = (float) Math.max(minX, Math.min(maxX, screenX));
        float drawY = (float) Math.max(minY, Math.min(maxY, screenY));
        if (clamped) {
            // A small dark disc-like backdrop makes the clamped arrow easy to spot at the edge.
            graphics.fill((int) drawX - 9, (int) drawY - 9, (int) drawX + 9, (int) drawY + 9, 0x990B1016);
            graphics.fill((int) drawX - 8, (int) drawY - 8, (int) drawX + 8, (int) drawY + 8, 0xCC2A3440);
        }
        MapRenderUtil.drawPlayerArrow(graphics, drawX, drawY, minecraft.player.getYRot());
    }

    private void drawBottomBar(GuiGraphicsExtractor graphics, int bottomBarHeight) {
        Font font = minecraft.font;
        int textY = height - 13;
        String left = String.format(Locale.ROOT, "X %.0f  Z %.0f  |  Chunk %d, %d  |  %s / %s  |  Zoom %s",
                centerX, centerZ,
                MapMath.blockToChunk((int) Math.floor(centerX)),
                MapMath.blockToChunk((int) Math.floor(centerZ)),
                selectedWorld.isEmpty() ? "World" : friendlyWorldName(selectedWorld),
                MapRenderUtil.dimensionShortName(selectedDimension), formatZoom(pixelsPerBlock));
        graphics.text(font, MapRenderUtil.fitText(font, left, width - 16), 8, textY, 0xFFD8E0E8, false);

        String hint = ViewportMath.shouldUseOverview(pixelsPerBlock, width, height)
                ? "Overview - zoom in for detailed tiles"
                : "Drag: pan  |  Scroll: zoom  |  WASD / arrows: move";
        int leftWidth = font.width(left);
        int hintWidth = font.width(hint);
        if (leftWidth + hintWidth + 36 < width) {
            graphics.text(font, hint, width - hintWidth - 8, textY, 0xFF8D9AA8, false);
        }
    }

    static String formatZoom(double pixelsPerBlock) {
        if (pixelsPerBlock >= 0.1) {
            return String.format(Locale.ROOT, "%.2fx", pixelsPerBlock);
        }
        if (pixelsPerBlock >= 0.01) {
            return String.format(Locale.ROOT, "%.3fx", pixelsPerBlock);
        }
        return String.format(Locale.ROOT, "%.4fx", pixelsPerBlock);
    }

    private void drawNotices(GuiGraphicsExtractor graphics, int topBarHeight, int bottomBarHeight,
                             boolean showingStale) {
        Font font = minecraft.font;
        if (!mapClient.isConfigured()) {
            drawSetupPanel(graphics, font);
            return;
        }

        String error = mapClient.lastError();
        if (mapClient.isMapServerOffline()) {
            drawNotice(graphics, font, topBarHeight, OFFLINE_NOTICE, 0xE63A2A14, 0xFFB07A2A, 0xFFFFDDA0);
        } else if (showingStale) {
            drawNotice(graphics, font, topBarHeight, STALE_NOTICE, 0xE63A2A14, 0xFFB07A2A, 0xFFFFDDA0);
        } else if (!error.isEmpty()) {
            drawNotice(graphics, font, topBarHeight, error, 0xE63A1D24, 0xFF8A3A45, 0xFFFFC4C4);
        } else if (!mapClient.config().uploadEnabled) {
            drawNotice(graphics, font, topBarHeight, "Uploads paused - showing the shared map read-only",
                    0xE61C2C40, 0xFF3F5E80, 0xFFCFE2FF);
        }
        if (draggingMap) {
            String hint = "Release to drop the map";
            int hintWidth = font.width(hint);
            graphics.text(font, hint, (width - hintWidth) / 2, height - bottomBarHeight - 14, 0xFF9AA8B8, false);
        }
    }

    private void drawNotice(GuiGraphicsExtractor graphics, Font font, int topBarHeight,
                            String message, int background, int border, int textColor) {
        String text = MapRenderUtil.fitText(font, message, width - 36);
        int boxWidth = font.width(text) + 16;
        int boxX = (width - boxWidth) / 2;
        int boxY = topBarHeight + 7;
        graphics.fill(boxX, boxY, boxX + boxWidth, boxY + 16, background);
        graphics.outline(boxX, boxY, boxWidth, 16, border);
        graphics.text(font, text, boxX + 8, boxY + 4, textColor, false);
    }

    private void drawSetupPanel(GuiGraphicsExtractor graphics, Font font) {
        int boxWidth = Math.min(400, width - 24);
        List<FormattedCharSequence> lines = font.split(
                Component.literal(mapClient.lastError()), Math.max(80, boxWidth - 24));
        int visibleLines = Math.min(3, lines.size());
        int boxHeight = 48 + visibleLines * (font.lineHeight + 2) + 14;
        int boxX = (width - boxWidth) / 2;
        int boxY = (height - boxHeight) / 2;
        graphics.fill(boxX + 3, boxY + 3, boxX + boxWidth + 3, boxY + boxHeight + 3, 0x66000000);
        graphics.fill(boxX, boxY, boxX + boxWidth, boxY + boxHeight, 0xF0141B24);
        graphics.outline(boxX, boxY, boxWidth, boxHeight, 0xFF3A4A5E);
        graphics.centeredText(font, Component.literal("Shared map not connected"), boxX + boxWidth / 2, boxY + 11, 0xFFFFFFFF);
        int textY = boxY + 27;
        for (int i = 0; i < visibleLines; i++) {
            int lineWidth = font.width(lines.get(i));
            graphics.text(font, lines.get(i), boxX + (boxWidth - lineWidth) / 2, textY, 0xFFD0D8E0, false);
            textY += font.lineHeight + 2;
        }
        String hint = "Click Settings above to configure the map server.";
        int hintWidth = font.width(hint);
        graphics.text(font, hint, boxX + (boxWidth - hintWidth) / 2, boxY + boxHeight - 16, 0xFF8FD1FF, false);
    }
}
