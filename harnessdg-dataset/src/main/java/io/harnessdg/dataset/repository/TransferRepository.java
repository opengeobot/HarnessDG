package io.harnessdg.dataset.repository;

import java.sql.Timestamp;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class TransferRepository {
    private final JdbcTemplate db;

    public TransferRepository(JdbcTemplate db) {
        this.db = db;
    }

    public Map<String, Object> lockRevisionForTask(long rid, long did, long wid) {
        return db.queryForMap("""
                SELECT r.*, d.workspace_id, d.archived FROM revision r JOIN dataset d ON d.id=r.dataset_id
                WHERE r.id=? AND d.id=? AND d.workspace_id=? FOR UPDATE OF d, r
                """, rid, did, wid);
    }

    public List<Map<String, Object>> findTaskByIdempotency(long wid, long userId, long rid, String idemKey) {
        return db.queryForList("""
                SELECT id, payload_hash FROM upload_task
                WHERE workspace_id=? AND created_by=? AND revision_id=? AND idempotency_key=?
                """, wid, userId, rid, idemKey);
    }

    public void insertTask(UUID tid, String code, long wid, long did, long rid, long userId,
                           String clientType, String mode, String strategy, long expectedGen,
                           String specDigest, String manifestDigest, String idemKey, String payloadHash,
                           String policyJson, String note, Timestamp expiresAt) {
        db.update("""
                INSERT INTO upload_task(
                    id, code, workspace_id, dataset_id, revision_id, created_by, client_type,
                    mode, strategy, state, expected_generation, spec_digest, manifest_digest,
                    idempotency_key, payload_hash, policy_json, note, expires_at
                ) VALUES (?,?,?,?,?,?,?,?,?,'PREFLIGHT',?,?,?,?,?,?::jsonb,?,?)
                """, tid, code, wid, did, rid, userId, clientType, mode, strategy, expectedGen,
                specDigest, manifestDigest, idemKey, payloadHash, policyJson, note, expiresAt);
    }

    public Map<String, Object> lockTask(UUID tid, long wid) {
        return db.queryForMap("SELECT * FROM upload_task WHERE id=? AND workspace_id=? FOR UPDATE", tid, wid);
    }

    public List<Map<String, Object>> lockTaskList(UUID tid, long wid) {
        return db.queryForList("SELECT * FROM upload_task WHERE id=? AND workspace_id=? FOR UPDATE", tid, wid);
    }

    public Map<String, Object> findTask(UUID tid) {
        return db.queryForMap("SELECT * FROM upload_task WHERE id=?", tid);
    }

    public Map<String, Object> findTaskCreator(UUID tid, long wid) {
        return db.queryForMap("SELECT created_by, state, confirmed_bytes FROM upload_task WHERE id=? AND workspace_id=?", tid, wid);
    }

    public void upsertTransferObject(UUID objId, UUID tid, int idx, String kind, String name,
                                     long bytes, String sha, int partSize, int partCount) {
        db.update("""
                INSERT INTO transfer_object(id, task_id, object_index, kind, display_name, total_bytes, sha256, part_size, part_count)
                VALUES (?,?,?,?,?,?,?,?,?)
                ON CONFLICT (task_id, object_index) DO UPDATE SET
                    kind=EXCLUDED.kind, display_name=EXCLUDED.display_name, total_bytes=EXCLUDED.total_bytes,
                    sha256=EXCLUDED.sha256, part_size=EXCLUDED.part_size, part_count=EXCLUDED.part_count
                """, objId, tid, idx, kind, name, bytes, sha, partSize, partCount);
    }

    public List<UUID> findTransferObjectId(UUID tid, int objectIndex) {
        return db.queryForList("SELECT id FROM transfer_object WHERE task_id=? AND object_index=?",
                UUID.class, tid, objectIndex);
    }

    public void upsertPackMember(UUID tid, UUID objId, int memberIdx, String subset, String split,
                                 String path, long bytes, String sha, String modality,
                                 String sampleId, String op, String oldSha) {
        db.update("""
                INSERT INTO pack_member(task_id, object_id, member_index, subset, split, path, bytes, sha256, modality, sample_id, operation, expected_old_sha256)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
                ON CONFLICT (task_id, subset, split, path) DO UPDATE SET
                    object_id=EXCLUDED.object_id, member_index=EXCLUDED.member_index, bytes=EXCLUDED.bytes,
                    sha256=EXCLUDED.sha256, modality=EXCLUDED.modality, sample_id=EXCLUDED.sample_id,
                    operation=EXCLUDED.operation, expected_old_sha256=EXCLUDED.expected_old_sha256
                """, tid, objId, memberIdx, subset, split, path, bytes, sha, modality, sampleId, op, oldSha);
    }

    public void touchTask(UUID tid) {
        db.update("UPDATE upload_task SET last_activity_at=now(), updated_at=now() WHERE id=?", tid);
    }

    public Integer countPackMembers(UUID tid) {
        return db.queryForObject("SELECT count(*) FROM pack_member WHERE task_id=?", Integer.class, tid);
    }

    public void clearPreflightErrors(UUID tid) {
        db.update("DELETE FROM transfer_error WHERE task_id=? AND stage='PREFLIGHT'", tid);
    }

    public List<Map<String, Object>> listPackMembersOrdered(UUID tid) {
        return db.queryForList("SELECT * FROM pack_member WHERE task_id=? ORDER BY subset, split, path", tid);
    }

    public List<Map<String, Object>> listPackMembersById(UUID tid) {
        return db.queryForList("SELECT * FROM pack_member WHERE task_id=? ORDER BY id", tid);
    }

    public List<Map<String, Object>> listTransferObjects(UUID tid) {
        return db.queryForList("SELECT * FROM transfer_object WHERE task_id=? ORDER BY object_index", tid);
    }

    public List<Map<String, Object>> listExistingRevisionEntries(long rid) {
        return db.queryForList("""
                SELECT m.subset, m.split, m.path, a.sha256
                FROM manifest_entry m JOIN asset a ON a.id=m.asset_id WHERE m.revision_id=?
                """, rid);
    }

    public void markPackMemberSkip(Object memberId) {
        db.update("UPDATE pack_member SET operation='skip' WHERE id=?", memberId);
    }

    public void updateTaskPreflight(UUID tid, String nextState, int totalFiles, long totalBytes) {
        db.update("""
                UPDATE upload_task SET state=?, total_files=?, total_bytes=?, last_activity_at=now(), updated_at=now()
                WHERE id=?
                """, nextState, totalFiles, totalBytes, tid);
    }

    public Map<String, Object> lockTransferObject(UUID oid, UUID tid) {
        return db.queryForMap("SELECT * FROM transfer_object WHERE id=? AND task_id=? FOR UPDATE", oid, tid);
    }

    public Map<String, Object> findTransferObject(UUID oid, UUID tid) {
        return db.queryForMap("SELECT * FROM transfer_object WHERE id=? AND task_id=?", oid, tid);
    }

    public List<Map<String, Object>> findTransferPart(UUID oid, int partNum) {
        return db.queryForList("SELECT sha256, length FROM transfer_part WHERE object_id=? AND part_number=?", oid, partNum);
    }

    public void insertTransferPart(UUID oid, int partNum, long offsetStart, int length, String sha) {
        db.update("""
                INSERT INTO transfer_part(object_id, part_number, offset_start, length, sha256)
                VALUES (?,?,?,?,?)
                """, oid, partNum, offsetStart, length, sha);
    }

    public long sumObjectConfirmedBytes(UUID oid) {
        return Optional.ofNullable(db.queryForObject(
                "SELECT coalesce(sum(length),0) FROM transfer_part WHERE object_id=?", Long.class, oid)).orElse(0L);
    }

    public void updateObjectUploading(UUID oid, long confirmedBytes) {
        db.update("UPDATE transfer_object SET confirmed_bytes=?, state='UPLOADING' WHERE id=?", confirmedBytes, oid);
    }

    public long sumTaskConfirmedBytes(UUID tid) {
        return Optional.ofNullable(db.queryForObject(
                "SELECT coalesce(sum(confirmed_bytes),0) FROM transfer_object WHERE task_id=?", Long.class, tid)).orElse(0L);
    }

    public void updateTaskTransferring(UUID tid, long taskConfirmed) {
        db.update("UPDATE upload_task SET confirmed_bytes=?, state='TRANSFERRING', error_code='', error_message='', last_activity_at=now(), updated_at=now() WHERE id=?",
                taskConfirmed, tid);
    }

    public List<Map<String, Object>> listTransferParts(UUID oid) {
        return db.queryForList("SELECT part_number, offset_start, length, sha256, confirmed_at FROM transfer_part WHERE object_id=? ORDER BY part_number", oid);
    }

    public List<Integer> listConfirmedPartNumbers(UUID oid) {
        return db.queryForList("SELECT part_number FROM transfer_part WHERE object_id=?", Integer.class, oid);
    }

    public int countTransferParts(UUID oid) {
        return Optional.ofNullable(db.queryForObject("SELECT count(*) FROM transfer_part WHERE object_id=?", Integer.class, oid)).orElse(0);
    }

    public void updateObjectState(UUID oid, String state) {
        db.update("UPDATE transfer_object SET state=? WHERE id=?", state, oid);
    }

    public void updateTaskUploaded(UUID tid) {
        db.update("UPDATE upload_task SET state='UPLOADED', last_activity_at=now(), updated_at=now() WHERE id=?", tid);
    }

    public void updateTaskState(UUID tid, String state) {
        db.update("UPDATE upload_task SET state=?, updated_at=now() WHERE id=?", state, tid);
    }

    public void updateTaskStateAndError(UUID tid, String state, String errorCode, String errorMessage) {
        db.update("UPDATE upload_task SET state=?, error_code=?, error_message=?, updated_at=now() WHERE id=?",
                state, errorCode, errorMessage, tid);
    }

    public void resumeTask(UUID tid) {
        db.update("UPDATE upload_task SET state='TRANSFERRING', error_code='', error_message='', last_activity_at=now(), updated_at=now() WHERE id=?", tid);
    }

    public List<Map<String, Object>> findUserAuthStatus(long userId) {
        return db.queryForList("SELECT status, is_legacy, is_platform_admin FROM app_user WHERE id=?", userId);
    }

    public String findUsername(long userId) {
        return db.queryForObject("SELECT username FROM app_user WHERE id=?", String.class, userId);
    }

    public Map<String, Object> findRevisionSpec(long rid) {
        return db.queryForMap("SELECT spec_snapshot::text AS spec_json, spec_digest FROM revision WHERE id=?", rid);
    }

    public Map<String, Object> lockDatasetArchived(long did) {
        return db.queryForMap("SELECT archived FROM dataset WHERE id=? FOR UPDATE", did);
    }

    public Map<String, Object> lockRevisionState(long rid) {
        return db.queryForMap("SELECT state, generation, spec_digest FROM revision WHERE id=? FOR UPDATE", rid);
    }

    public long insertIngestBatch(String batchCode, long wid, long did, long rid, UUID tid, long creatorId,
                                  String sourceLabel, long newGen, int fileCount, long rowCount,
                                  long sampleCount, long totalBytes, String manifestDigest, String specDigest) {
        return db.queryForObject("""
                INSERT INTO ingest_batch(
                    code, workspace_id, dataset_id, revision_id, task_id, actor_id,
                    source_label, parent_revision_id, new_generation, file_count, row_count,
                    sample_count, total_bytes, manifest_digest, spec_digest
                ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?) RETURNING id
                """, Long.class, batchCode, wid, did, rid, tid, creatorId, sourceLabel, null,
                newGen, fileCount, rowCount, sampleCount, totalBytes, manifestDigest, specDigest);
    }

    public List<Map<String, Object>> listRevisionEntryPaths(long rid) {
        return db.queryForList("SELECT id, subset, split, path FROM manifest_entry WHERE revision_id=?", rid);
    }

    public long upsertManifestEntry(long rid, UUID assetId, String subset, String split,
                                    String path, String modality, String sampleId, long batchId) {
        return db.queryForObject("""
                INSERT INTO manifest_entry(revision_id, asset_id, subset, split, path, modality, sample_id, batch_id)
                VALUES (?,?,?,?,?,?,?,?)
                ON CONFLICT (revision_id, subset, split, path) DO UPDATE SET
                    asset_id=EXCLUDED.asset_id, modality=EXCLUDED.modality,
                    sample_id=EXCLUDED.sample_id, batch_id=EXCLUDED.batch_id
                RETURNING id
                """, Long.class, rid, assetId, subset, split, path, modality, sampleId, batchId);
    }

    public long insertManifestEntry(long rid, UUID assetId, String subset, String split,
                                    String path, String modality, String sampleId, long batchId) {
        return db.queryForObject("""
                INSERT INTO manifest_entry(revision_id, asset_id, subset, split, path, modality, sample_id, batch_id)
                VALUES (?,?,?,?,?,?,?,?) RETURNING id
                """, Long.class, rid, assetId, subset, split, path, modality, sampleId, batchId);
    }

    public void updatePackMemberAsset(long memberId, UUID assetId) {
        db.update("UPDATE pack_member SET verified_asset_id=? WHERE id=?", assetId, memberId);
    }

    public Map<String, Object> findManifestEntryScope(long entryId) {
        return db.queryForMap("SELECT subset, split FROM manifest_entry WHERE id=?", entryId);
    }

    public void insertSampleLink(long rid, Object subset, Object split, String sampleId, long srcId, long targetId) {
        db.update("""
                INSERT INTO sample_link(revision_id, subset, split, sample_id, source_entry_id, target_entry_id, relation)
                VALUES (?,?,?,?,?,?,'media') ON CONFLICT DO NOTHING
                """, rid, subset, split, sampleId, srcId, targetId);
    }

    public void updateIngestBatchDigest(long batchId, String digest) {
        db.update("UPDATE ingest_batch SET manifest_digest=? WHERE id=?", digest, batchId);
    }

    public void updateRevisionAfterIngest(long rid, long newGen, String digest) {
        db.update("UPDATE revision SET generation=?, manifest_digest=?, updated_at=clock_timestamp() WHERE id=?",
                newGen, digest, rid);
    }

    public void insertContributorUpload(long rid, long creatorId) {
        db.update("""
                INSERT INTO revision_contributor(revision_id, user_id, action)
                VALUES (?,?,'upload') ON CONFLICT DO NOTHING
                """, rid, creatorId);
    }

    public void updateTaskIngested(UUID tid, String manifestDigest) {
        db.update("""
                UPDATE upload_task SET state='INGESTED', manifest_digest=?, error_code='', error_message='',
                last_activity_at=now(), updated_at=now() WHERE id=?
                """, manifestDigest, tid);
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

    public void updateAssetMetadata(UUID assetId, String metadataJson) {
        db.update("UPDATE asset SET metadata=?::jsonb WHERE id=?", metadataJson, assetId);
    }

    public void insertTransferError(UUID tid, String stage, UUID oid, String path, Integer line,
                                    String field, Integer part, String code, String msg, boolean retryable) {
        db.update("""
                INSERT INTO transfer_error(task_id, stage, object_id, path, line_num, field_name, part_num, code, message, retryable)
                VALUES (?,?,?,?,?,?,?,?,?,?)
                """, tid, stage, oid, path, line, field, part, code, msg, retryable);
    }

    public List<Map<String, Object>> listManifestDigestRows(long revisionId) {
        return db.queryForList("""
                SELECT m.subset, m.split, m.path, a.sha256, a.bytes
                FROM manifest_entry m JOIN asset a ON a.id=m.asset_id
                WHERE m.revision_id=? ORDER BY m.subset, m.split, m.path
                """, revisionId);
    }

    public void insertContribTask(UUID tid, String code, long wid, long did, long rid, long actorTokenId,
                                  String actorLabel, String mode, long expectedGen, String note, Timestamp expiresAt) {
        db.update("""
                INSERT INTO upload_task(
                    id, code, workspace_id, dataset_id, revision_id, created_by, actor_token_id, actor_label,
                    client_type, mode, strategy, state, expected_generation, spec_digest, manifest_digest,
                    payload_hash, policy_json, note, expires_at
                ) VALUES (?,?,?,?,?,NULL,?,?,'CONTRIB',?,'direct','TRANSFERRING',?,'','','','{}'::jsonb,?,?)
                """, tid, code, wid, did, rid, actorTokenId, actorLabel, mode, expectedGen, note, expiresAt);
    }

    public List<Map<String, Object>> listTasks(long wid, boolean all, long userId) {
        return db.queryForList("""
                SELECT t.*, d.slug AS dataset_slug, r.number AS revision_number,
                       coalesce(u.display_name, nullif(t.actor_label, ''), '外部投稿') AS creator_name,
                       (SELECT count(*) FROM transfer_object o WHERE o.task_id=t.id) AS object_count,
                       (SELECT count(*) FROM transfer_object o WHERE o.task_id=t.id AND o.state IN ('COMPLETE','VERIFIED')) AS objects_done
                FROM upload_task t
                JOIN dataset d ON d.id = t.dataset_id
                JOIN revision r ON r.id = t.revision_id
                LEFT JOIN app_user u ON u.id = t.created_by
                WHERE t.workspace_id = ? AND (? OR t.created_by = ?)
                ORDER BY t.created_at DESC LIMIT 100
                """, wid, all, userId);
    }

    public long countTasks(long wid, boolean all, long userId) {
        Long n = db.queryForObject("""
                SELECT count(*) FROM upload_task t
                WHERE t.workspace_id = ? AND (? OR t.created_by = ?)
                """, Long.class, wid, all, userId);
        return n == null ? 0L : n;
    }

    public List<Map<String, Object>> listTasksPaged(long wid, boolean all, long userId, int limit, int offset) {
        return db.queryForList("""
                SELECT t.*, d.slug AS dataset_slug, r.number AS revision_number,
                       coalesce(u.display_name, nullif(t.actor_label, ''), '外部投稿') AS creator_name,
                       (SELECT count(*) FROM transfer_object o WHERE o.task_id=t.id) AS object_count,
                       (SELECT count(*) FROM transfer_object o WHERE o.task_id=t.id AND o.state IN ('COMPLETE','VERIFIED')) AS objects_done
                FROM upload_task t
                JOIN dataset d ON d.id = t.dataset_id
                JOIN revision r ON r.id = t.revision_id
                LEFT JOIN app_user u ON u.id = t.created_by
                WHERE t.workspace_id = ? AND (? OR t.created_by = ?)
                ORDER BY t.created_at DESC LIMIT ? OFFSET ?
                """, wid, all, userId, limit, offset);
    }

    public Map<String, Object> findTaskDetail(UUID tid, long wid) {
        return db.queryForMap("""
                SELECT t.*, d.slug AS dataset_slug, r.number AS revision_number,
                       coalesce(u.display_name, nullif(t.actor_label, ''), '外部投稿') AS creator_name
                FROM upload_task t
                JOIN dataset d ON d.id = t.dataset_id
                JOIN revision r ON r.id = t.revision_id
                LEFT JOIN app_user u ON u.id = t.created_by
                WHERE t.id=? AND t.workspace_id=?
                """, tid, wid);
    }

    public List<Map<String, Object>> findIngestBatchesByTask(UUID tid) {
        return db.queryForList("SELECT * FROM ingest_batch WHERE task_id=?", tid);
    }

    public Map<String, Object> findIngestBatchByTask(UUID tid) {
        return db.queryForMap("SELECT * FROM ingest_batch WHERE task_id=?", tid);
    }

    public List<Map<String, Object>> listTransferErrors(UUID tid) {
        return db.queryForList("SELECT * FROM transfer_error WHERE task_id=? ORDER BY id LIMIT 500", tid);
    }

    public void expireStaleTasks() {
        db.update("""
                UPDATE upload_task SET state='EXPIRED', updated_at=now()
                WHERE state IN ('PREFLIGHT','PENDING_CONFIRM','TRANSFERRING','PAUSED') AND expires_at < now()
                """);
    }
}
