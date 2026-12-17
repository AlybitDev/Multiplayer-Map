package dev.alybit.multiplayermap.server;

import dev.alybit.multiplayermap.common.Hashing;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AuthServiceTest {
    @Test
    void tabContainingTokenIsRejectedEvenWhenDigestMatches() {
        AuthService withTabDigest = new AuthService(Hashing.sha256("tab\ttoken"));
        assertFalse(withTabDigest.isAuthorized("Bearer tab\ttoken"),
                "AuthService must reject a tab-containing token before comparing its digest");
    }

    @Test
    void printableTokenWithMatchingDigestIsAccepted() {
        AuthService printable = new AuthService(Hashing.sha256("tilde~ok"));
        assertTrue(printable.isAuthorized("Bearer tilde~ok"));
    }
}
