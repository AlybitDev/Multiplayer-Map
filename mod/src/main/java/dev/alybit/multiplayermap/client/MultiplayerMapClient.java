package dev.alybit.multiplayermap.client;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingContext;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.Identifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;

/**
 * Client entrypoint. Registers key mappings (rebindable in vanilla Controls), the HUD
 * minimap and the per-tick map sync loop.
 */
public final class MultiplayerMapClient implements ClientModInitializer {
    public static final String MOD_ID = "multiplayermap";
    private static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    private static MapClient mapClient;
    private static KeyMapping openMapKey;
    private static KeyMapping moveMinimapKey;

    @Override
    public void onInitializeClient() {
        Path configPath = MapConfig.defaultPath();
        MapConfig config = MapConfig.load(configPath);
        mapClient = new MapClient(config, configPath);

        KeyMapping.Category category = KeyMapping.Category.register(
                Identifier.fromNamespaceAndPath(MOD_ID, "main"));
        openMapKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.multiplayermap.open_map",
                InputConstants.Type.KEYBOARD,
                InputConstants.KEY_M,
                category), KeyMappingContext.IN_GAME);
        moveMinimapKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.multiplayermap.move_minimap",
                InputConstants.Type.KEYBOARD,
                InputConstants.KEY_N,
                category), KeyMappingContext.IN_GAME);

        ClientTickEvents.END_CLIENT_TICK.register(this::onEndClientTick);
        HudElementRegistry.addLast(
                Identifier.fromNamespaceAndPath(MOD_ID, "minimap"),
                new MinimapHud(mapClient));

        LOGGER.info("Multiplayer Map ready. Config: {}", configPath.toAbsolutePath());
    }

    private void onEndClientTick(Minecraft minecraft) {
        MapClient client = mapClient;
        if (client == null) {
            return;
        }
        client.tick(minecraft);

        while (openMapKey.consumeClick()) {
            if (minecraft.player != null && minecraft.level != null && minecraft.gui.screen() == null) {
                minecraft.gui.setScreen(new MapScreen(client));
            }
        }
        while (moveMinimapKey.consumeClick()) {
            if (minecraft.player != null && minecraft.level != null && minecraft.gui.screen() == null) {
                minecraft.gui.setScreen(new MinimapLayoutScreen(client, null));
            }
        }
    }

    public static MapClient mapClient() {
        return mapClient;
    }
}
