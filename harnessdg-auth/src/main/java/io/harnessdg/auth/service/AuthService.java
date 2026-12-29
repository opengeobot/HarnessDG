package io.harnessdg.auth.service;

import io.harnessdg.auth.repository.AuthRepository;
import io.harnessdg.common.exception.ApiError;
import io.harnessdg.common.model.Principal;
import io.harnessdg.common.service.AuditService;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.*;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import static io.harnessdg.common.exception.ApiError.check;

@Service
public class AuthService implements ApplicationRunner {
    public static final String SESSION_COOKIE = "hdg_session";
    public static final String CSRF_COOKIE = "hdg_csrf";
    public static final Set<String> WORKSPACE_ROLES = Set.of("dict_admin", "editor", "reviewer", "reader");
    public static final List<String> ALL_WORKSPACE_ROLES = List.of("dict_admin", "editor", "reviewer", "reader");

    private static final SecureRandom RNG = new SecureRandom();
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder();
    private final String dummyHash = encoder.encode("timing-equalizer-placeholder-value");

    private final AuthRepository repo;
    private final AuditService audit;

    @Value("${dg.bootstrap.admin-user:}") String bootstrapUser;
    @Value("${dg.bootstrap.admin-password:}") String bootstrapPassword;
    @Value("${dg.bootstrap.admin-name:平台管理员}") String bootstrapName;
    @Value("${dg.auth.session-ttl-hours:24}") int sessionTtlHours;
    @Value("${dg.auth.access-ttl-minutes:15}") int accessTtlMinutes;
    @Value("${dg.auth.refresh-ttl-days:7}") int refreshTtlDays;
    @Value("${dg.auth.invite-ttl-hours:24}") int inviteTtlHours;
    @Value("${dg.auth.reset-ttl-minutes:30}") int resetTtlMinutes;
    @Value("${dg.auth.max-failed-logins:5}") int maxFailedLogins;
    @Value("${dg.auth.lock-minutes:15}") int lockMinutes;
    @Value("${dg.auth.cookie-secure:false}") boolean cookieSecure;

    public AuthService(AuthRepository repo, AuditService audit) {
        this.repo = repo;
        this.audit = audit;
    }

    public static String randomToken(int bytes) {
        byte[] buf = new byte[bytes];
        RNG.nextBytes(buf);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(buf);
    }

