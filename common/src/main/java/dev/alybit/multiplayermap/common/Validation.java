package dev.alybit.multiplayermap.common;

import java.util.regex.Pattern;

/**
 * Input validation for identifiers that originate from clients.
 */
public final class Validation {
    private Validation() {
    }

    private static final Pattern WORLD_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.-]{0,63}");
    private static final Pattern DIMENSION_ID = Pattern.compile("[a-z0-9_.-]+:[a-z0-9_./-]+");
    private static final Pattern HASH_HEX = Pattern.compile("[0-9a-f]{" + Protocol.HASH_HEX_LENGTH + "}");

    /**
     * World IDs are derived from the Minecraft server address (or singleplayer world name)
     * by the client. They become a Base64URL directory name on disk, and this check is an
     * additional line of defense against hostile input.
     */
    public static boolean isValidWorldId(String world) {
        return world != null && WORLD_ID.matcher(world).matches() && !world.contains("..");
    }

    /**
     * Accepts namespaced resource locations such as {@code minecraft:overworld}. A path may
     * contain slashes for custom dimensions; the server never uses this string as a path.
     */
    public static boolean isValidDimensionId(String dimension) {
        return dimension != null
                && dimension.length() <= 128
                && !dimension.contains("..")
                && !dimension.endsWith("/")
                && DIMENSION_ID.matcher(dimension).matches();
    }

    public static boolean isValidHashHex(String hash) {
        return hash != null && HASH_HEX.matcher(hash).matches();
    }

    public static void requireValidPixels(byte[] pixels) {
        if (pixels == null || pixels.length != Protocol.CHUNK_PIXEL_BYTES) {
            throw new IllegalArgumentException(
                    "Chunk pixel payload must be exactly " + Protocol.CHUNK_PIXEL_BYTES + " bytes");
        }
    }
}
