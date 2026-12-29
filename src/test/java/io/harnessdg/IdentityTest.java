package io.harnessdg;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import static org.junit.jupiter.api.Assertions.*;

class IdentityTest {
    private static final String T1 = "111111111111111111111111";
    private static final String T2 = "222222222222222222222222";
    private static final String T3 = "333333333333333333333333";
    private static final String VALID = "ed:editor:" + T1 + ",rv:reviewer:" + T2 + ",rd:reader:" + T3;

    @Test
    void parsesValidKeysAndAuthenticates() {
        Identity id = new Identity(VALID);
        for (var pair : new String[][]{{T1, "ed", "editor"}, {T2, "rv", "reviewer"}, {T3, "rd", "reader"}}) {
            MockHttpServletRequest req = new MockHttpServletRequest();
            MockHttpServletResponse res = new MockHttpServletResponse();
            req.addHeader("Authorization", "Bearer " + pair[0]);
            assertTrue(id.preHandle(req, res, new Object()));
            assertEquals("no-store", res.getHeader("Cache-Control"));
            assertEquals("nosniff", res.getHeader("X-Content-Type-Options"));
            Actor actor = (Actor) req.getAttribute("actor");
            assertEquals(pair[1], actor.name());
            assertEquals(pair[2], actor.role());
            assertEquals(pair[2].equals("reader"), actor.reader());
            assertDoesNotThrow(() -> actor.require(pair[2]));
            ApiError forbidden = assertThrows(ApiError.class, () -> actor.require("nonexistent"));
            assertEquals(403, forbidden.status);
        }
    }

    @Test
    void rejectsInvalidConfig() {
        assertThrows(IllegalArgumentException.class, () -> new Identity("a:editor:" + T1 + ",a:reader:" + T2));
        assertThrows(IllegalArgumentException.class, () -> new Identity("a:editor:" + T1 + ",b:reader:" + T1));
        assertThrows(IllegalArgumentException.class, () -> new Identity("a:admin:" + T1));
        assertThrows(IllegalArgumentException.class, () -> new Identity("a:editor:short"));
        assertThrows(IllegalArgumentException.class, () -> new Identity("bad name:editor:" + T1));
    }

    @Test
    void rejectsMissingOrWrongBearerWith401AndSecurityHeaders() {
        Identity id = new Identity(VALID);
        for (String header : new String[]{null, "Basic abc", "Bearer invalid-token-1234567890"}) {
            MockHttpServletRequest req = new MockHttpServletRequest();
            MockHttpServletResponse res = new MockHttpServletResponse();
            if (header != null) req.addHeader("Authorization", header);
            ApiError ex = assertThrows(ApiError.class, () -> id.preHandle(req, res, new Object()));
            assertEquals(401, ex.status);
            assertEquals("no-store", res.getHeader("Cache-Control"));
            assertEquals("nosniff", res.getHeader("X-Content-Type-Options"));
        }
    }
}
