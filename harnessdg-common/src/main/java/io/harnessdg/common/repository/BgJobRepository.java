package io.harnessdg.common.repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class BgJobRepository {
    private final JdbcTemplate db;

    public BgJobRepository(JdbcTemplate db) {
        this.db = db;
    }

    public List<Map<String, Object>> findByIdempotencyKey(long workspaceId, String jobType, String idempotencyKey) {
        return db.queryForList(
                "SELECT * FROM bg_job WHERE workspace_id=? AND job_type=? AND idempotency_key=? LIMIT 1",
                workspaceId, jobType, idempotencyKey);
    }

    public void insertQueued(UUID id, long workspaceId, Long datasetId, Long revisionId,
                             String jobType, String bizRefType, String bizRefId,
                             String idempotencyKey, int priority, String payloadJson,
                             int maxAttempts, Long actorUserId, Long actorTokenId, String actorLabel) {
        db.update("""
                INSERT INTO bg_job(id, workspace_id, dataset_id, revision_id, job_type,
                    business_ref_type, business_ref_id, idempotency_key, priority, state,
                    payload_json, max_attempts, actor_user_id, actor_token_id, actor_label)
                VALUES (?,?,?,?,?,?,?,?,?,'QUEUED',?::jsonb,?,?,?,?)
                """, id, workspaceId, datasetId, revisionId, jobType,
                bizRefType == null ? "" : bizRefType, bizRefId == null ? "" : bizRefId,
                idempotencyKey, priority, payloadJson == null ? "{}" : payloadJson,
                Math.max(1, maxAttempts), actorUserId, actorTokenId,
                actorLabel == null ? "" : actorLabel);
    }

    public Optional<Map<String, Object>> findById(long workspaceId, UUID jobId) {
        var rows = db.queryForList("SELECT * FROM bg_job WHERE id=? AND workspace_id=?", jobId, workspaceId);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    public List<Map<String, Object>> list(long workspaceId, String jobType, String state, int limit, int offset) {
        StringBuilder sql = new StringBuilder("SELECT * FROM bg_job WHERE workspace_id=?");
        List<Object> params = new ArrayList<>();
        params.add(workspaceId);
        if (jobType != null && !jobType.isBlank()) {
            sql.append(" AND job_type=?");
            params.add(jobType.strip());
        }
        if (state != null && !state.isBlank()) {
            sql.append(" AND state=?");
            params.add(state.strip().toUpperCase(Locale.ROOT));
        }
        sql.append(" ORDER BY created_at DESC LIMIT ? OFFSET ?");
        params.add(Math.max(1, Math.min(limit, 200)));
        params.add(Math.max(0, offset));
        return db.queryForList(sql.toString(), params.toArray());
    }

    public Optional<Map<String, Object>> claimNext(String jobType, String leaseOwner, int leaseSeconds) {
        var rows = db.queryForList("""
                UPDATE bg_job
                SET state='RUNNING',
                    lease_owner=?,
                    lease_epoch=lease_epoch + 1,
                    lease_until=now() + (? || ' seconds')::interval,
                    attempts=attempts + 1,
                    started_at=coalesce(started_at, now()),
                    updated_at=now()
                WHERE id = (
                    SELECT id FROM bg_job
                    WHERE state='QUEUED' AND job_type=? AND run_after <= now() AND NOT cancel_requested
                    ORDER BY priority DESC, created_at ASC
                    FOR UPDATE SKIP LOCKED
                    LIMIT 1
                )
                RETURNING *
                """, leaseOwner, String.valueOf(Math.max(15, leaseSeconds)), jobType);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    public int heartbeat(UUID jobId, long leaseEpoch, int leaseSeconds, String progressJson) {
        if (progressJson != null) {
            return db.update("""
                    UPDATE bg_job
                    SET lease_until=now() + (? || ' seconds')::interval,
                        progress_json=?::jsonb,
                        updated_at=now()
                    WHERE id=? AND state='RUNNING' AND lease_epoch=?
                    """, String.valueOf(Math.max(15, leaseSeconds)), progressJson, jobId, leaseEpoch);
        }
        return db.update("""
                UPDATE bg_job
                SET lease_until=now() + (? || ' seconds')::interval,
                    updated_at=now()
                WHERE id=? AND state='RUNNING' AND lease_epoch=?
                """, String.valueOf(Math.max(15, leaseSeconds)), jobId, leaseEpoch);
    }

    public boolean isCancelRequested(UUID jobId, long leaseEpoch) {
        var rows = db.queryForList(
                "SELECT cancel_requested, state, lease_epoch FROM bg_job WHERE id=?", jobId);
        if (rows.isEmpty()) return true;
        var r = rows.get(0);
        boolean cancel = Boolean.TRUE.equals(r.get("cancel_requested"));
        String state = Objects.toString(r.get("state"), "");
        long curEpoch = ((Number) r.get("lease_epoch")).longValue();
        return cancel || !"RUNNING".equals(state) || curEpoch != leaseEpoch;
    }

    public int markSucceeded(UUID jobId, long leaseEpoch, String resultJson) {
        return db.update("""
                UPDATE bg_job
                SET state='SUCCEEDED',
                    result_json=?::jsonb,
                    error_code='',
                    error_message='',
                    lease_until=NULL,
                    finished_at=now(),
                    updated_at=now()
                WHERE id=? AND state='RUNNING' AND lease_epoch=? AND NOT cancel_requested
                """, resultJson == null ? "{}" : resultJson, jobId, leaseEpoch);
    }

    public int markFailed(UUID jobId, long leaseEpoch, String errorCode, String errorMessage, boolean retryable) {
        if (retryable) {
            return db.update("""
                    UPDATE bg_job
                    SET state = CASE WHEN attempts < max_attempts THEN 'QUEUED' ELSE 'FAILED' END,
                        run_after = CASE WHEN attempts < max_attempts THEN now() + (LEAST(attempts * 15, 300) || ' seconds')::interval ELSE run_after END,
                        error_code=?,
                        error_message=?,
                        lease_owner=NULL,
                        lease_until=NULL,
                        finished_at = CASE WHEN attempts < max_attempts THEN NULL ELSE now() END,
                        updated_at=now()
                    WHERE id=? AND state='RUNNING' AND lease_epoch=?
                    """, safe(errorCode, 64), safe(errorMessage, 2000), jobId, leaseEpoch);
        }
        return db.update("""
                UPDATE bg_job
                SET state='FAILED',
                    error_code=?,
                    error_message=?,
                    lease_owner=NULL,
                    lease_until=NULL,
                    finished_at=now(),
                    updated_at=now()
                WHERE id=? AND state='RUNNING' AND lease_epoch=?
                """, safe(errorCode, 64), safe(errorMessage, 2000), jobId, leaseEpoch);
    }

    public int markCancelled(UUID jobId, long leaseEpoch) {
        return db.update("""
                UPDATE bg_job
                SET state='CANCELLED',
                    lease_owner=NULL,
                    lease_until=NULL,
                    finished_at=now(),
                    updated_at=now()
                WHERE id=? AND state='RUNNING' AND lease_epoch=?
                """, jobId, leaseEpoch);
    }

    public int requestCancel(long workspaceId, UUID jobId) {
        return db.update("""
                UPDATE bg_job
                SET cancel_requested=true,
                    state = CASE WHEN state='QUEUED' THEN 'CANCELLED' ELSE state END,
                    finished_at = CASE WHEN state='QUEUED' THEN now() ELSE finished_at END,
                    updated_at=now()
                WHERE id=? AND workspace_id=? AND state IN ('QUEUED','RUNNING')
                """, jobId, workspaceId);
    }

    public int reclaimExpiredLeases() {
        return db.update("""
                UPDATE bg_job
                SET state = CASE
                        WHEN cancel_requested THEN 'CANCELLED'
                        WHEN attempts < max_attempts THEN 'QUEUED'
                        ELSE 'FAILED'
                    END,
                    error_code = CASE WHEN attempts >= max_attempts THEN 'LEASE_EXPIRED' ELSE error_code END,
                    error_message = CASE WHEN attempts >= max_attempts THEN '后台执行租约过期且已达最大重试次数' ELSE error_message END,
                    lease_owner=NULL,
                    lease_until=NULL,
                    run_after = CASE WHEN attempts < max_attempts THEN now() + interval '5 seconds' ELSE run_after END,
                    finished_at = CASE WHEN cancel_requested OR attempts >= max_attempts THEN now() ELSE NULL END,
                    updated_at=now()
                WHERE state='RUNNING' AND lease_until < ?
                """, Timestamp.from(Instant.now()));
    }

    private static String safe(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max);
    }
}
