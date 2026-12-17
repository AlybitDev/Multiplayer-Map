package dev.alybit.multiplayermap.client;

import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TilePngValidationTest {
    private static byte[] fakePng(int width, int height) {
        byte[] png = new byte[40];
        byte[] signature = {(byte) 0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a};
        System.arraycopy(signature, 0, png, 0, 8);
        byte[] ihdr = "IHDR".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(ihdr, 0, png, 12, 4);
        png[16] = (byte) (width >>> 24);
        png[17] = (byte) (width >>> 16);
        png[18] = (byte) (width >>> 8);
        png[19] = (byte) width;
        png[20] = (byte) (height >>> 24);
        png[21] = (byte) (height >>> 16);
        png[22] = (byte) (height >>> 8);
        png[23] = (byte) height;
        return png;
    }

    @Test
    void acceptsValidHeaderWithTileDimensions() {
        assertDoesNotThrow(() -> TileTextureManager.validateTilePng(fakePng(256, 256)));
    }

    @Test
    void rejectsWrongSignatureChunkTypeDimensionsAndTruncatedData() {
        byte[] wrongSignature = fakePng(256, 256);
        wrongSignature[1] = 0;
        assertThrows(MapApiClient.ApiException.class, () -> TileTextureManager.validateTilePng(wrongSignature));

        byte[] wrongChunk = fakePng(256, 256);
        wrongChunk[12] = 'X';
        assertThrows(MapApiClient.ApiException.class, () -> TileTextureManager.validateTilePng(wrongChunk));

        assertThrows(MapApiClient.ApiException.class, () -> TileTextureManager.validateTilePng(fakePng(512, 256)));
        assertThrows(MapApiClient.ApiException.class, () -> TileTextureManager.validateTilePng(fakePng(256, 255)));
        assertThrows(MapApiClient.ApiException.class, () -> TileTextureManager.validateTilePng(fakePng(0, 0)));
        assertThrows(MapApiClient.ApiException.class, () -> TileTextureManager.validateTilePng(new byte[10]));
        assertThrows(MapApiClient.ApiException.class, () -> TileTextureManager.validateTilePng(null));
        MapApiClient.ApiException error = assertThrows(MapApiClient.ApiException.class,
                () -> TileTextureManager.validateTilePng(fakePng(512, 512)));
        assertTrue(error.getMessage().contains("dimensions"));
    }

    private static byte[] realPng(int width, int height) throws Exception {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        image.setRGB(0, 0, 0xff336699);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, "png", out);
        return out.toByteArray();
    }

    @Test
    void fullDecodeAcceptsValidTileAndRejectsMalformedReplacement() throws Exception {
        byte[] valid = realPng(256, 256);
        assertDoesNotThrow(() -> TileTextureManager.validateTileImage(valid));

        // Header looks valid (so validateTilePng passes), but the pixel data is truncated.
        byte[] truncated = Arrays.copyOf(valid, valid.length / 2);
        assertDoesNotThrow(() -> TileTextureManager.validateTilePng(truncated));
        assertThrows(MapApiClient.ApiException.class, () -> TileTextureManager.validateTileImage(truncated));

        // Valid PNG encoding, wrong dimensions.
        byte[] wrongSize = realPng(64, 64);
        assertThrows(MapApiClient.ApiException.class, () -> TileTextureManager.validateTileImage(wrongSize));

        // Valid header claiming 256x256 but not actually PNG image data.
        assertThrows(MapApiClient.ApiException.class, () -> TileTextureManager.validateTileImage(fakePng(256, 256)));
        assertThrows(MapApiClient.ApiException.class, () -> TileTextureManager.validateTileImage(null));
    }
}
