package io.harnessdg.auth.controller;

import io.harnessdg.auth.service.AuthService;
import io.harnessdg.common.exception.ApiError;
import io.harnessdg.common.model.Principal;
import jakarta.servlet.http.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v2")
public class AuthController {
    private final AuthService auth;

    @Value("${dg.auth.cookie-secure:false}") boolean cookieSecure;
    @Value("${dg.auth.session-ttl-hours:24}") int sessionTtlHours;
    @Value("${dg.min-sdk-version:2.0.0}") String minSdkVersion;
    @Value("${dg.transfer.small-file-max-bytes:1048576}") long smallFileMaxBytes;
    @Value("${dg.transfer.small-file-min-count:500}") int smallFileMinCount;
    @Value("${dg.transfer.pack-max-files:1000}") int packMaxFiles;
    @Value("${dg.transfer.pack-max-bytes:134217728}") long packMaxBytes;
    @Value("${dg.transfer.chunk-size-bytes:8388608}") int chunkSizeBytes;
    @Value("${dg.transfer.max-concurrency:4}") int maxConcurrency;

    public AuthController(AuthService auth) {
        this.auth = auth;
    }

    private void setAuthCookies(HttpServletResponse res, String sessionToken, String csrfToken, int maxAgeSeconds) {
        ResponseCookie sc = ResponseCookie.from(AuthService.SESSION_COOKIE, sessionToken)
                .httpOnly(true).secure(cookieSecure).sameSite("Lax").path("/").maxAge(maxAgeSeconds).build();
        ResponseCookie cc = ResponseCookie.from(AuthService.CSRF_COOKIE, csrfToken)
                .httpOnly(false).secure(cookieSecure).sameSite("Lax").path("/").maxAge(maxAgeSeconds).build();
        res.addHeader(HttpHeaders.SET_COOKIE, sc.toString());
        res.addHeader(HttpHeaders.SET_COOKIE, cc.toString());
    }

    @PostMapping("/auth/login")
    public Map<String, Object> login(@RequestBody Map<String, String> body, HttpServletRequest req, HttpServletResponse res) {
        var result = auth.login(body.get("username"), body.get("password"), req.getHeader("User-Agent"));
        setAuthCookies(res, result.sessionToken(), result.csrfToken(), sessionTtlHours * 3600);
        var out = new LinkedHashMap<String, Object>();
        out.put("user", result.user());
        out.put("workspaces", result.workspaces());
        out.put("csrf_token", result.csrfToken());
        return out;
    }

    @PostMapping("/auth/logout")
    public Map<String, Object> logout(@RequestAttribute(Principal.ATTR) Principal principal,
                                      @RequestBody(required = false) Map<String, Object> body,
                                      HttpServletResponse res) {
        boolean all = body != null && Boolean.TRUE.equals(body.get("all_devices"));
        auth.logout(principal, all);
        setAuthCookies(res, "", "", 0);
        return Map.of("ok", true);
    }

    @PostMapping("/auth/activate")
    public Map<String, Object> activate(@RequestBody Map<String, String> body) {
        auth.consumePasswordToken(body.get("token"), body.get("password"), "INVITE");
        return Map.of("ok", true);
    }

    @PostMapping("/auth/reset-password")
    public Map<String, Object> resetPassword(@RequestBody Map<String, String> body) {
        auth.consumePasswordToken(body.get("token"), body.get("password"), "RESET");
        return Map.of("ok", true);
    }

    @GetMapping("/me")
    public Map<String, Object> me(@RequestAttribute(Principal.ATTR) Principal principal) {
        var user = new LinkedHashMap<String, Object>();
        user.put("id", principal.userId());
        user.put("username", principal.username());
        user.put("display_name", principal.displayName());
        user.put("is_platform_admin", principal.platformAdmin());
        user.put("client_type", principal.clientType());
        var out = new LinkedHashMap<String, Object>();
        out.put("user", user);
        out.put("workspaces", auth.listUserWorkspaces(principal.userId(), principal.platformAdmin()));
        out.put("csrf_token", principal.csrfToken());
        out.put("token_workspace_id", principal.tokenWorkspaceId());
        return out;
    }

    @GetMapping("/workspaces/{wid}/capabilities")
    public Map<String, Object> capabilities(@RequestAttribute(Principal.ATTR) Principal principal, @PathVariable long wid) {
        Set<String> roles = auth.requireWorkspaceMember(principal, wid);
        var policy = new LinkedHashMap<String, Object>();
        policy.put("small_file_max_bytes", smallFileMaxBytes);
        policy.put("small_file_min_count", smallFileMinCount);
        policy.put("pack_max_files", packMaxFiles);
        policy.put("pack_max_bytes", packMaxBytes);
        policy.put("chunk_size_bytes", chunkSizeBytes);
        policy.put("max_concurrency", maxConcurrency);
        policy.put("direct_upload_max_bytes", chunkSizeBytes);
        var actions = new LinkedHashSet<String>();
        if (roles.contains("reader") || roles.contains("editor") || roles.contains("reviewer")) {
            actions.add("dataset:read_published");
            actions.add("dict:read");
        }
        if (roles.contains("dict_admin")) {
            actions.add("dict:read");
            actions.add("dict:manage");
        }
        if (roles.contains("editor")) {
            actions.add("dataset:read_draft");
            actions.add("dataset:write");
            actions.add("transfer:upload");
        }
        if (roles.contains("reviewer")) {
            actions.add("dataset:read_draft");
            actions.add("dataset:review");
            actions.add("dataset:archive");
        }
        if (principal.platformAdmin()) actions.add("admin:manage");
        var out = new LinkedHashMap<String, Object>();
        out.put("protocol_version", "2.0");
        out.put("min_sdk_version", minSdkVersion);
        out.put("manifest_format", "hdg-manifest/2.0");
        out.put("workspace_id", wid);
        out.put("roles", roles);
        out.put("actions", actions);
        out.put("policy", policy);
        return out;
    }

    @PostMapping("/oauth/authorize")
    public Map<String, Object> authorize(@RequestAttribute(Principal.ATTR) Principal principal,
                                         @RequestBody Map<String, Object> body) {
        long wid = ((Number) body.get("workspace_id")).longValue();
        return auth.issueAuthCode(
                principal, wid,
                Objects.toString(body.get("client_id"), "hdg-cli"),
                Objects.toString(body.get("redirect_uri"), ""),
                Objects.toString(body.get("code_challenge"), ""),
                Objects.toString(body.get("code_challenge_method"), "S256"),
                Objects.toString(body.get("state"), ""),
                Objects.toString(body.get("scope"), "")
        );
    }

    @PostMapping("/oauth/token")
    public Map<String, Object> token(@RequestBody Map<String, String> body) {
        String grant = Objects.toString(body.get("grant_type"), "");
        if ("authorization_code".equals(grant)) {
            return auth.exchangeAuthCode(body.get("code"), body.get("code_verifier"), body.get("redirect_uri"));
        }
        if ("refresh_token".equals(grant)) {
            return auth.refreshOAuthToken(body.get("refresh_token"));
        }
        throw new ApiError(400, "UNSUPPORTED_GRANT_TYPE", "不支持的授权类型");
    }

    @PostMapping("/oauth/revoke")
    public Map<String, Object> revoke(@RequestBody Map<String, String> body) {
        auth.revokeOAuthToken(body.get("token"));
        return Map.of("ok", true);
    }
}