    public static String sha256Hex(String value) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String pkceS256(String verifier) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return Base64.getUrlEncoder().withoutPadding().encodeToString(
                    md.digest(verifier.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static boolean constantEquals(String a, String b) {
        if (a == null || b == null) return false;
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    public String hashPassword(String raw) {
        return encoder.encode(raw);
    }

    public boolean matchesPassword(String raw, String hash) {
        return raw != null && hash != null && encoder.matches(raw, hash);
    }

    public void validatePasswordStrength(String password) {
        check(password != null && password.length() >= 8 && password.length() <= 128,
                "密码长度须在 8 至 128 字符之间");
    }

    @Override
    public void run(ApplicationArguments args) {
        if (repo.countActivePlatformAdmins() > 0) return;
        String user = bootstrapUser == null ? "" : bootstrapUser.strip();
        String pass = bootstrapPassword == null ? "" : bootstrapPassword;
        if (user.isEmpty() || pass.isEmpty()) {
            System.getLogger("AuthService").log(System.Logger.Level.WARNING,
                    "未检测到活跃平台管理员，请设置 DG_BOOTSTRAP_ADMIN_USER 与 DG_BOOTSTRAP_ADMIN_PASSWORD 进行初始化");
            return;
        }
        if (pass.length() < 8) {
            throw new IllegalArgumentException("DG_BOOTSTRAP_ADMIN_PASSWORD 至少需要 8 位字符");
        }
        if (!user.matches("[A-Za-z0-9._-]{2,64}")) {
            throw new IllegalArgumentException("DG_BOOTSTRAP_ADMIN_USER 格式无效");
        }
        String hash = encoder.encode(pass);
        var existing = repo.findUserIdByUsername(user);
        if (existing.isEmpty()) {
            long uid = repo.insertBootstrapAdmin(user, bootstrapName, hash);
            audit.recordRaw(null, null, null, uid, user, "SYSTEM",
                    "bootstrap_admin", "user", String.valueOf(uid), null, "SUCCESS",
                    "初始化平台管理员", Map.of());
        } else {
            long uid = (long) existing.get(0).get("id");
            repo.resetUserAsActiveAdmin(uid, hash);
        }
    }

    public record LoginResult(String sessionToken, String csrfToken, Map<String, Object> user, List<Map<String, Object>> workspaces) {}

    @Transactional(noRollbackFor = ApiError.class)
    public LoginResult login(String username, String password, String userAgent) {
        String uname = username == null ? "" : username.strip();
        String pwd = password == null ? "" : password;
        if (uname.isEmpty() || pwd.isEmpty()) {
            throw new ApiError(401, "UNAUTHORIZED", "账号或密码不正确，或当前账号不可用");
        }
        var rows = repo.lockUserByUsername(uname);
        if (rows.isEmpty()) {
            encoder.matches(pwd, dummyHash);
            audit.recordRaw(null, null, null, null, uname, "WEB",
                    "login_failed", "user", uname, null, "DENIED", "账号不存在或不可用", Map.of());
            throw new ApiError(401, "UNAUTHORIZED", "账号或密码不正确，或当前账号不可用");
        }
        var u = rows.get(0);
        long uid = (long) u.get("id");
        String status = (String) u.get("status");
        boolean legacy = (boolean) u.get("is_legacy");
        Timestamp lockedUntilTs = (Timestamp) u.get("locked_until");
        Instant now = Instant.now();

        if (lockedUntilTs != null && lockedUntilTs.toInstant().isAfter(now)) {
            long waitSeconds = Math.max(1, Duration.between(now, lockedUntilTs.toInstant()).getSeconds());
            audit.recordRaw(null, null, null, uid, uname, "WEB",
                    "login_failed", "user", String.valueOf(uid), null, "DENIED", "账号处于锁定中", Map.of());
            throw new ApiError(429, "RATE_LIMITED",
                    "登录尝试过于频繁，请在 " + Math.max(1, (waitSeconds + 59) / 60) + " 分钟后重试",
                    true, Map.of("retry_after_seconds", waitSeconds));
        }

        if (legacy || !"ACTIVE".equals(status) && !"LOCKED".equals(status)) {
            encoder.matches(pwd, dummyHash);
            audit.recordRaw(null, null, null, uid, uname, "WEB",
                    "login_failed", "user", String.valueOf(uid), null, "DENIED", "账号状态不可登录", Map.of());
            throw new ApiError(401, "UNAUTHORIZED", "账号或密码不正确，或当前账号不可用");
        }

        String hash = (String) u.get("password_hash");
        if (!matchesPassword(pwd, hash)) {
            int fails = ((Number) u.get("failed_attempts")).intValue() + 1;
            if (fails >= maxFailedLogins) {
                Instant until = now.plus(Duration.ofMinutes(lockMinutes));
                repo.lockUserAccount(uid, fails, Timestamp.from(until));
                audit.recordRaw(null, null, null, uid, uname, "WEB",
                        "login_locked", "user", String.valueOf(uid), null, "DENIED", "连续登录失败触发锁定", Map.of());
                throw new ApiError(429, "RATE_LIMITED",
                        "连续失败次数过多，账号已锁定 " + lockMinutes + " 分钟",
                        true, Map.of("retry_after_seconds", lockMinutes * 60L));
            }
            repo.updateFailedAttempts(uid, fails);
            audit.recordRaw(null, null, null, uid, uname, "WEB",
                    "login_failed", "user", String.valueOf(uid), null, "DENIED", "密码校验失败", Map.of());
            throw new ApiError(401, "UNAUTHORIZED", "账号或密码不正确，或当前账号不可用");
        }

        repo.resetLoginState(uid);

        String rawSession = randomToken(32);
        String csrfToken = randomToken(24);
        UUID sessionId = UUID.randomUUID();
        Instant expires = now.plus(Duration.ofHours(sessionTtlHours));
        repo.insertSession(sessionId, sha256Hex(rawSession), csrfToken, uid,
                userAgent == null ? "" : userAgent.substring(0, Math.min(200, userAgent.length())),
                Timestamp.from(expires));

        boolean isAdmin = (boolean) u.get("is_platform_admin");
        String displayName = (String) u.get("display_name");
        audit.recordRaw(null, null, null, uid, uname, "WEB",
                "login_success", "user", String.valueOf(uid), null, "SUCCESS", "网页登录成功", Map.of());

        var userMap = new LinkedHashMap<String, Object>();
        userMap.put("id", uid);
        userMap.put("username", uname);
        userMap.put("display_name", displayName);
        userMap.put("is_platform_admin", isAdmin);
        return new LoginResult(rawSession, csrfToken, userMap, listUserWorkspaces(uid, isAdmin));
    }

    /**
     * Explicit transitional scopes granted to legacy V2 OAuth tokens whose stored scope column was empty.
     * Never interpreted as unrestricted wildcard access.
     */
    public static final Set<String> V2_TRANSITION_SCOPES = Set.of(
            "v2:legacy", "dataset:read", "dataset:query", "dataset:download", "dataset:write"
    );

    static Set<String> parseTokenScopes(String rawScope) {
        if (rawScope == null || rawScope.isBlank()) {
            return V2_TRANSITION_SCOPES;
        }
        Set<String> out = new LinkedHashSet<>();
        for (String tok : rawScope.split("[\\s,]+")) {
            String s = tok.strip();
            if (!s.isEmpty()) out.add(s);
        }
        return out.isEmpty() ? V2_TRANSITION_SCOPES : Collections.unmodifiableSet(out);
    }

    public Optional<Principal> resolveSession(String rawSessionToken) {
        if (rawSessionToken == null || rawSessionToken.isBlank()) return Optional.empty();
        var rows = repo.findActiveSessionByHash(sha256Hex(rawSessionToken));
        if (rows.isEmpty()) return Optional.empty();
        var r = rows.get(0);
        UUID sid = (UUID) r.get("sid");
        repo.touchSession(sid);
        return Optional.of(new Principal(
                (long) r.get("uid"), (String) r.get("username"), (String) r.get("display_name"),
                (boolean) r.get("is_platform_admin"), "WEB", sid, ((String) r.get("csrf_token")).strip(), null,
                Set.of("*"), "USER", null, null, null, null
        ));
    }

    public Optional<Principal> resolveOAuthAccess(String rawAccessToken) {
        if (rawAccessToken == null || rawAccessToken.isBlank()) return Optional.empty();
        var rows = repo.findActiveOAuthAccessByHash(sha256Hex(rawAccessToken));
        if (rows.isEmpty()) return Optional.empty();
        var r = rows.get(0);
        Set<String> scopes = parseTokenScopes(Objects.toString(r.get("scope"), ""));
        return Optional.of(new Principal(
                (long) r.get("uid"), (String) r.get("username"), (String) r.get("display_name"),
                (boolean) r.get("is_platform_admin"), "SDK", (UUID) r.get("tid"), "", (Long) r.get("workspace_id"),
                scopes, "USER", null, null, null, null
        ));
    }

    public void requireScope(Principal principal, String requiredScope) {
        if (principal == null) {
            throw new ApiError(401, "UNAUTHORIZED", "请先登录后再访问");
        }
        if (principal.isWeb()) {
            return;
        }
        if (!principal.hasScope(requiredScope)) {
            audit.record(principal.tokenWorkspaceId(), null, null, principal, "scope_denied", "token",
                    String.valueOf(principal.sessionOrTokenId()), null, "DENIED",
                    "缺少所需令牌 Scope: " + requiredScope, Map.of());
            throw new ApiError(403, "SCOPE_DENIED", "当前访问凭据缺少所需授权范围：" + requiredScope);
        }
    }

    @Transactional
    public void logout(Principal principal, boolean allDevices) {
        if (allDevices) {
            revokeAllForUser(principal.userId());
            audit.record(null, null, null, principal, "logout_all", "user",
                    String.valueOf(principal.userId()), null, "SUCCESS", "退出全部设备", Map.of());
        } else if (principal.isWeb()) {
            repo.revokeSessionById(principal.sessionOrTokenId());
            audit.record(null, null, null, principal, "logout", "session",
                    principal.sessionOrTokenId().toString(), null, "SUCCESS", "退出当前设备", Map.of());
        } else {
            repo.revokeOAuthTokenById(principal.sessionOrTokenId());
            audit.record(principal.tokenWorkspaceId(), null, null, principal, "logout", "oauth_token",
                    principal.sessionOrTokenId().toString(), null, "SUCCESS", "注销客户端授权", Map.of());
        }
    }

    public void revokeAllForUser(long userId) {
        repo.revokeAllForUser(userId);
    }

    public void pauseUserActiveTransfers(long userId, Long workspaceId, String reason) {
        repo.pauseUserActiveTransfers(userId, workspaceId, reason);
    }

    public String createOneTimeToken(long userId, String purpose) {
        String raw = randomToken(32);
        Duration ttl = "INVITE".equals(purpose) ? Duration.ofHours(inviteTtlHours) : Duration.ofMinutes(resetTtlMinutes);
        repo.invalidateUnusedTokens(userId, purpose);
        repo.insertOneTimeToken(UUID.randomUUID(), sha256Hex(raw), userId, purpose, Timestamp.from(Instant.now().plus(ttl)));
        return raw;
    }

    @Transactional
    public void consumePasswordToken(String rawToken, String newPassword, String expectedPurpose) {
        check(rawToken != null && !rawToken.isBlank(), "令牌无效或已过期");
        validatePasswordStrength(newPassword);
        var rows = repo.lockValidPasswordToken(sha256Hex(rawToken), expectedPurpose);
        if (rows.isEmpty()) {
            throw new ApiError(400, "INVALID_TOKEN", "链接无效、已使用或已过期");
        }
        var r = rows.get(0);
        long uid = (long) r.get("user_id");
        String uname = (String) r.get("username");
        String userStatus = (String) r.get("status");
        if ("DISABLED".equals(userStatus)) {
            throw new ApiError(403, "FORBIDDEN", "该账号已停用，无法设置密码");
        }
        repo.activateUserWithPassword(uid, encoder.encode(newPassword));
        repo.invalidateUnusedTokens(uid, null);
        revokeAllForUser(uid);
        audit.recordRaw(null, null, null, uid, uname, "WEB",
                "INVITE".equals(expectedPurpose) ? "invite_activated" : "password_reset",
                "user", String.valueOf(uid), null, "SUCCESS",
                "INVITE".equals(expectedPurpose) ? "账号完成邀请激活" : "完成密码重置并吊销旧会话", Map.of());
    }

    @Transactional
    public Map<String, Object> issueAuthCode(Principal webUser, long workspaceId, String clientId,
                                             String redirectUri, String codeChallenge, String method, String state, String scope) {
        check(webUser.isWeb(), 403, "FORBIDDEN", "客户端授权必须通过网页会话完成");
        check("S256".equals(method), "仅支持 PKCE S256 校验方式");
        check(codeChallenge != null && codeChallenge.matches("[A-Za-z0-9_-]{43,128}"), "code_challenge 格式无效");
        check(redirectUri != null && (redirectUri.startsWith("http://127.0.0.1:") || redirectUri.startsWith("http://localhost:")
                || "urn:ietf:wg:oauth:2.0:oob".equals(redirectUri)), "仅允许本机回调地址");
        if (!repo.workspaceExists(workspaceId)) throw new ApiError(404, "NOT_FOUND", "工作区不存在");
        var roles = rolesInWorkspace(webUser.userId(), workspaceId);
        if (roles.isEmpty() && !webUser.platformAdmin()) {
            audit.record(workspaceId, null, null, webUser, "oauth_authorize", "workspace",
                    String.valueOf(workspaceId), null, "DENIED", "无该工作区成员资格", Map.of());
            throw new ApiError(403, "FORBIDDEN", "您不是该工作区成员，无法授权客户端");
        }
        String rawCode = randomToken(32);
        String cid = (clientId == null || clientId.isBlank()) ? "hdg-cli" : clientId.substring(0, Math.min(100, clientId.length()));
        repo.insertAuthCode(sha256Hex(rawCode), webUser.userId(), workspaceId, cid, redirectUri, codeChallenge,
                scope == null ? "" : scope, Timestamp.from(Instant.now().plus(Duration.ofMinutes(5))));
        audit.record(workspaceId, null, null, webUser, "oauth_authorize", "workspace",
                String.valueOf(workspaceId), null, "SUCCESS", "授权客户端 " + cid, Map.of());
        var res = new LinkedHashMap<String, Object>();
        res.put("code", rawCode);
        res.put("state", state == null ? "" : state);
        res.put("redirect_uri", redirectUri);
        res.put("workspace_id", workspaceId);
        return res;
    }

    @Transactional
    public Map<String, Object> exchangeAuthCode(String rawCode, String codeVerifier, String redirectUri) {
        check(rawCode != null && !rawCode.isBlank() && codeVerifier != null && !codeVerifier.isBlank(),
                400, "BAD_REQUEST", "缺少授权码或 code_verifier");
        var rows = repo.lockValidAuthCode(sha256Hex(rawCode));
        if (rows.isEmpty()) throw new ApiError(401, "INVALID_GRANT", "授权码无效或已过期");
        var r = rows.get(0);
        if (!"ACTIVE".equals(r.get("status")) || (boolean) r.get("is_legacy")) {
            throw new ApiError(401, "INVALID_GRANT", "账号不可用");
        }
        String storedRedirect = (String) r.get("redirect_uri");
        if (redirectUri != null && !redirectUri.isEmpty() && !storedRedirect.equals(redirectUri)) {
            throw new ApiError(400, "INVALID_GRANT", "redirect_uri 不匹配");
        }
        String expectedChallenge = (String) r.get("code_challenge");
        if (!constantEquals(expectedChallenge, pkceS256(codeVerifier))) {
            throw new ApiError(401, "INVALID_GRANT", "PKCE 校验失败");
        }
        repo.markAuthCodeUsed(sha256Hex(rawCode));
        long uid = (long) r.get("user_id");
        long wid = (long) r.get("workspace_id");
        return mintOAuthToken(uid, (String) r.get("username"), wid, UUID.randomUUID(), (String) r.get("scope"));
    }

    @Transactional
    public Map<String, Object> refreshOAuthToken(String rawRefresh) {
        check(rawRefresh != null && !rawRefresh.isBlank(), 400, "BAD_REQUEST", "缺少 refresh_token");
        var rows = repo.lockValidRefreshToken(sha256Hex(rawRefresh));
        if (rows.isEmpty()) throw new ApiError(401, "INVALID_GRANT", "刷新凭据无效或已过期");
        var r = rows.get(0);
        if (!"ACTIVE".equals(r.get("status")) || (boolean) r.get("is_legacy")) {
            throw new ApiError(401, "INVALID_GRANT", "账号不可用");
        }
        long uid = (long) r.get("user_id");
        long wid = (long) r.get("workspace_id");
        if (rolesInWorkspace(uid, wid).isEmpty() && !Boolean.TRUE.equals(r.get("is_platform_admin"))) {
            repo.revokeOAuthFamily(r.get("family_id"));
            throw new ApiError(403, "FORBIDDEN", "工作区成员资格已撤销");
        }
        repo.revokeOAuthTokenById((UUID) r.get("id"));
        return mintOAuthToken(uid, (String) r.get("username"), wid, (UUID) r.get("family_id"), (String) r.get("scope"));
    }

    private Map<String, Object> mintOAuthToken(long uid, String username, long wid, UUID familyId, String scope) {
        String access = randomToken(32);
        String refresh = randomToken(32);
        Instant now = Instant.now();
        Instant accessExp = now.plus(Duration.ofMinutes(accessTtlMinutes));
        Instant refreshExp = now.plus(Duration.ofDays(refreshTtlDays));
        repo.insertOAuthToken(UUID.randomUUID(), familyId, uid, wid, sha256Hex(access), sha256Hex(refresh),
                scope == null ? "" : scope, Timestamp.from(accessExp), Timestamp.from(refreshExp));
        String wsCode = repo.findWorkspaceCode(wid);
        audit.recordRaw(wid, null, null, uid, username, "SDK",
                "oauth_token", "workspace", String.valueOf(wid), null, "SUCCESS", "签发/轮换客户端短期凭据", Map.of());
        var out = new LinkedHashMap<String, Object>();
        out.put("token_type", "Bearer");
        out.put("access_token", access);
        out.put("refresh_token", refresh);
        out.put("expires_in", accessTtlMinutes * 60);
        out.put("workspace_id", wid);
        out.put("workspace_code", wsCode);
        out.put("scope", scope == null ? "" : scope);
        return out;
    }

    @Transactional
    public void revokeOAuthToken(String rawToken) {
        if (rawToken == null || rawToken.isBlank()) return;
        var rows = repo.findOAuthTokensByHash(sha256Hex(rawToken));
        for (var r : rows) {
            repo.revokeOAuthFamily(r.get("family_id"));
            audit.recordRaw((Long) r.get("workspace_id"), null, null, (Long) r.get("user_id"), "sdk", "SDK",
                    "oauth_revoke", "oauth_token", r.get("family_id").toString(), null, "SUCCESS", "客户端凭据已撤销", Map.of());
        }
    }

    public boolean isActivePlatformAdmin(long userId) {
        var rows = repo.findUserAdminFlags(userId);
        if (rows.isEmpty()) return false;
        var u = rows.get(0);
        return Boolean.TRUE.equals(u.get("is_platform_admin"))
                && "ACTIVE".equals(u.get("status"))
                && !Boolean.TRUE.equals(u.get("is_legacy"));
    }

    public Set<String> rolesInWorkspace(long userId, long workspaceId) {
        return new LinkedHashSet<>(repo.findUserRolesInWorkspace(userId, workspaceId));
    }

    public List<Map<String, Object>> listUserWorkspaces(long userId, boolean isPlatformAdmin) {
        var all = repo.findUserWorkspaces(userId, isPlatformAdmin);
        List<Map<String, Object>> result = new ArrayList<>();
        for (var row : all) {
            var m = new LinkedHashMap<String, Object>();
            m.put("id", row.get("id"));
            m.put("code", row.get("code"));
            m.put("name", row.get("name"));
            m.put("description", row.get("description"));
            Object rolesArr = row.get("roles");
            List<String> roles = new ArrayList<>();
            if (isPlatformAdmin) {
                roles.addAll(ALL_WORKSPACE_ROLES);
            } else if (rolesArr instanceof java.sql.Array sqlArr) {
                try {
                    String[] s = (String[]) sqlArr.getArray();
                    if (s != null) Collections.addAll(roles, s);
                } catch (Exception ignored) {}
            }
            m.put("roles", roles);
            result.add(m);
        }
        return result;
    }

    public Set<String> requireWorkspaceMember(Principal principal, long workspaceId) {
        if (principal.tokenWorkspaceId() != null && !principal.tokenWorkspaceId().equals(workspaceId)) {
            audit.record(workspaceId, null, null, principal, "access_denied", "workspace",
                    String.valueOf(workspaceId), null, "DENIED", "跨工作区使用客户端凭据被拒绝", Map.of());
            throw new ApiError(403, "FORBIDDEN", "当前客户端授权仅限所属工作区使用");
        }
        if (!repo.workspaceExists(workspaceId)) throw new ApiError(404, "NOT_FOUND", "工作区不存在");
        if (principal.platformAdmin()) {
            return new LinkedHashSet<>(ALL_WORKSPACE_ROLES);
        }
        Set<String> roles = rolesInWorkspace(principal.userId(), workspaceId);
        if (roles.isEmpty()) {
            audit.record(workspaceId, null, null, principal, "access_denied", "workspace",
                    String.valueOf(workspaceId), null, "DENIED", "无该工作区访问权限", Map.of());
            throw new ApiError(403, "FORBIDDEN", "没有该工作区的访问权限");
        }
        return roles;
    }

    public Set<String> requireWorkspaceRole(Principal principal, long workspaceId, String... allowedRoles) {
        if (principal.tokenWorkspaceId() != null && !principal.tokenWorkspaceId().equals(workspaceId)) {
            audit.record(workspaceId, null, null, principal, "access_denied", "workspace",
                    String.valueOf(workspaceId), null, "DENIED", "跨工作区访问被拒绝", Map.of());
            throw new ApiError(403, "FORBIDDEN", "当前客户端授权仅限所属工作区使用");
        }
        if (!repo.workspaceExists(workspaceId)) throw new ApiError(404, "NOT_FOUND", "工作区不存在");
        if (principal.platformAdmin()) {
            return new LinkedHashSet<>(ALL_WORKSPACE_ROLES);
        }
        Set<String> roles = rolesInWorkspace(principal.userId(), workspaceId);
        for (String expected : allowedRoles) {
            if (roles.contains(expected)) return roles;
        }
        audit.record(workspaceId, null, null, principal, "access_denied", "workspace",
                String.valueOf(workspaceId), null, "DENIED", "缺少所需角色: " + String.join("/", allowedRoles), Map.of());
        throw new ApiError(403, "FORBIDDEN", "当前角色无权执行此操作");
    }

    public void requirePlatformAdmin(Principal principal) {
        if (!principal.platformAdmin()) {
            audit.record(null, null, null, principal, "access_denied", "admin",
                    "", null, "DENIED", "非平台管理员尝试执行管理操作", Map.of());
            throw new ApiError(403, "FORBIDDEN", "仅平台管理员可执行该操作");
        }
    }

    public void recordContributor(long revisionId, long userId, String action) {
        repo.insertRevisionContributor(revisionId, userId, action);
    }

    public void assertCanReview(Principal principal, long workspaceId, long datasetId, long revisionId) {
        requireWorkspaceRole(principal, workspaceId, "reviewer");
        if (principal.platformAdmin()) {
            return;
        }
        if (repo.countSelfWrites(revisionId, principal.userId()) > 0) {
            audit.record(workspaceId, datasetId, revisionId, principal, "self_review_blocked",
                    "revision", String.valueOf(revisionId), null, "DENIED", "禁止审核本人参与编写或提审的版本", Map.of());
            throw new ApiError(403, "SELF_REVIEW_FORBIDDEN", "职责分离：禁止审核本人创建、编辑或提审的版本");
        }
    }

    public void assertOwnsWorkspaceResource(long expectedWsId, long actualWsId) {
        if (expectedWsId != actualWsId) {
            throw new ApiError(404, "NOT_FOUND", "找不到该资源或没有访问权限");
        }
    }
}
