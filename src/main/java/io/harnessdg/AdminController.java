package io.harnessdg;

import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import static io.harnessdg.ApiError.check;

@RestController
@RequestMapping("/api/v2")
class AdminController {
    private final AuthService auth;
    private final JdbcTemplate db;
    private final AuditService audit;
    private final DictionaryService dicts;

    AdminController(AuthService auth, JdbcTemplate db, AuditService audit, DictionaryService dicts) {
        this.auth = auth;
        this.db = db;
        this.audit = audit;
        this.dicts = dicts;
    }

    @GetMapping("/workspaces")
    List<Map<String, Object>> listWorkspaces(@RequestAttribute(Principal.ATTR) Principal principal) {
        return auth.listUserWorkspaces(principal.userId(), principal.platformAdmin());
    }

    @PostMapping("/workspaces")
    @Transactional
    Map<String, Object> createWorkspace(@RequestAttribute(Principal.ATTR) Principal principal,
                                        @RequestBody Map<String, String> body) {
        auth.requirePlatformAdmin(principal);
        String code = Card.clean(body.get("code"), 64);
        String name = Card.clean(body.get("name"), 100);
        String desc = Card.clean(body.get("description"), 500);
        check(code.matches("[a-z0-9][a-z0-9_-]{1,63}"), "工作区编码需以小写字母或数字开头，长度 2–64");
        check(!name.isEmpty(), "请输入工作区名称");
        long id = db.queryForObject(
                "INSERT INTO workspace(code, name, description) VALUES (?,?,?) RETURNING id",
                Long.class, code, name, desc);
        dicts.seedDefaultDictionaries(id, principal.userId());
        audit.record(id, null, null, principal, "workspace_create", "workspace", String.valueOf(id),
                null, "SUCCESS", code + " · " + name, Map.of());
        return Map.of("id", id, "code", code, "name", name, "description", desc);
    }

    @GetMapping("/users")
    List<Map<String, Object>> listUsers(@RequestAttribute(Principal.ATTR) Principal principal,
                                        @RequestParam(defaultValue = "") String q) {
        auth.requirePlatformAdmin(principal);
        String kw = "%" + q.strip().toLowerCase(Locale.ROOT) + "%";
        var rows = db.queryForList("""
                SELECT id, username, display_name, status, is_platform_admin, is_legacy,
                       failed_attempts, locked_until, created_at, updated_at
                FROM app_user
                WHERE lower(username) LIKE ? OR lower(display_name) LIKE ?
                ORDER BY is_legacy ASC, id ASC
                """, kw, kw);
        List<Map<String, Object>> out = new ArrayList<>();
        for (var r : rows) {
            var m = new LinkedHashMap<>(r);
            long uid = (long) r.get("id");
            m.put("memberships", db.queryForList("""
                    SELECT m.workspace_id, w.code AS workspace_code, w.name AS workspace_name, m.role
                    FROM workspace_member m JOIN workspace w ON w.id = m.workspace_id
                    WHERE m.user_id = ? ORDER BY m.workspace_id, m.role
                    """, uid));
            out.add(m);
        }
        return out;
    }

