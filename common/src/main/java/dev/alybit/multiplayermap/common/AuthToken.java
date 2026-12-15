package dev.alybit.multiplayermap.common;

/**
 * The map-server password doubles as a bearer token. It travels in an HTTP header, so it
 * is restricted to printable ASCII without whitespace. This keeps client, server, curl
 * examples and the bundled web viewer consistent.
 */
public final class AuthToken {
    private AuthToken() {
    }

    public static final int MAX_PASSWORD_LENGTH = 256;

    public static boolean isValidPassword(String password) {
        if (password == null || password.isEmpty() || password.length() > MAX_PASSWORD_LENGTH) {
            return false;
        }
        for (int i = 0; i < password.length(); i++) {
            char c = password.charAt(i);
            if (c < 0x21 || c > 0x7e) {
                return false;
            }
        }
        return true;
    }
}
