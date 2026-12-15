package dev.alybit.multiplayermap.common;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

public final class Hashing {
    private Hashing() {
    }

    private static final HexFormat HEX = HexFormat.of();

    public static byte[] sha256(byte[] input) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(input);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required by every Java runtime", e);
        }
    }

    public static byte[] sha256(String input) {
        return sha256(input.getBytes(StandardCharsets.UTF_8));
    }

    public static String sha256Hex(String input) {
        return HEX.formatHex(sha256(input));
    }

    public static String hex(byte[] bytes) {
        return HEX.formatHex(bytes);
    }

    public static byte[] unhex(String hex) {
        return HEX.parseHex(hex);
    }

    /**
     * Short content fingerprint for a 16x16 RGBA chunk. The first 8 bytes of SHA-256 give
     * a 64-bit identifier; it is used to notice that terrain changed, not for security.
     */
    public static byte[] chunkHash(byte[] pixels) {
        Validation.requireValidPixels(pixels);
        byte[] digest = sha256(pixels);
        byte[] shortHash = new byte[Protocol.HASH_BYTES];
        System.arraycopy(digest, 0, shortHash, 0, Protocol.HASH_BYTES);
        return shortHash;
    }

    public static String chunkHashHex(byte[] pixels) {
        return hex(chunkHash(pixels));
    }

    public static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        return MessageDigest.isEqual(
                a.getBytes(StandardCharsets.UTF_8),
                b.getBytes(StandardCharsets.UTF_8));
    }

    public static boolean constantTimeEquals(byte[] a, byte[] b) {
        if (a == null || b == null) {
            return false;
        }
        return MessageDigest.isEqual(a, b);
    }
}