    @PostMapping("/users")
    @Transactional
    Map<String, Object> createUser(@RequestAttribute(Principal.ATTR) Principal principal,
                                   @RequestBody Map<String, Object> body) {
        auth.requirePlatformAdmin(principal);
        String username = Card.clean(Objects.toString(body.get("username"), ""), 64);
        String displayName = Card.clean(Objects.toString(body.get("display_name"), ""), 100);
        boolean isAdmin = Boolean.TRUE.equals(body.get("is_platform_admin"));
        check(username.matches("[A-Za-z0-9][A-Za-z0-9._-]{1,63}"), "用户名需以字母或数字开头，长度 2–64");
        check(!displayName.isEmpty(), "请输入显示名称");

        long uid = db.queryForObject("""
                INSERT INTO app_user(username, display_name, status, is_platform_admin, is_legacy)
                VALUES (?, ?, 'PENDING', ?, false) RETURNING id
                """, Long.class, username, displayName, isAdmin);

        if (body.get("workspace_id") instanceof Number wsNum && body.get("roles") instanceof List<?> roleList) {
            long wid = wsNum.longValue();
            for (Object ro : roleList) {
                String role = String.valueOf(ro);
                check(AuthService.WORKSPACE_ROLES.contains(role), "角色无效：" + role);
                db.update("""
                        INSERT INTO workspace_member(workspace_id, user_id, role, granted_by)
                        VALUES (?,?,?,?) ON CONFLICT DO NOTHING
                        """, wid, uid, role, principal.userId());
            }
        }
        String inviteToken = auth.createOneTimeToken(uid, "INVITE");
        audit.record(null, null, null, principal, "user_create", "user", String.valueOf(uid),
                null, "SUCCESS", username + " · " + displayName, Map.of("is_platform_admin", isAdmin));
        var out = new LinkedHashMap<String, Object>();
        out.put("id", uid);
        out.put("username", username);
        out.put("display_name", displayName);
        out.put("status", "PENDING");
        out.put("invite_token", inviteToken);
        out.put("invite_url", "/?activate=" + inviteToken);
        return out;
    }

    @PatchMapping("/users/{uid}")
    @Transactional
    Map<String, Object> updateUser(@RequestAttribute(Principal.ATTR) Principal principal,
                                   @PathVariable long uid, @RequestBody Map<String, Object> body) {
        auth.requirePlatformAdmin(principal);
        var u = db.queryForMap("SELECT * FROM app_user WHERE id=? FOR UPDATE", uid);
        String displayName = body.containsKey("display_name")
                ? Card.clean(Objects.toString(body.get("display_name"), ""), 100)
                : (String) u.get("display_name");
        check(!displayName.isEmpty(), "显示名称不能为空");
        String status = body.containsKey("status")
                ? Objects.toString(body.get("status"), "")
                : (String) u.get("status");
        check(Set.of("PENDING", "ACTIVE", "LOCKED", "DISABLED").contains(status), "账号状态无效");
        boolean isAdmin = body.containsKey("is_platform_admin")
                ? Boolean.TRUE.equals(body.get("is_platform_admin"))
                : (boolean) u.get("is_platform_admin");

        boolean wasActiveAdmin = (boolean) u.get("is_platform_admin") && "ACTIVE".equals(u.get("status"));
        boolean staysActiveAdmin = isAdmin && "ACTIVE".equals(status);
        if (wasActiveAdmin && !staysActiveAdmin) {
            Integer others = db.queryForObject(
                    "SELECT count(*) FROM app_user WHERE is_platform_admin=true AND status='ACTIVE' AND id<>?",
                    Integer.class, uid);
            if (others == null || others == 0) {
                throw new ApiError(409, "LAST_ADMIN", "禁止停用或降级最后一名有效平台管理员");
            }
        }
        if ("DISABLED".equals(status)) {
            auth.revokeAllForUser(uid);
            auth.pauseUserActiveTransfers(uid, null, "账号已停用，上传任务已暂停");
        }
        if ("ACTIVE".equals(status)) {
            db.update("""
                    UPDATE app_user SET display_name=?, status=?, is_platform_admin=?,
                    failed_attempts=0, locked_until=NULL, updated_at=now() WHERE id=?
                    """, displayName, status, isAdmin, uid);
        } else {
            db.update("""
                    UPDATE app_user SET display_name=?, status=?, is_platform_admin=?, updated_at=now() WHERE id=?
                    """, displayName, status, isAdmin, uid);
        }
        audit.record(null, null, null, principal, "user_update", "user", String.valueOf(uid),
                null, "SUCCESS", u.get("username") + " -> " + status, Map.of("is_platform_admin", isAdmin));
        return Map.of("id", uid, "display_name", displayName, "status", status, "is_platform_admin", isAdmin);
    }

