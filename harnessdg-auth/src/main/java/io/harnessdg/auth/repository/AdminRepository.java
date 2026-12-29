package io.harnessdg.auth.repository;

import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class AdminRepository {
    private final JdbcTemplate db;

    public AdminRepository(JdbcTemplate db) {
        this.db = db;
    }

    public long insertWorkspace(String code, String name, String desc) {
        return db.queryForObject(
                "INSERT INTO workspace(code, name, description) VALUES (?,?,?) RETURNING id",
                Long.class, code, name, desc);
    }

    public List<Map<String, Object>> searchUsers(String keywordLike) {
        return db.queryForList("""
                SELECT id, username, display_name, status, is_platform_admin, is_legacy,
                       failed_attempts, locked_until, created_at, updated_at
                FROM app_user
                WHERE lower(username) LIKE ? OR lower(display_name) LIKE ?
                ORDER BY is_legacy ASC, id ASC
                """, keywordLike, keywordLike);
    }

    public List<Map<String, Object>> findUserMemberships(long uid) {
        return db.queryForList("""
                SELECT m.workspace_id, w.code AS workspace_code, w.name AS workspace_name, m.role
                FROM workspace_member m JOIN workspace w ON w.id = m.workspace_id
                WHERE m.user_id = ? ORDER BY m.workspace_id, m.role
                """, uid);
    }

    public long insertPendingUser(String username, String displayName, boolean isAdmin) {
        return db.queryForObject("""
                INSERT INTO app_user(username, display_name, status, is_platform_admin, is_legacy)
                VALUES (?, ?, 'PENDING', ?, false) RETURNING id
                """, Long.class, username, displayName, isAdmin);
    }

    public void addMemberRoleIgnoreConflict(long wid, long uid, String role, long grantedBy) {
        db.update("""
                INSERT INTO workspace_member(workspace_id, user_id, role, granted_by)
                VALUES (?,?,?,?) ON CONFLICT DO NOTHING
                """, wid, uid, role, grantedBy);
    }

    public Map<String, Object> lockUser(long uid) {
        return db.queryForMap("SELECT * FROM app_user WHERE id=? FOR UPDATE", uid);
    }

    public int countOtherActiveAdmins(long excludeUid) {
        Integer n = db.queryForObject(
                "SELECT count(*) FROM app_user WHERE is_platform_admin=true AND status='ACTIVE' AND id<>?",
                Integer.class, excludeUid);
        return n == null ? 0 : n;
    }

    public void updateUser(long uid, String displayName, String status, boolean isAdmin, boolean clearLock) {
        if (clearLock) {
            db.update("""
                    UPDATE app_user SET display_name=?, status=?, is_platform_admin=?,
                    failed_attempts=0, locked_until=NULL, updated_at=now() WHERE id=?
                    """, displayName, status, isAdmin, uid);
        } else {
            db.update("""
                    UPDATE app_user SET display_name=?, status=?, is_platform_admin=?, updated_at=now() WHERE id=?
                    """, displayName, status, isAdmin, uid);
        }
    }

    public int unlockUser(long uid) {
        return db.update("""
                UPDATE app_user SET status='ACTIVE', failed_attempts=0, locked_until=NULL, updated_at=now()
                WHERE id=? AND NOT is_legacy
                """, uid);
    }

    public Map<String, Object> findUserStatus(long uid) {
        return db.queryForMap("SELECT username, status, is_legacy FROM app_user WHERE id=?", uid);
    }

    public List<Map<String, Object>> listWorkspaceMembers(long wid) {
        return db.queryForList("""
                SELECT u.id AS user_id, u.username, u.display_name, u.status,
                       array_agg(m.role ORDER BY m.role) AS roles
                FROM workspace_member m JOIN app_user u ON u.id = m.user_id
                WHERE m.workspace_id = ?
                GROUP BY u.id ORDER BY u.id
                """, wid);
    }

    public void deleteMemberRoles(long wid, long uid) {
        db.update("DELETE FROM workspace_member WHERE workspace_id=? AND user_id=?", wid, uid);
    }

    public void insertMemberRole(long wid, long uid, String role, long grantedBy) {
        db.update("INSERT INTO workspace_member(workspace_id, user_id, role, granted_by) VALUES (?,?,?,?)",
                wid, uid, role, grantedBy);
    }

    public void revokeOAuthForWorkspace(long uid, long wid) {
        db.update("UPDATE oauth_token SET revoked=true WHERE user_id=? AND workspace_id=?", uid, wid);
    }
}
