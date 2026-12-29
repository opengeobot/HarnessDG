package io.harnessdg;

import java.nio.charset.StandardCharsets;
import java.security.*;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import static io.harnessdg.ApiError.check;

@Service
class AuthService implements ApplicationRunner {
    static final String SESSION_COOKIE = "hdg_session";
    static final String CSRF_COOKIE = "hdg_csrf";
    static final Set<String> WORKSPACE_ROLES = Set.of("dict_admin", "editor", "reviewer", "reader");
    static final List<String> ALL_WORKSPACE_ROLES = List.of("dict_admin", "editor", "reviewer", "reader");

    private static final SecureRandom RNG = new SecureRandom();
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder();
    private final String dummyHash = encoder.encode("timing-equalizer-placeholder-value");

    final JdbcTemplate db;
    final AuditService audit;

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

    AuthService(JdbcTemplate db, AuditService audit) {
        this.db = db;
        this.audit = audit;
    }

    static String randomToken(int bytes) {
        byte[] buf = new byte[bytes];
        RNG.nextBytes(buf);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(buf);
    }

    static String sha256Hex(String value) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static String pkceS256(String verifier) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return Base64.getUrlEncoder().withoutPadding().encodeToString(
                    md.digest(verifier.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static boolean constantEquals(String a, String b) {
        if (a == null || b == null) return false;
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    String hashPassword(String raw) {
        return encoder.encode(raw);
    }

    boolean matchesPassword(String raw, String hash) {
        return raw != null && hash != null && encoder.matches(raw, hash);
    }

    void validatePasswordStrength(String password) {
        check(password != null && password.length() >= 8 && password.length() <= 128,
                "密码长度须在 8 至 128 字符之间");
    }

    @Override
    public void run(ApplicationArguments args) {
        Integer activeAdmins = db.queryForObject(
                "SELECT count(*) FROM app_user WHERE is_platform_admin = true AND status = 'ACTIVE'",
                Integer.class);
        if (activeAdmins != null && activeAdmins > 0) return;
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
        var existing = db.queryForList("SELECT id FROM app_user WHERE username = ?", user);
        if (existing.isEmpty()) {
            long uid = db.queryForObject("""
                    INSERT INTO app_user(username, display_name, password_hash, status, is_platform_admin, is_legacy)
                    VALUES (?, ?, ?, 'ACTIVE', true, false) RETURNING id
                    """, Long.class, user, bootstrapName, hash);
            audit.recordRaw(null, null, null, uid, user, "SYSTEM",
                    "bootstrap_admin", "user", String.valueOf(uid), null, "SUCCESS",
                    "初始化平台管理员", Map.of());
        } else {
            long uid = (long) existing.get(0).get("id");
            db.update("""
                    UPDATE app_user SET password_hash=?, status='ACTIVE', is_platform_admin=true,
                    failed_attempts=0, locked_until=NULL, updated_at=now() WHERE id=?
                    """, hash, uid);
        }
    }

    record LoginResult(String sessionToken, String csrfToken, Map<String, Object> user, List<Map<String, Object>> workspaces) {}

    @Transactional(noRollbackFor = ApiError.class)
    LoginResult login(String username, String password, String userAgent) {
        String uname = username == null ? "" : username.strip();
        String pwd = password == null ? "" : password;
        if (uname.isEmpty() || pwd.isEmpty()) {
            throw new ApiError(401, "UNAUTHORIZED", "账号或密码不正确，或当前账号不可用");
        }
        var rows = db.queryForList("""
                SELECT id, username, display_name, password_hash, status, is_platform_admin,
                       is_legacy, failed_attempts, locked_until
                FROM app_user WHERE username = ? FOR UPDATE
                """, uname);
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
                db.update("""
                        UPDATE app_user SET failed_attempts=?, status='LOCKED', locked_until=?, updated_at=now()
                        WHERE id=?
                        """, fails, Timestamp.from(until), uid);
                audit.recordRaw(null, null, null, uid, uname, "WEB",
                        "login_locked", "user", String.valueOf(uid), null, "DENIED", "连续登录失败触发锁定", Map.of());
                throw new ApiError(429, "RATE_LIMITED",
                        "连续失败次数过多，账号已锁定 " + lockMinutes + " 分钟",
                        true, Map.of("retry_after_seconds", lockMinutes * 60L));
            }
            db.update("UPDATE app_user SET failed_attempts=?, updated_at=now() WHERE id=?", fails, uid);
            audit.recordRaw(null, null, null, uid, uname, "WEB",
                    "login_failed", "user", String.valueOf(uid), null, "DENIED", "密码校验失败", Map.of());
            throw new ApiError(401, "UNAUTHORIZED", "账号或密码不正确，或当前账号不可用");
        }

        db.update("""
                UPDATE app_user SET status='ACTIVE', failed_attempts=0, locked_until=NULL, updated_at=now()
                WHERE id=?
                """, uid);

        String rawSession = randomToken(32);
        String csrfToken = randomToken(24);
        UUID sessionId = UUID.randomUUID();
        Instant expires = now.plus(Duration.ofHours(sessionTtlHours));
        db.update("""
                INSERT INTO user_session(id, token_hash, csrf_token, user_id, user_agent, expires_at)
                VALUES (?,?,?,?,?,?)
                """, sessionId, sha256Hex(rawSession), csrfToken, uid,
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

    Optional<Principal> resolveSession(String rawSessionToken) {
        if (rawSessionToken == null || rawSessionToken.isBlank()) return Optional.empty();
        var rows = db.queryForList("""
                SELECT s.id AS sid, s.csrf_token, u.id AS uid, u.username, u.display_name, u.is_platform_admin
                FROM user_session s JOIN app_user u ON u.id = s.user_id
                WHERE s.token_hash = ? AND NOT s.revoked AND s.expires_at > now()
                  AND u.status = 'ACTIVE' AND NOT u.is_legacy
                """, sha256Hex(rawSessionToken));
        if (rows.isEmpty()) return Optional.empty();
        var r = rows.get(0);
        UUID sid = (UUID) r.get("sid");
        db.update("UPDATE user_session SET last_seen_at = now() WHERE id = ?", sid);
        return Optional.of(new Principal(
                (long) r.get("uid"), (String) r.get("username"), (String) r.get("display_name"),
                (boolean) r.get("is_platform_admin"), "WEB", sid, ((String) r.get("csrf_token")).strip(), null
        ));
    }

    Optional<Principal> resolveOAuthAccess(String rawAccessToken) {
        if (rawAccessToken == null || rawAccessToken.isBlank()) return Optional.empty();
        var rows = db.queryForList("""
                SELECT t.id AS tid, t.workspace_id, u.id AS uid, u.username, u.display_name, u.is_platform_admin
                FROM oauth_token t JOIN app_user u ON u.id = t.user_id
                WHERE t.access_hash = ? AND NOT t.revoked AND t.access_expires_at > now()
                  AND u.status = 'ACTIVE' AND NOT u.is_legacy
                """, sha256Hex(rawAccessToken));
        if (rows.isEmpty()) return Optional.empty();
        var r = rows.get(0);
        return Optional.of(new Principal(
                (long) r.get("uid"), (String) r.get("username"), (String) r.get("display_name"),
                (boolean) r.get("is_platform_admin"), "SDK", (UUID) r.get("tid"), "", (Long) r.get("workspace_id")
        ));
    }

    @Transactional
    void logout(Principal principal, boolean allDevices) {
        if (allDevices) {
            revokeAllForUser(principal.userId());
            audit.record(null, null, null, principal, "logout_all", "user",
                    String.valueOf(principal.userId()), null, "SUCCESS", "退出全部设备", Map.of());
        } else if (principal.isWeb()) {
            db.update("UPDATE user_session SET revoked=true WHERE id=?", principal.sessionOrTokenId());
            audit.record(null, null, null, principal, "logout", "session",
                    principal.sessionOrTokenId().toString(), null, "SUCCESS", "退出当前设备", Map.of());
        } else {
            db.update("UPDATE oauth_token SET revoked=true WHERE id=?", principal.sessionOrTokenId());
            audit.record(principal.tokenWorkspaceId(), null, null, principal, "logout", "oauth_token",
                    principal.sessionOrTokenId().toString(), null, "SUCCESS", "注销客户端授权", Map.of());
        }
    }

    void revokeAllForUser(long userId) {
        db.update("UPDATE user_session SET revoked=true WHERE user_id=? AND NOT revoked", userId);
        db.update("UPDATE oauth_token SET revoked=true WHERE user_id=? AND NOT revoked", userId);
        db.update("UPDATE oauth_auth_code SET used_at=now() WHERE user_id=? AND used_at IS NULL", userId);
    }

    void pauseUserActiveTransfers(long userId, Long workspaceId, String reason) {
        if (workspaceId == null) {
            db.update("""
                    UPDATE upload_task SET state='PAUSED', error_code='AUTH_REVOKED', error_message=?, updated_at=now()
                    WHERE created_by=? AND state IN ('PREFLIGHT','PENDING_CONFIRM','TRANSFERRING','UPLOADED')
                    """, reason, userId);
        } else {
            db.update("""
                    UPDATE upload_task SET state='PAUSED', error_code='AUTH_REVOKED', error_message=?, updated_at=now()
                    WHERE created_by=? AND workspace_id=? AND state IN ('PREFLIGHT','PENDING_CONFIRM','TRANSFERRING','UPLOADED')
                    """, reason, userId, workspaceId);
        }
    }

    String createOneTimeToken(long userId, String purpose) {
        String raw = randomToken(32);
        Duration ttl = "INVITE".equals(purpose) ? Duration.ofHours(inviteTtlHours) : Duration.ofMinutes(resetTtlMinutes);
        db.update("""
                UPDATE user_token SET used_at=now() WHERE user_id=? AND purpose=? AND used_at IS NULL
                """, userId, purpose);
        db.update("""
                INSERT INTO user_token(id, token_hash, user_id, purpose, expires_at)
                VALUES (?,?,?,?,?)
                """, UUID.randomUUID(), sha256Hex(raw), userId, purpose, Timestamp.from(Instant.now().plus(ttl)));
        return raw;
    }

    @Transactional
    void consumePasswordToken(String rawToken, String newPassword, String expectedPurpose) {
        check(rawToken != null && !rawToken.isBlank(), "令牌无效或已过期");
        validatePasswordStrength(newPassword);
        var rows = db.queryForList("""
                SELECT t.id, t.user_id, t.purpose, u.username, u.status
                FROM user_token t JOIN app_user u ON u.id = t.user_id
                WHERE t.token_hash = ? AND t.purpose = ? AND t.used_at IS NULL AND t.expires_at > now()
                FOR UPDATE OF t, u
                """, sha256Hex(rawToken), expectedPurpose);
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
        db.update("""
                UPDATE app_user SET password_hash=?, status='ACTIVE', failed_attempts=0, locked_until=NULL, updated_at=now()
                WHERE id=?
                """, encoder.encode(newPassword), uid);
        // Consume this token AND invalidate all other unused invite/reset tokens + existing sessions/OAuth tokens
        db.update("UPDATE user_token SET used_at=now() WHERE user_id=? AND used_at IS NULL", uid);
        revokeAllForUser(uid);
        audit.recordRaw(null, null, null, uid, uname, "WEB",
                "INVITE".equals(expectedPurpose) ? "invite_activated" : "password_reset",
                "user", String.valueOf(uid), null, "SUCCESS",
                "INVITE".equals(expectedPurpose) ? "账号完成邀请激活" : "完成密码重置并吊销旧会话", Map.of());
    }

    // --- OAuth2 Authorization Code + PKCE (S256) ---
    @Transactional
    Map<String, Object> issueAuthCode(Principal webUser, long workspaceId, String clientId,
                                      String redirectUri, String codeChallenge, String method, String state, String scope) {
        check(webUser.isWeb(), 403, "FORBIDDEN", "客户端授权必须通过网页会话完成");
        check("S256".equals(method), "仅支持 PKCE S256 校验方式");
        check(codeChallenge != null && codeChallenge.matches("[A-Za-z0-9_-]{43,128}"), "code_challenge 格式无效");
        check(redirectUri != null && (redirectUri.startsWith("http://127.0.0.1:") || redirectUri.startsWith("http://localhost:")
                || "urn:ietf:wg:oauth:2.0:oob".equals(redirectUri)), "仅允许本机回调地址");
        Integer wsExists = db.queryForObject("SELECT count(*) FROM workspace WHERE id=?", Integer.class, workspaceId);
        if (wsExists == null || wsExists == 0) throw new ApiError(404, "NOT_FOUND", "工作区不存在");
        var roles = rolesInWorkspace(webUser.userId(), workspaceId);
        if (roles.isEmpty() && !webUser.platformAdmin()) {
            audit.record(workspaceId, null, null, webUser, "oauth_authorize", "workspace",
                    String.valueOf(workspaceId), null, "DENIED", "无该工作区成员资格", Map.of());
            throw new ApiError(403, "FORBIDDEN", "您不是该工作区成员，无法授权客户端");
        }
        String rawCode = randomToken(32);
        String cid = (clientId == null || clientId.isBlank()) ? "hdg-cli" : clientId.substring(0, Math.min(100, clientId.length()));
        db.update("""
                INSERT INTO oauth_auth_code(code_hash, user_id, workspace_id, client_id, redirect_uri,
                    code_challenge, code_challenge_method, scope, expires_at)
                VALUES (?,?,?,?,?,?,'S256',?,?)
                """, sha256Hex(rawCode), webUser.userId(), workspaceId, cid, redirectUri, codeChallenge,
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
    Map<String, Object> exchangeAuthCode(String rawCode, String codeVerifier, String redirectUri) {
        check(rawCode != null && !rawCode.isBlank() && codeVerifier != null && !codeVerifier.isBlank(),
                400, "BAD_REQUEST", "缺少授权码或 code_verifier");
        var rows = db.queryForList("""
                SELECT c.*, u.username, u.status, u.is_legacy
                FROM oauth_auth_code c JOIN app_user u ON u.id = c.user_id
                WHERE c.code_hash = ? AND c.used_at IS NULL AND c.expires_at > now()
                FOR UPDATE OF c
                """, sha256Hex(rawCode));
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
        db.update("UPDATE oauth_auth_code SET used_at=now() WHERE code_hash=?", sha256Hex(rawCode));
        long uid = (long) r.get("user_id");
        long wid = (long) r.get("workspace_id");
        return mintOAuthToken(uid, (String) r.get("username"), wid, UUID.randomUUID(), (String) r.get("scope"));
    }

    @Transactional
    Map<String, Object> refreshOAuthToken(String rawRefresh) {
        check(rawRefresh != null && !rawRefresh.isBlank(), 400, "BAD_REQUEST", "缺少 refresh_token");
        var rows = db.queryForList("""
                SELECT t.*, u.username, u.status, u.is_legacy, u.is_platform_admin
                FROM oauth_token t JOIN app_user u ON u.id = t.user_id
                WHERE t.refresh_hash = ? AND NOT t.revoked AND t.refresh_expires_at > now()
                FOR UPDATE OF t
                """, sha256Hex(rawRefresh));
        if (rows.isEmpty()) throw new ApiError(401, "INVALID_GRANT", "刷新凭据无效或已过期");
        var r = rows.get(0);
        if (!"ACTIVE".equals(r.get("status")) || (boolean) r.get("is_legacy")) {
            throw new ApiError(401, "INVALID_GRANT", "账号不可用");
        }
        long uid = (long) r.get("user_id");
        long wid = (long) r.get("workspace_id");
        if (rolesInWorkspace(uid, wid).isEmpty() && !Boolean.TRUE.equals(r.get("is_platform_admin"))) {
            db.update("UPDATE oauth_token SET revoked=true WHERE family_id=?", r.get("family_id"));
            throw new ApiError(403, "FORBIDDEN", "工作区成员资格已撤销");
        }
        // Rotate refresh token: revoke previous token
        db.update("UPDATE oauth_token SET revoked=true WHERE id=?", r.get("id"));
        return mintOAuthToken(uid, (String) r.get("username"), wid, (UUID) r.get("family_id"), (String) r.get("scope"));
    }

    private Map<String, Object> mintOAuthToken(long uid, String username, long wid, UUID familyId, String scope) {
        String access = randomToken(32);
        String refresh = randomToken(32);
        Instant now = Instant.now();
        Instant accessExp = now.plus(Duration.ofMinutes(accessTtlMinutes));
        Instant refreshExp = now.plus(Duration.ofDays(refreshTtlDays));
        db.update("""
                INSERT INTO oauth_token(id, family_id, user_id, workspace_id, access_hash, refresh_hash,
                    scope, access_expires_at, refresh_expires_at)
                VALUES (?,?,?,?,?,?,?,?,?)
                """, UUID.randomUUID(), familyId, uid, wid, sha256Hex(access), sha256Hex(refresh),
                scope == null ? "" : scope, Timestamp.from(accessExp), Timestamp.from(refreshExp));
        String wsCode = db.queryForObject("SELECT code FROM workspace WHERE id=?", String.class, wid);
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
    void revokeOAuthToken(String rawToken) {
        if (rawToken == null || rawToken.isBlank()) return;
        String h = sha256Hex(rawToken);
        var rows = db.queryForList("SELECT family_id, user_id, workspace_id FROM oauth_token WHERE access_hash=? OR refresh_hash=?", h, h);
        for (var r : rows) {
            db.update("UPDATE oauth_token SET revoked=true WHERE family_id=?", r.get("family_id"));
            audit.recordRaw((Long) r.get("workspace_id"), null, null, (Long) r.get("user_id"), "sdk", "SDK",
                    "oauth_revoke", "oauth_token", r.get("family_id").toString(), null, "SUCCESS", "客户端凭据已撤销", Map.of());
        }
    }

    // --- RBAC helpers ---
    boolean isActivePlatformAdmin(long userId) {
        var rows = db.queryForList("SELECT is_platform_admin, status, is_legacy FROM app_user WHERE id=?", userId);
        if (rows.isEmpty()) return false;
        var u = rows.get(0);
        return Boolean.TRUE.equals(u.get("is_platform_admin"))
                && "ACTIVE".equals(u.get("status"))
                && !Boolean.TRUE.equals(u.get("is_legacy"));
    }

    Set<String> rolesInWorkspace(long userId, long workspaceId) {
        var list = db.queryForList(
                "SELECT role FROM workspace_member WHERE user_id=? AND workspace_id=?",
                String.class, userId, workspaceId);
        return new LinkedHashSet<>(list);
    }

    List<Map<String, Object>> listUserWorkspaces(long userId, boolean isPlatformAdmin) {
        var all = db.queryForList("""
                SELECT w.id, w.code, w.name, w.description,
                       coalesce(array_agg(m.role ORDER BY m.role) FILTER (WHERE m.role IS NOT NULL), ARRAY[]::text[]) AS roles
                FROM workspace w
                LEFT JOIN workspace_member m ON m.workspace_id = w.id AND m.user_id = ?
                WHERE ? OR m.user_id IS NOT NULL
                GROUP BY w.id
                ORDER BY w.id
                """, userId, isPlatformAdmin);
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

    Set<String> requireWorkspaceMember(Principal principal, long workspaceId) {
        if (principal.tokenWorkspaceId() != null && !principal.tokenWorkspaceId().equals(workspaceId)) {
            audit.record(workspaceId, null, null, principal, "access_denied", "workspace",
                    String.valueOf(workspaceId), null, "DENIED", "跨工作区使用客户端凭据被拒绝", Map.of());
            throw new ApiError(403, "FORBIDDEN", "当前客户端授权仅限所属工作区使用");
        }
        Integer exists = db.queryForObject("SELECT count(*) FROM workspace WHERE id=?", Integer.class, workspaceId);
        if (exists == null || exists == 0) throw new ApiError(404, "NOT_FOUND", "工作区不存在");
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

    Set<String> requireWorkspaceRole(Principal principal, long workspaceId, String... allowedRoles) {
        if (principal.tokenWorkspaceId() != null && !principal.tokenWorkspaceId().equals(workspaceId)) {
            audit.record(workspaceId, null, null, principal, "access_denied", "workspace",
                    String.valueOf(workspaceId), null, "DENIED", "跨工作区访问被拒绝", Map.of());
            throw new ApiError(403, "FORBIDDEN", "当前客户端授权仅限所属工作区使用");
        }
        Integer exists = db.queryForObject("SELECT count(*) FROM workspace WHERE id=?", Integer.class, workspaceId);
        if (exists == null || exists == 0) throw new ApiError(404, "NOT_FOUND", "工作区不存在");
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

    void requirePlatformAdmin(Principal principal) {
        if (!principal.platformAdmin()) {
            audit.record(null, null, null, principal, "access_denied", "admin",
                    "", null, "DENIED", "非平台管理员尝试执行管理操作", Map.of());
            throw new ApiError(403, "FORBIDDEN", "仅平台管理员可执行该操作");
        }
    }

    void recordContributor(long revisionId, long userId, String action) {
        db.update("""
                INSERT INTO revision_contributor(revision_id, user_id, action)
                VALUES (?,?,?) ON CONFLICT DO NOTHING
                """, revisionId, userId, action);
    }

    void assertCanReview(Principal principal, long workspaceId, long datasetId, long revisionId) {
        requireWorkspaceRole(principal, workspaceId, "reviewer");
        if (principal.platformAdmin()) {
            return;
        }
        Integer selfWrites = db.queryForObject("""
                SELECT (
                    SELECT count(*) FROM revision_contributor WHERE revision_id=? AND user_id=?
                ) + (
                    SELECT count(*) FROM revision WHERE id=? AND (created_by=? OR submitted_by=?)
                )
                """, Integer.class, revisionId, principal.userId(), revisionId, principal.userId(), principal.userId());
        if (selfWrites != null && selfWrites > 0) {
            audit.record(workspaceId, datasetId, revisionId, principal, "self_review_blocked",
                    "revision", String.valueOf(revisionId), null, "DENIED", "禁止审核本人参与编写或提审的版本", Map.of());
            throw new ApiError(403, "SELF_REVIEW_FORBIDDEN", "职责分离：禁止审核本人创建、编辑或提审的版本");
        }
    }

    void assertOwnsWorkspaceResource(long expectedWsId, long actualWsId) {
        if (expectedWsId != actualWsId) {
            throw new ApiError(404, "NOT_FOUND", "找不到该资源或没有访问权限");
        }
    }
}
