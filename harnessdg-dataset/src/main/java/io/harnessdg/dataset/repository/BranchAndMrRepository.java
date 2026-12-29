package io.harnessdg.dataset.repository;

import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class BranchAndMrRepository {
    private final JdbcTemplate db;

    public BranchAndMrRepository(JdbcTemplate db) {
        this.db = db;
    }

    public Map<String, Object> findDataset(long wid, long did) {
        return db.queryForMap("SELECT * FROM dataset WHERE id=? AND workspace_id=?", did, wid);
    }

    public void lockDataset(long wid, long did) {
        db.queryForObject("SELECT id FROM dataset WHERE id=? AND workspace_id=? FOR UPDATE", Long.class, did, wid);
    }

    public List<Map<String, Object>> listBranches(long did, boolean includeContrib) {
        return db.queryForList("""
                SELECT b.*, r.number AS head_number, r.state AS head_state, r.commit_digest AS head_commit_digest,
                       u.username AS created_by_username
                FROM dataset_branch b
                LEFT JOIN revision r ON r.id = b.head_revision_id
                LEFT JOIN app_user u ON u.id = b.created_by
                WHERE b.dataset_id=? AND (? OR NOT b.is_contrib)
                ORDER BY b.is_default DESC, b.is_contrib ASC, b.name ASC
                """, did, includeContrib);
    }

    public Map<String, Object> findBranch(long did, long bid) {
        return db.queryForMap("SELECT * FROM dataset_branch WHERE dataset_id=? AND id=?", did, bid);
    }

    public Optional<Map<String, Object>> findBranchByName(long did, String name) {
        var rows = db.queryForList("SELECT * FROM dataset_branch WHERE dataset_id=? AND name=?", did, name);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    public Map<String, Object> findDefaultBranch(long did) {
        return db.queryForMap("SELECT * FROM dataset_branch WHERE dataset_id=? AND is_default=true", did);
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

    public void updateBranchProtection(long did, long bid, boolean isProtected, String policyJson) {
        db.update("""
                UPDATE dataset_branch SET is_protected=?, merge_policy_json=?::jsonb, updated_at=clock_timestamp()
                WHERE dataset_id=? AND id=?
                """, isProtected, policyJson == null || policyJson.isBlank() ? "{}" : policyJson, did, bid);
    }

    public int updateBranchHeadCas(long bid, Long expectedHead, Long newHead) {
        return db.update("""
                UPDATE dataset_branch SET head_revision_id=?, updated_at=clock_timestamp()
                WHERE id=? AND head_revision_id IS NOT DISTINCT FROM ?
                """, newHead, bid, expectedHead);
    }

    public void setDefaultRevision(long did, long rid) {
        db.update("UPDATE dataset SET default_revision_id=? WHERE id=?", rid, did);
    }

    public List<Map<String, Object>> listBranchRevisions(long did, long bid, boolean showWorking) {
        return db.queryForList("""
                SELECT r.id, r.dataset_id, r.branch_id, r.number, r.state, r.generation,
                       r.parent_revision_id, r.title, r.change_summary, r.manifest_digest,
                       r.spec_digest, r.commit_digest, r.published_at, r.withdrawn_at, r.updated_at
                FROM revision r
                WHERE r.dataset_id=? AND r.branch_id=?
                  AND (? OR r.state='PUBLISHED')
                ORDER BY r.number DESC
                """, did, bid, showWorking);
    }

    public Map<String, Object> findRevision(long did, long rid) {
        return db.queryForMap("SELECT * FROM revision WHERE dataset_id=? AND id=?", did, rid);
    }

    public int maxRevisionNumber(long did) {
        return Optional.ofNullable(db.queryForObject("SELECT max(number) FROM revision WHERE dataset_id=?", Integer.class, did)).orElse(0);
    }

    public long createDraftRevisionOnBranch(long did, long branchId, long srcRid, int nextNum, String title,
                                            String changeSummary, Long actorId) {
        long newRid = db.queryForObject("""
                INSERT INTO revision(
                    dataset_id, branch_id, number, state, generation, parent_revision_id,
                    title, modality, category, task, summary, readme_md, source, license, tags,
                    schema_version_id, spec_snapshot, spec_digest, manifest_digest, change_summary, created_by
                )
                SELECT dataset_id, ?, ?, 'DRAFT', 1, id,
                       coalesce(nullif(?, ''), title), modality, category, task, summary, readme_md, source, license, tags,
                       schema_version_id, spec_snapshot, spec_digest, manifest_digest, ?, ?
                FROM revision WHERE dataset_id=? AND id=? RETURNING id
                """, Long.class, branchId, nextNum, title == null ? "" : title,
                changeSummary == null ? "" : changeSummary, actorId, did, srcRid);
        db.update("INSERT INTO revision_parent(revision_id, parent_revision_id, ordinal) VALUES (?,?,1) ON CONFLICT DO NOTHING",
                newRid, srcRid);
        db.update("""
                INSERT INTO manifest_entry(revision_id, asset_id, subset, split, path, modality, sample_id, batch_id)
                SELECT ?, asset_id, subset, split, path, modality, sample_id, batch_id
                FROM manifest_entry WHERE revision_id=?
                """, newRid, srcRid);
        return newRid;
    }

    public long createEmptyDraftRevisionOnBranch(long did, long branchId, int nextNum, String title,
                                                 String changeSummary, Long actorId) {
        return db.queryForObject("""
                INSERT INTO revision(
                    dataset_id, branch_id, number, state, generation,
                    title, modality, category, task, summary, readme_md, source, license, tags,
                    spec_snapshot, spec_digest, manifest_digest, change_summary, created_by
                ) VALUES (?,?,?,'DRAFT',1,?,'表格','','','外部投稿草稿','','外部投稿','受控','','{}'::jsonb,'','',?,?)
                RETURNING id
                """, Long.class, did, branchId, nextNum, title == null || title.isBlank() ? "外部投稿" : title,
                changeSummary == null ? "" : changeSummary, actorId);
    }

    public long createMergedRevision(long did, long targetBranchId, Long primaryParentRid, Long sourceRevId,
                                     int nextNum, String title, String summary, String manifestDigest,
                                     String specSnapshotJson, String specDigest, String commitDigest,
                                     Long publishedBy) {
        long metaSrcRevId = primaryParentRid != null ? primaryParentRid : sourceRevId;
        long newRid = db.queryForObject("""
                INSERT INTO revision(
                    dataset_id, branch_id, number, state, generation, parent_revision_id,
                    title, modality, category, task, summary, readme_md, source, license, tags,
                    schema_version_id, spec_snapshot, spec_digest, manifest_digest, commit_digest,
                    commit_digest_version, change_summary, created_by, published_by, published_at
                )
                SELECT ?, ?, ?, 'PUBLISHED', 1, ?,
                       ?, r.modality, r.category, r.task, r.summary, r.readme_md, r.source, r.license, r.tags,
                       r.schema_version_id, ?::jsonb, ?, ?, ?,
                       'v3.0', ?, ?, ?, clock_timestamp()
                FROM revision r WHERE r.id=?
                RETURNING id
                """, Long.class, did, targetBranchId, nextNum, primaryParentRid,
                title, specSnapshotJson == null || specSnapshotJson.isBlank() ? "{}" : specSnapshotJson,
                specDigest == null ? "" : specDigest, manifestDigest, commitDigest,
                summary == null ? "" : summary, publishedBy, publishedBy, metaSrcRevId);
        int ord = 1;
        if (primaryParentRid != null && primaryParentRid != newRid) {
            db.update("INSERT INTO revision_parent(revision_id, parent_revision_id, ordinal) VALUES (?,?,?) ON CONFLICT DO NOTHING",
                    newRid, primaryParentRid, ord++);
        }
        if (sourceRevId != null && !Objects.equals(sourceRevId, primaryParentRid) && sourceRevId != newRid) {
            db.update("INSERT INTO revision_parent(revision_id, parent_revision_id, ordinal) VALUES (?,?,?) ON CONFLICT DO NOTHING",
                    newRid, sourceRevId, ord);
        }
        return newRid;
    }

    public void updateMergeStrategy(long mrId, String strategy) {
        db.update("UPDATE merge_request SET merge_strategy=?, updated_at=clock_timestamp() WHERE id=?", strategy, mrId);
    }

    public void copyMatchingSampleLinks(long srcRevId, long tgtRevId) {
        db.update("""
                INSERT INTO sample_link(revision_id, subset, split, sample_id, source_entry_id, target_entry_id, relation)
                SELECT ?, sl.subset, sl.split, sl.sample_id, ts.id, tt.id, sl.relation
                FROM sample_link sl
                JOIN manifest_entry ss ON ss.id = sl.source_entry_id
                JOIN manifest_entry st ON st.id = sl.target_entry_id
                JOIN manifest_entry ts ON ts.revision_id = ? AND ts.subset = ss.subset AND ts.split = ss.split AND ts.path = ss.path
                JOIN manifest_entry tt ON tt.revision_id = ? AND tt.subset = st.subset AND tt.split = st.split AND tt.path = st.path
                WHERE sl.revision_id = ?
                ON CONFLICT DO NOTHING
                """, tgtRevId, tgtRevId, tgtRevId, srcRevId);
    }

    public void insertManifestEntryDirect(long revId, UUID assetId, String subset, String split,
                                          String path, String modality, String sampleId) {
        db.update("""
                INSERT INTO manifest_entry(revision_id, asset_id, subset, split, path, modality, sample_id)
                VALUES (?,?,?,?,?,?,?)
                ON CONFLICT (revision_id, subset, split, path) DO UPDATE SET
                    asset_id = EXCLUDED.asset_id, modality = EXCLUDED.modality, sample_id = EXCLUDED.sample_id
                """, revId, assetId, subset, split, path, modality, sampleId == null ? "" : sampleId);
    }

    public List<Map<String, Object>> listManifestForMerge(long revId) {
        return db.queryForList("""
                SELECT m.subset, m.split, m.path, m.asset_id, m.modality, m.sample_id,
                       a.sha256, a.bytes
                FROM manifest_entry m JOIN asset a ON a.id = m.asset_id
                WHERE m.revision_id=?
                ORDER BY m.subset, m.split, m.path
                """, revId);
    }

    public Map<Long, List<Long>> loadParentGraphForDataset(long did) {
        var rows = db.queryForList("""
                SELECT rp.revision_id, rp.parent_revision_id
                FROM revision_parent rp
                JOIN revision r ON r.id = rp.revision_id
                WHERE r.dataset_id=?
                ORDER BY rp.revision_id, rp.ordinal
                """, did);
        Map<Long, List<Long>> graph = new HashMap<>();
        for (var row : rows) {
            long child = ((Number) row.get("revision_id")).longValue();
            long parent = ((Number) row.get("parent_revision_id")).longValue();
            graph.computeIfAbsent(child, k -> new ArrayList<>()).add(parent);
        }
        return graph;
    }

    public void publishRevisionDirect(long rid, String manifestDigest, String commitDigest, Long actorId) {
        db.update("""
                UPDATE revision SET state='PUBLISHED', manifest_digest=?, commit_digest=?, commit_digest_version='v3.0',
                published_by=?, published_at=clock_timestamp(), updated_at=clock_timestamp()
                WHERE id=?
                """, manifestDigest, commitDigest, actorId, rid);
    }

    public void updateRevisionCommitDigest(long rid, String commitDigest) {
        db.update("UPDATE revision SET commit_digest=?, commit_digest_version='v3.0' WHERE id=?", commitDigest, rid);
    }

    // Tags
    public List<Map<String, Object>> listTags(long did) {
        return db.queryForList("""
                SELECT t.*, r.number AS revision_number, r.state AS revision_state,
                       r.commit_digest, r.manifest_digest, b.name AS branch_name
                FROM dataset_tag t
                JOIN revision r ON r.id = t.revision_id
                JOIN dataset_branch b ON b.id = r.branch_id
                WHERE t.dataset_id=?
                ORDER BY t.created_at DESC, t.name ASC
                """, did);
    }

    public Optional<Map<String, Object>> findTagByName(long did, String name) {
        var rows = db.queryForList("""
                SELECT t.*, r.number AS revision_number, r.state AS revision_state,
                       r.commit_digest, r.manifest_digest, b.name AS branch_name, d.archived
                FROM dataset_tag t
                JOIN dataset d ON d.id = t.dataset_id
                JOIN revision r ON r.id = t.revision_id
                JOIN dataset_branch b ON b.id = r.branch_id
                WHERE t.dataset_id=? AND t.name=?
                """, did, name);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    public long insertTag(long did, String name, long revId, String note, long createdBy) {
        return db.queryForObject("""
                INSERT INTO dataset_tag(dataset_id, name, revision_id, note, created_by)
                VALUES (?,?,?,?,?) RETURNING id
                """, Long.class, did, name, revId, note == null ? "" : note, createdBy);
    }

    // Merge requests
    public long insertMergeRequest(long wid, long did, long srcBranchId, long tgtBranchId,
                                   long srcRevId, Long tgtBaseRevId, Long lcaRevId,
                                   String title, String description, String state,
                                   String policyJson, String candidateManifestJson, String candidateDigest,
                                   String diffSummaryJson, String conflictSummaryJson,
                                   String overridesJson, String resolutionLogJson,
                                   Long qualityReportId, String qualityReportDigest,
                                   Long createdBy, String actorLabel) {
        return db.queryForObject("""
                INSERT INTO merge_request(
                    workspace_id, dataset_id, source_branch_id, target_branch_id,
                    source_revision_id, target_base_rev_id, lca_revision_id,
                    title, description, state, merge_strategy, merge_policy_json,
                    candidate_manifest_json, candidate_digest, diff_summary, conflict_summary,
                    overrides_json, resolution_log, quality_report_id, quality_report_digest,
                    created_by, actor_label
                ) VALUES (?,?,?,?,?,?,?,?,?,?,'FILE_THREE_WAY',?::jsonb,?::jsonb,?,?::jsonb,?::jsonb,?::jsonb,?::jsonb,?,?,?,?)
                RETURNING id
                """, Long.class, wid, did, srcBranchId, tgtBranchId, srcRevId, tgtBaseRevId, lcaRevId,
                title, description == null ? "" : description, state,
                policyJson, candidateManifestJson, candidateDigest,
                diffSummaryJson, conflictSummaryJson, overridesJson, resolutionLogJson,
                qualityReportId, qualityReportDigest == null ? "" : qualityReportDigest,
                createdBy, actorLabel == null ? "" : actorLabel);
    }

    public List<Map<String, Object>> listMergeRequests(long did, String state) {
        return db.queryForList("""
                SELECT mr.*, sb.name AS source_branch_name, tb.name AS target_branch_name,
                       tb.is_protected AS target_is_protected, tb.is_default AS target_is_default,
                       sr.number AS source_revision_number, tr.number AS merged_revision_number,
                       cu.username AS created_by_username, au.username AS approved_by_username,
                       mu.username AS merged_by_username
                FROM merge_request mr
                JOIN dataset_branch sb ON sb.id = mr.source_branch_id
                JOIN dataset_branch tb ON tb.id = mr.target_branch_id
                JOIN revision sr ON sr.id = mr.source_revision_id
                LEFT JOIN revision tr ON tr.id = mr.merged_revision_id
                LEFT JOIN app_user cu ON cu.id = mr.created_by
                LEFT JOIN app_user au ON au.id = mr.approved_by
                LEFT JOIN app_user mu ON mu.id = mr.merged_by
                WHERE mr.dataset_id=? AND (? = '' OR mr.state = ?)
                ORDER BY mr.id DESC
                """, did, state == null ? "" : state, state == null ? "" : state);
    }

    public Map<String, Object> findMergeRequest(long did, long mrId) {
        return db.queryForMap("""
                SELECT mr.*, sb.name AS source_branch_name, tb.name AS target_branch_name,
                       tb.is_protected AS target_is_protected, tb.is_default AS target_is_default,
                       tb.head_revision_id AS current_target_head, sb.head_revision_id AS current_source_head,
                       sr.number AS source_revision_number,
                       cu.username AS created_by_username, au.username AS approved_by_username,
                       mu.username AS merged_by_username
                FROM merge_request mr
                JOIN dataset_branch sb ON sb.id = mr.source_branch_id
                JOIN dataset_branch tb ON tb.id = mr.target_branch_id
                JOIN revision sr ON sr.id = mr.source_revision_id
                LEFT JOIN app_user cu ON cu.id = mr.created_by
                LEFT JOIN app_user au ON au.id = mr.approved_by
                LEFT JOIN app_user mu ON mu.id = mr.merged_by
                WHERE mr.dataset_id=? AND mr.id=?
                """, did, mrId);
    }

    public Map<String, Object> lockMergeRequest(long did, long mrId) {
        return db.queryForMap("SELECT * FROM merge_request WHERE dataset_id=? AND id=? FOR UPDATE", did, mrId);
    }

    public void updateMergeRequestSnapshot(long mrId, long srcRevId, Long tgtBaseRevId, Long lcaRevId,
                                           String state, String candidateManifestJson, String candidateDigest,
                                           String diffSummaryJson, String conflictSummaryJson,
                                           String overridesJson, String resolutionLogJson,
                                           Long qualityReportId, String qualityReportDigest,
                                           boolean clearApproval) {
        if (clearApproval) {
            db.update("""
                    UPDATE merge_request SET
                        source_revision_id=?, target_base_rev_id=?, lca_revision_id=?,
                        state=?, candidate_manifest_json=?::jsonb, candidate_digest=?,
                        diff_summary=?::jsonb, conflict_summary=?::jsonb,
                        overrides_json=?::jsonb, resolution_log=?::jsonb,
                        quality_report_id=?, quality_report_digest=?,
                        approved_by=NULL, approved_at=NULL, approved_candidate_digest='',
                        updated_at=clock_timestamp()
                    WHERE id=?
                    """, srcRevId, tgtBaseRevId, lcaRevId, state, candidateManifestJson, candidateDigest,
                    diffSummaryJson, conflictSummaryJson, overridesJson, resolutionLogJson,
                    qualityReportId, qualityReportDigest == null ? "" : qualityReportDigest, mrId);
        } else {
            db.update("""
                    UPDATE merge_request SET
                        source_revision_id=?, target_base_rev_id=?, lca_revision_id=?,
                        state=?, candidate_manifest_json=?::jsonb, candidate_digest=?,
                        diff_summary=?::jsonb, conflict_summary=?::jsonb,
                        overrides_json=?::jsonb, resolution_log=?::jsonb,
                        quality_report_id=?, quality_report_digest=?,
                        updated_at=clock_timestamp()
                    WHERE id=?
                    """, srcRevId, tgtBaseRevId, lcaRevId, state, candidateManifestJson, candidateDigest,
                    diffSummaryJson, conflictSummaryJson, overridesJson, resolutionLogJson,
                    qualityReportId, qualityReportDigest == null ? "" : qualityReportDigest, mrId);
        }
    }

    public void markMrOutdated(long mrId) {
        db.update("""
                UPDATE merge_request
                SET state='OUTDATED', approved_by=NULL, approved_at=NULL, approved_candidate_digest='',
                    updated_at=clock_timestamp()
                WHERE id=? AND state NOT IN ('MERGED','CLOSED')
                """, mrId);
    }

    public void approveMr(long mrId, long approvedBy, String approvedDigest) {
        db.update("""
                UPDATE merge_request
                SET approved_by=?, approved_at=clock_timestamp(), approved_candidate_digest=?, updated_at=clock_timestamp()
                WHERE id=?
                """, approvedBy, approvedDigest, mrId);
    }

    public void markMrMerged(long mrId, long mergedBy, long mergedRevId) {
        db.update("""
                UPDATE merge_request
                SET state='MERGED', merged_by=?, merged_at=clock_timestamp(), merged_revision_id=?,
                    updated_at=clock_timestamp()
                WHERE id=?
                """, mergedBy, mergedRevId, mrId);
    }

    public int countSelfWritesOnRevision(long revId, long userId) {
        Integer n = db.queryForObject("""
                SELECT (
                    SELECT count(*) FROM revision_contributor WHERE revision_id=? AND user_id=?
                ) + (
                    SELECT count(*) FROM revision WHERE id=? AND (created_by=? OR submitted_by=?)
                )
                """, Integer.class, revId, userId, revId, userId, userId);
        return n == null ? 0 : n;
    }

    public Optional<Map<String, Object>> findLatestQualityReport(long revId) {
        var rows = db.queryForList("SELECT id, report_digest, gate_status FROM quality_report WHERE revision_id=? ORDER BY id DESC LIMIT 1", revId);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    // Multi-hop recursive CTE lineage
    public List<Map<String, Object>> listMultiHopUpstream(long wid, long did, int maxDepth) {
        return db.queryForList("""
                WITH RECURSIVE up AS (
                    SELECT l.id, l.source_dataset_id, l.source_revision_id, l.target_dataset_id, l.target_revision_id,
                           l.relation_type, l.transform_summary, l.ref_mode, l.staleness_state, l.job_id,
                           1 AS hop, ARRAY[l.target_dataset_id, l.source_dataset_id] AS path
                    FROM dataset_lineage l
                    WHERE l.workspace_id=? AND l.target_dataset_id=?
                    UNION ALL
                    SELECT l.id, l.source_dataset_id, l.source_revision_id, l.target_dataset_id, l.target_revision_id,
                           l.relation_type, l.transform_summary, l.ref_mode, l.staleness_state, l.job_id,
                           u.hop + 1, u.path || l.source_dataset_id
                    FROM dataset_lineage l
                    JOIN up u ON l.target_dataset_id = u.source_dataset_id
                    WHERE l.workspace_id=? AND u.hop < ? AND NOT (l.source_dataset_id = ANY(u.path))
                )
                SELECT u.id, u.hop, u.relation_type, u.transform_summary, u.ref_mode, u.staleness_state, u.job_id,
                       u.source_dataset_id AS dataset_id, u.source_revision_id AS revision_id,
                       u.target_dataset_id, u.target_revision_id,
                       sd.slug, sd.dataset_kind, sd.master_domain,
                       coalesce(sr.title, sd.slug) AS title, sr.number AS version_number, sr.state AS source_revision_state,
                       (u.staleness_state = 'UPSTREAM_WITHDRAWN' OR sr.state = 'WITHDRAWN') AS is_withdrawn
                FROM up u
                JOIN dataset sd ON sd.id = u.source_dataset_id
                LEFT JOIN revision sr ON sr.id = u.source_revision_id
                ORDER BY u.hop ASC, u.id ASC
                """, wid, did, wid, maxDepth);
    }

    public List<Map<String, Object>> listMultiHopDownstream(long wid, long did, int maxDepth) {
        return db.queryForList("""
                WITH RECURSIVE dn AS (
                    SELECT l.id, l.source_dataset_id, l.source_revision_id, l.target_dataset_id, l.target_revision_id,
                           l.relation_type, l.transform_summary, l.ref_mode, l.staleness_state, l.job_id,
                           1 AS hop, ARRAY[l.source_dataset_id, l.target_dataset_id] AS path
                    FROM dataset_lineage l
                    WHERE l.workspace_id=? AND l.source_dataset_id=?
                    UNION ALL
                    SELECT l.id, l.source_dataset_id, l.source_revision_id, l.target_dataset_id, l.target_revision_id,
                           l.relation_type, l.transform_summary, l.ref_mode, l.staleness_state, l.job_id,
                           d.hop + 1, d.path || l.target_dataset_id
                    FROM dataset_lineage l
                    JOIN dn d ON l.source_dataset_id = d.target_dataset_id
                    WHERE l.workspace_id=? AND d.hop < ? AND NOT (l.target_dataset_id = ANY(d.path))
                )
                SELECT dn.id, dn.hop, dn.relation_type, dn.transform_summary, dn.ref_mode, dn.staleness_state, dn.job_id,
                       dn.target_dataset_id AS dataset_id, dn.target_revision_id AS revision_id,
                       dn.source_dataset_id, dn.source_revision_id,
                       td.slug, td.dataset_kind, td.master_domain,
                       coalesce(tr.title, td.slug) AS title, tr.number AS version_number, sr.state AS source_revision_state,
                       (dn.staleness_state = 'UPSTREAM_WITHDRAWN' OR sr.state = 'WITHDRAWN') AS is_withdrawn
                FROM dn
                JOIN dataset td ON td.id = dn.target_dataset_id
                LEFT JOIN revision tr ON tr.id = dn.target_revision_id
                LEFT JOIN revision sr ON sr.id = dn.source_revision_id
                ORDER BY dn.hop ASC, dn.id ASC
                """, wid, did, wid, maxDepth);
    }
}
