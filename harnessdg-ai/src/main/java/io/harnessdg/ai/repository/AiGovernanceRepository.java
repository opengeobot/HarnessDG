package io.harnessdg.ai.repository;

import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class AiGovernanceRepository {
    private final JdbcTemplate db;

    public AiGovernanceRepository(JdbcTemplate db) {
        this.db = db;
    }

    public List<Map<String, Object>> listJobs(long wid, String jt, String st, String kw, String kwLike) {
        return db.queryForList("""
                SELECT j.*, u.display_name AS creator_name,
                       td.slug AS target_slug, tr.number AS target_version, tr.state AS target_state,
                       sk.name AS skill_name, sk.code AS skill_code,
                       mm.name AS master_model_name, mm.code AS master_model_code,
                       mv.version AS master_model_version
                FROM ai_governance_job j
                JOIN app_user u ON u.id = j.created_by
                LEFT JOIN dataset td ON td.id = j.target_dataset_id
                LEFT JOIN revision tr ON tr.id = j.target_revision_id
                LEFT JOIN ai_governance_skill sk ON sk.id = j.skill_id
                LEFT JOIN master_data_model mm ON mm.id = j.master_model_id
                LEFT JOIN master_data_model_version mv ON mv.id = j.master_model_version_id
                WHERE j.workspace_id = ?
                  AND (? = '' OR j.job_type = ?)
                  AND (? = '' OR j.state = ?)
                  AND (? = '' OR lower(j.name) LIKE ? OR lower(j.code) LIKE ? OR lower(j.description) LIKE ?)
                ORDER BY j.created_at DESC
                LIMIT 200
                """, wid, jt, jt, st, st, kw, kwLike, kwLike, kwLike);
    }

    public long countJobs(long wid, String jt, String st, String kw, String kwLike) {
        Long n = db.queryForObject("""
                SELECT count(*) FROM ai_governance_job j
                WHERE j.workspace_id = ?
                  AND (? = '' OR j.job_type = ?)
                  AND (? = '' OR j.state = ?)
                  AND (? = '' OR lower(j.name) LIKE ? OR lower(j.code) LIKE ? OR lower(j.description) LIKE ?)
                """, Long.class, wid, jt, jt, st, st, kw, kwLike, kwLike, kwLike);
        return n == null ? 0L : n;
    }

    public List<Map<String, Object>> listJobsPaged(long wid, String jt, String st, String kw, String kwLike, int limit, int offset) {
        return db.queryForList("""
                SELECT j.*, u.display_name AS creator_name,
                       td.slug AS target_slug, tr.number AS target_version, tr.state AS target_state,
                       sk.name AS skill_name, sk.code AS skill_code,
                       mm.name AS master_model_name, mm.code AS master_model_code,
                       mv.version AS master_model_version
                FROM ai_governance_job j
                JOIN app_user u ON u.id = j.created_by
                LEFT JOIN dataset td ON td.id = j.target_dataset_id
                LEFT JOIN revision tr ON tr.id = j.target_revision_id
                LEFT JOIN ai_governance_skill sk ON sk.id = j.skill_id
                LEFT JOIN master_data_model mm ON mm.id = j.master_model_id
                LEFT JOIN master_data_model_version mv ON mv.id = j.master_model_version_id
                WHERE j.workspace_id = ?
                  AND (? = '' OR j.job_type = ?)
                  AND (? = '' OR j.state = ?)
                  AND (? = '' OR lower(j.name) LIKE ? OR lower(j.code) LIKE ? OR lower(j.description) LIKE ?)
                ORDER BY j.created_at DESC
                LIMIT ? OFFSET ?
                """, wid, jt, jt, st, st, kw, kwLike, kwLike, kwLike, limit, offset);
    }

    public Map<String, Object> findJobDetail(UUID jobId, long wid) {
        return db.queryForMap("""
                SELECT j.*, u.display_name AS creator_name,
                       td.slug AS target_slug, tr.number AS target_version, tr.state AS target_state,
                       sk.name AS skill_name, sk.code AS skill_code,
                       mm.name AS master_model_name, mm.code AS master_model_code,
                       mv.version AS master_model_version
                FROM ai_governance_job j
                JOIN app_user u ON u.id = j.created_by
                LEFT JOIN dataset td ON td.id = j.target_dataset_id
                LEFT JOIN revision tr ON tr.id = j.target_revision_id
                LEFT JOIN ai_governance_skill sk ON sk.id = j.skill_id
                LEFT JOIN master_data_model mm ON mm.id = j.master_model_id
                LEFT JOIN master_data_model_version mv ON mv.id = j.master_model_version_id
                WHERE j.id = ? AND j.workspace_id = ?
                """, jobId, wid);
    }

    public Map<String, Object> lockJob(UUID jobId, long wid) {
        return db.queryForMap("SELECT * FROM ai_governance_job WHERE id=? AND workspace_id=? FOR UPDATE", jobId, wid);
    }

    public void insertJob(UUID jobId, String code, long wid, String jobType, String name, String desc,
                          String providerKey, String sourcesJson, long targetDid, long targetRid,
                          String masterDomain, String entityKeyField, Long modelId, Long modelVersionId,
                          Long skillId, String aiPrompt, String pipelineSpecJson,
                          String sourceModalitiesJson, String etlStepsJson, String outputFormat,
                          Long targetSchemaVersionId, long createdBy) {
        db.update("""
                INSERT INTO ai_governance_job(
                    id, code, workspace_id, job_type, name, description, state, provider_key,
                    source_inputs, target_dataset_id, target_revision_id, master_domain, entity_key_field,
                    master_model_id, master_model_version_id, skill_id, ai_prompt, pipeline_spec,
                    source_modalities, etl_steps, output_format, target_schema_version_id, created_by
                ) VALUES (?,?,?,?,?,?,'DRAFT',?,?::jsonb,?,?,?,?,?,?,?,?,?::jsonb,?::jsonb,?::jsonb,?,?,?)
                """, jobId, code, wid, jobType, name, desc, providerKey,
                sourcesJson, targetDid, targetRid, masterDomain, entityKeyField,
                modelId, modelVersionId, skillId, aiPrompt, pipelineSpecJson,
                sourceModalitiesJson, etlStepsJson, outputFormat, targetSchemaVersionId, createdBy);
    }

    public void updateJobDraft(UUID jobId, String name, String desc, String providerKey, Long skillId,
                               Long modelId, Long modelVersionId, String masterDomain, String entityKeyField,
                               String srcJson, String specJson, String aiPrompt,
                               String sourceModalitiesJson, String etlStepsJson, String outputFormat,
                               Long targetSchemaVersionId) {
        db.update("""
                UPDATE ai_governance_job
                SET name=?, description=?, provider_key=?, skill_id=?, master_model_id=?, master_model_version_id=?,
                    master_domain=?, entity_key_field=?, source_inputs=?::jsonb, pipeline_spec=?::jsonb,
                    ai_prompt=?, source_modalities=?::jsonb, etl_steps=?::jsonb, output_format=?,
                    target_schema_version_id=?, state='DRAFT', error_message='', updated_at=now()
                WHERE id=?
                """, name, desc, providerKey, skillId, modelId, modelVersionId,
                masterDomain, entityKeyField, srcJson, specJson, aiPrompt,
                sourceModalitiesJson, etlStepsJson, outputFormat, targetSchemaVersionId, jobId);
    }

    public void bindDatasetMasterModel(long targetDid, long modelId, long modelVersionId) {
        db.update("UPDATE dataset SET master_model_id=?, master_model_version_id=? WHERE id=?",
                modelId, modelVersionId, targetDid);
    }

    public void updateDatasetMasterModelAndDomain(long targetDid, long modelId, long modelVersionId,
                                                  String masterDomain, String entityKeyField) {
        db.update("UPDATE dataset SET master_model_id=?, master_model_version_id=?, master_domain=?, entity_key_field=? WHERE id=?",
                modelId, modelVersionId, masterDomain, entityKeyField, targetDid);
    }

    public void updateTargetDraftRevisionMeta(long targetRid, String title, String desc) {
        db.update("UPDATE revision SET title=?, summary=?, updated_at=clock_timestamp() WHERE id=? AND state='DRAFT'",
                title, desc, targetRid);
    }

    public void setJobState(UUID jobId, String state) {
        db.update("UPDATE ai_governance_job SET state=?, updated_at=now() WHERE id=?", state, jobId);
    }

    public void setJobRunning(UUID jobId) {
        db.update("UPDATE ai_governance_job SET state='RUNNING', error_message='', updated_at=now() WHERE id=?", jobId);
    }

    public void setJobQueued(UUID jobId, String summaryJson, String logJson) {
        db.update("""
                UPDATE ai_governance_job SET state='QUEUED', result_summary=?::jsonb,
                execution_log=?::jsonb, run_count=run_count+1, updated_at=now() WHERE id=?
                """, summaryJson, logJson, jobId);
    }

    public void setJobSucceeded(UUID jobId, String summaryJson, String logJson,
                                Double qualityScore, String qualityReportJson, String etlStepsJson,
                                String sourceModalitiesJson, String outputFormat) {
        db.update("""
                UPDATE ai_governance_job SET state='SUCCEEDED', result_summary=?::jsonb,
                execution_log=?::jsonb, quality_score=?, quality_report=?::jsonb,
                etl_steps=COALESCE(?::jsonb, etl_steps),
                source_modalities=COALESCE(?::jsonb, source_modalities),
                output_format=COALESCE(?::varchar, output_format),
                run_count=run_count+1, finished_at=now(), updated_at=now()
                WHERE id=?
                """, summaryJson, logJson, qualityScore, qualityReportJson,
                etlStepsJson, sourceModalitiesJson, outputFormat, jobId);
    }

    public void saveJobPreviewSnapshot(UUID jobId, String snapshotJson, Double qualityScore) {
        db.update("UPDATE ai_governance_job SET preview_snapshot=?::jsonb, quality_score=COALESCE(?, quality_score), updated_at=now() WHERE id=?",
                snapshotJson, qualityScore, jobId);
    }

    public void setJobFailed(UUID jobId, String errorMsg) {
        db.update("UPDATE ai_governance_job SET state='FAILED', error_message=?, finished_at=now(), updated_at=now() WHERE id=?",
                errorMsg, jobId);
    }

    public void setJobCallbackResult(UUID jobId, String state, String summaryJson, String errorMsg) {
        db.update("""
                UPDATE ai_governance_job SET state=?, result_summary=?::jsonb, error_message=?,
                finished_at=now(), updated_at=now() WHERE id=?
                """, state, summaryJson, errorMsg, jobId);
    }

    public void deleteJobCascadeRefs(UUID jobId) {
        db.update("UPDATE dataset_lineage SET job_id=NULL WHERE job_id=?", jobId);
        db.update("UPDATE ai_governance_skill SET source_job_id=NULL WHERE source_job_id=?", jobId);
        db.update("DELETE FROM ai_governance_job WHERE id=?", jobId);
    }

    public Map<String, Object> findSourceRevision(long wid, long did, long rid) {
        return db.queryForMap("""
                SELECT r.id, r.number, r.title, d.slug
                FROM revision r JOIN dataset d ON d.id = r.dataset_id
                WHERE d.workspace_id=? AND d.id=? AND r.id=? AND NOT d.archived
                """, wid, did, rid);
    }

    public List<Map<String, Object>> findLatestSourceRevision(long wid, long did) {
        return db.queryForList("""
                SELECT r.id, r.number, r.title, d.slug
                FROM revision r JOIN dataset d ON d.id = r.dataset_id
                WHERE d.workspace_id=? AND d.id=? AND NOT d.archived
                ORDER BY (CASE WHEN r.state='PUBLISHED' THEN 1 ELSE 0 END) DESC, r.number DESC
                LIMIT 1
                """, wid, did);
    }

    public String findRevisionState(long rid) {
        return db.queryForObject("SELECT state FROM revision WHERE id=?", String.class, rid);
    }

    public long countRevisionRows(long rid) {
        Long cnt = db.queryForObject("""
                SELECT count(*)
                FROM data_row dr JOIN manifest_entry m ON m.asset_id = dr.asset_id
                WHERE m.revision_id = ?
                """, Long.class, rid);
        return cnt == null ? 0L : cnt;
    }

    public List<String> listRevisionRows(long rid, int limit) {
        return db.queryForList("""
                SELECT dr.payload::text
                FROM data_row dr JOIN manifest_entry m ON m.asset_id = dr.asset_id
                WHERE m.revision_id = ?
                ORDER BY m.id, dr.ordinal
                LIMIT ?
                """, String.class, rid, limit);
    }

    public void streamRevisionRows(long rid, int batchSize, java.util.function.Consumer<String> consumer) {
        long lastEntryId = Long.MIN_VALUE;
        int lastOrdinal = Integer.MIN_VALUE;
        int size = Math.max(100, Math.min(batchSize, 5000));
        while (true) {
            List<Map<String, Object>> page = db.queryForList("""
                    SELECT m.id AS entry_id, dr.ordinal, dr.payload::text AS payload
                    FROM data_row dr JOIN manifest_entry m ON m.asset_id = dr.asset_id
                    WHERE m.revision_id = ?
                      AND (m.id > ? OR (m.id = ? AND dr.ordinal > ?))
                    ORDER BY m.id, dr.ordinal
                    LIMIT ?
                    """, rid, lastEntryId, lastEntryId, lastOrdinal, size);
            if (page.isEmpty()) break;
            for (var row : page) {
                lastEntryId = ((Number) row.get("entry_id")).longValue();
                lastOrdinal = ((Number) row.get("ordinal")).intValue();
                consumer.accept(String.valueOf(row.get("payload")));
            }
            if (page.size() < size) break;
        }
    }

    public List<Map<String, Object>> listRevisionAssets(long rid) {
        return db.queryForList("""
                SELECT m.id AS entry_id, m.asset_id, m.subset, m.split, m.path, m.modality, m.sample_id,
                       a.storage_key, a.sha256, a.bytes, a.kind, a.row_count, a.metadata
                FROM manifest_entry m JOIN asset a ON a.id = m.asset_id
                WHERE m.revision_id = ?
                ORDER BY m.id
                """, rid);
    }

    public void insertAsset(UUID assetId, long wid, String storageKey, String sha256, long bytes, String kind) {
        db.update("""
                INSERT INTO asset(id, workspace_id, storage_key, sha256, bytes, kind, row_count, missing_rows, duplicate_rows, metadata)
                VALUES (?,?,?,?,?,?,0,0,0,'{}'::jsonb)
                """, assetId, wid, storageKey, sha256, bytes, kind);
    }

    public void updateAssetCounts(UUID assetId, int rows, int missing, int duplicates) {
        db.update("UPDATE asset SET row_count=?, missing_rows=?, duplicate_rows=? WHERE id=?",
                rows, missing, duplicates, assetId);
    }

    public void deleteCuratedEntries(long targetRid) {
        db.update("DELETE FROM manifest_entry WHERE revision_id=? AND path LIKE 'curated/%'", targetRid);
    }

    public void linkCuratedAsset(long targetRid, UUID assetId, String subset, String split,
                                 String path, String modality, String sampleId) {
        db.update("""
                INSERT INTO manifest_entry(revision_id, asset_id, subset, split, path, modality, sample_id)
                VALUES (?,?,?,?,?,?,?)
                ON CONFLICT (revision_id, subset, split, path) DO UPDATE SET
                    asset_id = EXCLUDED.asset_id, modality = EXCLUDED.modality, sample_id = EXCLUDED.sample_id
                """, targetRid, assetId, subset, split, path, modality, sampleId);
    }

    public void upsertGovernedEntry(long targetRid, UUID assetId, String entryPath, String modality) {
        db.update("""
                INSERT INTO manifest_entry(revision_id, asset_id, subset, split, path, modality, sample_id)
                VALUES (?,?,'default','other',?,?,'')
                ON CONFLICT (revision_id, subset, split, path) DO UPDATE SET asset_id = EXCLUDED.asset_id, modality = EXCLUDED.modality
                """, targetRid, assetId, entryPath, modality);
    }

    public void updateTargetRevisionAfterRun(long targetRid, String readmeMd, String manifestDigest) {
        db.update("""
                UPDATE revision SET readme_md=?, manifest_digest=?, generation=generation+1, updated_at=clock_timestamp()
                WHERE id=?
                """, readmeMd, manifestDigest, targetRid);
    }

    public void updateTargetRevisionReadme(long targetRid, String readmeMd) {
        db.update("UPDATE revision SET readme_md=?, generation=generation+1, updated_at=clock_timestamp() WHERE id=?",
                readmeMd, targetRid);
    }

    public void insertLineage(long wid, long srcDid, long srcRid, long targetDid, long targetRid,
                              UUID jobId, String relType, String transformSummary) {
        db.update("""
                INSERT INTO dataset_lineage(workspace_id, source_dataset_id, source_revision_id,
                    source_branch_id, target_dataset_id, target_revision_id, target_branch_id,
                    job_id, relation_type, transform_summary, staleness_state)
                VALUES (?,?,?,
                    (SELECT branch_id FROM revision WHERE id=?),
                    ?,?,
                    (SELECT branch_id FROM revision WHERE id=?),
                    ?,?,?,'FRESH')
                ON CONFLICT DO NOTHING
                """, wid, srcDid, srcRid, srcRid, targetDid, targetRid, targetRid, jobId, relType, transformSummary);
    }

    public List<Map<String, Object>> findMainPublishedRevision(long wid, long did) {
        return db.queryForList("""
                SELECT r.id, r.number, r.title, d.slug
                FROM dataset d
                JOIN dataset_branch b ON b.dataset_id = d.id AND b.is_default = true
                JOIN revision r ON r.id = b.head_revision_id AND r.state = 'PUBLISHED'
                WHERE d.workspace_id=? AND d.id=? AND NOT d.archived
                """, wid, did);
    }

    public void updateJobForRerun(UUID jobId, String sourcesJson, long targetRid) {
        db.update("""
                UPDATE ai_governance_job
                SET source_inputs=?::jsonb, target_revision_id=?, state='DRAFT', error_message='', updated_at=now()
                WHERE id=?
                """, sourcesJson, targetRid, jobId);
    }

    public void refreshDownstreamLineageAfterRerun(long wid, long targetDid, long targetRid, UUID jobId) {
        db.update("""
                DELETE FROM dataset_lineage
                WHERE workspace_id=? AND target_dataset_id=? AND staleness_state='UPSTREAM_WITHDRAWN'
                """, wid, targetDid);
        db.update("""
                UPDATE dataset_lineage
                SET staleness_state='FRESH', staleness_detected_at=NULL
                WHERE workspace_id=? AND target_dataset_id=?
                  AND (target_revision_id=? OR job_id=?)
                """, wid, targetDid, targetRid, jobId);
        int stillWithdrawn = Optional.ofNullable(db.queryForObject("""
                SELECT count(*) FROM dataset_lineage l
                LEFT JOIN revision sr ON sr.id = l.source_revision_id
                WHERE l.workspace_id=? AND l.target_dataset_id=?
                  AND (l.staleness_state='UPSTREAM_WITHDRAWN' OR sr.state='WITHDRAWN')
                """, Integer.class, wid, targetDid)).orElse(0);
        int stillStale = Optional.ofNullable(db.queryForObject("""
                SELECT count(*) FROM dataset_lineage
                WHERE workspace_id=? AND target_dataset_id=? AND staleness_state='UPSTREAM_STALE'
                """, Integer.class, wid, targetDid)).orElse(0);
        String branchStatus = stillWithdrawn > 0 ? "UPSTREAM_WITHDRAWN" : (stillStale > 0 ? "UPSTREAM_STALE" : "HEALTHY");
        db.update("UPDATE dataset_branch SET upstream_status=?, updated_at=now() WHERE dataset_id=?",
                branchStatus, targetDid);
    }
}
