package io.harnessdg.dataset;

import io.harnessdg.common.exception.ApiError;
import io.harnessdg.dataset.service.ShareAndAclService;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MaskingAndShareViewTest {
    @Test
    void allSevenMaskingOperatorsWorkDeterministically() {
        assertEquals("138****5678", ShareAndAclService.applyMask("MASK_PHONE", "13812345678", "s"));
        assertEquals("a***@example.com", ShareAndAclService.applyMask("MASK_EMAIL", "alice@example.com", "s"));
        assertEquals("1101**********1234", ShareAndAclService.applyMask("MASK_ID_CARD", "110101199001011234", "s"));
        assertEquals("[REDACTED]", ShareAndAclService.applyMask("REDACT", "secret", "s"));
        assertEquals("20-29", ShareAndAclService.applyMask("BUCKET_RANGE", 27, "s"));
        assertEquals("2026-12", ShareAndAclService.applyMask("GENERALIZE_DATE", "2026-12-29", "s"));
        String h1 = String.valueOf(ShareAndAclService.applyMask("HASH_SHA256_SALT", "P001", "viewA"));
        String h2 = String.valueOf(ShareAndAclService.applyMask("HASH_SHA256_SALT", "P001", "viewA"));
        String h3 = String.valueOf(ShareAndAclService.applyMask("HASH_SHA256_SALT", "P001", "viewB"));
        assertEquals(h1, h2);
        assertNotEquals(h1, h3);
        assertEquals(16, h1.length());
    }

    @Test
    void stricterAuthModeAlwaysWins() {
        assertEquals("TOKEN_ONLY", ShareAndAclService.stricterAuthMode("TOKEN_ONLY", "TOKEN_ONLY"));
        assertEquals("LOGIN_REQUIRED", ShareAndAclService.stricterAuthMode("TOKEN_ONLY", "LOGIN_REQUIRED"));
        assertEquals("LOGIN_REQUIRED", ShareAndAclService.stricterAuthMode("LOGIN_REQUIRED", "TOKEN_ONLY"));
        assertEquals("LOGIN_REQUIRED", ShareAndAclService.stricterAuthMode("LOGIN_REQUIRED", "LOGIN_REQUIRED"));
    }

    @Test
    void columnWhitelistBlocksDisallowedProjectionAndMasksAllowed() {
        Map<String, Object> raw = Map.of("id", "S1", "phone", "13900001111", "secret", "top-secret");
        var projected = ShareAndAclService.projectAndMaskRow(
                raw, List.of("id", "phone"), List.of("id", "phone"),
                Map.of("phone", "MASK_PHONE"), "salt1");
        assertEquals("S1", projected.get("id"));
        assertEquals("139****1111", projected.get("phone"));
        assertFalse(projected.containsKey("secret"));

        ApiError err = assertThrows(ApiError.class, () ->
                ShareAndAclService.projectAndMaskRow(raw, List.of("id", "phone"), List.of("secret"), Map.of(), "salt1"));
        assertEquals(403, err.status);
        assertEquals("COLUMN_NOT_ALLOWED", err.code);
    }
}
