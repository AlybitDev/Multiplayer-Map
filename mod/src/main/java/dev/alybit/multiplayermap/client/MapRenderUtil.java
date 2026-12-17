package dev.alybit.multiplayermap.client;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.GuiPipeline;
import net.minecraft.resources.Identifier;

public final class MapRenderUtil {
    private MapRenderUtil() {
    }

    /** 16x16 marker that points south (down) at yaw 0; rotating by yaw orients it correctly. */
    public static final Identifier PLAYER_ARROW = Identifier.fromNamespaceAndPath(
            MultiplayerMapClient.MOD_ID, "textures/gui/player_arrow.png");

    public static void drawPlayerArrow(GuiGraphicsExtractor graphics, float centerX, float centerY, float yawDegrees) {
        graphics.pose().pushMatrix();
        graphics.pose().translate(centerX, centerY);
        graphics.pose().rotate((float) Math.toRadians(yawDegrees));
        graphics.blit(GuiPipeline.TEXTURED, PLAYER_ARROW, -8, -8, 0.0F, 0.0F, 16, 16, 16, 16);
        graphics.pose().popMatrix();
    }

    /** Short human-readable dimension label, e.g. "minecraft:the_nether" -&gt; "Nether". */
    public static String dimensionShortName(String dimensionId) {
        if (dimensionId == null || dimensionId.isEmpty()) {
            return "Map";
        }
        String path = dimensionId;
        int colon = path.indexOf(':');
        if (colon >= 0) {
            path = path.substring(colon + 1);
        }
        if (path.equals("overworld")) {
            return "Overworld";
        }
        if (path.equals("the_nether")) {
            return "Nether";
        }
        if (path.equals("the_end")) {
            return "End";
        }
        if (path.startsWith("the_")) {
            path = path.substring(4);
        }
        String pretty = path.replace('_', ' ').replace('/', ' ').trim();
        if (pretty.isEmpty()) {
            return "Map";
        }
        StringBuilder builder = new StringBuilder(pretty.length());
        boolean capitalize = true;
        for (int i = 0; i < pretty.length(); i++) {
            char c = pretty.charAt(i);
            if (capitalize && Character.isLetter(c)) {
                builder.append(Character.toUpperCase(c));
                capitalize = false;
            } else {
                builder.append(c);
                if (c == ' ') {
                    capitalize = true;
                }
            }
        }
        String result = builder.toString();
        return result.length() > 16 ? result.substring(0, 15) + "…" : result;
    }

    /** Truncates a string with an ellipsis so it fits a pixel width. */
    public static String fitText(net.minecraft.client.gui.Font font, String text, int maxWidth) {
        if (font.width(text) <= maxWidth) {
            return text;
        }
        String ellipsis = "...";
        int available = maxWidth - font.width(ellipsis);
        if (available <= 0) {
            return ellipsis;
        }
        int end = text.length();
        while (end > 0 && font.width(text.substring(0, end)) > available) {
            end--;
        }
        return text.substring(0, end) + ellipsis;
    }
}
