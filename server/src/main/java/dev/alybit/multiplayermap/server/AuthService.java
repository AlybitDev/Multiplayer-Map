package dev.alybit.multiplayermap.server;

import dev.alybit.multiplayermap.common.AuthToken;
import dev.alybit.multiplayermap.common.Hashing;

/**
 * Bearer-token authentication. The configured password itself is never stored by the
 * server; every incoming token is hashed and compared in constant time.
 */
public final class AuthService {
    private static final String BEARER_PREFIX = "bearer ";

    private final byte[] expectedTokenHash;

    public AuthService(byte[] expectedTokenHash) {
        if (expectedTokenHash == null || expectedTokenHash.length != 32) {
            throw new IllegalArgumentException("expectedTokenHash must be a SHA-256 digest");
        }
        this.expectedTokenHash = expectedTokenHash.clone();
    }

    /**
     * @param authorizationHeader value of the Authorization header, or {@code null}
     * @return true iff the header is a Bearer token whose SHA-256 equals the configured hash
     */
    public boolean isAuthorized(String authorizationHeader) {
        if (authorizationHeader == null) {
            return false;
        }
        String trimmed = authorizationHeader.trim();
        if (trimmed.length() <= BEARER_PREFIX.length()
                || !trimmed.regionMatches(true, 0, BEARER_PREFIX, 0, BEARER_PREFIX.length())) {
            return false;
        }
        String token = trimmed.substring(BEARER_PREFIX.length()).trim();
        // Enforce the same token format as plaintext configuration, the mod and the viewer,
        // even when the expected value came from a precomputed passwordSha256 digest.
        if (!AuthToken.isValidPassword(token)) {
            return false;
        }
        byte[] presentedHash = Hashing.sha256(token);
        return Hashing.constantTimeEquals(expectedTokenHash, presentedHash);
    }
}
