package io.harnessdg.common.repository;

import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class CasRepository {
    private final JdbcTemplate db;

    public CasRepository(JdbcTemplate db) {
        this.db = db;
    }

    public List<Map<String, Object>> findCasObject(long workspaceId, String sha256) {
        return db.queryForList("SELECT * FROM cas_object WHERE workspace_id=? AND sha256=?", workspaceId, sha256);
    }

    public void upsertCasActive(long workspaceId, String sha256, long bytes, String storageKey,
                                String chunkDigestsJson, int chunkSizeBytes) {
        db.update("""
                INSERT INTO cas_object(workspace_id, sha256, bytes, storage_key, chunk_digests_json,
                    chunk_size_bytes, ref_count, state, corrupt, updated_at)
                VALUES (?,?,?,?,?::jsonb,?,0,'ACTIVE',false,now())
                ON CONFLICT (workspace_id, sha256) DO UPDATE SET
                    storage_key = EXCLUDED.storage_key,
                    chunk_digests_json = CASE WHEN jsonb_array_length(cas_object.chunk_digests_json) = 0
                                              THEN EXCLUDED.chunk_digests_json ELSE cas_object.chunk_digests_json END,
                    chunk_size_bytes = EXCLUDED.chunk_size_bytes,
                    state = CASE WHEN cas_object.state='WRITING' THEN 'ACTIVE' ELSE cas_object.state END,
                    unreferenced_since = NULL,
                    updated_at = now()
                """, workspaceId, sha256, bytes, storageKey, chunkDigestsJson, chunkSizeBytes);
    }

    public void linkAssetToCas(UUID assetId, long workspaceId, String sha256) {
        // Only increment ref_count when transitioning an asset from NULL -> sha256 (single ref_count owner: active asset row)
        int updated = db.update("""
                UPDATE asset SET cas_sha256=?
                WHERE id=? AND workspace_id=? AND sha256=? AND cas_sha256 IS NULL
                """, sha256, assetId, workspaceId, sha256);
        if (updated > 0) {
            db.update("""
                    UPDATE cas_object
                    SET ref_count = (SELECT count(*) FROM asset WHERE workspace_id=? AND cas_sha256=?),
                        unreferenced_since = NULL,
                        updated_at = now()
                    WHERE workspace_id=? AND sha256=?
                    """, workspaceId, sha256, workspaceId, sha256);
        }
    }

    public void refreshRefCount(long workspaceId, String sha256) {
        db.update("""
                UPDATE cas_object
                SET ref_count = (SELECT count(*) FROM asset WHERE workspace_id=? AND cas_sha256=?),
                    unreferenced_since = CASE
                        WHEN (SELECT count(*) FROM asset WHERE workspace_id=? AND cas_sha256=?) = 0
                        THEN coalesce(unreferenced_since, now()) ELSE NULL END,
                    updated_at = now()
                WHERE workspace_id=? AND sha256=?
                """, workspaceId, sha256, workspaceId, sha256, workspaceId, sha256);
    }

    public void setCorrupt(long workspaceId, String sha256, boolean corrupt) {
        db.update("""
                UPDATE cas_object
                SET corrupt=?, state=CASE WHEN ? THEN 'QUARANTINED' ELSE 'ACTIVE' END,
                    last_scrubbed_at=now(), updated_at=now()
                WHERE workspace_id=? AND sha256=?
                """, corrupt, corrupt, workspaceId, sha256);
    }

    public boolean isCorrupt(long workspaceId, String sha256) {
        var list = db.queryForList(
                "SELECT corrupt FROM cas_object WHERE workspace_id=? AND sha256=?",
                Boolean.class, workspaceId, sha256);
        return !list.isEmpty() && Boolean.TRUE.equals(list.get(0));
    }

    public List<Map<String, Object>> listUnreferencedForDryRun(long workspaceId, int graceHours) {
        return db.queryForList("""
                SELECT workspace_id, sha256, bytes, storage_key, ref_count, unreferenced_since, state
                FROM cas_object
                WHERE workspace_id=? AND ref_count=0 AND state='ACTIVE'
                  AND (unreferenced_since IS NULL OR unreferenced_since < now() - (? || ' hours')::interval)
                ORDER BY unreferenced_since ASC NULLS FIRST
                LIMIT 500
                """, workspaceId, String.valueOf(Math.max(0, graceHours)));
    }

    public List<Map<String, Object>> listWorkspaceAssetsForBackfill(long workspaceId) {
        return db.queryForList("""
                SELECT id, storage_key, sha256, bytes, kind, row_count, cas_sha256, parquet_key, storage_format
                FROM asset
                WHERE workspace_id=?
                ORDER BY id
                """, workspaceId);
    }

    public void upsertMigrationLedger(long workspaceId, UUID assetId, String sourceKind, String sourceKey,
                                      String targetKey, String sourceSha256, long sourceBytes,
                                      String state, String reconcileJson, String errorMessage) {
        db.update("""
                INSERT INTO migration_ledger(workspace_id, asset_id, source_kind, source_key, target_key,
                    source_sha256, source_bytes, state, reconcile_json, error_message, attempts, updated_at)
                VALUES (?,?,?,?,?,?,?,?,?::jsonb,?,1,now())
                ON CONFLICT (workspace_id, source_kind, source_key) DO UPDATE SET
                    target_key = EXCLUDED.target_key,
                    source_sha256 = EXCLUDED.source_sha256,
                    source_bytes = EXCLUDED.source_bytes,
                    state = EXCLUDED.state,
                    reconcile_json = EXCLUDED.reconcile_json,
                    error_message = EXCLUDED.error_message,
                    attempts = migration_ledger.attempts + 1,
                    updated_at = now()
                """, workspaceId, assetId, sourceKind, sourceKey, targetKey,
                sourceSha256, sourceBytes, state, reconcileJson == null ? "{}" : reconcileJson,
                errorMessage == null ? "" : errorMessage);
    }

    public List<Map<String, Object>> listMigrationLedger(long workspaceId, int limit) {
        return db.queryForList("""
                SELECT * FROM migration_ledger WHERE workspace_id=? ORDER BY updated_at DESC LIMIT ?
                """, workspaceId, Math.max(1, Math.min(limit, 500)));
    }

    public void markAssetParquetDual(UUID assetId, String parquetKey, String colStatsJson) {
        db.update("""
                UPDATE asset SET parquet_key=?, col_stats_json=?::jsonb, storage_format='PARQUET_DUAL'
                WHERE id=?
                """, parquetKey, colStatsJson == null ? "{}" : colStatsJson, assetId);
    }

    public void upsertMaterializedRowSet(long workspaceId, UUID assetId, String casSha256, String encoding,
                                         String parquetKey, String parquetSha, long parquetBytes,
                                         long rowCount, String colStatsJson, String state, String errMsg) {
        db.update("""
                INSERT INTO materialized_row_set(workspace_id, asset_id, cas_sha256, parser_version, encoding,
                    parse_options_digest, spec_digest, storage_format, parquet_key, parquet_sha256,
                    parquet_bytes, row_count, col_stats_json, state, error_message, verified_at, updated_at)
                VALUES (?,?,?,'v3.0',?,'','','PARQUET',?,?,?,?,?::jsonb,?,?,CASE WHEN ?='READY' THEN now() ELSE NULL END,now())
                ON CONFLICT (workspace_id, cas_sha256, parser_version, encoding, parse_options_digest, spec_digest) DO UPDATE SET
                    asset_id = EXCLUDED.asset_id,
                    parquet_key = EXCLUDED.parquet_key,
                    parquet_sha256 = EXCLUDED.parquet_sha256,
                    parquet_bytes = EXCLUDED.parquet_bytes,
                    row_count = EXCLUDED.row_count,
                    col_stats_json = EXCLUDED.col_stats_json,
                    state = EXCLUDED.state,
                    error_message = EXCLUDED.error_message,
                    verified_at = EXCLUDED.verified_at,
                    updated_at = now()
                """, workspaceId, assetId, casSha256, encoding == null ? "utf-8" : encoding,
                parquetKey, parquetSha, parquetBytes, rowCount, colStatsJson == null ? "{}" : colStatsJson,
                state, errMsg == null ? "" : errMsg, state);
    }

    public List<String> listAllReferencedKeys(long workspaceId) {
        Set<String> keys = new LinkedHashSet<>();
        keys.addAll(db.queryForList("SELECT storage_key FROM asset WHERE workspace_id=? AND storage_key<>''", String.class, workspaceId));
        keys.addAll(db.queryForList("SELECT storage_key FROM cas_object WHERE workspace_id=? AND storage_key<>''", String.class, workspaceId));
        keys.addAll(db.queryForList("SELECT parquet_key FROM asset WHERE workspace_id=? AND parquet_key<>''", String.class, workspaceId));
        keys.addAll(db.queryForList("SELECT sidecar_parquet_key FROM asset WHERE workspace_id=? AND sidecar_parquet_key<>''", String.class, workspaceId));
        return new ArrayList<>(keys);
    }

    public long countDistinctCasObjects(long workspaceId) {
        Long c = db.queryForObject("SELECT count(*) FROM cas_object WHERE workspace_id=?", Long.class, workspaceId);
        return c == null ? 0L : c;
    }

    public long sumAssetBytes(long workspaceId) {
        Long b = db.queryForObject("SELECT coalesce(sum(bytes),0) FROM asset WHERE workspace_id=?", Long.class, workspaceId);
        return b == null ? 0L : b;
    }

    public long sumCasBytes(long workspaceId) {
        Long b = db.queryForObject("SELECT coalesce(sum(bytes),0) FROM cas_object WHERE workspace_id=?", Long.class, workspaceId);
        return b == null ? 0L : b;
    }
}
