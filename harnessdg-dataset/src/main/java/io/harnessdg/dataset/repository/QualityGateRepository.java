package io.harnessdg.dataset.repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class QualityGateRepository {
    private final JdbcTemplate db;

    public QualityGateRepository(JdbcTemplate db) {
        this.db = db;
    }

    public Map<String, Object> findRevisionContext(long wid, long did, long rid) {
        return db.queryForMap("""
                SELECT r.id, r.dataset_id, r.number, r.state, r.generation, r.parent_revision_id,
                       r.manifest_digest, r.spec_digest, r.spec_snapshot,
                       d.workspace_id, d.slug, d.entity_key_field
                FROM revision r JOIN dataset d ON d.id = r.dataset_id
                WHERE d.workspace_id=? AND d.id=? AND r.id=?
                """, wid, did, rid);
    }

    public List<Map<String, Object>> listRevisionEntriesWithAssets(long rid, long wid) {
        return db.queryForList("""
                SELECT m.id AS entry_id, m.subset, m.split, m.path, m.modality, m.sample_id,
                       a.id AS asset_id, a.sha256, a.cas_sha256, a.bytes, a.kind, a.row_count,
                       a.metadata, a.col_stats_json,
                       coalesce(c.corrupt, false) AS cas_corrupt
                FROM manifest_entry m
                JOIN asset a ON a.id = m.asset_id
                LEFT JOIN cas_object c ON c.workspace_id = ? AND c.sha256 = a.sha256
                WHERE m.revision_id = ?
                ORDER BY m.id
                """, wid, rid);
    }

    public int countSampleLinks(long rid) {
        Integer c = db.queryForObject("SELECT count(*) FROM sample_link WHERE revision_id=?", Integer.class, rid);
        return c == null ? 0 : c;
    }

    public List<Map<String, Object>> listActiveWaivers(long rid, long generation) {
        return db.queryForList("""
                SELECT id, revision_id, generation, rule_code, scope_key, severity, reason,
                       approved_by, expires_at, created_at
                FROM quality_waiver
                WHERE revision_id=? AND generation=?
                  AND (expires_at IS NULL OR expires_at > now())
                ORDER BY id DESC
                """, rid, generation);
    }

    public List<Map<String, Object>> listAllWaivers(long rid) {
        return db.queryForList("""
                SELECT w.*, u.username AS approved_by_username
                FROM quality_waiver w LEFT JOIN app_user u ON u.id = w.approved_by
                WHERE w.revision_id=?
                ORDER BY w.id DESC
                """, rid);
    }

    public long insertWaiver(long rid, long generation, String ruleCode, String scopeKey,
                             String reason, long approvedBy, Instant expiresAt) {
        return db.queryForObject("""
                INSERT INTO quality_waiver(revision_id, generation, rule_code, scope_key, severity, reason, approved_by, expires_at)
                VALUES (?,?,?,?,'WARNING',?,?,?)
                ON CONFLICT (revision_id, generation, rule_code, scope_key) DO UPDATE SET
                    reason = EXCLUDED.reason,
                    approved_by = EXCLUDED.approved_by,
                    expires_at = EXCLUDED.expires_at,
                    created_at = now()
                RETURNING id
                """, Long.class, rid, generation, ruleCode, scopeKey, reason, approvedBy,
                expiresAt == null ? null : Timestamp.from(expiresAt));
    }

    public Optional<Map<String, Object>> findLatestReport(long rid) {
        var rows = db.queryForList("""
                SELECT * FROM quality_report WHERE revision_id=? ORDER BY id DESC LIMIT 1
                """, rid);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    public long insertReport(long rid, long generation, String specDigest, String manifestDigest,
                             String reportDigest, String ruleVersion, Double overallScore,
                             String gateStatus, String blockersJson, String warningsJson,
                             String statsJson, String driftJson, String leakJson, boolean frozen) {
        return db.queryForObject("""
                INSERT INTO quality_report(revision_id, generation, spec_digest, manifest_digest,
                    report_digest, rule_version, overall_score, gate_status,
                    blockers, warnings, stats, drift_summary, leak_summary, is_frozen)
                VALUES (?,?,?,?,?,?,?,?,?::jsonb,?::jsonb,?::jsonb,?::jsonb,?::jsonb,?)
                RETURNING id
                """, Long.class, rid, generation, specDigest, manifestDigest, reportDigest, ruleVersion,
                overallScore, gateStatus, blockersJson, warningsJson, statsJson, driftJson, leakJson, frozen);
    }

    public void freezeLatestReport(long rid, long generation) {
        db.update("""
                UPDATE quality_report SET is_frozen = true
                WHERE id = (SELECT id FROM quality_report WHERE revision_id=? ORDER BY id DESC LIMIT 1)
                """, rid);
    }
}
