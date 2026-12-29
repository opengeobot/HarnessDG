package io.harnessdg.auth;

import io.harnessdg.auth.service.AuthService;
import io.harnessdg.common.exception.ApiError;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class AuthServiceTest {
    @Test
    void pkceS256MatchesRfc7636Vector() {
        String verifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk";
        String expected = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM";
        assertEquals(expected, AuthService.pkceS256(verifier));
    }

    @Test
    void sha256AndConstantEquals() {
        assertEquals(64, AuthService.sha256Hex("hello").length());
        assertTrue(AuthService.constantEquals("abc", "abc"));
        assertFalse(AuthService.constantEquals("abc", "abd"));
        assertFalse(AuthService.constantEquals("abc", null));
    }

    @Test
    void bcryptHashAndVerify() {
        AuthService svc = new AuthService(null, null);
        String hash = svc.hashPassword("SecurePass!2026");
        assertNotEquals("SecurePass!2026", hash);
        assertTrue(svc.matchesPassword("SecurePass!2026", hash));
        assertFalse(svc.matchesPassword("WrongPass!2026", hash));
        assertEquals(422, assertThrows(ApiError.class, () -> svc.validatePasswordStrength("short")).status);
        assertDoesNotThrow(() -> svc.validatePasswordStrength("long-enough-123"));
    }

    @Test
    void randomTokensAreUniqueAndUrlSafe() {
        String a = AuthService.randomToken(32);
        String b = AuthService.randomToken(32);
        assertNotEquals(a, b);
        assertTrue(a.matches("[A-Za-z0-9_-]{43}"));
    }

    @Test
    void allWorkspaceRolesContainsAllFourBusinessRoles() {
        assertEquals(4, AuthService.ALL_WORKSPACE_ROLES.size());
        assertTrue(AuthService.ALL_WORKSPACE_ROLES.containsAll(AuthService.WORKSPACE_ROLES));
    }
}
