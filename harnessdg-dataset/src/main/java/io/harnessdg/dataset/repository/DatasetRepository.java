package io.harnessdg.dataset.repository;

import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class DatasetRepository {
    private final JdbcTemplate db;

    public DatasetRepository(JdbcTemplate db) {
        this.db = db;
    }

    private record SqlFilter(String sql, List<Object> params) {}

    private SqlFilter buildDatasetFilter(long wid, boolean showWorking, String kw,
                                         String modFilter, String stateFilter, String catFilter,
                                         String tagFilter, String kindFilter, String domainFilter) {
        StringBuilder sql = new StringBuilder("""
                FROM (
                    SELECT DISTINCT ON (c.dataset_id) c.*
                    FROM catalog c
                    WHERE c.workspace_id = ?
                      AND c.is_default_branch = true
                      AND (? OR (NOT c.archived AND c.state = 'PUBLISHED'))
                    ORDER BY c.dataset_id,
                             CASE WHEN ? THEN c.number ELSE (CASE WHEN c.state = 'PUBLISHED' THEN c.number ELSE -1 END) END DESC
                ) latest
                LEFT JOIN revision pub ON pub.id = latest.default_revision_id AND pub.state = 'PUBLISHED'
                WHERE (lower(latest.title) LIKE ? OR lower(latest.slug) LIKE ? OR lower(latest.task) LIKE ?
                       OR lower(latest.owner_name) LIKE ? OR lower(latest.tags) LIKE ?
                       OR lower(latest.category) LIKE ? OR lower(latest.master_domain) LIKE ?
                       OR lower(latest.summary) LIKE ? OR lower(latest.readme_md) LIKE ?)
                  AND (? = '' OR latest.modality = ?)
                  AND (? = '' OR (? = 'ACTIVE' AND NOT latest.archived) OR (? = 'ARCHIVED' AND latest.archived) OR (NOT latest.archived AND latest.state = ?))
                  AND (? = '' OR latest.category = ?)
                  AND (? = '' OR latest.dataset_kind = ?)
                  AND (? = '' OR latest.master_domain = ?)
                """);
        List<Object> params = new ArrayList<>();
        params.add(wid);
        params.add(showWorking);
        params.add(showWorking);
        for (int i = 0; i < 9; i++) params.add(kw);
        params.add(modFilter); params.add(modFilter);
        params.add(stateFilter); params.add(stateFilter); params.add(stateFilter); params.add(stateFilter);
        params.add(catFilter); params.add(catFilter);
        params.add(kindFilter); params.add(kindFilter);
        params.add(domainFilter); params.add(domainFilter);
        if (tagFilter != null && !tagFilter.isBlank()) {
            for (String tok : tagFilter.split("[,，]")) {
                String t = tok.strip().toLowerCase(Locale.ROOT);
                if (!t.isEmpty()) {
                    sql.append(" AND lower(latest.tags) LIKE ?");
                    params.add("%" + t + "%");
                }
            }
        }
        return new SqlFilter(sql.toString(), params);
    }

    public List<Map<String, Object>> listDatasets(long wid, boolean showWorking, String kw,
                                                  String modFilter, String stateFilter, String catFilter,
                                                  String tagFilter, String kindFilter, String domainFilter,
                                                  String orderClause) {
        SqlFilter f = buildDatasetFilter(wid, showWorking, kw, modFilter, stateFilter, catFilter, tagFilter, kindFilter, domainFilter);
        String sql = "SELECT latest.*, pub.number AS published_number, pub.id AS published_revision_id "
                + f.sql() + " ORDER BY " + orderClause;
        return db.queryForList(sql, f.params().toArray());
    }

    public long countDatasets(long wid, boolean showWorking, String kw,
                              String modFilter, String stateFilter, String catFilter,
                              String tagFilter, String kindFilter, String domainFilter) {
        SqlFilter f = buildDatasetFilter(wid, showWorking, kw, modFilter, stateFilter, catFilter, tagFilter, kindFilter, domainFilter);
        Long n = db.queryForObject("SELECT count(*) " + f.sql(), Long.class, f.params().toArray());
        return n == null ? 0L : n;
    }

    public List<Map<String, Object>> listDatasetsPage(long wid, boolean showWorking, String kw,
                                                      String modFilter, String stateFilter, String catFilter,
                                                      String tagFilter, String kindFilter, String domainFilter,
                                                      String orderClause, int limit, int offset) {
        SqlFilter f = buildDatasetFilter(wid, showWorking, kw, modFilter, stateFilter, catFilter, tagFilter, kindFilter, domainFilter);
        List<Object> params = new ArrayList<>(f.params());
        params.add(limit);
        params.add(offset);
        String sql = "SELECT latest.*, pub.number AS published_number, pub.id AS published_revision_id "
                + f.sql() + " ORDER BY " + orderClause + " LIMIT ? OFFSET ?";
        return db.queryForList(sql, params.toArray());
    }

    public Map<String, Object> countDatasetStates(long wid, boolean showWorking) {
        var row = db.queryForMap("""
                SELECT count(*) FILTER (WHERE NOT latest.archived) AS active_count,
                       count(*) FILTER (WHERE NOT latest.archived AND latest.state = 'DRAFT') AS draft_count,
                       count(*) FILTER (WHERE NOT latest.archived AND latest.state = 'REVIEW') AS review_count,
                       count(*) FILTER (WHERE NOT latest.archived AND latest.state = 'PUBLISHED') AS published_count,
                       count(*) FILTER (WHERE latest.archived) AS archived_count
                FROM (
                    SELECT DISTINCT ON (c.dataset_id) c.dataset_id, c.archived, c.state
                    FROM catalog c
                    WHERE c.workspace_id = ?
                      AND c.is_default_branch = true
                      AND (? OR (NOT c.archived AND c.state = 'PUBLISHED'))
                    ORDER BY c.dataset_id,
                             CASE WHEN ? THEN c.number ELSE (CASE WHEN c.state = 'PUBLISHED' THEN c.number ELSE -1 END) END DESC
                ) latest
                """, wid, showWorking, showWorking);
        var out = new LinkedHashMap<String, Object>();
        out.put("ALL", ((Number) row.get("active_count")).longValue());
        out.put("DRAFT", ((Number) row.get("draft_count")).longValue());
        out.put("REVIEW", ((Number) row.get("review_count")).longValue());
        out.put("PUBLISHED", ((Number) row.get("published_count")).longValue());
        out.put("ARCHIVED", ((Number) row.get("archived_count")).longValue());
        return out;
    }

    public List<String> listDistinctTags(long wid, boolean showWorking) {
        List<String> rawTags = db.queryForList("""
                SELECT latest.tags
                FROM (
                    SELECT DISTINCT ON (c.dataset_id) c.dataset_id, c.archived, c.tags
                    FROM catalog c
                    WHERE c.workspace_id = ?
                      AND c.is_default_branch = true
                      AND (? OR (NOT c.archived AND c.state = 'PUBLISHED'))
                    ORDER BY c.dataset_id,
                             CASE WHEN ? THEN c.number ELSE (CASE WHEN c.state = 'PUBLISHED' THEN c.number ELSE -1 END) END DESC
                ) latest
                WHERE NOT latest.archived AND latest.tags IS NOT NULL AND btrim(latest.tags) <> ''
                """, String.class, wid, showWorking, showWorking);
        TreeSet<String> distinct = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (String line : rawTags) {
            if (line == null) continue;
            for (String tok : line.split("[,，]")) {
                String t = tok.strip();
                if (!t.isEmpty()) distinct.add(t);
            }
        }
        return new ArrayList<>(distinct);
    }

    public String findWorkspaceCode(long wid) {
        return db.queryForObject("SELECT code FROM workspace WHERE id=?", String.class, wid);
    }

    public int countSlug(long wid, String candidate) {
        Integer exists = db.queryForObject(
                "SELECT count(*) FROM dataset WHERE workspace_id=? AND slug=?",
                Integer.class, wid, candidate);
        return exists == null ? 0 : exists;
    }

    public long insertDataset(long wid, String slug, String ownerName, long ownerId,
                              String kind, String domain, String entityKey) {
        return db.queryForObject("""
                INSERT INTO dataset(workspace_id, slug, owner_name, owner_id, dataset_kind, master_domain, entity_key_field)
                VALUES (?,?,?,?,?,?,?) RETURNING id
                """, Long.class, wid, slug, ownerName, ownerId, kind, domain, entityKey);
    }

    public void verifyPublishedSchemaVersion(long schemaVersionId, long wid) {
        db.queryForObject("""
                SELECT sv.id FROM schema_version sv JOIN dataset_schema s ON s.id=sv.schema_id
                WHERE sv.id=? AND s.workspace_id=? AND sv.state='PUBLISHED'
                """, Long.class, schemaVersionId, wid);
    }

    public long insertBranch(long did, String name, Long headRevId, boolean isDefault, boolean isProtected,
                             boolean isContrib, String policyJson, Long createdBy) {
        return db.queryForObject("""
                INSERT INTO dataset_branch(dataset_id, name, head_revision_id, is_default, is_protected, is_contrib,
                    merge_policy_json, created_by)
                VALUES (?,?,?,?,?,?,?::jsonb,?) RETURNING id
                """, Long.class, did, name, headRevId, isDefault, isProtected, isContrib,
                policyJson == null || policyJson.isBlank() ? "{}" : policyJson, createdBy);
    }

    public Map<String, Object> findDefaultBranch(long did) {
        return db.queryForMap("SELECT * FROM dataset_branch WHERE dataset_id=? AND is_default=true", did);
    }

    public Map<String, Object> findBranchById(long did, long bid) {
        return db.queryForMap("SELECT * FROM dataset_branch WHERE dataset_id=? AND id=?", did, bid);
    }

    public long insertInitialRevision(long did, String title, String modality, String category, String task,
                                      String summary, String readmeMd, String source, String license, String tags,
                                      Long verifiedSvId, String specJson, String specDigest, long createdBy) {
        long mainBranchId = ((Number) findDefaultBranch(did).get("id")).longValue();
        return insertInitialRevision(did, mainBranchId, title, modality, category, task,
                summary, readmeMd, source, license, tags, verifiedSvId, specJson, specDigest, "", createdBy);
    }

    public long insertInitialRevision(long did, long branchId, String title, String modality, String category, String task,
                                      String summary, String readmeMd, String source, String license, String tags,
                                      Long verifiedSvId, String specJson, String specDigest, String commitDigest, long createdBy) {
        return db.queryForObject("""
                INSERT INTO revision(
                    dataset_id, branch_id, number, state, generation, title, modality, category, task, summary, readme_md,
                    source, license, tags, schema_version_id, spec_snapshot, spec_digest, commit_digest, commit_digest_version, created_by
                ) VALUES (?,?,1,'DRAFT',1,?,?,?,?,?,?,?,?,?, ?,?::jsonb,?,?,'v3.0',?) RETURNING id
                """, Long.class, did, branchId, title, modality, category, task, summary, readmeMd,
                source, license, tags, verifiedSvId, specJson, specDigest, commitDigest == null ? "" : commitDigest, createdBy);
    }

    public List<Map<String, Object>> listDatasetVersions(long did, boolean showWorking) {
        return db.queryForList("""
                SELECT r.id, r.number, r.state, r.generation, r.published_at, r.withdrawn_at, r.withdraw_reason,
                       r.manifest_digest, r.spec_digest, r.commit_digest, r.parent_revision_id, r.rollback_from_revision_id,
                       r.change_summary, b.id AS branch_id, b.name AS branch_name
                FROM revision r
                JOIN dataset_branch b ON b.id = r.branch_id
                WHERE r.dataset_id = ? AND b.is_default = true AND (? OR r.state = 'PUBLISHED')
                ORDER BY r.number DESC
                """, did, showWorking);
    }

    public Map<String, Object> findCatalogRevision(long rid, long did, long wid, boolean showWorking) {
        return db.queryForMap("""
                SELECT * FROM catalog WHERE id=? AND dataset_id=? AND workspace_id=?
                  AND (? OR (NOT archived AND state='PUBLISHED' AND is_default_branch = true AND NOT is_contrib_branch))
                """, rid, did, wid, showWorking);
    }

    public Map<String, Object> findCatalogRevisionAny(long rid, long did, long wid) {
        return db.queryForMap("SELECT * FROM catalog WHERE id=? AND dataset_id=? AND workspace_id=?", rid, did, wid);
    }

    public List<Map<String, Object>> listBriefVersions(long did, long wid, boolean showWorking) {
        return db.queryForList("""
                SELECT r.id, r.number, r.state, r.generation, r.parent_revision_id,
                       b.id AS branch_id, b.name AS branch_name, r.commit_digest
                FROM revision r
                JOIN dataset d ON d.id=r.dataset_id
                JOIN dataset_branch b ON b.id=r.branch_id
                WHERE d.id=? AND d.workspace_id=? AND b.is_default = true
                  AND (? OR (NOT d.archived AND r.state='PUBLISHED'))
                ORDER BY r.number DESC
                """, did, wid, showWorking);
    }

    public List<Map<String, Object>> listBatches(long rid) {
        return db.queryForList("""
                SELECT id, code, source_label, new_generation, file_count, row_count, sample_count,
                       total_bytes, manifest_digest, created_at
                FROM ingest_batch WHERE revision_id=? ORDER BY id DESC LIMIT 20
                """, rid);
    }

    public List<Map<String, Object>> listUpstreamLineage(long wid, long did) {
        return db.queryForList("""
                SELECT l.id, l.relation_type, l.transform_summary, l.created_at, l.job_id,
                       l.source_dataset_id AS dataset_id, l.source_revision_id AS revision_id,
                       sd.slug, sd.dataset_kind, sd.master_domain,
                       coalesce(sr.title, sd.slug) AS title, sr.number AS version_number,
                       j.code AS job_code, j.name AS job_name
                FROM dataset_lineage l
                JOIN dataset sd ON sd.id = l.source_dataset_id
                LEFT JOIN revision sr ON sr.id = l.source_revision_id
                LEFT JOIN ai_governance_job j ON j.id = l.job_id
                WHERE l.workspace_id = ? AND l.target_dataset_id = ?
                ORDER BY l.id
                """, wid, did);
    }

    public List<Map<String, Object>> listDownstreamLineage(long wid, long did) {
        return db.queryForList("""
                SELECT l.id, l.relation_type, l.transform_summary, l.created_at, l.job_id,
                       l.target_dataset_id AS dataset_id, l.target_revision_id AS revision_id,
                       td.slug, td.dataset_kind, td.master_domain,
                       coalesce(tr.title, td.slug) AS title, tr.number AS version_number,
                       j.code AS job_code, j.name AS job_name
                FROM dataset_lineage l
                JOIN dataset td ON td.id = l.target_dataset_id
                LEFT JOIN revision tr ON tr.id = l.target_revision_id
                LEFT JOIN ai_governance_job j ON j.id = l.job_id
                WHERE l.workspace_id = ? AND l.source_dataset_id = ?
                ORDER BY l.id
                """, wid, did);
    }

    public List<Map<String, Object>> listManifest(long rid, String subset, String split, String pathPrefix) {
        return db.queryForList("""
                SELECT m.id AS entry_id, m.asset_id AS id, m.subset, m.split, m.path, m.path AS filename,
                       m.modality, m.sample_id, m.batch_id,
                       a.sha256, a.bytes, a.kind, a.row_count, a.missing_rows, a.duplicate_rows, a.metadata,
                       b.code AS batch_code
                FROM manifest_entry m
                JOIN asset a ON a.id = m.asset_id
                LEFT JOIN ingest_batch b ON b.id = m.batch_id
                WHERE m.revision_id = ?
                  AND (? = '' OR m.subset = ?)
                  AND (? = '' OR m.split = ?)
                  AND (? = '' OR m.path LIKE ?)
                ORDER BY m.subset, m.split, m.path
                """, rid, subset, subset, split, split, pathPrefix, pathPrefix + "%");
    }

    public Map<String, Object> findRevisionSpec(long rid, long did, long wid, boolean showWorking) {
        return db.queryForMap("""
                SELECT r.id AS revision_id, r.generation, r.schema_version_id, r.spec_digest, r.spec_snapshot
                FROM revision r JOIN dataset d ON d.id=r.dataset_id
                WHERE r.id=? AND d.id=? AND d.workspace_id=? AND (? OR (NOT d.archived AND r.state='PUBLISHED'))
                """, rid, did, wid, showWorking);
    }

    public Map<String, Object> findRevisionManifestMeta(long rid, long did, long wid, boolean showWorking) {
        return db.queryForMap("""
                SELECT r.id, r.number, r.state, r.generation, r.manifest_digest, r.spec_digest, r.spec_snapshot
                FROM revision r JOIN dataset d ON d.id=r.dataset_id
                WHERE r.id=? AND d.id=? AND d.workspace_id=? AND (? OR (NOT d.archived AND r.state='PUBLISHED'))
                """, rid, did, wid, showWorking);
    }

    public List<Map<String, Object>> listRelatedEntries(long rid, String subset, String split) {
        return db.queryForList("""
                SELECT DISTINCT m.id AS entry_id, m.asset_id AS id, m.subset, m.split, m.path,
                       m.modality, m.sample_id, a.sha256, a.bytes, a.kind
                FROM sample_link sl
                JOIN manifest_entry src ON src.id = sl.source_entry_id
                JOIN manifest_entry m ON m.id = sl.target_entry_id
                JOIN asset a ON a.id = m.asset_id
                WHERE sl.revision_id = ?
                  AND (? = '' OR src.subset = ?)
                  AND (? = '' OR src.split = ?)
                """, rid, subset, subset, split, split);
    }

    public void updateRevisionCard(long rid, String title, String modality, String category, String task,
                                   String summary, String readmeMd, String source, String license, String tags,
                                   String changeSummary, long newGen) {
        db.update("""
                UPDATE revision SET title=?, modality=?, category=?, task=?, summary=?, readme_md=?, source=?, license=?, tags=?,
                change_summary=?, generation=?, updated_at=clock_timestamp() WHERE id=?
                """, title, modality, category, task, summary, readmeMd, source, license, tags, changeSummary, newGen, rid);
    }

    public void updateRevisionReadme(long rid, String readmeMd, long newGen) {
        db.update("UPDATE revision SET readme_md=?, generation=?, updated_at=clock_timestamp() WHERE id=?",
                readmeMd, newGen, rid);
    }

    public int countManifestPath(long rid, String subset, String split, String path) {
        Integer exists = db.queryForObject(
                "SELECT count(*) FROM manifest_entry WHERE revision_id=? AND subset=? AND split=? AND path=?",
                Integer.class, rid, subset, split, path);
        return exists == null ? 0 : exists;
    }

    public void insertAsset(UUID assetId, long wid, String storageKey, String sha256, long bytes, String kind) {
        db.update("""
                INSERT INTO asset(id, workspace_id, storage_key, sha256, bytes, kind, row_count, missing_rows, duplicate_rows, metadata)
                VALUES (?,?,?,?,?,?,0,0,0,'{}'::jsonb)
                """, assetId, wid, storageKey, sha256, bytes, kind);
    }

    public void updateAssetCounts(UUID assetId, int rows, int missing, int dup) {
        db.update("UPDATE asset SET row_count=?, missing_rows=?, duplicate_rows=? WHERE id=?",
                rows, missing, dup, assetId);
    }

    public void updateAssetMetadata(UUID assetId, String metadataJson) {
        db.update("UPDATE asset SET metadata=?::jsonb WHERE id=?", metadataJson, assetId);
    }

    public long insertManifestEntry(long rid, UUID assetId, String subset, String split,
                                    String path, String modality, String sampleId) {
        return db.queryForObject("""
                INSERT INTO manifest_entry(revision_id, asset_id, subset, split, path, modality, sample_id)
                VALUES (?,?,?,?,?,?,?) RETURNING id
                """, Long.class, rid, assetId, subset, split, path, modality, sampleId);
    }

    public void updateRevisionDigestAndGen(long rid, long newGen, String digest) {
        db.update("UPDATE revision SET generation=?, manifest_digest=?, updated_at=clock_timestamp() WHERE id=?",
                newGen, digest, rid);
    }

    public int countSampleLinks(long rid, long entryId) {
        Integer refs = db.queryForObject(
                "SELECT count(*) FROM sample_link WHERE revision_id=? AND target_entry_id=?",
                Integer.class, rid, entryId);
        return refs == null ? 0 : refs;
    }

    public String deleteManifestEntryReturning(long entryId, long rid) {
        return db.queryForObject(
                "DELETE FROM manifest_entry WHERE id=? AND revision_id=? RETURNING path || ' · ' || asset_id::text",
                String.class, entryId, rid);
    }

    public void updateRevisionSpec(long rid, long schemaVersionId, String specJson, String specDigest) {
        db.update("""
                UPDATE revision SET schema_version_id=?, spec_snapshot=?::jsonb, spec_digest=?
                WHERE id=?
                """, schemaVersionId, specJson, specDigest, rid);
    }

    public List<Map<String, Object>> findFieldRowsForValidation(long rid, String fieldCode) {
        return db.queryForList("""
                SELECT m.path, dr.ordinal, dr.payload->>? AS val
                FROM data_row dr JOIN manifest_entry m ON m.asset_id = dr.asset_id
                WHERE m.revision_id = ? AND jsonb_exists(dr.payload, ?)
                """, fieldCode, rid, fieldCode);
    }

    public void lockDataset(long did, long wid) {
        db.queryForObject("SELECT id FROM dataset WHERE id=? AND workspace_id=? FOR UPDATE", Long.class, did, wid);
    }

    public Map<String, Object> lockDatasetArchived(long did, long wid) {
        return db.queryForMap("SELECT archived FROM dataset WHERE id=? AND workspace_id=? FOR UPDATE", did, wid);
    }

    public Map<String, Object> findRevision(long rid, long did) {
        return db.queryForMap("SELECT * FROM revision WHERE id=? AND dataset_id=?", rid, did);
    }

    public int maxRevisionNumber(long did) {
        return Optional.ofNullable(db.queryForObject("SELECT max(number) FROM revision WHERE dataset_id=?", Integer.class, did)).orElse(0);
    }

    public int maxPublishedRevisionNumber(long did) {
        return Optional.ofNullable(db.queryForObject("SELECT max(number) FROM revision WHERE dataset_id=? AND state='PUBLISHED'", Integer.class, did)).orElse(0);
    }

    public long forkRevision(long srcRid, int nextNum, Long rollbackFrom, String changeSummary, long actorId) {
        long newRid = db.queryForObject("""
                INSERT INTO revision(
                    dataset_id, branch_id, number, state, generation, parent_revision_id, rollback_from_revision_id,
                    title, modality, category, task, summary, readme_md, source, license, tags,
                    schema_version_id, spec_snapshot, spec_digest, manifest_digest, change_summary, created_by
                )
                SELECT dataset_id, branch_id, ?, 'DRAFT', 1, id, ?,
                       title, modality, category, task, summary, readme_md, source, license, tags,
                       schema_version_id, spec_snapshot, spec_digest, manifest_digest, ?, ?
                FROM revision WHERE id=? RETURNING id
                """, Long.class, nextNum, rollbackFrom, changeSummary, actorId, srcRid);
        db.update("""
                INSERT INTO revision_parent(revision_id, parent_revision_id, ordinal)
                VALUES (?,?,1) ON CONFLICT DO NOTHING
                """, newRid, srcRid);
        return newRid;
    }

    public void copyManifestEntries(long newRid, long srcRid) {
        db.update("""
                INSERT INTO manifest_entry(revision_id, asset_id, subset, split, path, modality, sample_id, batch_id)
                SELECT ?, asset_id, subset, split, path, modality, sample_id, batch_id
                FROM manifest_entry WHERE revision_id=?
                """, newRid, srcRid);
    }

    public int countActiveTransfers(long rid) {
        Integer n = db.queryForObject("""
                SELECT count(*) FROM upload_task WHERE revision_id=?
                  AND state IN ('TRANSFERRING','PAUSED','UPLOADED','VERIFYING','INGESTING')
                """, Integer.class, rid);
        return n == null ? 0 : n;
    }

    public String findAssetStorageKey(Object assetId) {
        return db.queryForObject("SELECT storage_key FROM asset WHERE id=?", String.class, assetId);
    }

    public void submitRevision(long rid, long newGen, String digest, long submittedBy) {
        db.update("""
                UPDATE revision SET state='REVIEW', note='', generation=?, manifest_digest=?, submitted_by=?, updated_at=clock_timestamp()
                WHERE id=?
                """, newGen, digest, submittedBy, rid);
    }

    public void rejectRevision(long rid, String note, long newGen) {
        db.update("""
                UPDATE revision SET state='DRAFT', note=?, generation=?, updated_at=clock_timestamp()
                WHERE id=?
                """, note, newGen, rid);
    }

    public void publishRevision(long rid, String digest, String commitDigest, long publishedBy) {
        db.update("""
                UPDATE revision SET state='PUBLISHED', note='', manifest_digest=?, commit_digest=?, commit_digest_version='v3.0',
                published_by=?, published_at=clock_timestamp(), updated_at=clock_timestamp()
                WHERE id=?
                """, digest, commitDigest == null ? "" : commitDigest, publishedBy, rid);
    }

    public int updateBranchHeadCas(long branchId, Long expectedHead, Long newHead) {
        return db.update("""
                UPDATE dataset_branch SET head_revision_id=?, updated_at=clock_timestamp()
                WHERE id=? AND head_revision_id IS NOT DISTINCT FROM ?
                """, newHead, branchId, expectedHead);
    }

    public void updateBranchHead(long branchId, Long newHead) {
        db.update("UPDATE dataset_branch SET head_revision_id=?, updated_at=clock_timestamp() WHERE id=?",
                newHead, branchId);
    }

    public void updateRevisionCommitDigest(long rid, String commitDigest) {
        db.update("UPDATE revision SET commit_digest=?, commit_digest_version='v3.0' WHERE id=?", commitDigest, rid);
    }

    public void setDefaultRevision(long did, long rid) {
        db.update("UPDATE dataset SET default_revision_id=? WHERE id=?", rid, did);
    }

    public void withdrawRevision(long rid, String note, long withdrawnBy) {
        db.update("""
                UPDATE revision SET state='WITHDRAWN', withdraw_reason=?, withdrawn_by=?, withdrawn_at=clock_timestamp(),
                updated_at=clock_timestamp() WHERE id=?
                """, note, withdrawnBy, rid);
    }

    public List<Long> findLatestPublishedRevision(long did) {
        return db.queryForList("""
                SELECT r.id FROM revision r JOIN dataset_branch b ON b.id = r.branch_id
                WHERE r.dataset_id=? AND b.is_default=true AND r.state='PUBLISHED'
                ORDER BY r.number DESC LIMIT 1
                """, Long.class, did);
    }

    public List<Long> findLatestPublishedRevisionOnBranch(long branchId) {
        return db.queryForList("""
                SELECT id FROM revision WHERE branch_id=? AND state='PUBLISHED'
                ORDER BY number DESC LIMIT 1
                """, Long.class, branchId);
    }

    public void replaceDefaultRevision(long did, Long newDefault, long oldRid) {
        db.update("UPDATE dataset SET default_revision_id=? WHERE id=? AND default_revision_id=?", newDefault, did, oldRid);
    }

    public void propagateUpstreamStale(long wid, long sourceDid) {
        db.update("""
                UPDATE dataset_lineage
                SET staleness_state='UPSTREAM_STALE', staleness_detected_at=now()
                WHERE workspace_id=? AND source_dataset_id=?
                  AND staleness_state <> 'UPSTREAM_WITHDRAWN'
                """, wid, sourceDid);
        db.update("""
                UPDATE dataset_branch b
                SET upstream_status='UPSTREAM_STALE', updated_at=now()
                FROM dataset_lineage l
                WHERE l.workspace_id=? AND l.source_dataset_id=?
                  AND b.dataset_id = l.target_dataset_id
                  AND b.upstream_status <> 'UPSTREAM_WITHDRAWN'
                """, wid, sourceDid);
    }

    public void propagateUpstreamWithdrawn(long wid, long sourceDid, long withdrawnRid) {
        db.update("""
                UPDATE dataset_lineage
                SET staleness_state='UPSTREAM_WITHDRAWN', staleness_detected_at=now()
                WHERE workspace_id=? AND source_dataset_id=?
                  AND (source_revision_id=? OR source_revision_id IS NULL)
                """, wid, sourceDid, withdrawnRid);
        db.update("""
                UPDATE dataset_branch b
                SET upstream_status='UPSTREAM_WITHDRAWN', updated_at=now()
                FROM dataset_lineage l
                WHERE l.workspace_id=? AND l.source_dataset_id=?
                  AND (l.source_revision_id=? OR l.source_revision_id IS NULL)
                  AND b.dataset_id = l.target_dataset_id
                """, wid, sourceDid, withdrawnRid);
    }

    public int countWithdrawnDirectUpstreams(long wid, long targetDid) {
        Integer n = db.queryForObject("""
                SELECT count(*)
                FROM dataset_lineage l
                LEFT JOIN revision sr ON sr.id = l.source_revision_id
                WHERE l.workspace_id=? AND l.target_dataset_id=?
                  AND (l.staleness_state='UPSTREAM_WITHDRAWN' OR sr.state='WITHDRAWN')
                """, Integer.class, wid, targetDid);
        return n == null ? 0 : n;
    }

    public void upsertInternalMrForSubmit(long wid, long did, long branchId, long revId, Long baseHeadRevId,
                                          String title, String candidateDigest, long actorId) {
        Integer existing = db.queryForObject("""
                SELECT count(*) FROM merge_request
                WHERE dataset_id=? AND source_revision_id=? AND target_branch_id=? AND state IN ('OPEN','READY','CONFLICT','BLOCKED','CHANGES_REQUESTED','OUTDATED')
                """, Integer.class, did, revId, branchId);
        if (existing != null && existing > 0) {
            db.update("""
                    UPDATE merge_request
                    SET candidate_digest=?, target_base_rev_id=?, state='READY',
                        approved_by=NULL, approved_at=NULL, approved_candidate_digest='', updated_at=now()
                    WHERE dataset_id=? AND source_revision_id=? AND target_branch_id=?
                      AND state IN ('OPEN','READY','CONFLICT','BLOCKED','CHANGES_REQUESTED','OUTDATED')
                    """, candidateDigest, baseHeadRevId, did, revId, branchId);
            return;
        }
        db.update("""
                INSERT INTO merge_request(
                    workspace_id, dataset_id, source_branch_id, target_branch_id,
                    source_revision_id, target_base_rev_id, title, description,
                    state, merge_strategy, candidate_digest, created_by, actor_label
                ) VALUES (?,?,?,?,?,?,?,'V2 提审自动创建的保护分支内部 MR','READY','FAST_FORWARD',?,?,?)
                """, wid, did, branchId, branchId, revId, baseHeadRevId,
                title == null || title.isBlank() ? "V2 提交审核" : title,
                candidateDigest, actorId, "user:" + actorId);
    }

    public void markInternalMrMerged(long did, long revId, long branchId, long mergedBy) {
        db.update("""
                UPDATE merge_request
                SET state='MERGED', merged_by=?, merged_at=now(), merged_revision_id=?, updated_at=now()
                WHERE dataset_id=? AND source_revision_id=? AND target_branch_id=?
                  AND state IN ('OPEN','READY','OUTDATED')
                """, mergedBy, revId, did, revId, branchId);
    }

    public Map<String, Object> findDataset(long did, long wid) {
        return db.queryForMap("SELECT * FROM dataset WHERE id=? AND workspace_id=?", did, wid);
    }

    public void updateDatasetArchived(long did, boolean archive) {
        db.update("UPDATE dataset SET archived=? WHERE id=?", archive, did);
    }

    public void pauseActiveUploadTasksForDataset(long did) {
        db.update("""
                UPDATE upload_task SET state='PAUSED', error_code='DATASET_ARCHIVED',
                error_message='数据集已归档，任务已暂停', updated_at=now()
                WHERE dataset_id=? AND state IN ('PREFLIGHT','PENDING_CONFIRM','TRANSFERRING','UPLOADED')
                """, did);
    }

    public Map<String, Object> findVisibleAsset(long wid, long did, long rid, UUID assetId, boolean showWorking) {
        return db.queryForMap("""
                SELECT m.path, a.sha256, a.bytes, a.storage_key, a.row_count
                FROM manifest_entry m
                JOIN asset a ON a.id = m.asset_id
                JOIN revision r ON r.id = m.revision_id
                JOIN dataset d ON d.id = r.dataset_id
                JOIN dataset_branch b ON b.id = r.branch_id
                WHERE d.workspace_id=? AND d.id=? AND r.id=? AND a.id=?
                  AND NOT d.archived AND r.state <> 'WITHDRAWN'
                  AND (? OR (r.state = 'PUBLISHED' AND b.is_default = true AND NOT b.is_contrib))
                LIMIT 1
                """, wid, did, rid, assetId, showWorking);
    }

    public List<String> listAssetRowsPage(UUID assetId, int offset) {
        return db.queryForList("""
                SELECT payload::text FROM data_row WHERE asset_id=? AND ordinal>? ORDER BY ordinal LIMIT 20
                """, String.class, assetId, offset);
    }

    public List<String> listWorkspaceAssetKeys(long wid) {
        return db.queryForList("SELECT storage_key FROM asset WHERE workspace_id=?", String.class, wid);
    }

    public List<Map<String, Object>> listEventsAdmin(long wid, Long datasetId, int limit) {
        return db.queryForList("""
                SELECT e.*, d.slug, r.number FROM audit_event e
                LEFT JOIN dataset d ON e.dataset_id = d.id
                LEFT JOIN revision r ON e.revision_id = r.id
                WHERE (e.workspace_id = ? OR e.workspace_id IS NULL)
                  AND (?::bigint IS NULL OR e.dataset_id = ?)
                ORDER BY e.id DESC LIMIT ?
                """, wid, datasetId, datasetId, limit);
    }

    public List<Map<String, Object>> listEventsReviewer(long wid, Long datasetId, int limit) {
        return db.queryForList("""
                SELECT e.*, d.slug, r.number FROM audit_event e
                LEFT JOIN dataset d ON e.dataset_id = d.id
                LEFT JOIN revision r ON e.revision_id = r.id
                WHERE e.workspace_id = ? AND (?::bigint IS NULL OR e.dataset_id = ?)
                ORDER BY e.id DESC LIMIT ?
                """, wid, datasetId, datasetId, limit);
    }

    public List<Map<String, Object>> listEventsEditor(long wid, Long datasetId, long userId, int limit) {
        return db.queryForList("""
                SELECT e.*, d.slug, r.number FROM audit_event e
                LEFT JOIN dataset d ON e.dataset_id = d.id
                LEFT JOIN revision r ON e.revision_id = r.id
                WHERE e.workspace_id = ? AND (?::bigint IS NULL OR e.dataset_id = ?)
                  AND (e.actor_id = ? OR d.owner_id = ? OR EXISTS (
                      SELECT 1 FROM revision_contributor rc JOIN revision rx ON rx.id=rc.revision_id
                      WHERE rx.dataset_id = e.dataset_id AND rc.user_id = ?
                  ))
                ORDER BY e.id DESC LIMIT ?
                """, wid, datasetId, datasetId, userId, userId, userId, limit);
    }

    public List<Map<String, Object>> listEventsDictAdmin(long wid, int limit) {
        return db.queryForList("""
                SELECT e.*, NULL::text AS slug, NULL::int AS number FROM audit_event e
                WHERE e.workspace_id = ? AND e.resource_type IN ('dictionary','dict_version','field_def','dataset_schema','schema_version')
                ORDER BY e.id DESC LIMIT ?
                """, wid, limit);
    }

    public List<Map<String, Object>> listEventsReader(long wid, long userId, int limit) {
        return db.queryForList("""
                SELECT e.*, d.slug, r.number FROM audit_event e
                LEFT JOIN dataset d ON e.dataset_id = d.id
                LEFT JOIN revision r ON e.revision_id = r.id
                WHERE e.workspace_id = ? AND e.actor_id = ?
                ORDER BY e.id DESC LIMIT ?
                """, wid, userId, limit);
    }

    private SqlFilter buildEventsFilter(String scope, long wid, Long datasetId, long userId, String kw, String outcome) {
        StringBuilder sql = new StringBuilder();
        List<Object> params = new ArrayList<>();
        sql.append("FROM audit_event e ");
        if ("DICT_ADMIN".equals(scope)) {
            sql.append("WHERE e.workspace_id = ? AND e.resource_type IN ('dictionary','dict_version','field_def','dataset_schema','schema_version') ");
            params.add(wid);
        } else {
            sql.append("LEFT JOIN dataset d ON e.dataset_id = d.id LEFT JOIN revision r ON e.revision_id = r.id ");
            switch (scope) {
                case "ADMIN" -> {
                    sql.append("WHERE (e.workspace_id = ? OR e.workspace_id IS NULL) AND (?::bigint IS NULL OR e.dataset_id = ?) ");
                    params.add(wid); params.add(datasetId); params.add(datasetId);
                }
                case "REVIEWER" -> {
                    sql.append("WHERE e.workspace_id = ? AND (?::bigint IS NULL OR e.dataset_id = ?) ");
                    params.add(wid); params.add(datasetId); params.add(datasetId);
                }
                case "EDITOR" -> {
                    sql.append("""
                            WHERE e.workspace_id = ? AND (?::bigint IS NULL OR e.dataset_id = ?)
                              AND (e.actor_id = ? OR d.owner_id = ? OR EXISTS (
                                  SELECT 1 FROM revision_contributor rc JOIN revision rx ON rx.id=rc.revision_id
                                  WHERE rx.dataset_id = e.dataset_id AND rc.user_id = ?
                              ))
                            """);
                    params.add(wid); params.add(datasetId); params.add(datasetId);
                    params.add(userId); params.add(userId); params.add(userId);
                }
                default -> {
                    sql.append("WHERE e.workspace_id = ? AND e.actor_id = ? ");
                    params.add(wid); params.add(userId);
                }
            }
        }
        if (outcome != null && !outcome.isBlank()) {
            sql.append(" AND e.outcome = ?");
            params.add(outcome.strip().toUpperCase(Locale.ROOT));
        }
        if (kw != null && !kw.isBlank()) {
            String like = "%" + kw.strip().toLowerCase(Locale.ROOT) + "%";
            if ("DICT_ADMIN".equals(scope)) {
                sql.append(" AND (lower(coalesce(e.actor,'')) LIKE ? OR lower(coalesce(e.action,'')) LIKE ? OR lower(coalesce(e.detail,'')) LIKE ? OR lower(coalesce(e.resource_type,'')) LIKE ?)");
                params.add(like); params.add(like); params.add(like); params.add(like);
            } else {
                sql.append(" AND (lower(coalesce(e.actor,'')) LIKE ? OR lower(coalesce(e.action,'')) LIKE ? OR lower(coalesce(e.detail,'')) LIKE ? OR lower(coalesce(d.slug,'')) LIKE ? OR lower(coalesce(e.resource_type,'')) LIKE ?)");
                params.add(like); params.add(like); params.add(like); params.add(like); params.add(like);
            }
        }
        return new SqlFilter(sql.toString(), params);
    }

    public long countEvents(String scope, long wid, Long datasetId, long userId, String kw, String outcome) {
        SqlFilter f = buildEventsFilter(scope, wid, datasetId, userId, kw, outcome);
        Long n = db.queryForObject("SELECT count(*) " + f.sql(), Long.class, f.params().toArray());
        return n == null ? 0L : n;
    }

    public List<Map<String, Object>> listEventsPaged(String scope, long wid, Long datasetId, long userId,
                                                     String kw, String outcome, int limit, int offset) {
        SqlFilter f = buildEventsFilter(scope, wid, datasetId, userId, kw, outcome);
        String select = "DICT_ADMIN".equals(scope)
                ? "SELECT e.*, NULL::text AS slug, NULL::int AS number "
                : "SELECT e.*, d.slug, r.number ";
        List<Object> params = new ArrayList<>(f.params());
        params.add(limit);
        params.add(offset);
        return db.queryForList(select + f.sql() + " ORDER BY e.id DESC LIMIT ? OFFSET ?", params.toArray());
    }
}
