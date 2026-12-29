package io.harnessdg.auth.service;

import io.harnessdg.auth.repository.AdminRepository;
import io.harnessdg.common.exception.ApiError;
import io.harnessdg.common.model.Card;
import io.harnessdg.common.model.Principal;
import io.harnessdg.common.service.AuditService;
import io.harnessdg.common.spi.WorkspaceSeedContributor;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import static io.harnessdg.common.exception.ApiError.check;

@Service
public class AdminService {
    private final AuthService auth;
    private final AdminRepository repo;
    private final AuditService audit;
    private final List<WorkspaceSeedContributor> seedContributors;

    public AdminService(AuthService auth, AdminRepository repo, AuditService audit,
                        List<WorkspaceSeedContributor> seedContributors) {
        this.auth = auth;
        this.repo = repo;
        this.audit = audit;
        this.seedContributors = seedContributors;
    }

    public List<Map<String, Object>> listWorkspaces(Principal principal) {
        return auth.listUserWorkspaces(principal.userId(), principal.platformAdmin());
    }

    @Transactional
    public Map<String, Object> createWorkspace(Principal principal, Map<String, String> body) {
        auth.requirePlatformAdmin(principal);
        String code = Card.clean(body.get("code"), 64);
        String name = Card.clean(body.get("name"), 100);
        String desc = Card.clean(body.get("description"), 500);
        check(code.matches("[a-z0-9][a-z0-9_-]{1,63}"), "工作区编码需以小写字母或数字开头，长度 2–64");
        check(!name.isEmpty(), "请输入工作区名称");
        long id = repo.insertWorkspace(code, name, desc);
        for (WorkspaceSeedContributor contributor : seedContributors) {
            contributor.onWorkspaceCreated(id, principal.userId());
        }
        audit.record(id, null, null, principal, "workspace_create", "workspace", String.valueOf(id),
                null, "SUCCESS", code + " · " + name, Map.of());
        return Map.of("id", id, "code", code, "name", name, "description", desc);
    }

    public List<Map<String, Object>> listUsers(Principal principal, String q) {
        auth.requirePlatformAdmin(principal);
        String kw = "%" + (q == null ? "" : q).strip().toLowerCase(Locale.ROOT) + "%";
        var rows = repo.searchUsers(kw);
        List<Map<String, Object>> out = new ArrayList<>();
        for (var r : rows) {
            var m = new LinkedHashMap<>(r);
            long uid = (long) r.get("id");
            m.put("memberships", repo.findUserMemberships(uid));
            out.add(m);
        }
        return out;
    }

    @Transactional
    public Map<String, Object> createUser(Principal principal, Map<String, Object> body) {
        auth.requirePlatformAdmin(principal);
        String username = Card.clean(Objects.toString(body.get("username"), ""), 64);
        String displayName = Card.clean(Objects.toString(body.get("display_name"), ""), 100);
        boolean isAdmin = Boolean.TRUE.equals(body.get("is_platform_admin"));
        check(username.matches("[A-Za-z0-9][A-Za-z0-9._-]{1,63}"), "用户名需以字母或数字开头，长度 2–64");
        check(!displayName.isEmpty(), "请输入显示名称");

        long uid = repo.insertPendingUser(username, displayName, isAdmin);
        if (body.get("workspace_id") instanceof Number wsNum && body.get("roles") instanceof List<?> roleList) {
            long wid = wsNum.longValue();
            for (Object ro : roleList) {
                String role = String.valueOf(ro);
                check(AuthService.WORKSPACE_ROLES.contains(role), "角色无效：" + role);
                repo.addMemberRoleIgnoreConflict(wid, uid, role, principal.userId());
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

    @Transactional
    public Map<String, Object> updateUser(Principal principal, long uid, Map<String, Object> body) {
        auth.requirePlatformAdmin(principal);
        var u = repo.lockUser(uid);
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
        if (wasActiveAdmin && !staysActiveAdmin && repo.countOtherActiveAdmins(uid) == 0) {
            throw new ApiError(409, "LAST_ADMIN", "禁止停用或降级最后一名有效平台管理员");
        }
        if ("DISABLED".equals(status)) {
            auth.revokeAllForUser(uid);
            auth.pauseUserActiveTransfers(uid, null, "账号已停用，上传任务已暂停");
        }
        repo.updateUser(uid, displayName, status, isAdmin, "ACTIVE".equals(status));
        audit.record(null, null, null, principal, "user_update", "user", String.valueOf(uid),
                null, "SUCCESS", u.get("username") + " -> " + status, Map.of("is_platform_admin", isAdmin));
        return Map.of("id", uid, "display_name", displayName, "status", status, "is_platform_admin", isAdmin);
    }

    @Transactional
    public Map<String, Object> unlockUser(Principal principal, long uid) {
        auth.requirePlatformAdmin(principal);
        if (repo.unlockUser(uid) != 1) throw new ApiError(404, "NOT_FOUND", "账号不存在或为历史账号");
        audit.record(null, null, null, principal, "user_unlock", "user", String.valueOf(uid),
                null, "SUCCESS", "解锁账号", Map.of());
        return Map.of("ok", true);
    }

    @Transactional
    public Map<String, Object> resetLink(Principal principal, long uid) {
        auth.requirePlatformAdmin(principal);
        var u = repo.findUserStatus(uid);
        check(!(boolean) u.get("is_legacy") && !"DISABLED".equals(u.get("status")), "历史或停用账号无法签发重置链接");
        String token = auth.createOneTimeToken(uid, "RESET");
        auth.revokeAllForUser(uid);
        audit.record(null, null, null, principal, "password_reset_issued", "user", String.valueOf(uid),
                null, "SUCCESS", "签发一次性密码重置链接", Map.of());
        return Map.of("reset_token", token, "reset_url", "/?reset=" + token);
    }

    public List<Map<String, Object>> listMembers(Principal principal, long wid) {
        auth.requirePlatformAdmin(principal);
        return repo.listWorkspaceMembers(wid);
    }

    @Transactional
    public Map<String, Object> setMemberRoles(Principal principal, long wid, long uid, Map<String, Object> body) {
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
        repo.deleteMemberRoles(wid, uid);
        for (String role : newRoles) {
            repo.insertMemberRole(wid, uid, role, principal.userId());
        }
        boolean isSuperAdmin = auth.isActivePlatformAdmin(uid);
        if (existing.contains("editor") && !newRoles.contains("editor") && !isSuperAdmin) {
            auth.pauseUserActiveTransfers(uid, wid, "编辑权限已收回，上传任务已暂停");
        }
        if (newRoles.isEmpty() && !isSuperAdmin) {
            repo.revokeOAuthForWorkspace(uid, wid);
        }
        audit.record(wid, null, null, principal, "member_roles_update", "workspace_member",
                wid + ":" + uid, null, "SUCCESS",
                "旧角色=" + existing + " -> 新角色=" + newRoles,
                Map.of("user_id", uid, "roles", newRoles));
        return Map.of("workspace_id", wid, "user_id", uid, "roles", newRoles);
    }
}