    @PostMapping("/users/{uid}/unlock")
    @Transactional
    Map<String, Object> unlockUser(@RequestAttribute(Principal.ATTR) Principal principal, @PathVariable long uid) {
        auth.requirePlatformAdmin(principal);
        int updated = db.update("""
                UPDATE app_user SET status='ACTIVE', failed_attempts=0, locked_until=NULL, updated_at=now()
                WHERE id=? AND NOT is_legacy
                """, uid);
        if (updated != 1) throw new ApiError(404, "NOT_FOUND", "账号不存在或为历史账号");
        audit.record(null, null, null, principal, "user_unlock", "user", String.valueOf(uid),
                null, "SUCCESS", "解锁账号", Map.of());
        return Map.of("ok", true);
    }

    @PostMapping("/users/{uid}/reset-link")
    @Transactional
    Map<String, Object> resetLink(@RequestAttribute(Principal.ATTR) Principal principal, @PathVariable long uid) {
        auth.requirePlatformAdmin(principal);
        var u = db.queryForMap("SELECT username, status, is_legacy FROM app_user WHERE id=?", uid);
        check(!(boolean) u.get("is_legacy") && !"DISABLED".equals(u.get("status")), "历史或停用账号无法签发重置链接");
        String token = auth.createOneTimeToken(uid, "RESET");
        auth.revokeAllForUser(uid);
        audit.record(null, null, null, principal, "password_reset_issued", "user", String.valueOf(uid),
                null, "SUCCESS", "签发一次性密码重置链接", Map.of());
        return Map.of("reset_token", token, "reset_url", "/?reset=" + token);
    }

    @GetMapping("/workspaces/{wid}/members")
    List<Map<String, Object>> listMembers(@RequestAttribute(Principal.ATTR) Principal principal, @PathVariable long wid) {
        auth.requirePlatformAdmin(principal);
        return db.queryForList("""
                SELECT u.id AS user_id, u.username, u.display_name, u.status,
                       array_agg(m.role ORDER BY m.role) AS roles
                FROM workspace_member m JOIN app_user u ON u.id = m.user_id
                WHERE m.workspace_id = ?
                GROUP BY u.id ORDER BY u.id
                """, wid);
    }

    @PutMapping("/workspaces/{wid}/members/{uid}")
    @Transactional
    Map<String, Object> setMemberRoles(@RequestAttribute(Principal.ATTR) Principal principal,
                                       @PathVariable long wid, @PathVariable long uid,
                                       @RequestBody Map<String, Object> body) {
        auth.requirePlatformAdmin(principal);
        Object rawRoles = body.get("roles");
        Set<String> newRoles = new LinkedHashSet<>();
        if (rawRoles instanceof List<?> list) {
            for (Object ro : list) {
                String r = String.valueOf(ro);
                check(AuthService.WORKSPACE_ROLES.contains(r), "无效的工作区角色：" + r);
                newRoles.add(r);
            }
        }
        Set<String> existing = auth.rolesInWorkspace(uid, wid);
        db.update("DELETE FROM workspace_member WHERE workspace_id=? AND user_id=?", wid, uid);
        for (String role : newRoles) {
            db.update("INSERT INTO workspace_member(workspace_id, user_id, role, granted_by) VALUES (?,?,?,?)",
                    wid, uid, role, principal.userId());
        }
        boolean isSuperAdmin = auth.isActivePlatformAdmin(uid);
        if (existing.contains("editor") && !newRoles.contains("editor") && !isSuperAdmin) {
            auth.pauseUserActiveTransfers(uid, wid, "编辑权限已收回，上传任务已暂停");
        }
        if (newRoles.isEmpty() && !isSuperAdmin) {
            db.update("UPDATE oauth_token SET revoked=true WHERE user_id=? AND workspace_id=?", uid, wid);
        }
        audit.record(wid, null, null, principal, "member_roles_update", "workspace_member",
                wid + ":" + uid, null, "SUCCESS",
                "旧角色=" + existing + " -> 新角色=" + newRoles,
                Map.of("user_id", uid, "roles", newRoles));
        return Map.of("workspace_id", wid, "user_id", uid, "roles", newRoles);
    }
}
