package io.harnessdg.auth.repository;

import java.sql.Timestamp;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class AuthRepository {
    private final JdbcTemplate db;

    public AuthRepository(JdbcTemplate db) {
        this.db = db;
    }

    public int countActivePlatformAdmins() {
        Integer n = db.queryForObject(
                "SELECT count(*) FROM app_user WHERE is_platform_admin = true AND status = 'ACTIVE'",
                Integer.class);
        return n == null ? 0 : n;
    }

    public List<Map<String, Object>> findUserIdByUsername(String username) {
        return db.queryForList("SELECT id FROM app_user WHERE username = ?", username);
    }

    public long insertBootstrapAdmin(String username, String displayName, String passwordHash) {
        return db.queryForObject("""
                INSERT INTO app_user(username, display_name, password_hash, status, is_platform_admin, is_legacy)
                VALUES (?, ?, ?, 'ACTIVE', true, false) RETURNING id
                """, Long.class, username, displayName, passwordHash);
    }

    public void resetUserAsActiveAdmin(long uid, String passwordHash) {
        db.update("""
                UPDATE app_user SET password_hash=?, status='ACTIVE', is_platform_admin=true,
                failed_attempts=0, locked_until=NULL, updated_at=now() WHERE id=?
                """, passwordHash, uid);
    }

    public List<Map<String, Object>> lockUserByUsername(String username) {
        return db.queryForList("""
                SELECT id, username, display_name, password_hash, status, is_platform_admin,
                       is_legacy, failed_attempts, locked_until
                FROM app_user WHERE username = ? FOR UPDATE
                """, username);
    }

    public void lockUserAccount(long uid, int fails, Timestamp until) {
        db.update("""
                UPDATE app_user SET failed_attempts=?, status='LOCKED', locked_until=?, updated_at=now()
                WHERE id=?
                """, fails, until, uid);
    }

    public void updateFailedAttempts(long uid, int fails) {
        db.update("UPDATE app_user SET failed_attempts=?, updated_at=now() WHERE id=?", fails, uid);
    }

    public void resetLoginState(long uid) {
        db.update("""
                UPDATE app_user SET status='ACTIVE', failed_attempts=0, locked_until=NULL, updated_at=now()
                WHERE id=?
                """, uid);
    }

    public void insertSession(UUID sessionId, String tokenHash, String csrfToken, long uid, String userAgent, Timestamp expires) {
        db.update("""
                INSERT INTO user_session(id, token_hash, csrf_token, user_id, user_agent, expires_at)
                VALUES (?,?,?,?,?,?)
                """, sessionId, tokenHash, csrfToken, uid, userAgent, expires);
    }

    public List<Map<String, Object>> findActiveSessionByHash(String tokenHash) {
        return db.queryForList("""
                SELECT s.id AS sid, s.csrf_token, u.id AS uid, u.username, u.display_name, u.is_platform_admin
                FROM user_session s JOIN app_user u ON u.id = s.user_id
                WHERE s.token_hash = ? AND NOT s.revoked AND s.expires_at > now()
                  AND u.status = 'ACTIVE' AND NOT u.is_legacy
                """, tokenHash);
    }

    public void touchSession(UUID sid) {
        db.update("UPDATE user_session SET last_seen_at = now() WHERE id = ?", sid);
    }

    public List<Map<String, Object>> findActiveOAuthAccessByHash(String accessHash) {
        return db.queryForList("""
                SELECT t.id AS tid, t.workspace_id, t.scope, u.id AS uid, u.username, u.display_name, u.is_platform_admin
                FROM oauth_token t JOIN app_user u ON u.id = t.user_id
                WHERE t.access_hash = ? AND NOT t.revoked AND t.access_expires_at > now()
                  AND u.status = 'ACTIVE' AND NOT u.is_legacy
                """, accessHash);
    }

    public void revokeSessionById(UUID sid) {
        db.update("UPDATE user_session SET revoked=true WHERE id=?", sid);
    }

    public void revokeOAuthTokenById(UUID tid) {
        db.update("UPDATE oauth_token SET revoked=true WHERE id=?", tid);
    }

    public void revokeAllForUser(long userId) {
        db.update("UPDATE user_session SET revoked=true WHERE user_id=? AND NOT revoked", userId);
        db.update("UPDATE oauth_token SET revoked=true WHERE user_id=? AND NOT revoked", userId);
        db.update("UPDATE oauth_auth_code SET used_at=now() WHERE user_id=? AND used_at IS NULL", userId);
    }

    public void pauseUserActiveTransfers(long userId, Long workspaceId, String reason) {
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

    public void invalidateUnusedTokens(long userId, String purpose) {
        if (purpose == null) {
            db.update("UPDATE user_token SET used_at=now() WHERE user_id=? AND used_at IS NULL", userId);
        } else {
            db.update("UPDATE user_token SET used_at=now() WHERE user_id=? AND purpose=? AND used_at IS NULL", userId, purpose);
        }
    }

    public void insertOneTimeToken(UUID id, String tokenHash, long userId, String purpose, Timestamp expires) {
        db.update("""
                INSERT INTO user_token(id, token_hash, user_id, purpose, expires_at)
                VALUES (?,?,?,?,?)
                """, id, tokenHash, userId, purpose, expires);
    }

    public List<Map<String, Object>> lockValidPasswordToken(String tokenHash, String purpose) {
        return db.queryForList("""
                SELECT t.id, t.user_id, t.purpose, u.username, u.status
                FROM user_token t JOIN app_user u ON u.id = t.user_id
                WHERE t.token_hash = ? AND t.purpose = ? AND t.used_at IS NULL AND t.expires_at > now()
                FOR UPDATE OF t, u
                """, tokenHash, purpose);
    }

    public void activateUserWithPassword(long uid, String passwordHash) {
        db.update("""
                UPDATE app_user SET password_hash=?, status='ACTIVE', failed_attempts=0, locked_until=NULL, updated_at=now()
                WHERE id=?
                """, passwordHash, uid);
    }

    public boolean workspaceExists(long workspaceId) {
        Integer n = db.queryForObject("SELECT count(*) FROM workspace WHERE id=?", Integer.class, workspaceId);
        return n != null && n > 0;
    }

    public String findWorkspaceCode(long workspaceId) {
        return db.queryForObject("SELECT code FROM workspace WHERE id=?", String.class, workspaceId);
    }

    public void insertAuthCode(String codeHash, long userId, long workspaceId, String clientId,
                               String redirectUri, String codeChallenge, String scope, Timestamp expires) {
        db.update("""
                INSERT INTO oauth_auth_code(code_hash, user_id, workspace_id, client_id, redirect_uri,
                    code_challenge, code_challenge_method, scope, expires_at)
                VALUES (?,?,?,?,?,?,'S256',?,?)
                """, codeHash, userId, workspaceId, clientId, redirectUri, codeChallenge, scope, expires);
    }

    public List<Map<String, Object>> lockValidAuthCode(String codeHash) {
        return db.queryForList("""
                SELECT c.*, u.username, u.status, u.is_legacy
                FROM oauth_auth_code c JOIN app_user u ON u.id = c.user_id
                WHERE c.code_hash = ? AND c.used_at IS NULL AND c.expires_at > now()
                FOR UPDATE OF c
                """, codeHash);
    }

    public void markAuthCodeUsed(String codeHash) {
        db.update("UPDATE oauth_auth_code SET used_at=now() WHERE code_hash=?", codeHash);
    }

    public List<Map<String, Object>> lockValidRefreshToken(String refreshHash) {
        return db.queryForList("""
                SELECT t.*, u.username, u.status, u.is_legacy, u.is_platform_admin
                FROM oauth_token t JOIN app_user u ON u.id = t.user_id
                WHERE t.refresh_hash = ? AND NOT t.revoked AND t.refresh_expires_at > now()
                FOR UPDATE OF t
                """, refreshHash);
    }

    public void revokeOAuthFamily(Object familyId) {
        db.update("UPDATE oauth_token SET revoked=true WHERE family_id=?", familyId);
    }

    public void insertOAuthToken(UUID id, UUID familyId, long uid, long wid, String accessHash,
                                 String refreshHash, String scope, Timestamp accessExp, Timestamp refreshExp) {
        db.update("""
                INSERT INTO oauth_token(id, family_id, user_id, workspace_id, access_hash, refresh_hash,
                    scope, access_expires_at, refresh_expires_at)
                VALUES (?,?,?,?,?,?,?,?,?)
                """, id, familyId, uid, wid, accessHash, refreshHash, scope, accessExp, refreshExp);
    }

    public List<Map<String, Object>> findOAuthTokensByHash(String tokenHash) {
        return db.queryForList(
                "SELECT family_id, user_id, workspace_id FROM oauth_token WHERE access_hash=? OR refresh_hash=?",
                tokenHash, tokenHash);
    }

    public List<Map<String, Object>> findUserAdminFlags(long userId) {
        return db.queryForList("SELECT is_platform_admin, status, is_legacy FROM app_user WHERE id=?", userId);
    }

    public List<String> findUserRolesInWorkspace(long userId, long workspaceId) {
        return db.queryForList(
                "SELECT role FROM workspace_member WHERE user_id=? AND workspace_id=?",
                String.class, userId, workspaceId);
    }

    public List<Map<String, Object>> findUserWorkspaces(long userId, boolean isPlatformAdmin) {
        return db.queryForList("""
                SELECT w.id, w.code, w.name, w.description,
                       coalesce(array_agg(m.role ORDER BY m.role) FILTER (WHERE m.role IS NOT NULL), ARRAY[]::text[]) AS roles
                FROM workspace w
                LEFT JOIN workspace_member m ON m.workspace_id = w.id AND m.user_id = ?
                WHERE ? OR m.user_id IS NOT NULL
                GROUP BY w.id
                ORDER BY w.id
                """, userId, isPlatformAdmin);
    }

    public void insertRevisionContributor(long revisionId, long userId, String action) {
        db.update("""
                INSERT INTO revision_contributor(revision_id, user_id, action)
                VALUES (?,?,?) ON CONFLICT DO NOTHING
                """, revisionId, userId, action);
    }

    public int countSelfWrites(long revisionId, long userId) {
        Integer n = db.queryForObject("""
                SELECT (
                    SELECT count(*) FROM revision_contributor WHERE revision_id=? AND user_id=?
                ) + (
                    SELECT count(*) FROM revision WHERE id=? AND (created_by=? OR submitted_by=?)
                )
                """, Integer.class, revisionId, userId, revisionId, userId, userId);
        return n == null ? 0 : n;
    }
}
