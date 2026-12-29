package io.harnessdg;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import static io.harnessdg.ApiError.check;

@Service
class TransferService {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final StorageService store;
    private final WorkerRunner worker;
    private final AuthService auth;
    private final AuditService audit;
    private final ObjectMapper mapper;
    private final ExecutorService executor = Executors.newFixedThreadPool(4);

    @Value("${dg.transfer.small-file-max-bytes:1048576}") long smallFileMaxBytes;
    @Value("${dg.transfer.small-file-min-count:500}") int smallFileMinCount;
    @Value("${dg.transfer.pack-max-files:1000}") int packMaxFiles;
    @Value("${dg.transfer.pack-max-bytes:134217728}") long packMaxBytes;
    @Value("${dg.transfer.chunk-size-bytes:8388608}") int chunkSizeBytes;
    @Value("${dg.transfer.max-concurrency:4}") int maxConcurrency;
    @Value("${dg.transfer.expire-days:7}") int expireDays;
    @Value("${dg.transfer.cancel-gc-hours:24}") int cancelGcHours;

    TransferService(JdbcTemplate db, TransactionTemplate tx, StorageService store,
                    WorkerRunner worker, AuthService auth, AuditService audit, ObjectMapper mapper) {
        this.db = db;
        this.tx = tx;
        this.store = store;
        this.worker = worker;
        this.auth = auth;
        this.audit = audit;
        this.mapper = mapper;
    }

    private String shortCode(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase(Locale.ROOT);
    }

    Map<String, Object> policy() {
        var p = new LinkedHashMap<String, Object>();
        p.put("small_file_max_bytes", smallFileMaxBytes);
        p.put("small_file_min_count", smallFileMinCount);
        p.put("pack_max_files", packMaxFiles);
        p.put("pack_max_bytes", packMaxBytes);
        p.put("chunk_size_bytes", chunkSizeBytes);
        p.put("max_concurrency", maxConcurrency);
        return p;
    }

