package io.harnessdg.dictionary.repository;

import java.math.BigDecimal;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class DictionaryRepository {
    private final JdbcTemplate db;

    public DictionaryRepository(JdbcTemplate db) {
        this.db = db;
    }

    public List<Map<String, Object>> listDictionaries(long wid, String kwLike, String category) {
        return db.queryForList("""
                SELECT d.*,
                       u.display_name AS owner_name,
                       (SELECT max(v.version) FROM dict_version v WHERE v.dictionary_id=d.id AND v.state='PUBLISHED') AS published_version,
                       (SELECT v.version FROM dict_version v WHERE v.dictionary_id=d.id AND v.state='DRAFT' LIMIT 1) AS draft_version,
                       (SELECT v.id FROM dict_version v WHERE v.dictionary_id=d.id AND v.state='DRAFT' LIMIT 1) AS draft_version_id,
                       (SELECT count(*) FROM field_def f WHERE f.dictionary_id=d.id) AS ref_field_count,
                       (SELECT max(v.updated_at) FROM dict_version v WHERE v.dictionary_id=d.id) AS updated_at
                FROM dictionary d
                LEFT JOIN app_user u ON u.id = d.owner_id
                WHERE d.workspace_id = ?
                  AND (lower(d.code) LIKE ? OR lower(d.name) LIKE ? OR lower(d.category) LIKE ?)
                  AND (? = '' OR d.category = ?)
                ORDER BY d.id DESC
                """, wid, kwLike, kwLike, kwLike, category, category);
    }

    public Map<String, Object> findDictionary(long did, long wid) {
        return db.queryForMap("SELECT * FROM dictionary WHERE id=? AND workspace_id=?", did, wid);
    }

    public Map<String, Object> lockDictionary(long did, long wid) {
        return db.queryForMap("SELECT * FROM dictionary WHERE id=? AND workspace_id=? FOR UPDATE", did, wid);
    }

    public long insertDictionary(long wid, String code, String name, String category, String desc, String structure, Long ownerId) {
        return db.queryForObject("""
                INSERT INTO dictionary(workspace_id, code, name, category, description, structure, owner_id)
                VALUES (?,?,?,?,?,?,?) RETURNING id
                """, Long.class, wid, code, name, category, desc, structure, ownerId);
    }

    public void upsertSystemDictionary(long wid, String code, String name, String desc, Long ownerId) {
        db.update("""
                INSERT INTO dictionary(workspace_id, code, name, category, description, structure, owner_id)
                VALUES (?, ?, ?, '系统内置', ?, 'FLAT', ?)
                ON CONFLICT (workspace_id, code) DO NOTHING
                """, wid, code, name, desc, ownerId);
    }

    public Long findDictionaryIdByCode(long wid, String code) {
        return db.queryForObject("SELECT id FROM dictionary WHERE workspace_id=? AND code=?", Long.class, wid, code);
    }

    public int countDictVersions(long dictId) {
        Integer n = db.queryForObject("SELECT count(*) FROM dict_version WHERE dictionary_id=?", Integer.class, dictId);
        return n == null ? 0 : n;
    }

    public int countDraftVersions(long dictId) {
        Integer n = db.queryForObject(
                "SELECT count(*) FROM dict_version WHERE dictionary_id=? AND state='DRAFT'", Integer.class, dictId);
        return n == null ? 0 : n;
    }

    public int maxDictVersion(long dictId) {
        Integer n = db.queryForObject(
                "SELECT coalesce(max(version),0) FROM dict_version WHERE dictionary_id=?", Integer.class, dictId);
        return n == null ? 0 : n;
    }

    public Long findDictVersionIdByNumber(long dictId, int version) {
        return db.queryForObject(
                "SELECT id FROM dict_version WHERE dictionary_id=? AND version=?", Long.class, dictId, version);
    }

    public List<Long> findLatestPublishedDictVersionId(long dictId) {
        return db.queryForList(
                "SELECT id FROM dict_version WHERE dictionary_id=? AND state='PUBLISHED' ORDER BY version DESC LIMIT 1",
                Long.class, dictId);
    }

    public long insertDictVersion(long dictId, int version, String state, String note) {
        return db.queryForObject("""
                INSERT INTO dict_version(dictionary_id, version, state, note) VALUES (?,?,?,?) RETURNING id
                """, Long.class, dictId, version, state, note);
    }

    public long insertPublishedDictVersion(long dictId, int version, String note, Long publishedBy) {
        return db.queryForObject("""
                INSERT INTO dict_version(dictionary_id, version, state, note, published_by, published_at)
                VALUES (?,?, 'PUBLISHED', ?, ?, now()) RETURNING id
                """, Long.class, dictId, version, note, publishedBy);
    }

    public List<Map<String, Object>> listDictVersionsWithCounts(long did) {
        return db.queryForList("""
                SELECT v.*, u.display_name AS published_by_name,
                       (SELECT count(*) FROM dict_item i WHERE i.dict_version_id=v.id) AS item_count
                FROM dict_version v LEFT JOIN app_user u ON u.id = v.published_by
                WHERE v.dictionary_id = ? ORDER BY v.version DESC
                """, did);
    }

    public void verifyDictVersionOwnership(long vid, long did, long wid) {
        db.queryForObject("""
                SELECT v.id FROM dict_version v JOIN dictionary d ON d.id=v.dictionary_id
                WHERE v.id=? AND d.id=? AND d.workspace_id=?
                """, Long.class, vid, did, wid);
    }

    public void verifyDictVersionInWorkspace(long dvId, long wid) {
        db.queryForObject("""
                SELECT v.id FROM dict_version v JOIN dictionary d ON d.id=v.dictionary_id
                WHERE v.id=? AND d.workspace_id=?
                """, Long.class, dvId, wid);
    }

    public Map<String, Object> findDictVersionMeta(long vid, long did, long wid) {
        return db.queryForMap("""
                SELECT v.version, v.state, d.code FROM dict_version v JOIN dictionary d ON d.id=v.dictionary_id
                WHERE v.id=? AND d.id=? AND d.workspace_id=?
                """, vid, did, wid);
    }

    public Map<String, Object> findDictVersionWithDict(long vid, long did, long wid) {
        return db.queryForMap("""
                SELECT v.*, d.code AS dict_code, d.name AS dict_name, d.workspace_id
                FROM dict_version v JOIN dictionary d ON d.id = v.dictionary_id
                WHERE v.id=? AND d.id=? AND d.workspace_id=?
                """, vid, did, wid);
    }

    public Map<String, Object> lockDictVersionWithDict(long vid, long did, long wid) {
        return db.queryForMap("""
                SELECT v.*, d.structure, d.code AS dict_code, d.workspace_id
                FROM dict_version v JOIN dictionary d ON d.id = v.dictionary_id
                WHERE v.id=? AND d.id=? AND d.workspace_id=? FOR UPDATE OF v
                """, vid, did, wid);
    }

    public List<Map<String, Object>> findPreviousPublishedDictVersion(long dictId, Object beforeVersion) {
        return db.queryForList("""
                SELECT id, version FROM dict_version WHERE dictionary_id=? AND state='PUBLISHED' AND version < ?
                ORDER BY version DESC LIMIT 1
                """, dictId, beforeVersion);
    }

    public void publishDictVersion(long versionId, String note, long publishedBy) {
        db.update("""
                UPDATE dict_version SET state='PUBLISHED', note=?, published_by=?, published_at=now(), updated_at=now()
                WHERE id=?
                """, note, publishedBy, versionId);
    }

    public void touchDictVersion(long versionId) {
        db.update("UPDATE dict_version SET updated_at=now() WHERE id=?", versionId);
    }

    public void copyDictItems(long targetVerId, long srcVerId) {
        db.update("""
                INSERT INTO dict_item(dict_version_id, code, label, aliases, parent_code, sort_order, status, description)
                SELECT ?, code, label, aliases, parent_code, sort_order, status, description
                FROM dict_item WHERE dict_version_id = ?
                """, targetVerId, srcVerId);
    }

    public List<String> findPublishedCodes(long dictId) {
        return db.queryForList("""
                SELECT DISTINCT i.code FROM dict_item i
                JOIN dict_version v ON v.id = i.dict_version_id
                WHERE v.dictionary_id = ? AND v.state = 'PUBLISHED'
                """, String.class, dictId);
    }

    public List<Map<String, Object>> listDictItems(long vid) {
        return db.queryForList("""
                SELECT code, label, aliases, parent_code, sort_order, status, description
                FROM dict_item WHERE dict_version_id=? ORDER BY sort_order, code
                """, vid);
    }

    public List<Map<String, Object>> listSnapshotDictItems(long dvId) {
        return db.queryForList("""
                SELECT code, label, aliases, parent_code, status
                FROM dict_item WHERE dict_version_id = ? ORDER BY sort_order, code
                """, dvId);
    }

    public void deleteDictItems(long vid) {
        db.update("DELETE FROM dict_item WHERE dict_version_id=?", vid);
    }

    public void insertDictItem(long vid, String code, String label, String aliases,
                               String parentCode, int sortOrder, String status, String description) {
        db.update("""
                INSERT INTO dict_item(dict_version_id, code, label, aliases, parent_code, sort_order, status, description)
                VALUES (?,?,?,?,?,?,?,?)
                """, vid, code, label, aliases, parentCode, sortOrder, status, description);
    }

    public List<Map<String, Object>> findPublishedOptionsByCode(long wid, String code) {
        return db.queryForList("""
                SELECT i.code, i.label, i.aliases, i.description, i.sort_order
                FROM dictionary d
                JOIN dict_version v ON v.id = (
                    SELECT id FROM dict_version
                    WHERE dictionary_id = d.id AND state = 'PUBLISHED'
                    ORDER BY version DESC LIMIT 1
                )
                JOIN dict_item i ON i.dict_version_id = v.id
                WHERE d.workspace_id = ? AND d.code = ? AND i.status = 'ACTIVE'
                ORDER BY i.sort_order, i.code
                """, wid, code);
    }

    // --- Impact queries ---
    public List<Map<String, Object>> findRefFieldsByDict(long wid, long dictId) {
        return db.queryForList("SELECT id, code, name FROM field_def WHERE workspace_id=? AND dictionary_id=?", wid, dictId);
    }

    public List<Map<String, Object>> findRefFieldsDetailByDict(long wid, long dictId) {
        return db.queryForList("SELECT * FROM field_def WHERE workspace_id=? AND dictionary_id=? ORDER BY code", wid, dictId);
    }

    public List<Map<String, Object>> findRefSchemasByDict(long dictId) {
        return db.queryForList("""
                SELECT DISTINCT s.id, s.code, s.name, sv.version
                FROM schema_field sf
                JOIN field_def f ON f.id = sf.field_id
                JOIN schema_version sv ON sv.id = sf.schema_version_id
                JOIN dataset_schema s ON s.id = sv.schema_id
                WHERE f.dictionary_id = ?
                """, dictId);
    }

    public int countAffectedDatasets(long wid, String dictCode) {
        return Optional.ofNullable(db.queryForObject("""
                SELECT count(DISTINCT r.dataset_id) FROM revision r
                JOIN dataset d ON d.id = r.dataset_id
                WHERE d.workspace_id = ? AND r.spec_snapshot::text LIKE ?
                """, Integer.class, wid, "%\"" + dictCode + "\"%")).orElse(0);
    }

    public int countAffectedRevisions(long wid, String dictCode) {
        return Optional.ofNullable(db.queryForObject("""
                SELECT count(*) FROM revision r
                JOIN dataset d ON d.id = r.dataset_id
                WHERE d.workspace_id = ? AND r.spec_snapshot::text LIKE ?
                """, Integer.class, wid, "%\"" + dictCode + "\"%")).orElse(0);
    }

    public int countActiveUploadTasksForDict(long wid, String dictCode) {
        return Optional.ofNullable(db.queryForObject("""
                SELECT count(*) FROM upload_task t
                JOIN revision r ON r.id = t.revision_id
                WHERE t.workspace_id = ? AND r.spec_snapshot::text LIKE ?
                  AND t.state IN ('PREFLIGHT','PENDING_CONFIRM','TRANSFERRING','PAUSED','UPLOADED','VERIFYING','INGESTING')
                """, Integer.class, wid, "%\"" + dictCode + "\"%")).orElse(0);
    }

    public int countRowsUsingFieldCode(long wid, String fieldCode, String code) {
        Integer c = db.queryForObject("""
                SELECT count(*) FROM data_row dr
                JOIN manifest_entry me ON me.asset_id = dr.asset_id
                JOIN revision r ON r.id = me.revision_id
                JOIN dataset d ON d.id = r.dataset_id
                WHERE d.workspace_id = ? AND r.state IN ('DRAFT','REVIEW','PUBLISHED')
                  AND dr.payload->>? = ?
                """, Integer.class, wid, fieldCode, code);
        return c == null ? 0 : c;
    }

    // --- Field Definitions ---
    public List<Map<String, Object>> listFields(long wid) {
        return db.queryForList("""
                SELECT f.*, d.code AS dict_code, d.name AS dict_name,
                       (SELECT max(v.version) FROM dict_version v WHERE v.dictionary_id=d.id AND v.state='PUBLISHED') AS dict_published_version
                FROM field_def f LEFT JOIN dictionary d ON d.id = f.dictionary_id
                WHERE f.workspace_id = ? ORDER BY f.code
                """, wid);
    }

    public void verifyFieldOwnership(long fieldId, long wid) {
        db.queryForObject("SELECT id FROM field_def WHERE id=? AND workspace_id=?", Long.class, fieldId, wid);
    }

    public long insertField(long wid, String code, String name, String type, String precisionScale,
                            String unit, boolean required, BigDecimal min, BigDecimal max,
                            Long dictId, String description, String example) {
        return db.queryForObject("""
                INSERT INTO field_def(workspace_id, code, name, data_type, precision_scale, unit, required,
                    min_value, max_value, dictionary_id, description, example)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?) RETURNING id
                """, Long.class, wid, code, name, type, precisionScale, unit, required, min, max, dictId, description, example);
    }

    // --- Dataset Schemas / Templates ---
    public List<Map<String, Object>> listSchemas(long wid) {
        return db.queryForList("""
                SELECT s.*,
                       (SELECT max(sv.version) FROM schema_version sv WHERE sv.schema_id=s.id AND sv.state='PUBLISHED') AS published_version,
                       (SELECT sv.id FROM schema_version sv WHERE sv.schema_id=s.id AND sv.state='PUBLISHED' ORDER BY sv.version DESC LIMIT 1) AS published_version_id,
                       (SELECT sv.id FROM schema_version sv WHERE sv.schema_id=s.id AND sv.state='DRAFT' LIMIT 1) AS draft_version_id
                FROM dataset_schema s WHERE s.workspace_id = ? ORDER BY s.id DESC
                """, wid);
    }

    public long insertSchema(long wid, String code, String name, String desc, String allowedModalities,
                             String sampleIdField, String mediaRefField, boolean allowDuplicateFiles) {
        return db.queryForObject("""
                INSERT INTO dataset_schema(workspace_id, code, name, description, allowed_modalities,
                    sample_id_field, media_ref_field, allow_duplicate_files)
                VALUES (?,?,?,?,?,?,?,?) RETURNING id
                """, Long.class, wid, code, name, desc, allowedModalities, sampleIdField, mediaRefField, allowDuplicateFiles);
    }

    public long insertSchemaVersion(long schemaId, int version, String state) {
        return db.queryForObject(
                "INSERT INTO schema_version(schema_id, version, state) VALUES (?, ?, ?) RETURNING id",
                Long.class, schemaId, version, state);
    }

    public void deleteSchemaFields(long svId) {
        db.update("DELETE FROM schema_field WHERE schema_version_id=?", svId);
    }

    public void insertSchemaField(long svId, long fieldId, Long dvId, boolean req, boolean uniq, int sortOrder) {
        db.update("""
                INSERT INTO schema_field(schema_version_id, field_id, dict_version_id, required, unique_in_subset, sort_order)
                VALUES (?,?,?,?,?,?)
                """, svId, fieldId, dvId, req, uniq, sortOrder);
    }

    public long findSchemaVersionIdByNumber(long sid, long wid, int version) {
        return db.queryForObject("""
                SELECT sv.id FROM schema_version sv JOIN dataset_schema s ON s.id=sv.schema_id
                WHERE s.id=? AND s.workspace_id=? AND sv.version=?
                """, Long.class, sid, wid, version);
    }

    public void lockSchemaVersion(long svId, long sid, long wid) {
        db.queryForObject("""
                SELECT sv.id FROM schema_version sv JOIN dataset_schema s ON s.id=sv.schema_id
                WHERE sv.id=? AND s.id=? AND s.workspace_id=? FOR UPDATE OF sv
                """, Long.class, svId, sid, wid);
    }

    public void publishSchemaVersion(long svId, String digest, String rulesJson) {
        db.update("""
                UPDATE schema_version SET state='PUBLISHED', spec_digest=?, rules_json=?::jsonb, published_at=now()
                WHERE id=?
                """, digest, rulesJson, svId);
    }

    public Map<String, Object> findSchemaVersionWithSchema(long schemaVersionId) {
        return db.queryForMap("""
                SELECT sv.*, s.code AS schema_code, s.name AS schema_name, s.allowed_modalities,
                       s.sample_id_field, s.media_ref_field, s.allow_duplicate_files, s.workspace_id
                FROM schema_version sv JOIN dataset_schema s ON s.id = sv.schema_id
                WHERE sv.id = ?
                """, schemaVersionId);
    }

    public List<Map<String, Object>> findSchemaFieldsWithDict(long schemaVersionId) {
        return db.queryForList("""
                SELECT f.id AS field_id, f.code, f.name, f.data_type, f.precision_scale, f.unit,
                       (f.required OR sf.required) AS required, sf.unique_in_subset,
                       f.min_value, f.max_value, f.description, f.example,
                       sf.dict_version_id, d.code AS dict_code, d.name AS dict_name, dv.version AS dict_version
                FROM schema_field sf
                JOIN field_def f ON f.id = sf.field_id
                LEFT JOIN dict_version dv ON dv.id = sf.dict_version_id
                LEFT JOIN dictionary d ON d.id = dv.dictionary_id
                WHERE sf.schema_version_id = ?
                ORDER BY sf.sort_order, f.code
                """, schemaVersionId);
    }
}
