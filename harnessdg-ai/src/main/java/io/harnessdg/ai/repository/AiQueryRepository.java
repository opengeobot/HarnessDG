package io.harnessdg.ai.repository;

import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class AiQueryRepository {
    private final JdbcTemplate db;

    public AiQueryRepository(JdbcTemplate db) {
        this.db = db;
    }

    public Map<String, Object> findVisibleRevisionById(long wid, long did, long revId, boolean showWorking) {
        return db.queryForMap("""
                SELECT * FROM catalog
                WHERE workspace_id = ? AND dataset_id = ? AND id = ?
                  AND (? OR (NOT archived AND state = 'PUBLISHED' AND is_default_branch = true AND NOT is_contrib_branch))
                """, wid, did, revId, showWorking);
    }

    public List<Map<String, Object>> findLatestVisibleRevision(long wid, long did, boolean showWorking) {
        return db.queryForList("""
                SELECT * FROM catalog
                WHERE workspace_id = ? AND dataset_id = ?
                  AND is_default_branch = true
                  AND (? OR (NOT archived AND state = 'PUBLISHED'))
                ORDER BY (CASE WHEN state = 'PUBLISHED' THEN 1 ELSE 0 END) DESC, number DESC
                LIMIT 1
                """, wid, did, showWorking);
    }

    public Map<String, Object> findWorkspace(long wid) {
        return db.queryForMap("SELECT id, code, name, description FROM workspace WHERE id=?", wid);
    }

    public Map<String, Object> findWorkspaceBrief(long wid) {
        return db.queryForMap("SELECT code, name FROM workspace WHERE id=?", wid);
    }

    public List<Map<String, Object>> listSchemas(long wid) {
        return db.queryForList("""
                SELECT s.id, s.code, s.name, s.description,
                       (SELECT max(sv.version) FROM schema_version sv WHERE sv.schema_id=s.id AND sv.state='PUBLISHED') AS published_version
                FROM dataset_schema s WHERE s.workspace_id=? ORDER BY s.code
                """, wid);
    }

    public Map<String, Object> countDatasetsSummary(long wid, boolean showWorking) {
        return db.queryForMap("""
                SELECT count(*) AS total_datasets,
                       count(*) FILTER (WHERE dataset_kind='RAW') AS raw_datasets,
                       count(*) FILTER (WHERE dataset_kind='DERIVED') AS derived_datasets,
                       count(*) FILTER (WHERE dataset_kind='MASTER_DATA') AS master_datasets
                FROM dataset d
                WHERE d.workspace_id = ?
                  AND (? OR (NOT d.archived AND EXISTS (
                      SELECT 1 FROM revision r
                      JOIN dataset_branch b ON b.id = r.branch_id
                      WHERE r.dataset_id=d.id AND r.state='PUBLISHED' AND b.is_default=true
                  )))
                """, wid, showWorking);
    }

    public List<Map<String, Object>> countByCategory(long wid, boolean showWorking) {
        return db.queryForList("""
                SELECT coalesce(nullif(latest.category, ''), '未分类') AS category, count(*) AS count
                FROM (
                    SELECT DISTINCT ON (c.dataset_id) c.category, c.archived, c.state
                    FROM catalog c WHERE c.workspace_id = ?
                    AND c.is_default_branch = true
                    AND (? OR (NOT c.archived AND c.state = 'PUBLISHED'))
                    ORDER BY c.dataset_id, c.number DESC
                ) latest
                GROUP BY 1 ORDER BY 2 DESC, 1 ASC
                """, wid, showWorking);
    }

    public List<String> listSamplePayloads(long rid, int limit) {
        return db.queryForList("""
                SELECT dr.payload::text
                FROM data_row dr JOIN manifest_entry m ON m.asset_id = dr.asset_id
                WHERE m.revision_id = ?
                ORDER BY m.id, dr.ordinal
                LIMIT ?
                """, String.class, rid, limit);
    }

    public List<Map<String, Object>> listSmallTextAssets(long rid) {
        return db.queryForList("""
                SELECT m.path, a.storage_key, a.sha256, a.kind, a.bytes
                FROM manifest_entry m JOIN asset a ON a.id = m.asset_id
                WHERE m.revision_id = ? AND a.kind = 'text' AND a.bytes <= 262144
                ORDER BY m.id LIMIT 2
                """, rid);
    }

    public Long countMatchedRows(String fromSql, Object[] params) {
        return db.queryForObject("SELECT count(*)" + fromSql, Long.class, params);
    }

    public List<Map<String, Object>> queryGroups(String grpSql, Object[] grpParams) {
        return db.queryForList(grpSql, grpParams);
    }

    public List<Map<String, Object>> queryPagedRows(String sql, Object[] rowParams) {
        return db.queryForList(sql, rowParams);
    }
}
