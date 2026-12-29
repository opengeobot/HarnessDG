package io.harnessdg.dataset.repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class ShareAndAclRepository {
    private final JdbcTemplate db;

    public ShareAndAclRepository(JdbcTemplate db) {
        this.db = db;
    }

    // ---- Dataset ACL ----
    public List<Map<String, Object>> listAcl(long wid, long did) {
        return db.queryForList("""
                SELECT a.*, u.username AS granted_by_username
                FROM dataset_acl a
                LEFT JOIN app_user u ON u.id = a.granted_by
                WHERE a.workspace_id=? AND a.dataset_id=?
                ORDER BY a.id DESC
                """, wid, did);
    }

    public long insertAcl(long wid, long did, String subjectType, long subjectId, String effect,
                          String permission, Long shareViewId, String subStatus, Long grantedBy, Instant expiresAt) {
        return db.queryForObject("""
                INSERT INTO dataset_acl(workspace_id, dataset_id, subject_type, subject_id, effect,
                    permission, share_view_id, subscription_status, granted_by, expires_at)
                VALUES (?,?,?,?,?,?,?,?,?,?) RETURNING id
                """, Long.class, wid, did, subjectType, subjectId, effect, permission, shareViewId, subStatus, grantedBy,
                expiresAt == null ? null : Timestamp.from(expiresAt));
    }

    public int updateAclSubscriptionStatus(long wid, long did, long aclId, String status) {
        return db.update("""
                UPDATE dataset_acl SET subscription_status=?, updated_at=clock_timestamp()
                WHERE id=? AND workspace_id=? AND dataset_id=?
                """, status, aclId, wid, did);
    }

    public int deleteAcl(long wid, long did, long aclId) {
        return db.update("DELETE FROM dataset_acl WHERE id=? AND workspace_id=? AND dataset_id=?", aclId, wid, did);
    }

    // ---- Service accounts ----
    public long insertServiceAccount(long wid, String code, String name, String desc, Long createdBy) {
        return db.queryForObject("""
                INSERT INTO service_account(workspace_id, code, name, description, status, created_by)
                VALUES (?,?,?,?,'ACTIVE',?) RETURNING id
                """, Long.class, wid, code, name, desc == null ? "" : desc, createdBy);
    }

    public List<Map<String, Object>> listServiceAccounts(long wid) {
        return db.queryForList("SELECT * FROM service_account WHERE workspace_id=? ORDER BY id DESC", wid);
    }

    public Optional<Map<String, Object>> findServiceAccount(long wid, long saId) {
        var rows = db.queryForList("SELECT * FROM service_account WHERE workspace_id=? AND id=?", wid, saId);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    public int updateServiceAccountStatus(long wid, long saId, String status) {
        return db.update("UPDATE service_account SET status=?, updated_at=clock_timestamp() WHERE workspace_id=? AND id=?",
                status, wid, saId);
    }

    // ---- Share views ----
    public long insertShareView(String publicId, long wid, long did, long branchId, Long revId,
                                String name, String desc, String mode,
                                String rowFiltersJson, String allowedColsJson, String maskingRulesJson,
                                boolean allowDownload, boolean allowQuery, String authMode,
                                boolean requireDua, String duaVersion, String duaTextMd, Long createdBy) {
        return db.queryForObject("""
                INSERT INTO share_view(
                    public_id, workspace_id, dataset_id, branch_id, revision_id, name, description, mode,
                    row_filters_json, allowed_columns_json, masking_rules_json,
                    allow_download, allow_query, auth_mode, require_dua, dua_version, dua_text_md,
                    rule_version, status, created_by
                ) VALUES (?,?,?,?,?,?,?,?,?::jsonb,?::jsonb,?::jsonb,?,?,?,?,?,?,'v3.0','ACTIVE',?)
                RETURNING id
                """, Long.class, publicId, wid, did, branchId, revId, name, desc == null ? "" : desc, mode,
                rowFiltersJson, allowedColsJson, maskingRulesJson,
                allowDownload, allowQuery, authMode, requireDua,
                duaVersion == null || duaVersion.isBlank() ? "1.0" : duaVersion,
                duaTextMd == null ? "" : duaTextMd, createdBy);
    }

    public void updateShareViewMaterialized(long svId, long matBranchId, long matRevId) {
        db.update("""
                UPDATE share_view SET materialized_branch_id=?, materialized_rev_id=?, updated_at=clock_timestamp()
                WHERE id=?
                """, matBranchId, matRevId, svId);
    }

    public List<Map<String, Object>> listShareViews(long wid, long did) {
        return db.queryForList("""
                SELECT sv.*, b.name AS branch_name, r.number AS revision_number
                FROM share_view sv
                JOIN dataset_branch b ON b.id = sv.branch_id
                LEFT JOIN revision r ON r.id = sv.revision_id
                WHERE sv.workspace_id=? AND sv.dataset_id=?
                ORDER BY sv.id DESC
                """, wid, did);
    }

    public Optional<Map<String, Object>> findShareViewById(long wid, long did, long svId) {
        var rows = db.queryForList("""
                SELECT sv.*, d.archived AS dataset_archived, b.head_revision_id AS branch_head_rev_id
                FROM share_view sv
                JOIN dataset d ON d.id = sv.dataset_id
                JOIN dataset_branch b ON b.id = sv.branch_id
                WHERE sv.workspace_id=? AND sv.dataset_id=? AND sv.id=?
                """, wid, did, svId);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    public Optional<Map<String, Object>> findShareViewByPublicId(String publicId) {
        var rows = db.queryForList("""
                SELECT sv.*, d.archived AS dataset_archived, d.slug AS dataset_slug,
                       b.head_revision_id AS branch_head_rev_id,
                       r.state AS target_rev_state, r.number AS target_rev_number,
                       mr.state AS mat_rev_state
                FROM share_view sv
                JOIN dataset d ON d.id = sv.dataset_id
                JOIN dataset_branch b ON b.id = sv.branch_id
                LEFT JOIN revision r ON r.id = coalesce(sv.revision_id, b.head_revision_id)
                LEFT JOIN revision mr ON mr.id = sv.materialized_rev_id
                WHERE sv.public_id=?
                """, publicId);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    public void revokeShareView(long svId) {
        db.update("UPDATE share_view SET status='REVOKED', updated_at=clock_timestamp() WHERE id=?", svId);
        db.update("UPDATE access_token SET revoked_at=now() WHERE share_view_id=? AND revoked_at IS NULL", svId);
        db.update("""
                UPDATE revision SET state='WITHDRAWN', withdraw_reason='分享视图已撤销', withdrawn_at=now()
                WHERE id = (SELECT materialized_rev_id FROM share_view WHERE id=?)
                  AND state='PUBLISHED'
                """, svId);
    }

    // ---- Access tokens ----
    public long insertAccessToken(long wid, String tokenType, String name, String prefix, String tokenHash,
                                  Long userId, Long saId, Long datasetId, Long targetBranchId, Long shareViewId,
                                  String scopes, String authMode, String passcodeHash,
                                  Integer maxDownloads, Long maxBytes, int rateLimit,
                                  Long createdBy, Instant expiresAt) {
        return db.queryForObject("""
                INSERT INTO access_token(
                    workspace_id, token_type, name, token_prefix, token_hash,
                    user_id, service_account_id, dataset_id, target_branch_id, share_view_id,
                    scopes, auth_mode, passcode_hash, max_downloads, max_bytes, rate_limit_per_min,
                    created_by, expires_at
                ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                RETURNING id
                """, Long.class, wid, tokenType, name, prefix, tokenHash,
                userId, saId, datasetId, targetBranchId, shareViewId,
                scopes, authMode, passcodeHash, maxDownloads, maxBytes, rateLimit,
                createdBy, expiresAt == null ? null : Timestamp.from(expiresAt));
    }

    public List<Map<String, Object>> listTokens(long wid, String tokenType) {
        return db.queryForList("""
                SELECT id, workspace_id, token_type, name, token_prefix, user_id, service_account_id,
                       dataset_id, target_branch_id, share_view_id, scopes, auth_mode,
                       (passcode_hash IS NOT NULL) AS has_passcode,
                       max_downloads, used_downloads, max_bytes, used_bytes, rate_limit_per_min,
                       expires_at, revoked_at, last_used_at, created_at
                FROM access_token
                WHERE workspace_id=? AND (? = '' OR token_type = ?)
                ORDER BY id DESC
                """, wid, tokenType == null ? "" : tokenType, tokenType == null ? "" : tokenType);
    }

    public Optional<Map<String, Object>> findTokenById(long tokenId) {
        var rows = db.queryForList("SELECT * FROM access_token WHERE id=?", tokenId);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    public int revokeToken(long wid, long tokenId) {
        return db.update("UPDATE access_token SET revoked_at=now() WHERE workspace_id=? AND id=? AND revoked_at IS NULL",
                wid, tokenId);
    }

    public int reserveDownloadQuota(long tokenId, long bytes) {
        return db.update("""
                UPDATE access_token
                SET used_downloads = used_downloads + 1,
                    used_bytes = used_bytes + ?,
                    last_used_at = now()
                WHERE id = ?
                  AND revoked_at IS NULL
                  AND (expires_at IS NULL OR expires_at > now())
                  AND (max_downloads IS NULL OR used_downloads + 1 <= max_downloads)
                  AND (max_bytes IS NULL OR used_bytes + ? <= max_bytes)
                """, bytes, tokenId, bytes);
    }

    public int reserveUploadQuota(long tokenId, long bytes) {
        return db.update("""
                UPDATE access_token
                SET used_bytes = used_bytes + ?,
                    last_used_at = now()
                WHERE id = ?
                  AND revoked_at IS NULL
                  AND (expires_at IS NULL OR expires_at > now())
                  AND (max_bytes IS NULL OR used_bytes + ? <= max_bytes)
                """, bytes, tokenId, bytes);
    }

    // ---- DUA acceptance ----
    public boolean hasDuaAcceptance(long svId, String duaVersion, String actorIdentifier) {
        Integer n = db.queryForObject("""
                SELECT count(*) FROM dua_acceptance
                WHERE share_view_id=? AND dua_version=? AND actor_identifier=?
                """, Integer.class, svId, duaVersion, actorIdentifier);
        return n != null && n > 0;
    }

    public void insertDuaAcceptance(long svId, String duaVersion, String actorType, Long actorUserId,
                                    Long actorTokenId, String actorIdentifier, String ip) {
        db.update("""
                INSERT INTO dua_acceptance(share_view_id, dua_version, actor_type, actor_user_id, actor_token_id, actor_identifier, accepted_ip)
                VALUES (?,?,?,?,?,?,?)
                ON CONFLICT (share_view_id, dua_version, actor_identifier) DO NOTHING
                """, svId, duaVersion, actorType, actorUserId, actorTokenId, actorIdentifier, ip == null ? "" : ip);
    }

    // ---- Share download receipts ----
    public void insertDownloadReceipt(UUID id, long wid, long did, long rid, long svId, Long tokenId,
                                      String actorLabel, long reservedBytes, long actualBytes, long rowCount, String receiptHash) {
        db.update("""
                INSERT INTO share_download_receipt(id, workspace_id, dataset_id, revision_id, share_view_id,
                    token_id, actor_label, reserved_bytes, actual_bytes, row_count, receipt_hash)
                VALUES (?,?,?,?,?,?,?,?,?,?,?)
                """, id, wid, did, rid, svId, tokenId, actorLabel, reservedBytes, actualBytes, rowCount, receiptHash);
    }

    // ---- Contrib task helpers ----
    public Optional<Map<String, Object>> findContribTask(UUID taskId, long actorTokenId) {
        var rows = db.queryForList("""
                SELECT t.*, d.archived AS dataset_archived
                FROM upload_task t
                JOIN dataset d ON d.id = t.dataset_id
                WHERE t.id=? AND t.actor_token_id=? AND t.client_type='CONTRIB'
                """, taskId, actorTokenId);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    public void markContribTaskState(UUID taskId, String state) {
        db.update("UPDATE upload_task SET state=?, updated_at=now() WHERE id=?", state, taskId);
    }

    public int countRevisionFiles(long revId) {
        Integer n = db.queryForObject("SELECT count(*) FROM manifest_entry WHERE revision_id=?", Integer.class, revId);
        return n == null ? 0 : n;
    }

    public void updateRevisionManifestDigest(long revId, String digest) {
        db.update("UPDATE revision SET manifest_digest=?, updated_at=clock_timestamp() WHERE id=?", digest, revId);
    }
}
