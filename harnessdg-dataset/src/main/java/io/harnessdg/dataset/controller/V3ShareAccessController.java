package io.harnessdg.dataset.controller;

import io.harnessdg.common.model.Principal;
import io.harnessdg.dataset.service.ShareAndAclService;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

/**
 * Secret-free public share view access & isolated external contribution endpoints.
 * Credentials are passed strictly in Authorization: Bearer header (RFC 6750 §5.3), never in URL paths.
 */
@RestController
@RequestMapping("/api/v3")
public class V3ShareAccessController {
    private final ShareAndAclService shares;

    public V3ShareAccessController(ShareAndAclService shares) {
        this.shares = shares;
    }

    @GetMapping("/shares/{shareId}")
    public Map<String, Object> shareInfo(
            @RequestAttribute(Principal.ATTR) Principal actor,
            @PathVariable String shareId,
            @RequestHeader(value = "X-Share-Passcode", required = false) String passcode) {
        return shares.getShareInfo(actor, shareId, passcode);
    }

    @PostMapping("/shares/{shareId}/accept-dua")
    public Map<String, Object> acceptDua(
            @RequestAttribute(Principal.ATTR) Principal actor,
            @PathVariable String shareId,
            @RequestHeader(value = "X-Share-Passcode", required = false) String passcode,
            HttpServletRequest req) {
        return shares.acceptDua(actor, shareId, passcode, req.getRemoteAddr());
    }

    @PostMapping("/shares/{shareId}/query")
    public Map<String, Object> queryShare(
            @RequestAttribute(Principal.ATTR) Principal actor,
            @PathVariable String shareId,
            @RequestHeader(value = "X-Share-Passcode", required = false) String passcode,
            @RequestBody(required = false) Map<String, Object> body) {
        return shares.queryShareView(actor, shareId, passcode, body == null ? Map.of() : body);
    }

    @GetMapping("/shares/{shareId}/download")
    public ResponseEntity<byte[]> downloadShare(
            @RequestAttribute(Principal.ATTR) Principal actor,
            @PathVariable String shareId,
            @RequestHeader(value = "X-Share-Passcode", required = false) String passcode,
            @RequestParam(defaultValue = "csv") String format) {
        var dl = shares.downloadShareView(actor, shareId, passcode, format);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + dl.filename() + "\"")
                .header("X-Receipt-Id", dl.receiptId().toString())
                .header("X-Receipt-Hash", dl.receiptHash())
                .header("X-Row-Count", String.valueOf(dl.rowCount()))
                .contentType(MediaType.parseMediaType(dl.contentType()))
                .body(dl.bytes());
    }

    @PostMapping("/contrib/sessions")
    public Map<String, Object> createContribSession(
            @RequestAttribute(Principal.ATTR) Principal actor,
            @RequestBody(required = false) Map<String, Object> body) {
        return shares.createContribSession(actor, body == null ? Map.of() : body);
    }

    @PostMapping("/contrib/sessions/{sessionId}/upload")
    public Map<String, Object> uploadContribFile(
            @RequestAttribute(Principal.ATTR) Principal actor,
            @PathVariable UUID sessionId,
            @RequestParam("file") MultipartFile file,
            @RequestParam(defaultValue = "default") String subset,
            @RequestParam(defaultValue = "other") String split,
            @RequestParam(required = false) String path,
            @RequestParam(defaultValue = "") String sample_id) throws IOException {
        return shares.uploadContribFile(actor, sessionId, file, subset, split, path, sample_id);
    }

    @PostMapping("/contrib/sessions/{sessionId}/submit")
    public Map<String, Object> submitContribSession(
            @RequestAttribute(Principal.ATTR) Principal actor,
            @PathVariable UUID sessionId,
            @RequestBody(required = false) Map<String, Object> body) {
        return shares.submitContribSession(actor, sessionId, body == null ? Map.of() : body);
    }
}
