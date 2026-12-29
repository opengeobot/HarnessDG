package io.harnessdg.auth;

import io.harnessdg.auth.service.AuthService;
import io.harnessdg.auth.web.RbacInterceptor;
import io.harnessdg.common.exception.ApiError;
import io.harnessdg.common.model.Principal;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RbacInterceptorTest {

    @Test
    void allowsV2V3AndMcpWhileBlockingLegacyPaths() {
        AuthService auth = mock(AuthService.class);
        Principal p = new Principal(1L, "u", "U", false, "SDK", UUID.randomUUID(), "", 1L,
                Set.of("dataset:read"), "USER", null, null, null, null);
        when(auth.resolveOAuthAccess("tok")).thenReturn(Optional.of(p));

        RbacInterceptor interceptor = new RbacInterceptor(auth);
        HttpServletResponse res = mock(HttpServletResponse.class);

        for (String uri : new String[]{"/api/v2/me", "/api/v3/workspaces/1/health/duckdb", "/api/v3/mcp"}) {
            HttpServletRequest req = mock(HttpServletRequest.class);
            when(req.getRequestURI()).thenReturn(uri);
            when(req.getHeader("Authorization")).thenReturn("Bearer tok");
            assertTrue(interceptor.preHandle(req, res, new Object()), "expected allowed: " + uri);
        }

        HttpServletRequest legacy = mock(HttpServletRequest.class);
        when(legacy.getRequestURI()).thenReturn("/api/datasets");
        ApiError err = assertThrows(ApiError.class, () -> interceptor.preHandle(legacy, res, new Object()));
        assertEquals(401, err.status);
        assertEquals("LEGACY_AUTH_DISABLED", err.code);
    }

    @Test
    void principalHasScopeIsFailClosed() {
        Principal restricted = new Principal(1L, "u", "U", true, "SDK", UUID.randomUUID(), "", 1L,
                Set.of("dataset:read"), "USER", null, null, null, null);
        assertTrue(restricted.hasScope("dataset:read"));
        assertFalse(restricted.hasScope("dataset:write"));

        Principal empty = new Principal(1L, "u", "U", false, "SDK", UUID.randomUUID(), "", 1L);
        assertFalse(empty.hasScope("dataset:read"));
    }

    @Test
    void shareAndContribTokensAreIsolatedToTheirUriPrefixes() {
        AuthService auth = mock(AuthService.class);
        Principal share = new Principal(0L, "share:abc", "Share", false, "SHARE", UUID.randomUUID(), "", 1L,
                Set.of("share:read"), "SHARE", 10L, 5L, 7L, null);
        Principal contrib = new Principal(0L, "contrib:xyz", "Contrib", false, "CONTRIB", UUID.randomUUID(), "", 1L,
                Set.of("contrib:upload"), "CONTRIB", 11L, 5L, null, 2L);
        when(auth.resolveAccessToken("hdg_shr_tok")).thenReturn(Optional.of(share));
        when(auth.resolveAccessToken("hdg_ctb_tok")).thenReturn(Optional.of(contrib));

        RbacInterceptor interceptor = new RbacInterceptor(auth);
        HttpServletResponse res = mock(HttpServletResponse.class);

        HttpServletRequest shareOk = mock(HttpServletRequest.class);
        when(shareOk.getRequestURI()).thenReturn("/api/v3/shares/sv_123/query");
        when(shareOk.getHeader("Authorization")).thenReturn("Bearer hdg_shr_tok");
        assertTrue(interceptor.preHandle(shareOk, res, new Object()));

        HttpServletRequest shareBad = mock(HttpServletRequest.class);
        when(shareBad.getRequestURI()).thenReturn("/api/v2/workspaces/1/datasets");
        when(shareBad.getHeader("Authorization")).thenReturn("Bearer hdg_shr_tok");
        assertEquals("SCOPE_DENIED", assertThrows(ApiError.class, () -> interceptor.preHandle(shareBad, res, new Object())).code);

        HttpServletRequest contribOk = mock(HttpServletRequest.class);
        when(contribOk.getRequestURI()).thenReturn("/api/v3/contrib/sessions");
        when(contribOk.getHeader("Authorization")).thenReturn("Bearer hdg_ctb_tok");
        assertTrue(interceptor.preHandle(contribOk, res, new Object()));

        HttpServletRequest contribBad = mock(HttpServletRequest.class);
        when(contribBad.getRequestURI()).thenReturn("/api/v3/workspaces/1/datasets/5/branches");
        when(contribBad.getHeader("Authorization")).thenReturn("Bearer hdg_ctb_tok");
        assertEquals("SCOPE_DENIED", assertThrows(ApiError.class, () -> interceptor.preHandle(contribBad, res, new Object())).code);
    }
}