    private String hashPayload(Object obj) {
        try {
            byte[] bytes = mapper.writeValueAsString(obj).getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Transactional
    Map<String, Object> createTask(Principal actor, long wid, long did, long rid, String idemKey, Map<String, Object> body) {
        auth.requireWorkspaceRole(actor, wid, "editor");
        var rev = db.queryForMap("""
                SELECT r.*, d.workspace_id, d.archived FROM revision r JOIN dataset d ON d.id=r.dataset_id
                WHERE r.id=? AND d.id=? AND d.workspace_id=? FOR UPDATE OF d, r
                """, rid, did, wid);
        if ((boolean) rev.get("archived")) {
            throw new ApiError(409, "DATASET_ARCHIVED", "数据集已归档，禁止新建传输任务");
        }
        if (!"DRAFT".equals(rev.get("state"))) {
            throw new ApiError(409, "REVISION_NOT_DRAFT", "仅草稿版本允许创建上传任务");
        }
        long currentGen = ((Number) rev.get("generation")).longValue();
        long expectedGen = body.get("expected_generation") instanceof Number n ? n.longValue() : currentGen;
        if (expectedGen != currentGen) {
            throw new ApiError(409, "GENERATION_CONFLICT", "草稿代次已变化（当前 " + currentGen + "），请刷新后重试",
                    false, Map.of("current_generation", currentGen));
        }
        String payloadHash = hashPayload(body);
        if (idemKey != null && !idemKey.isBlank()) {
            var existing = db.queryForList("""
                    SELECT id, payload_hash FROM upload_task
                    WHERE workspace_id=? AND created_by=? AND revision_id=? AND idempotency_key=?
                    """, wid, actor.userId(), rid, idemKey);
            if (!existing.isEmpty()) {
                if (!payloadHash.equals(Objects.toString(existing.get(0).get("payload_hash"), "").strip())) {
                    throw new ApiError(409, "IDEMPOTENCY_CONFLICT", "幂等键相同但请求载荷不一致");
                }
                return getTaskDetail(actor, wid, (UUID) existing.get(0).get("id"));
            }
        }
        String mode = Objects.toString(body.get("mode"), "append");
        String strategy = Objects.toString(body.get("strategy"), "auto");
        check(Set.of("append", "replace", "mixed").contains(mode), "写入模式无效");
        check(Set.of("auto", "pack", "direct").contains(strategy), "传输策略无效");
        String manifestDigest = Objects.toString(body.get("manifest_digest"), "");
        String note = Card.clean(Objects.toString(body.get("note"), ""), 500);
        String specDigest = Objects.toString(rev.get("spec_digest"), "").strip();
        UUID tid = UUID.randomUUID();
        String code = shortCode("U");
        String policyJson = worker.toJson(policy());
        Instant expires = Instant.now().plus(Duration.ofDays(expireDays));
        db.update("""
                INSERT INTO upload_task(
                    id, code, workspace_id, dataset_id, revision_id, created_by, client_type,
                    mode, strategy, state, expected_generation, spec_digest, manifest_digest,
                    idempotency_key, payload_hash, policy_json, note, expires_at
                ) VALUES (?,?,?,?,?,?,?,?,?,'PREFLIGHT',?,?,?,?,?,?::jsonb,?,?)
                """, tid, code, wid, did, rid, actor.userId(), actor.clientType(),
                mode, strategy, expectedGen, specDigest, manifestDigest,
                (idemKey == null || idemKey.isBlank()) ? null : idemKey,
                payloadHash, policyJson, note, Timestamp.from(expires));
        audit.record(wid, did, rid, actor, "transfer_create", "upload_task", tid.toString(),
                tid, "SUCCESS", code + " (" + mode + "/" + strategy + ")", Map.of("expected_generation", expectedGen));
        return getTaskDetail(actor, wid, tid);
    }

    private Map<String, Object> loadOwnedTaskForWrite(Principal actor, long wid, UUID tid) {
        auth.requireWorkspaceRole(actor, wid, "editor");
        var task = db.queryForMap("SELECT * FROM upload_task WHERE id=? AND workspace_id=? FOR UPDATE", tid, wid);
        if (!actor.platformAdmin() && actor.userId() != ((Number) task.get("created_by")).longValue()) {
            throw new ApiError(403, "FORBIDDEN", "只能操作本人创建的传输任务");
        }
        return task;
    }

    private boolean isTaskOwnerOrReviewer(Principal actor, long wid, Map<String, Object> task) {
        Set<String> roles = auth.requireWorkspaceMember(principalOrThrow(actor), wid);
        long owner = ((Number) task.get("created_by")).longValue();
        return owner == actor.userId() || roles.contains("reviewer");
    }

    private Principal principalOrThrow(Principal p) {
        return p;
    }

    @Transactional
    @SuppressWarnings("unchecked")
    Map<String, Object> submitManifestPage(Principal actor, long wid, UUID tid, int page, Map<String, Object> body) {
        auth.requireWorkspaceRole(actor, wid, "editor");
        var task = db.queryForMap("SELECT * FROM upload_task WHERE id=? AND workspace_id=? FOR UPDATE", tid, wid);
        if (!actor.platformAdmin() && ((Number) task.get("created_by")).longValue() != actor.userId()) {
            throw new ApiError(403, "FORBIDDEN", "只能操作本人创建的传输任务");
        }
        check(Set.of("PREFLIGHT", "PENDING_CONFIRM").contains(task.get("state")), 409, "CONFLICT", "当前任务状态不允许修改清单");

        // Optional objects declaration
        if (body.get("objects") instanceof List<?> objs) {
            for (Object item : objs) {
                if (!(item instanceof Map<?, ?> m)) continue;
                int idx = ((Number) m.get("object_index")).intValue();
                String kind = Objects.toString(m.get("kind"), "FILE").toUpperCase(Locale.ROOT);
                check(Set.of("FILE", "PACK").contains(kind), "传输对象类型无效：" + kind);
                String name = Card.clean(Objects.toString(m.get("display_name"), "obj-" + idx), 255);
                long bytes = ((Number) m.get("total_bytes")).longValue();
                String sha = Objects.toString(m.get("sha256"), "").toLowerCase(Locale.ROOT);
                int partSize = m.get("part_size") instanceof Number ps ? ps.intValue() : chunkSizeBytes;
                check(bytes > 0, "对象大小必须大于 0");
                check(partSize > 0 && partSize <= 64 * 1024 * 1024, "分块大小超出范围");
                check(sha.matches("[0-9a-f]{64}"), "对象 SHA-256 格式无效");
                int partCount = (int) ((bytes + partSize - 1) / partSize);
                db.update("""
                        INSERT INTO transfer_object(id, task_id, object_index, kind, display_name, total_bytes, sha256, part_size, part_count)
                        VALUES (?,?,?,?,?,?,?,?,?)
                        ON CONFLICT (task_id, object_index) DO UPDATE SET
                            kind=EXCLUDED.kind, display_name=EXCLUDED.display_name, total_bytes=EXCLUDED.total_bytes,
                            sha256=EXCLUDED.sha256, part_size=EXCLUDED.part_size, part_count=EXCLUDED.part_count
                        """, UUID.randomUUID(), tid, idx, kind, name, bytes, sha, partSize, partCount);
            }
        }

        if (body.get("entries") instanceof List<?> entries) {
            for (Object item : entries) {
                if (!(item instanceof Map<?, ?> m)) continue;
                String rawPath = Objects.toString(m.get("path"), "");
                String norm = LocalLakeStore.normalizeEntryPath(rawPath);
                if (!LocalLakeStore.isSafeRelativePath(norm)) {
                    recordError(tid, "MANIFEST", null, rawPath, null, "", null, "INVALID_PATH", "逻辑路径不合法：" + rawPath, false);
                    throw new ApiError(422, "INVALID_PATH", "逻辑路径不合法：" + rawPath, false, Map.of("path", rawPath));
                }
                String subset = Card.clean(Objects.toString(m.get("subset"), "default"), 64);
                String split = Card.clean(Objects.toString(m.get("split"), "other"), 20);
                check(subset.matches("[\\p{L}0-9_-]{1,64}"), "子集名无效：" + subset);
                check(Set.of("train", "validation", "test", "other").contains(split), "分片无效：" + split);
                long bytes = ((Number) m.get("bytes")).longValue();
                String sha = Objects.toString(m.get("sha256"), "").toLowerCase(Locale.ROOT);
                check(bytes > 0 && sha.matches("[0-9a-f]{64}"), "文件长度或摘要无效：" + norm);
                String modality = Objects.toString(m.get("modality"), WorkerRunner.classifyKind(norm));
                String sampleId = Card.clean(Objects.toString(m.get("sample_id"), ""), 128);
                String op = Objects.toString(m.get("operation"), "add");
                check(Set.of("add", "replace", "skip").contains(op), "操作类型无效");
                String oldSha = m.get("expected_old_sha256") == null ? null : Objects.toString(m.get("expected_old_sha256"), "").toLowerCase(Locale.ROOT);
                int memberIdx = m.get("member_index") instanceof Number mi ? mi.intValue() : 0;
                UUID objId = null;
                if (m.get("object_index") instanceof Number oi) {
                    var olist = db.queryForList("SELECT id FROM transfer_object WHERE task_id=? AND object_index=?",
                            UUID.class, tid, oi.intValue());
                    if (!olist.isEmpty()) objId = olist.get(0);
                }
                db.update("""
                        INSERT INTO pack_member(task_id, object_id, member_index, subset, split, path, bytes, sha256, modality, sample_id, operation, expected_old_sha256)
                        VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
                        ON CONFLICT (task_id, subset, split, path) DO UPDATE SET
                            object_id=EXCLUDED.object_id, member_index=EXCLUDED.member_index, bytes=EXCLUDED.bytes,
                            sha256=EXCLUDED.sha256, modality=EXCLUDED.modality, sample_id=EXCLUDED.sample_id,
                            operation=EXCLUDED.operation, expected_old_sha256=EXCLUDED.expected_old_sha256
                        """, tid, objId, memberIdx, subset, split, norm, bytes, sha, modality, sampleId, op, oldSha);
            }
        }
        db.update("UPDATE upload_task SET last_activity_at=now(), updated_at=now() WHERE id=?", tid);
        Integer count = db.queryForObject("SELECT count(*) FROM pack_member WHERE task_id=?", Integer.class, tid);
        return Map.of("ok", true, "page", page, "manifest_count", count == null ? 0 : count);
    }

    @Transactional
    Map<String, Object> preflight(Principal actor, long wid, UUID tid) {
        auth.requireWorkspaceRole(actor, wid, "editor");
        var task = db.queryForMap("SELECT * FROM upload_task WHERE id=? AND workspace_id=? FOR UPDATE", tid, wid);
        if (!actor.platformAdmin() && ((Number) task.get("created_by")).longValue() != actor.userId()) {
            throw new ApiError(403, "FORBIDDEN", "只能操作本人创建的传输任务");
        }
        long rid = (long) task.get("revision_id");
        String mode = (String) task.get("mode");
        db.update("DELETE FROM transfer_error WHERE task_id=? AND stage='PREFLIGHT'", tid);

        var members = db.queryForList("SELECT * FROM pack_member WHERE task_id=? ORDER BY subset, split, path", tid);
        var objects = db.queryForList("SELECT * FROM transfer_object WHERE task_id=? ORDER BY object_index", tid);
        check(!members.isEmpty() && !objects.isEmpty(), "请先提交传输清单与对象列表");

        var existingEntries = db.queryForList("""
                SELECT m.subset, m.split, m.path, a.sha256
                FROM manifest_entry m JOIN asset a ON a.id=m.asset_id WHERE m.revision_id=?
                """, rid);
        Map<String, String> existingByKey = new HashMap<>();
        for (var e : existingEntries) {
            existingByKey.put(e.get("subset") + "\0" + e.get("split") + "\0" + e.get("path"), ((String) e.get("sha256")).strip());
        }

        // Case-conflict detection (PRD §10)
        Set<String> seenLower = new HashSet<>();
        int added = 0, replaced = 0, skipped = 0, conflicts = 0;
        long totalBytes = 0;
        List<Map<String, Object>> errorList = new ArrayList<>();

        for (var m : members) {
            String key = m.get("subset") + "\0" + m.get("split") + "\0" + m.get("path");
            String lowerKey = key.toLowerCase(Locale.ROOT);
            if (!seenLower.add(lowerKey)) {
                conflicts++;
                String msg = "存在大小写冲突路径：" + m.get("path");
                recordError(tid, "PREFLIGHT", (UUID) m.get("object_id"), (String) m.get("path"), null, "", null, "CASE_CONFLICT", msg, false);
                errorList.add(Map.of("path", m.get("path"), "code", "CASE_CONFLICT", "message", msg));
                continue;
            }
            long b = ((Number) m.get("bytes")).longValue();
            String sha = ((String) m.get("sha256")).strip();
            String op = (String) m.get("operation");
            String oldSha = existingByKey.get(key);
            if (oldSha != null) {
                if (oldSha.equalsIgnoreCase(sha)) {
                    skipped++;
                    db.update("UPDATE pack_member SET operation='skip' WHERE id=?", m.get("id"));
                } else if ("replace".equals(op)) {
                    String expOld = m.get("expected_old_sha256") == null ? "" : ((String) m.get("expected_old_sha256")).strip();
                    if (!expOld.isEmpty() && !expOld.equalsIgnoreCase(oldSha)) {
                        conflicts++;
                        String msg = "替换预期旧摘要不符：" + m.get("path");
                        recordError(tid, "PREFLIGHT", (UUID) m.get("object_id"), (String) m.get("path"), null, "", null, "REPLACE_CONFLICT", msg, false);
                        errorList.add(Map.of("path", m.get("path"), "code", "REPLACE_CONFLICT", "message", msg));
                    } else {
                        replaced++;
                        totalBytes += b;
                    }
                } else if ("append".equals(mode)) {
                    conflicts++;
                    String msg = "同名路径已存在不同内容（请改用 replace 替换模式）：" + m.get("path");
                    recordError(tid, "PREFLIGHT", (UUID) m.get("object_id"), (String) m.get("path"), null, "", null, "PATH_CONFLICT", msg, false);
                    errorList.add(Map.of("path", m.get("path"), "code", "PATH_CONFLICT", "message", msg));
                } else {
                    replaced++;
                    totalBytes += b;
                }
            } else {
                added++;
                totalBytes += b;
            }
        }

        // Check storage budget for transfer objects + unpacked bytes
        long transferBytes = objects.stream().mapToLong(o -> ((Number) o.get("total_bytes")).longValue()).sum();
        store.checkBudget(transferBytes + totalBytes);

        String nextState = conflicts > 0 ? "CONFLICT" : "TRANSFERRING";
        db.update("""
                UPDATE upload_task SET state=?, total_files=?, total_bytes=?, last_activity_at=now(), updated_at=now()
                WHERE id=?
                """, nextState, members.size(), transferBytes, tid);

        var out = new LinkedHashMap<String, Object>();
        out.put("task_id", tid);
        out.put("state", nextState);
        out.put("added", added);
        out.put("replaced", replaced);
        out.put("skipped", skipped);
        out.put("conflicts", conflicts);
        out.put("total_bytes", transferBytes);
        out.put("errors", errorList);
        out.put("objects", objects);
        out.put("policy", policy());
        return out;
    }

    @Transactional
    Map<String, Object> uploadPart(Principal actor, long wid, UUID tid, UUID oid, int partNum,
                                   long offsetStart, int length, String expectedSha, InputStream body) {
        auth.requireWorkspaceRole(actor, wid, "editor");
        var task = db.queryForMap("SELECT * FROM upload_task WHERE id=? AND workspace_id=? FOR UPDATE", tid, wid);
        if (!actor.platformAdmin() && ((Number) task.get("created_by")).longValue() != actor.userId()) {
            throw new ApiError(403, "FORBIDDEN", "只能上传本人创建的传输任务");
        }
        String tState = (String) task.get("state");
        if (!Set.of("TRANSFERRING", "PAUSED").contains(tState)) {
            throw new ApiError(409, "CONFLICT", "当前任务状态不允许上传分块：" + tState);
        }
        var obj = db.queryForMap("SELECT * FROM transfer_object WHERE id=? AND task_id=? FOR UPDATE", oid, tid);
        int partCount = ((Number) obj.get("part_count")).intValue();
        int partSize = ((Number) obj.get("part_size")).intValue();
        long totalBytes = ((Number) obj.get("total_bytes")).longValue();
        check(partNum >= 1 && partNum <= partCount, "块序号越界：" + partNum);
        long expectedOffset = (long) (partNum - 1) * partSize;
        int expectedLen = (int) Math.min(partSize, totalBytes - expectedOffset);
        check(offsetStart == expectedOffset, "块起始偏移不正确，期望 " + expectedOffset);
        check(length == expectedLen, "块长度不正确，期望 " + expectedLen);

        // Idempotent retry / conflict detection
        var existingPart = db.queryForList("SELECT sha256, length FROM transfer_part WHERE object_id=? AND part_number=?", oid, partNum);
        if (!existingPart.isEmpty()) {
            String prevSha = ((String) existingPart.get(0).get("sha256")).strip();
            if (prevSha.equalsIgnoreCase(expectedSha)) {
                long objConfirmed = ((Number) obj.get("confirmed_bytes")).longValue();
                long taskConfirmed = ((Number) task.get("confirmed_bytes")).longValue();
                return Map.of("part_number", partNum, "sha256", prevSha, "idempotent", true,
                        "object_confirmed_bytes", objConfirmed, "task_confirmed_bytes", taskConfirmed);
            }
            recordError(tid, "PART_UPLOAD", oid, (String) obj.get("display_name"), null, "", partNum,
                    "PART_CONFLICT", "同序号分块摘要与已确认内容冲突，禁止覆盖", false);
            throw new ApiError(409, "PART_CONFLICT", "分块 #" + partNum + " 摘要与已确认内容冲突，禁止覆盖",
                    false, Map.of("part", partNum));
        }

        // Write & verify part on disk
        store.writePart(wid, tid, oid, partNum, body, length, expectedSha);

        db.update("""
                INSERT INTO transfer_part(object_id, part_number, offset_start, length, sha256)
                VALUES (?,?,?,?,?)
                """, oid, partNum, offsetStart, length, expectedSha.toLowerCase(Locale.ROOT));
        long objConfirmed = Optional.ofNullable(db.queryForObject(
                "SELECT coalesce(sum(length),0) FROM transfer_part WHERE object_id=?", Long.class, oid)).orElse(0L);
        db.update("UPDATE transfer_object SET confirmed_bytes=?, state='UPLOADING' WHERE id=?", objConfirmed, oid);
        long taskConfirmed = Optional.ofNullable(db.queryForObject(
                "SELECT coalesce(sum(confirmed_bytes),0) FROM transfer_object WHERE task_id=?", Long.class, tid)).orElse(0L);
        db.update("UPDATE upload_task SET confirmed_bytes=?, state='TRANSFERRING', error_code='', error_message='', last_activity_at=now(), updated_at=now() WHERE id=?",
                taskConfirmed, tid);
        return Map.of("part_number", partNum, "sha256", expectedSha.toLowerCase(Locale.ROOT),
                "idempotent", false, "object_confirmed_bytes", objConfirmed, "task_confirmed_bytes", taskConfirmed);
    }

    Map<String, Object> listObjectParts(Principal actor, long wid, UUID tid, UUID oid) {
        var task = db.queryForMap("SELECT * FROM upload_task WHERE id=? AND workspace_id=?", tid, wid);
        Set<String> roles = auth.requireWorkspaceMember(actor, wid);
        if (((Number) task.get("created_by")).longValue() != actor.userId() && !roles.contains("reviewer")) {
            throw new ApiError(403, "FORBIDDEN", "无权查看他人的传输断点");
        }
        var obj = db.queryForMap("SELECT * FROM transfer_object WHERE id=? AND task_id=?", oid, tid);
        var parts = db.queryForList("SELECT part_number, offset_start, length, sha256, confirmed_at FROM transfer_part WHERE object_id=? ORDER BY part_number", oid);
        Set<Integer> confirmed = new HashSet<>();
        for (var p : parts) confirmed.add(((Number) p.get("part_number")).intValue());
        int totalParts = ((Number) obj.get("part_count")).intValue();
        List<Integer> missing = new ArrayList<>();
        for (int i = 1; i <= totalParts; i++) {
            if (!confirmed.contains(i)) missing.add(i);
        }
        var out = new LinkedHashMap<String, Object>();
        out.put("object", obj);
        out.put("confirmed_parts", parts);
        out.put("missing_parts", missing);
        return out;
    }

    @Transactional
    Map<String, Object> completeObject(Principal actor, long wid, UUID tid, UUID oid) {
        auth.requireWorkspaceRole(actor, wid, "editor");
        var task = db.queryForMap("SELECT * FROM upload_task WHERE id=? AND workspace_id=? FOR UPDATE", tid, wid);
        if (!actor.platformAdmin() && ((Number) task.get("created_by")).longValue() != actor.userId()) {
            throw new ApiError(403, "FORBIDDEN", "只能操作本人创建的传输任务");
        }
        var obj = db.queryForMap("SELECT * FROM transfer_object WHERE id=? AND task_id=? FOR UPDATE", oid, tid);
        int totalParts = ((Number) obj.get("part_count")).intValue();
        var confirmedList = db.queryForList("SELECT part_number FROM transfer_part WHERE object_id=?", Integer.class, oid);
        Set<Integer> confirmed = new HashSet<>(confirmedList);
        List<Integer> missing = new ArrayList<>();
        for (int i = 1; i <= totalParts; i++) {
            if (!confirmed.contains(i)) missing.add(i);
        }
        if (!missing.isEmpty()) {
            throw new ApiError(422, "MISSING_PARTS", "对象尚有 " + missing.size() + " 个缺失分块",
                    true, Map.of("missing_parts", missing.subList(0, Math.min(50, missing.size()))));
        }
        db.update("UPDATE transfer_object SET state='COMPLETE' WHERE id=?", oid);
        db.update("UPDATE upload_task SET last_activity_at=now(), updated_at=now() WHERE id=?", tid);
        return Map.of("ok", true, "object_id", oid, "state", "COMPLETE");
    }

    @Transactional
    Map<String, Object> completeTask(Principal actor, long wid, UUID tid) {
        auth.requireWorkspaceRole(actor, wid, "editor");
        var task = db.queryForMap("SELECT * FROM upload_task WHERE id=? AND workspace_id=? FOR UPDATE", tid, wid);
        if (!actor.platformAdmin() && ((Number) task.get("created_by")).longValue() != actor.userId()) {
            throw new ApiError(403, "FORBIDDEN", "只能提交本人创建的传输任务");
        }
        String state = (String) task.get("state");
        if ("INGESTED".equals(state)) {
            return getReceipt(actor, wid, tid);
        }
        if (Set.of("UPLOADED", "VERIFYING", "INGESTING").contains(state)) {
            return Map.of("task_id", tid, "state", state, "status_url", "/api/v2/workspaces/" + wid + "/transfers/" + tid);
        }
        if (!Set.of("TRANSFERRING", "PAUSED").contains(state)) {
            throw new ApiError(409, "CONFLICT", "当前任务状态不允许完成登记：" + state);
        }
        // Check all objects have all parts confirmed
        var objs = db.queryForList("SELECT id, display_name, part_count FROM transfer_object WHERE task_id=?", tid);
        for (var o : objs) {
            UUID oid = (UUID) o.get("id");
            int partCount = ((Number) o.get("part_count")).intValue();
            int got = Optional.ofNullable(db.queryForObject("SELECT count(*) FROM transfer_part WHERE object_id=?", Integer.class, oid)).orElse(0);
            if (got != partCount) {
                throw new ApiError(422, "MISSING_PARTS", "对象 " + o.get("display_name") + " 尚缺分块（" + got + "/" + partCount + "）", true, Map.of("object_id", oid.toString()));
            }
            db.update("UPDATE transfer_object SET state='COMPLETE' WHERE id=?", oid);
        }
        db.update("UPDATE upload_task SET state='UPLOADED', last_activity_at=now(), updated_at=now() WHERE id=?", tid);
        executor.submit(() -> runIngest(wid, tid));
        return Map.of("task_id", tid, "state", "UPLOADED", "status_url", "/api/v2/workspaces/" + wid + "/transfers/" + tid);
    }

    void runIngest(long wid, UUID tid) {
        try {
            // Step 1: Acquire lease & re-verify creator authorization (PRD A05)
            Boolean claimed = tx.execute(st -> {
                var rows = db.queryForList("SELECT * FROM upload_task WHERE id=? AND workspace_id=? FOR UPDATE", tid, wid);
                if (rows.isEmpty()) return false;
                var t = rows.get(0);
                if (!Set.of("UPLOADED", "VERIFYING").contains(t.get("state"))) return false;
                long creatorId = ((Number) t.get("created_by")).longValue();
                var userRows = db.queryForList("SELECT status, is_legacy, is_platform_admin FROM app_user WHERE id=?", creatorId);
                boolean hasEditor = !userRows.isEmpty()
                        && (Boolean.TRUE.equals(userRows.get(0).get("is_platform_admin"))
                                || auth.rolesInWorkspace(creatorId, wid).contains("editor"));
                if (userRows.isEmpty() || !"ACTIVE".equals(userRows.get(0).get("status"))
                        || Boolean.TRUE.equals(userRows.get(0).get("is_legacy")) || !hasEditor) {
                    db.update("""
                            UPDATE upload_task SET state='PAUSED', error_code='AUTH_REVOKED',
                            error_message='发起人账号或编辑权限已变更，入湖任务已暂停', updated_at=now() WHERE id=?
                            """, tid);
                    return false;
                }
                db.update("UPDATE upload_task SET state='VERIFYING', updated_at=now() WHERE id=?", tid);
                return true;
            });
            if (!Boolean.TRUE.equals(claimed)) return;

            var task = db.queryForMap("SELECT * FROM upload_task WHERE id=?", tid);
            long did = (long) task.get("dataset_id");
            long rid = (long) task.get("revision_id");
            long creatorId = ((Number) task.get("created_by")).longValue();
            long expectedGen = ((Number) task.get("expected_generation")).longValue();
            String taskSpecDigest = ((String) task.get("spec_digest")).strip();
            String creatorName = db.queryForObject("SELECT username FROM app_user WHERE id=?", String.class, creatorId);
            String clientType = (String) task.get("client_type");

            var revRow = db.queryForMap("SELECT spec_snapshot::text AS spec_json, spec_digest FROM revision WHERE id=?", rid);
            String specJson = Objects.toString(revRow.get("spec_json"), "{}");
            String revSpecDigest = Objects.toString(revRow.get("spec_digest"), "").strip();
            if (!taskSpecDigest.equals(revSpecDigest)) {
                failTask(tid, "SPEC_CHANGED", "草稿规范快照已变更，请重新拉取规范并规划任务");
                return;
            }

            // Step 2: Assemble files / unpack TAR packs & verify checksums
            var objects = db.queryForList("SELECT * FROM transfer_object WHERE task_id=? ORDER BY object_index", tid);
            var allMembers = db.queryForList("SELECT * FROM pack_member WHERE task_id=? ORDER BY id", tid);
            Map<UUID, List<Map<String, Object>>> membersByObj = new HashMap<>();
            for (var m : allMembers) {
                membersByObj.computeIfAbsent((UUID) m.get("object_id"), k -> new ArrayList<>()).add(m);
            }

            List<PreparedMemberRef> prepared = new ArrayList<>();
            Map<String, Object> specMap = mapper.readValue(specJson.isBlank() ? "{}" : specJson, Map.class);
            String sampleIdField = Objects.toString(specMap.get("sample_id_field"), "");

            for (var obj : objects) {
                UUID oid = (UUID) obj.get("id");
                String oKind = (String) obj.get("kind");
                int partCount = ((Number) obj.get("part_count")).intValue();
                long totalBytes = ((Number) obj.get("total_bytes")).longValue();
                String oSha = ((String) obj.get("sha256")).strip();
                List<Map<String, Object>> objMembers = membersByObj.getOrDefault(oid, List.of());

                if ("PACK".equals(oKind)) {
                    List<StorageService.PackMemberSpec> specs = objMembers.stream().map(m -> new StorageService.PackMemberSpec(
                            ((Number) m.get("id")).longValue(),
                            ((Number) m.get("member_index")).intValue(),
                            (String) m.get("subset"), (String) m.get("split"), (String) m.get("path"),
                            ((Number) m.get("bytes")).longValue(), ((String) m.get("sha256")).strip(),
                            (String) m.get("modality"), (String) m.get("sample_id")
                    )).toList();
                    var unpacked = store.unpackAndVerifyPack(wid, tid, oid, partCount, totalBytes, oSha, specs);
                    Map<Long, StorageService.StoredObject> storedByMember = new HashMap<>();
                    for (var u : unpacked) storedByMember.put(u.memberId(), u.stored());
                    for (var m : objMembers) {
                        long mid = ((Number) m.get("id")).longValue();
                        StorageService.StoredObject st = storedByMember.get(mid);
                        if ("skip".equals(m.get("operation"))) continue;
                        prepared.add(inspectAndStageMember(wid, tid, oid, mid, st, m, specJson, revSpecDigest));
                    }
                } else {
                    if (objMembers.isEmpty()) continue;
                    var m = objMembers.get(0);
                    if ("skip".equals(m.get("operation"))) continue;
                    StorageService.StoredObject st = store.assembleFile(wid, tid, oid, partCount, totalBytes, oSha);
                    prepared.add(inspectAndStageMember(wid, tid, oid, ((Number) m.get("id")).longValue(), st, m, specJson, revSpecDigest));
                }
                db.update("UPDATE transfer_object SET state='VERIFIED' WHERE id=?", oid);
            }

            // Step 3: Validate sample links & commit batch in a SINGLE short PG transaction
            db.update("UPDATE upload_task SET state='INGESTING', updated_at=now() WHERE id=?", tid);

            tx.executeWithoutResult(status -> {
                var dRow = db.queryForMap("SELECT archived FROM dataset WHERE id=? FOR UPDATE", did);
                var rRow = db.queryForMap("SELECT state, generation, spec_digest FROM revision WHERE id=? FOR UPDATE", rid);
                if ((boolean) dRow.get("archived")) {
                    throw new ApiError(409, "DATASET_ARCHIVED", "数据集已归档，无法完成入湖");
                }
                if (!"DRAFT".equals(rRow.get("state"))) {
                    throw new ApiError(409, "REVISION_NOT_DRAFT", "草稿已锁定或发布");
                }
                long curGen = ((Number) rRow.get("generation")).longValue();
                if (curGen != expectedGen) {
                    throw new ApiError(409, "GENERATION_CONFLICT", "草稿代次已变化，请重新规划");
                }
                if (!taskSpecDigest.equals(Objects.toString(rRow.get("spec_digest"), "").strip())) {
                    throw new ApiError(409, "SPEC_CHANGED", "规范快照已变更，请重新拉取规范");
                }

                // Re-check creator auth inside final transaction (PRD §03 / A05)
                var uRows = db.queryForList("SELECT status, is_legacy, is_platform_admin FROM app_user WHERE id=?", creatorId);
                boolean hasEditor = !uRows.isEmpty()
                        && (Boolean.TRUE.equals(uRows.get(0).get("is_platform_admin"))
                                || auth.rolesInWorkspace(creatorId, wid).contains("editor"));
                if (uRows.isEmpty() || !"ACTIVE".equals(uRows.get(0).get("status"))
                        || Boolean.TRUE.equals(uRows.get(0).get("is_legacy")) || !hasEditor) {
                    throw new ApiError(403, "AUTH_REVOKED", "发起人权限已变更，中止入湖登记");
                }

                long newGen = curGen + 1;
                String batchCode = shortCode("B");
                long totalRowCount = prepared.stream().mapToLong(PreparedMemberRef::rows).sum();
                long totalStoredBytes = prepared.stream().mapToLong(pm -> pm.stored().bytes()).sum();
                long sampleCount = prepared.stream()
                        .mapToLong(pm -> pm.rawLinks().isEmpty() ? (pm.sampleId().isEmpty() ? 0 : 1) : pm.rawLinks().size())
                        .sum();

                long batchId = db.queryForObject("""
                        INSERT INTO ingest_batch(
                            code, workspace_id, dataset_id, revision_id, task_id, actor_id,
                            source_label, parent_revision_id, new_generation, file_count, row_count,
                            sample_count, total_bytes, manifest_digest, spec_digest
                        ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?) RETURNING id
                        """, Long.class, batchCode, wid, did, rid, tid, creatorId,
                        Objects.toString(task.get("note"), ""), null, newGen, prepared.size(),
                        totalRowCount, sampleCount, totalStoredBytes, "", taskSpecDigest);

                // Insert/replace manifest entries
                Map<String, Long> entryIdByPath = new HashMap<>();
                var existing = db.queryForList("SELECT id, subset, split, path FROM manifest_entry WHERE revision_id=?", rid);
                for (var e : existing) {
                    entryIdByPath.put(e.get("subset") + "\0" + e.get("split") + "\0" + e.get("path"), (long) e.get("id"));
                    entryIdByPath.putIfAbsent((String) e.get("path"), (long) e.get("id"));
                }

                List<Map.Entry<Long, WorkerRunner.SampleLinkRaw>> pendingLinks = new ArrayList<>();
                for (var pm : prepared) {
                    long entryId;
                    if ("replace".equals(pm.op())) {
                        entryId = db.queryForObject("""
                                INSERT INTO manifest_entry(revision_id, asset_id, subset, split, path, modality, sample_id, batch_id)
                                VALUES (?,?,?,?,?,?,?,?)
                                ON CONFLICT (revision_id, subset, split, path) DO UPDATE SET
                                    asset_id=EXCLUDED.asset_id, modality=EXCLUDED.modality,
                                    sample_id=EXCLUDED.sample_id, batch_id=EXCLUDED.batch_id
                                RETURNING id
                                """, Long.class, rid, pm.stored().assetId(), pm.subset(), pm.split(), pm.path(), pm.modality(), pm.sampleId(), batchId);
                    } else {
                        entryId = db.queryForObject("""
                                INSERT INTO manifest_entry(revision_id, asset_id, subset, split, path, modality, sample_id, batch_id)
                                VALUES (?,?,?,?,?,?,?,?) RETURNING id
                                """, Long.class, rid, pm.stored().assetId(), pm.subset(), pm.split(), pm.path(), pm.modality(), pm.sampleId(), batchId);
                    }
                    db.update("UPDATE pack_member SET verified_asset_id=? WHERE id=?", pm.stored().assetId(), pm.memberId());
                    entryIdByPath.put(pm.subset() + "\0" + pm.split() + "\0" + pm.path(), entryId);
                    entryIdByPath.put(pm.path(), entryId);
                    for (var sl : pm.rawLinks()) {
                        pendingLinks.add(Map.entry(entryId, sl));
                    }
                }

                // Resolve & persist sample_links
                for (var pl : pendingLinks) {
                    long srcId = pl.getKey();
                    var sl = pl.getValue();
                    Long targetId = entryIdByPath.get(sl.ref());
                    if (targetId != null) {
                        var srcEntry = db.queryForMap("SELECT subset, split FROM manifest_entry WHERE id=?", srcId);
                        db.update("""
                                INSERT INTO sample_link(revision_id, subset, split, sample_id, source_entry_id, target_entry_id, relation)
                                VALUES (?,?,?,?,?,?,'media') ON CONFLICT DO NOTHING
                                """, rid, srcEntry.get("subset"), srcEntry.get("split"), sl.sample_id(), srcId, targetId);
                    } else {
                        throw new ApiError(422, "DANGLING_REFERENCE", "样本引用目标文件不存在：" + sl.ref(),
                                false, Map.of("path", sl.ref()));
                    }
                }

                String newManifestDigest = computeRevisionManifestDigest(rid);
                db.update("UPDATE ingest_batch SET manifest_digest=? WHERE id=?", newManifestDigest, batchId);
                db.update("UPDATE revision SET generation=?, manifest_digest=?, updated_at=clock_timestamp() WHERE id=?",
                        newGen, newManifestDigest, rid);
                db.update("""
                        INSERT INTO revision_contributor(revision_id, user_id, action)
                        VALUES (?,?,'upload') ON CONFLICT DO NOTHING
                        """, rid, creatorId);
                db.update("""
                        UPDATE upload_task SET state='INGESTED', manifest_digest=?, error_code='', error_message='',
                        last_activity_at=now(), updated_at=now() WHERE id=?
                        """, newManifestDigest, tid);
                audit.recordRaw(wid, did, rid, creatorId, creatorName, clientType,
                        "batch_ingest", "ingest_batch", batchCode, tid, "SUCCESS",
                        "批次 " + batchCode + " 入湖：新增/替换 " + prepared.size() + " 文件，" + totalRowCount + " 行",
                        Map.of("batch_code", batchCode, "generation", newGen, "manifest_digest", newManifestDigest));
            });

            store.cleanupTaskStaging(wid, tid);
        } catch (ApiError e) {
            recordError(tid, "INGEST", null, Objects.toString(e.details.get("path"), ""), null, "", null, e.code, e.getMessage(), e.retryable);
            String errState = (e.status == 409) ? "CONFLICT" : (e.status == 403 ? "PAUSED" : "FAILED");
            failTaskWithState(tid, errState, e.code, e.getMessage());
        } catch (Exception e) {
            recordError(tid, "INGEST", null, "", null, "", null, "INTERNAL_ERROR", "入湖处理失败：" + e.getMessage(), true);
            failTaskWithState(tid, "FAILED", "INTERNAL_ERROR", "入湖处理失败，草稿未受影响");
        }
    }

    private PreparedMemberRef inspectAndStageMember(long wid, UUID tid, UUID oid, long memberId,
                                                    StorageService.StoredObject st, Map<String, Object> m,
                                                    String specJson, String ruleDigest) {
        String path = (String) m.get("path");
        String subset = (String) m.get("subset");
        String split = (String) m.get("split");
        String modality = (String) m.get("modality");
        String sampleId = Objects.toString(m.get("sample_id"), "");
        String op = (String) m.get("operation");
        String kind = WorkerRunner.classifyKind(path);
        Path rawFile = store.resolveVerified(st.storageKey(), st.sha256());

        db.update("""
                INSERT INTO asset(id, workspace_id, storage_key, sha256, bytes, kind, row_count, missing_rows, duplicate_rows, metadata)
                VALUES (?,?,?,?,?,?,0,0,0,'{}'::jsonb)
                """, st.assetId(), wid, st.storageKey(), st.sha256(), st.bytes(), kind);

        List<WorkerRunner.SampleLinkRaw> links = new ArrayList<>();
        if (WorkerRunner.isStructured(kind)) {
            var res = worker.inspectStructuredAndStageRows(st.assetId(), rawFile, kind, specJson, ruleDigest, links);
            if (res.error() != null) {
                throw new ApiError(422, "STRUCTURE_ERROR", path + ": " + res.error(), false, Map.of("path", path));
            }
            if (!res.errors().isEmpty()) {
                for (var we : res.errors()) {
                    recordError(tid, "VALIDATION", oid, path, we.line(), we.field(), null, we.code(), we.message(), false);
                }
                var first = res.errors().get(0);
                throw new ApiError(422, first.code(), path + " 第 " + first.line() + " 行: " + first.message(),
                        false, Map.of("path", path, "line", first.line(), "field", first.field()));
            }
            db.update("UPDATE asset SET row_count=?, missing_rows=?, duplicate_rows=? WHERE id=?",
                    res.rows(), res.missing(), res.duplicates(), st.assetId());
            return new PreparedMemberRef(memberId, st, subset, split, path, modality, sampleId, op,
                    res.rows(), res.missing(), res.duplicates(), Map.of(), links);
        } else {
            Map<String, Object> meta = worker.inspectMedia(rawFile, kind);
            db.update("UPDATE asset SET metadata=?::jsonb WHERE id=?", worker.toJson(meta), st.assetId());
            return new PreparedMemberRef(memberId, st, subset, split, path, modality, sampleId, op,
                    0, 0, 0, meta, List.of());
        }
    }

    private record PreparedMemberRef(long memberId, StorageService.StoredObject stored, String subset, String split,
                                     String path, String modality, String sampleId, String op,
                                     int rows, int missing, int dup, Map<String, Object> meta,
                                     List<WorkerRunner.SampleLinkRaw> rawLinks) {}

    private void failTask(UUID tid, String code, String msg) {
        failTaskWithState(tid, "CONFLICT", code, msg);
    }

    private void failTaskWithState(UUID tid, String state, String code, String msg) {
        db.update("UPDATE upload_task SET state=?, error_code=?, error_message=?, updated_at=now() WHERE id=?",
                state, code, msg, tid);
    }

    void recordError(UUID tid, String stage, UUID oid, String path, Integer line, String field, Integer part,
                     String code, String msg, boolean retryable) {
        db.update("""
                INSERT INTO transfer_error(task_id, stage, object_id, path, line_num, field_name, part_num, code, message, retryable)
                VALUES (?,?,?,?,?,?,?,?,?,?)
                """, tid, stage, oid, path == null ? "" : path, line, field == null ? "" : field, part, code, msg, retryable);
    }

    String computeRevisionManifestDigest(long revisionId) {
        var rows = db.queryForList("""
                SELECT m.subset, m.split, m.path, a.sha256, a.bytes
                FROM manifest_entry m JOIN asset a ON a.id=m.asset_id
                WHERE m.revision_id=? ORDER BY m.subset, m.split, m.path
                """, revisionId);
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            for (var r : rows) {
                String line = r.get("subset") + "|" + r.get("split") + "|" + r.get("path") + "|" + ((String) r.get("sha256")).strip() + "|" + r.get("bytes") + "\n";
                md.update(line.getBytes(StandardCharsets.UTF_8));
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Transactional
    Map<String, Object> transitionTask(Principal actor, long wid, UUID tid, String action) {
        Set<String> roles = auth.requireWorkspaceMember(actor, wid);
        var task = db.queryForMap("SELECT * FROM upload_task WHERE id=? AND workspace_id=? FOR UPDATE", tid, wid);
        boolean isCreator = ((Number) task.get("created_by")).longValue() == actor.userId();
        boolean isSuperAdmin = actor.platformAdmin();
        boolean canCancelAsReviewer = "cancel".equals(action) && roles.contains("reviewer");
        if (!isSuperAdmin && !canCancelAsReviewer && !roles.contains("editor")) {
            throw new ApiError(403, "FORBIDDEN", "当前角色无权操作该传输任务");
        }
        if (!isSuperAdmin && !isCreator && !canCancelAsReviewer) {
            throw new ApiError(403, "FORBIDDEN", "只能操作本人创建的传输任务");
        }
        String state = (String) task.get("state");
        if ("pause".equals(action)) {
            if (Set.of("INGESTING", "INGESTED", "CANCELLED").contains(state)) {
                throw new ApiError(409, "CONFLICT", "当前状态不可暂停：" + state);
            }
            db.update("UPDATE upload_task SET state='PAUSED', updated_at=now() WHERE id=?", tid);
        } else if ("resume".equals(action)) {
            if (!Set.of("PAUSED", "FAILED").contains(state)) {
                throw new ApiError(409, "CONFLICT", "当前状态不可恢复：" + state);
            }
            db.update("UPDATE upload_task SET state='TRANSFERRING', error_code='', error_message='', last_activity_at=now(), updated_at=now() WHERE id=?", tid);
        } else if ("cancel".equals(action)) {
            if ("INGESTED".equals(state)) {
                return getReceipt(actor, wid, tid);
            }
            if ("INGESTING".equals(state)) {
                throw new ApiError(409, "CONFLICT", "任务已进入最终登记事务，无法取消");
            }
            db.update("UPDATE upload_task SET state='CANCELLED', updated_at=now() WHERE id=?", tid);
            audit.record(wid, (long) task.get("dataset_id"), (long) task.get("revision_id"), actor,
                    "transfer_cancel", "upload_task", tid.toString(), tid, "SUCCESS", "取消任务 " + task.get("code"), Map.of());
        }
        return getTaskDetail(actor, wid, tid);
    }

    List<Map<String, Object>> listTasks(Principal actor, long wid) {
        Set<String> roles = auth.requireWorkspaceMember(actor, wid);
        boolean all = roles.contains("reviewer");
        return db.queryForList("""
                SELECT t.*, d.slug AS dataset_slug, r.number AS revision_number,
                       u.display_name AS creator_name,
                       (SELECT count(*) FROM transfer_object o WHERE o.task_id=t.id) AS object_count,
                       (SELECT count(*) FROM transfer_object o WHERE o.task_id=t.id AND o.state IN ('COMPLETE','VERIFIED')) AS objects_done
                FROM upload_task t
                JOIN dataset d ON d.id = t.dataset_id
                JOIN revision r ON r.id = t.revision_id
                JOIN app_user u ON u.id = t.created_by
                WHERE t.workspace_id = ? AND (? OR t.created_by = ?)
                ORDER BY t.created_at DESC LIMIT 100
                """, wid, all, actor.userId());
    }

    Map<String, Object> getTaskDetail(Principal actor, long wid, UUID tid) {
        var task = db.queryForMap("""
                SELECT t.*, d.slug AS dataset_slug, r.number AS revision_number, u.display_name AS creator_name
                FROM upload_task t
                JOIN dataset d ON d.id = t.dataset_id
                JOIN revision r ON r.id = t.revision_id
                JOIN app_user u ON u.id = t.created_by
                WHERE t.id=? AND t.workspace_id=?
                """, tid, wid);
        Set<String> roles = auth.requireWorkspaceMember(actor, wid);
        if (((Number) task.get("created_by")).longValue() != actor.userId() && !roles.contains("reviewer")) {
            throw new ApiError(403, "FORBIDDEN", "无权查看他人的传输任务");
        }
        var objects = db.queryForList("SELECT * FROM transfer_object WHERE task_id=? ORDER BY object_index", tid);
        var batches = db.queryForList("SELECT * FROM ingest_batch WHERE task_id=?", tid);
        var out = new LinkedHashMap<String, Object>();
        out.put("task", task);
        out.put("objects", objects);
        out.put("receipt", batches.isEmpty() ? null : batches.get(0));
        return out;
    }

    Map<String, Object> getReceipt(Principal actor, long wid, UUID tid) {
        var task = db.queryForMap("SELECT created_by FROM upload_task WHERE id=? AND workspace_id=?", tid, wid);
        Set<String> roles = auth.requireWorkspaceMember(actor, wid);
        if (((Number) task.get("created_by")).longValue() != actor.userId() && !roles.contains("reviewer")) {
            throw new ApiError(403, "FORBIDDEN", "无权查看该批次回执");
        }
        return db.queryForMap("SELECT * FROM ingest_batch WHERE task_id=?", tid);
    }

    List<Map<String, Object>> getErrors(Principal actor, long wid, UUID tid) {
        var task = db.queryForMap("SELECT created_by FROM upload_task WHERE id=? AND workspace_id=?", tid, wid);
        Set<String> roles = auth.requireWorkspaceMember(actor, wid);
        if (((Number) task.get("created_by")).longValue() != actor.userId() && !roles.contains("reviewer")) {
            throw new ApiError(403, "FORBIDDEN", "无权查看该任务错误报告");
        }
        return db.queryForList("SELECT * FROM transfer_error WHERE task_id=? ORDER BY id LIMIT 500", tid);
    }

    @Scheduled(fixedDelay = 600_000)
    void scheduledCleanup() {
        try {
            db.update("""
                    UPDATE upload_task SET state='EXPIRED', updated_at=now()
                    WHERE state IN ('PREFLIGHT','PENDING_CONFIRM','TRANSFERRING','PAUSED') AND expires_at < now()
                    """);
            Instant cutoff = Instant.now().minus(Duration.ofHours(cancelGcHours));
            store.cleanupExpiredStaging(cutoff);
        } catch (Exception ignored) {
        }
    }
}
