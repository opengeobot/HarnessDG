package io.harnessdg.ai.repository;

import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class MasterDataModelRepository {
    private final JdbcTemplate db;

    public MasterDataModelRepository(JdbcTemplate db) {
        this.db = db;
    }

    public int countModelByCode(long wid, String code) {
        Integer n = db.queryForObject(
                "SELECT count(*) FROM master_data_model WHERE workspace_id=? AND code=?", Integer.class, wid, code);
        return n == null ? 0 : n;
    }

    public long insertModel(long wid, String code, String name, String domain, String keyField, String desc, Long ownerId) {
        return db.queryForObject("""
                INSERT INTO master_data_model(workspace_id, code, name, master_domain, entity_key_field, description, status, owner_id)
                VALUES (?,?,?,?,?,?,'ACTIVE',?) RETURNING id
                """, Long.class, wid, code, name, domain, keyField, desc, ownerId);
    }

    public void insertPublishedVersion(long mid, int version, String keyField, String attrsJson,
                                       String matching, String survivorship, String quality,
                                       String note, String digest, Long actorId) {
        db.update("""
                INSERT INTO master_data_model_version(
                    model_id, version, state, entity_key_field, attributes, matching_rules, survivorship_rules,
                    quality_rules, change_note, spec_digest, published_by, published_at, created_by
                ) VALUES (?,?, 'PUBLISHED',?,?::jsonb,?::jsonb,?::jsonb,?::jsonb,?,?,?,now(),?)
                """, mid, version, keyField, attrsJson, matching, survivorship, quality, note, digest, actorId, actorId);
    }

    public long insertDraftVersion(long mid, int version, String keyField, String attrsJson,
                                   String matching, String survivorship, String quality,
                                   String note, String digest, Long actorId) {
        return db.queryForObject("""
                INSERT INTO master_data_model_version(
                    model_id, version, state, entity_key_field, attributes, matching_rules,
                    survivorship_rules, quality_rules, change_note, spec_digest, created_by
                ) VALUES (?,?,'DRAFT',?,?::jsonb,?::jsonb,?::jsonb,?::jsonb,?,?,?) RETURNING id
                """, Long.class, mid, version, keyField, attrsJson, matching, survivorship, quality, note, digest, actorId);
    }

    public List<Map<String, Object>> listModels(long wid) {
        return db.queryForList("""
                SELECT m.*, u.display_name AS owner_name,
                       pv.id AS published_version_id, pv.version AS published_version,
                       pv.attributes AS published_attributes, pv.spec_digest AS published_digest,
                       dv.id AS draft_version_id, dv.version AS draft_version,
                       dv.attributes AS draft_attributes,
                       (SELECT count(*) FROM dataset d WHERE d.master_model_id = m.id) AS usage_dataset_count,
                       (SELECT count(*) FROM ai_governance_job j WHERE j.master_model_id = m.id) AS usage_job_count
                FROM master_data_model m
                LEFT JOIN app_user u ON u.id = m.owner_id
                LEFT JOIN LATERAL (
                    SELECT id, version, attributes, spec_digest FROM master_data_model_version
                    WHERE model_id = m.id AND state = 'PUBLISHED' ORDER BY version DESC LIMIT 1
                ) pv ON true
                LEFT JOIN LATERAL (
                    SELECT id, version, attributes FROM master_data_model_version
                    WHERE model_id = m.id AND state = 'DRAFT' ORDER BY version DESC LIMIT 1
                ) dv ON true
                WHERE m.workspace_id = ?
                ORDER BY m.updated_at DESC, m.id ASC
                """, wid);
    }

    public Map<String, Object> findModelWithOwner(long mid, long wid) {
        return db.queryForMap("""
                SELECT m.*, u.display_name AS owner_name
                FROM master_data_model m LEFT JOIN app_user u ON u.id = m.owner_id
                WHERE m.id = ? AND m.workspace_id = ?
                """, mid, wid);
    }

    public Map<String, Object> findModel(long mid, long wid) {
        return db.queryForMap("SELECT * FROM master_data_model WHERE id=? AND workspace_id=?", mid, wid);
    }

    public Map<String, Object> lockModel(long mid, long wid) {
        return db.queryForMap("SELECT * FROM master_data_model WHERE id=? AND workspace_id=? FOR UPDATE", mid, wid);
    }

    public List<Map<String, Object>> listModelVersions(long mid) {
        return db.queryForList("""
                SELECT v.*, cu.display_name AS creator_name, pu.display_name AS publisher_name
                FROM master_data_model_version v
                LEFT JOIN app_user cu ON cu.id = v.created_by
                LEFT JOIN app_user pu ON pu.id = v.published_by
                WHERE v.model_id = ?
                ORDER BY v.version DESC
                """, mid);
    }

    public List<Map<String, Object>> listBoundDatasets(long wid, long mid) {
        return db.queryForList("""
                SELECT d.id AS dataset_id, d.slug, d.archived, d.master_model_version_id,
                       mv.version AS model_version,
                       (SELECT r.title FROM revision r WHERE r.dataset_id=d.id ORDER BY r.number DESC LIMIT 1) AS title,
                       (SELECT r.id FROM revision r WHERE r.dataset_id=d.id ORDER BY r.number DESC LIMIT 1) AS revision_id
                FROM dataset d
                LEFT JOIN master_data_model_version mv ON mv.id = d.master_model_version_id
                WHERE d.workspace_id = ? AND d.master_model_id = ?
                ORDER BY d.id DESC
                """, wid, mid);
    }

    public List<Map<String, Object>> listBoundJobs(long wid, long mid) {
        return db.queryForList("""
                SELECT j.id, j.code, j.name, j.state, j.created_at, mv.version AS model_version
                FROM ai_governance_job j
                LEFT JOIN master_data_model_version mv ON mv.id = j.master_model_version_id
                WHERE j.workspace_id = ? AND j.master_model_id = ?
                ORDER BY j.created_at DESC LIMIT 30
                """, wid, mid);
    }

    public void updateModelMeta(long mid, String name, String desc, String status) {
        db.update("UPDATE master_data_model SET name=?, description=?, status=?, updated_at=now() WHERE id=?",
                name, desc, status, mid);
    }

    public void touchModel(long mid) {
        db.update("UPDATE master_data_model SET updated_at=now() WHERE id=?", mid);
    }

    public void updateModelKeyField(long mid, String keyField) {
        db.update("UPDATE master_data_model SET entity_key_field=?, updated_at=now() WHERE id=?", keyField, mid);
    }

    public Map<String, Object> lockVersion(long vid, long mid) {
        return db.queryForMap("SELECT * FROM master_data_model_version WHERE id=? AND model_id=? FOR UPDATE", vid, mid);
    }

    public Map<String, Object> findVersion(long vid, long mid) {
        return db.queryForMap("SELECT * FROM master_data_model_version WHERE id=? AND model_id=?", vid, mid);
    }

    public Map<String, Object> findLatestVersion(long mid) {
        return db.queryForMap("SELECT * FROM master_data_model_version WHERE model_id=? ORDER BY version DESC LIMIT 1", mid);
    }

    public int countDraftVersions(long mid) {
        Integer n = db.queryForObject(
                "SELECT count(*) FROM master_data_model_version WHERE model_id=? AND state='DRAFT'", Integer.class, mid);
        return n == null ? 0 : n;
    }

    public int nextVersionNumber(long mid) {
        Integer n = db.queryForObject(
                "SELECT coalesce(max(version),0)+1 FROM master_data_model_version WHERE model_id=?", Integer.class, mid);
        return n == null ? 1 : n;
    }

    public void updateVersionDraft(long vid, String keyField, String attrsJson, String matchingJson,
                                   String survJson, String qualJson, String note, String digest) {
        db.update("""
                UPDATE master_data_model_version
                SET entity_key_field=?, attributes=?::jsonb, matching_rules=?::jsonb,
                    survivorship_rules=?::jsonb, quality_rules=?::jsonb, change_note=?,
                    spec_digest=?, updated_at=now()
                WHERE id=?
                """, keyField, attrsJson, matchingJson, survJson, qualJson, note, digest, vid);
    }

    public void publishVersion(long vid, String note, String digest, long publisherId) {
        db.update("""
                UPDATE master_data_model_version
                SET state='PUBLISHED', change_note=?, spec_digest=?, published_by=?, published_at=now(), updated_at=now()
                WHERE id=?
                """, note, digest, publisherId, vid);
    }

    public List<Map<String, Object>> findPublishedVersionSpec(long wid, long versionId) {
        return db.queryForList("""
                SELECT v.*, m.workspace_id, m.code AS model_code, m.name AS model_name,
                       m.master_domain, m.id AS master_model_id
                FROM master_data_model_version v
                JOIN master_data_model m ON m.id = v.model_id
                WHERE v.id = ? AND m.workspace_id = ? AND v.state = 'PUBLISHED'
                """, versionId, wid);
    }
}
