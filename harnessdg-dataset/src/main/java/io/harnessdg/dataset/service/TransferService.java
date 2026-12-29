package io.harnessdg.dataset.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.harnessdg.auth.service.AuthService;
import io.harnessdg.common.exception.ApiError;
import io.harnessdg.common.model.Card;
import io.harnessdg.common.model.PageResult;
import io.harnessdg.common.model.Principal;
import io.harnessdg.common.service.AuditService;
import io.harnessdg.common.service.LocalLakeStore;
import io.harnessdg.common.service.StorageService;
import io.harnessdg.common.service.WorkerRunner;
import io.harnessdg.dataset.repository.TransferRepository;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import static io.harnessdg.common.exception.ApiError.check;

@Service
public class TransferService {
    private final TransferRepository repo;
    private final TransactionTemplate tx;
    private final StorageService store;
    private final WorkerRunner worker;
    private final AuthService auth;
    private final AuditService audit;
    private final ObjectMapper mapper;
    private final io.harnessdg.common.service.CasService cas;
    private final ExecutorService executor = Executors.newFixedThreadPool(4);

    @Value("${dg.transfer.small-file-max-bytes:1048576}") long smallFileMaxBytes;
    @Value("${dg.transfer.small-file-min-count:500}") int smallFileMinCount;
    @Value("${dg.transfer.pack-max-files:1000}") int packMaxFiles;
    @Value("${dg.transfer.pack-max-bytes:134217728}") long packMaxBytes;
    @Value("${dg.transfer.chunk-size-bytes:8388608}") int chunkSizeBytes;
    @Value("${dg.transfer.max-concurrency:4}") int maxConcurrency;
    @Value("${dg.transfer.expire-days:7}") int expireDays;
    @Value("${dg.transfer.cancel-gc-hours:24}") int cancelGcHours;

    public TransferService(TransferRepository repo, TransactionTemplate tx, StorageService store,
                           WorkerRunner worker, AuthService auth, AuditService audit, ObjectMapper mapper) {
        this(repo, tx, store, worker, auth, audit, mapper, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public TransferService(TransferRepository repo, TransactionTemplate tx, StorageService store,
                           WorkerRunner worker, AuthService auth, AuditService audit, ObjectMapper mapper,
                           io.harnessdg.common.service.CasService cas) {
        this.repo = repo;
        this.tx = tx;
        this.store = store;
        this.worker = worker;
        this.auth = auth;
        this.audit = audit;
        this.mapper = mapper;
        this.cas = cas;
    }

    private String shortCode(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase(Locale.ROOT);
    }

    public Map<String, Object> policy() {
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
    public Map<String, Object> createTask(Principal actor, long wid, long did, long rid, String idemKey, Map<String, Object> body) {
        auth.requireWorkspaceRole(actor, wid, "editor");
        var rev = repo.lockRevisionForTask(rid, did, wid);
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
            var existing = repo.findTaskByIdempotency(wid, actor.userId(), rid, idemKey);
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
        repo.insertTask(tid, code, wid, did, rid, actor.userId(), actor.clientType(),
                mode, strategy, expectedGen, specDigest, manifestDigest,
                (idemKey == null || idemKey.isBlank()) ? null : idemKey,
                payloadHash, policyJson, note, Timestamp.from(expires));
        audit.record(wid, did, rid, actor, "transfer_create", "upload_task", tid.toString(),
                tid, "SUCCESS", code + " (" + mode + "/" + strategy + ")", Map.of("expected_generation", expectedGen));
        return getTaskDetail(actor, wid, tid);
    }

    @Transactional
    @SuppressWarnings("unchecked")
    public Map<String, Object> submitManifestPage(Principal actor, long wid, UUID tid, int page, Map<String, Object> body) {
        auth.requireWorkspaceRole(actor, wid, "editor");
        var task = repo.lockTask(tid, wid);
        if (!actor.platformAdmin() && ((Number) task.get("created_by")).longValue() != actor.userId()) {
            throw new ApiError(403, "FORBIDDEN", "只能操作本人创建的传输任务");
        }
        check(Set.of("PREFLIGHT", "PENDING_CONFIRM").contains(task.get("state")), 409, "CONFLICT", "当前任务状态不允许修改清单");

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
                repo.upsertTransferObject(UUID.randomUUID(), tid, idx, kind, name, bytes, sha, partSize, partCount);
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
                    var olist = repo.findTransferObjectId(tid, oi.intValue());
                    if (!olist.isEmpty()) objId = olist.get(0);
                }
                repo.upsertPackMember(tid, objId, memberIdx, subset, split, norm, bytes, sha, modality, sampleId, op, oldSha);
            }
        }
        repo.touchTask(tid);
        Integer count = repo.countPackMembers(tid);
        return Map.of("ok", true, "page", page, "manifest_count", count == null ? 0 : count);
    }

    @Transactional
    public Map<String, Object> preflight(Principal actor, long wid, UUID tid) {
        auth.requireWorkspaceRole(actor, wid, "editor");
        var task = repo.lockTask(tid, wid);
        if (!actor.platformAdmin() && ((Number) task.get("created_by")).longValue() != actor.userId()) {
            throw new ApiError(403, "FORBIDDEN", "只能操作本人创建的传输任务");
        }
        long rid = (long) task.get("revision_id");
        String mode = (String) task.get("mode");
        repo.clearPreflightErrors(tid);

        var members = repo.listPackMembersOrdered(tid);
        var objects = repo.listTransferObjects(tid);
        check(!members.isEmpty() && !objects.isEmpty(), "请先提交传输清单与对象列表");

        var existingEntries = repo.listExistingRevisionEntries(rid);
        Map<String, String> existingByKey = new HashMap<>();
        for (var e : existingEntries) {
            existingByKey.put(e.get("subset") + "\0" + e.get("split") + "\0" + e.get("path"), ((String) e.get("sha256")).strip());
        }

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
                    repo.markPackMemberSkip(m.get("id"));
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

        long transferBytes = objects.stream().mapToLong(o -> ((Number) o.get("total_bytes")).longValue()).sum();
        store.checkBudget(transferBytes + totalBytes);

        String nextState = conflicts > 0 ? "CONFLICT" : "TRANSFERRING";
        repo.updateTaskPreflight(tid, nextState, members.size(), transferBytes);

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

    public Map<String, Object> uploadPart(Principal actor, long wid, UUID tid, UUID oid, int partNum,
                                          long offsetStart, int length, String expectedSha, InputStream body) {
        auth.requireWorkspaceRole(actor, wid, "editor");
        // Phase A: short read transaction (no row locks held during request body streaming)
        Map<String, Object> idempotentResp = tx.execute(status -> {
            var task = repo.findTaskCreator(tid, wid);
            if (!actor.platformAdmin() && ((Number) task.get("created_by")).longValue() != actor.userId()) {
                throw new ApiError(403, "FORBIDDEN", "只能上传本人创建的传输任务");
            }
            var obj = repo.findTransferObject(oid, tid);
            String tState = Objects.toString(task.get("state"), "");
            if (!Set.of("TRANSFERRING", "PAUSED").contains(tState)) {
                throw new ApiError(409, "CONFLICT", "当前任务状态不允许上传分块：" + tState);
            }
            int partCount = ((Number) obj.get("part_count")).intValue();
            int partSize = ((Number) obj.get("part_size")).intValue();
            long totalBytes = ((Number) obj.get("total_bytes")).longValue();
            check(partNum >= 1 && partNum <= partCount, "块序号越界：" + partNum);
            long expectedOffset = (long) (partNum - 1) * partSize;
            int expectedLen = (int) Math.min(partSize, totalBytes - expectedOffset);
            check(offsetStart == expectedOffset, "块起始偏移不正确，期望 " + expectedOffset);
            check(length == expectedLen, "块长度不正确，期望 " + expectedLen);

            var existingPart = repo.findTransferPart(oid, partNum);
            if (!existingPart.isEmpty()) {
                String prevSha = ((String) existingPart.get(0).get("sha256")).strip();
                if (prevSha.equalsIgnoreCase(expectedSha)) {
                    long objConfirmed = ((Number) obj.get("confirmed_bytes")).longValue();
                    long taskConfirmed = task.get("confirmed_bytes") instanceof Number n ? n.longValue() : repo.sumTaskConfirmedBytes(tid);
                    return Map.of("part_number", partNum, "sha256", prevSha, "idempotent", true,
                            "object_confirmed_bytes", objConfirmed, "task_confirmed_bytes", taskConfirmed);
                }
                recordError(tid, "PART_UPLOAD", oid, (String) obj.get("display_name"), null, "", partNum,
                        "PART_CONFLICT", "同序号分块摘要与已确认内容冲突，禁止覆盖", false);
                throw new ApiError(409, "PART_CONFLICT", "分块 #" + partNum + " 摘要与已确认内容冲突，禁止覆盖",
                        false, Map.of("part", partNum));
            }
            return null;
        });
        if (idempotentResp != null) {
            return idempotentResp;
        }

        // Phase B: stream part bytes to staging & verify SHA-256 completely outside DB locks
        store.writePart(wid, tid, oid, partNum, body, length, expectedSha);

        // Phase C: short write transaction to re-verify permission/state and commit confirmed part
        return tx.execute(status -> {
            auth.requireWorkspaceRole(actor, wid, "editor");
            var task = repo.lockTask(tid, wid);
            if (!actor.platformAdmin() && ((Number) task.get("created_by")).longValue() != actor.userId()) {
                throw new ApiError(403, "FORBIDDEN", "只能上传本人创建的传输任务");
            }
            String tState = (String) task.get("state");
            if (!Set.of("TRANSFERRING", "PAUSED").contains(tState)) {
                throw new ApiError(409, "CONFLICT", "当前任务状态不允许上传分块：" + tState);
            }
            var obj = repo.lockTransferObject(oid, tid);
            var existingPart = repo.findTransferPart(oid, partNum);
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
            repo.insertTransferPart(oid, partNum, offsetStart, length, expectedSha.toLowerCase(Locale.ROOT));
            long objConfirmed = repo.sumObjectConfirmedBytes(oid);
            repo.updateObjectUploading(oid, objConfirmed);
            long taskConfirmed = repo.sumTaskConfirmedBytes(tid);
            repo.updateTaskTransferring(tid, taskConfirmed);
            return Map.of("part_number", partNum, "sha256", expectedSha.toLowerCase(Locale.ROOT),
                    "idempotent", false, "object_confirmed_bytes", objConfirmed, "task_confirmed_bytes", taskConfirmed);
        });
    }

    public Map<String, Object> listObjectParts(Principal actor, long wid, UUID tid, UUID oid) {
        var task = repo.findTaskCreator(tid, wid);
        Set<String> roles = auth.requireWorkspaceMember(actor, wid);
        if (((Number) task.get("created_by")).longValue() != actor.userId() && !roles.contains("reviewer")) {
            throw new ApiError(403, "FORBIDDEN", "无权查看他人的传输断点");
        }
        var obj = repo.findTransferObject(oid, tid);
        var parts = repo.listTransferParts(oid);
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
    public Map<String, Object> completeObject(Principal actor, long wid, UUID tid, UUID oid) {
        auth.requireWorkspaceRole(actor, wid, "editor");
        var task = repo.lockTask(tid, wid);
        if (!actor.platformAdmin() && ((Number) task.get("created_by")).longValue() != actor.userId()) {
            throw new ApiError(403, "FORBIDDEN", "只能操作本人创建的传输任务");
        }
        var obj = repo.lockTransferObject(oid, tid);
        int totalParts = ((Number) obj.get("part_count")).intValue();
        Set<Integer> confirmed = new HashSet<>(repo.listConfirmedPartNumbers(oid));
        List<Integer> missing = new ArrayList<>();
        for (int i = 1; i <= totalParts; i++) {
            if (!confirmed.contains(i)) missing.add(i);
        }
        if (!missing.isEmpty()) {
            throw new ApiError(422, "MISSING_PARTS", "对象尚有 " + missing.size() + " 个缺失分块",
                    true, Map.of("missing_parts", missing.subList(0, Math.min(50, missing.size()))));
        }
        repo.updateObjectState(oid, "COMPLETE");
        repo.touchTask(tid);
        return Map.of("ok", true, "object_id", oid, "state", "COMPLETE");
    }

    @Transactional
    public Map<String, Object> completeTask(Principal actor, long wid, UUID tid) {
        auth.requireWorkspaceRole(actor, wid, "editor");
        var task = repo.lockTask(tid, wid);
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
        var objs = repo.listTransferObjects(tid);
        for (var o : objs) {
            UUID oid = (UUID) o.get("id");
            int partCount = ((Number) o.get("part_count")).intValue();
            int got = repo.countTransferParts(oid);
            if (got != partCount) {
                throw new ApiError(422, "MISSING_PARTS", "对象 " + o.get("display_name") + " 尚缺分块（" + got + "/" + partCount + "）", true, Map.of("object_id", oid.toString()));
            }
            repo.updateObjectState(oid, "COMPLETE");
        }
        repo.updateTaskUploaded(tid);
        executor.submit(() -> runIngest(wid, tid));
        return Map.of("task_id", tid, "state", "UPLOADED", "status_url", "/api/v2/workspaces/" + wid + "/transfers/" + tid);
    }

    void runIngest(long wid, UUID tid) {
        try {
            Boolean claimed = tx.execute(st -> {
                var rows = repo.lockTaskList(tid, wid);
                if (rows.isEmpty()) return false;
                var t = rows.get(0);
                if (!Set.of("UPLOADED", "VERIFYING").contains(t.get("state"))) return false;
                long creatorId = ((Number) t.get("created_by")).longValue();
                var userRows = repo.findUserAuthStatus(creatorId);
                boolean hasEditor = !userRows.isEmpty()
                        && (Boolean.TRUE.equals(userRows.get(0).get("is_platform_admin"))
                                || auth.rolesInWorkspace(creatorId, wid).contains("editor"));
                if (userRows.isEmpty() || !"ACTIVE".equals(userRows.get(0).get("status"))
                        || Boolean.TRUE.equals(userRows.get(0).get("is_legacy")) || !hasEditor) {
                    repo.updateTaskStateAndError(tid, "PAUSED", "AUTH_REVOKED", "发起人账号或编辑权限已变更，入湖任务已暂停");
                    return false;
                }
                repo.updateTaskState(tid, "VERIFYING");
                return true;
            });
            if (!Boolean.TRUE.equals(claimed)) return;

            var task = repo.findTask(tid);
            long did = (long) task.get("dataset_id");
            long rid = (long) task.get("revision_id");
            long creatorId = ((Number) task.get("created_by")).longValue();
            long expectedGen = ((Number) task.get("expected_generation")).longValue();
            String taskSpecDigest = ((String) task.get("spec_digest")).strip();
            String creatorName = repo.findUsername(creatorId);
            String clientType = (String) task.get("client_type");

            var revRow = repo.findRevisionSpec(rid);
            String specJson = Objects.toString(revRow.get("spec_json"), "{}");
            String revSpecDigest = Objects.toString(revRow.get("spec_digest"), "").strip();
            if (!taskSpecDigest.equals(revSpecDigest)) {
                repo.updateTaskStateAndError(tid, "CONFLICT", "SPEC_CHANGED", "草稿规范快照已变更，请重新拉取规范并规划任务");
                return;
            }

            var objects = repo.listTransferObjects(tid);
            var allMembers = repo.listPackMembersById(tid);
            Map<UUID, List<Map<String, Object>>> membersByObj = new HashMap<>();
            for (var m : allMembers) {
                membersByObj.computeIfAbsent((UUID) m.get("object_id"), k -> new ArrayList<>()).add(m);
            }

            List<PreparedMemberRef> prepared = new ArrayList<>();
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
                repo.updateObjectState(oid, "VERIFIED");
            }

            repo.updateTaskState(tid, "INGESTING");

            tx.executeWithoutResult(status -> {
                var dRow = repo.lockDatasetArchived(did);
                var rRow = repo.lockRevisionState(rid);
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

                var uRows = repo.findUserAuthStatus(creatorId);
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

                long batchId = repo.insertIngestBatch(batchCode, wid, did, rid, tid, creatorId,
                        Objects.toString(task.get("note"), ""), newGen, prepared.size(),
                        totalRowCount, sampleCount, totalStoredBytes, "", taskSpecDigest);

                Map<String, Long> entryIdByPath = new HashMap<>();
                for (var e : repo.listRevisionEntryPaths(rid)) {
                    entryIdByPath.put(e.get("subset") + "\0" + e.get("split") + "\0" + e.get("path"), (long) e.get("id"));
                    entryIdByPath.putIfAbsent((String) e.get("path"), (long) e.get("id"));
                }

                List<Map.Entry<Long, WorkerRunner.SampleLinkRaw>> pendingLinks = new ArrayList<>();
                for (var pm : prepared) {
                    long entryId = "replace".equals(pm.op())
                            ? repo.upsertManifestEntry(rid, pm.stored().assetId(), pm.subset(), pm.split(), pm.path(), pm.modality(), pm.sampleId(), batchId)
                            : repo.insertManifestEntry(rid, pm.stored().assetId(), pm.subset(), pm.split(), pm.path(), pm.modality(), pm.sampleId(), batchId);
                    repo.updatePackMemberAsset(pm.memberId(), pm.stored().assetId());
                    entryIdByPath.put(pm.subset() + "\0" + pm.split() + "\0" + pm.path(), entryId);
                    entryIdByPath.put(pm.path(), entryId);
                    for (var sl : pm.rawLinks()) {
                        pendingLinks.add(Map.entry(entryId, sl));
                    }
                }

                for (var pl : pendingLinks) {
                    long srcId = pl.getKey();
                    var sl = pl.getValue();
                    Long targetId = entryIdByPath.get(sl.ref());
                    if (targetId != null) {
                        var srcEntry = repo.findManifestEntryScope(srcId);
                        repo.insertSampleLink(rid, srcEntry.get("subset"), srcEntry.get("split"), sl.sample_id(), srcId, targetId);
                    } else {
                        throw new ApiError(422, "DANGLING_REFERENCE", "样本引用目标文件不存在：" + sl.ref(),
                                false, Map.of("path", sl.ref()));
                    }
                }

                String newManifestDigest = computeRevisionManifestDigest(rid);
                repo.updateIngestBatchDigest(batchId, newManifestDigest);
                repo.updateRevisionAfterIngest(rid, newGen, newManifestDigest);
                repo.insertContributorUpload(rid, creatorId);
                repo.updateTaskIngested(tid, newManifestDigest);
                audit.recordRaw(wid, did, rid, creatorId, creatorName, clientType,
                        "batch_ingest", "ingest_batch", batchCode, tid, "SUCCESS",
                        "批次 " + batchCode + " 入湖：新增/替换 " + prepared.size() + " 文件，" + totalRowCount + " 行",
                        Map.of("batch_code", batchCode, "generation", newGen, "manifest_digest", newManifestDigest));
            });

            store.cleanupTaskStaging(wid, tid);
        } catch (ApiError e) {
            recordError(tid, "INGEST", null, Objects.toString(e.details.get("path"), ""), null, "", null, e.code, e.getMessage(), e.retryable);
            String errState = (e.status == 409) ? "CONFLICT" : (e.status == 403 ? "PAUSED" : "FAILED");
            repo.updateTaskStateAndError(tid, errState, e.code, e.getMessage());
        } catch (Exception e) {
            recordError(tid, "INGEST", null, "", null, "", null, "INTERNAL_ERROR", "入湖处理失败：" + e.getMessage(), true);
            repo.updateTaskStateAndError(tid, "FAILED", "INTERNAL_ERROR", "入湖处理失败，草稿未受影响");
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

        repo.insertAsset(st.assetId(), wid, st.storageKey(), st.sha256(), st.bytes(), kind);
        if (cas != null) {
            cas.registerAssetInCas(wid, st.assetId(), st.storageKey(), st.sha256());
        }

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
            repo.updateAssetCounts(st.assetId(), res.rows(), res.missing(), res.duplicates());
            if (cas != null && res.rows() > 0) {
                cas.materializeParquetForAsset(wid, st.assetId(), st.storageKey(), st.sha256(), kind, res.rows());
            }
            return new PreparedMemberRef(memberId, st, subset, split, path, modality, sampleId, op,
                    res.rows(), res.missing(), res.duplicates(), Map.of(), links);
        } else {
            Map<String, Object> meta = worker.inspectMedia(rawFile, kind);
            repo.updateAssetMetadata(st.assetId(), worker.toJson(meta));
            return new PreparedMemberRef(memberId, st, subset, split, path, modality, sampleId, op,
                    0, 0, 0, meta, List.of());
        }
    }

    private record PreparedMemberRef(long memberId, StorageService.StoredObject stored, String subset, String split,
                                     String path, String modality, String sampleId, String op,
                                     int rows, int missing, int dup, Map<String, Object> meta,
                                     List<WorkerRunner.SampleLinkRaw> rawLinks) {}

    private void recordError(UUID tid, String stage, UUID oid, String path, Integer line, String field, Integer part,
                             String code, String msg, boolean retryable) {
        repo.insertTransferError(tid, stage, oid, path == null ? "" : path, line, field == null ? "" : field, part, code, msg, retryable);
    }

    public String computeRevisionManifestDigest(long revisionId) {
        var rows = repo.listManifestDigestRows(revisionId);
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
    public Map<String, Object> transitionTask(Principal actor, long wid, UUID tid, String action) {
        Set<String> roles = auth.requireWorkspaceMember(actor, wid);
        var task = repo.lockTask(tid, wid);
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
            repo.updateTaskState(tid, "PAUSED");
        } else if ("resume".equals(action)) {
            if (!Set.of("PAUSED", "FAILED").contains(state)) {
                throw new ApiError(409, "CONFLICT", "当前状态不可恢复：" + state);
            }
            repo.resumeTask(tid);
        } else if ("cancel".equals(action)) {
            if ("INGESTED".equals(state)) {
                return getReceipt(actor, wid, tid);
            }
            if ("INGESTING".equals(state)) {
                throw new ApiError(409, "CONFLICT", "任务已进入最终登记事务，无法取消");
            }
            repo.updateTaskState(tid, "CANCELLED");
            audit.record(wid, (long) task.get("dataset_id"), (long) task.get("revision_id"), actor,
                    "transfer_cancel", "upload_task", tid.toString(), tid, "SUCCESS", "取消任务 " + task.get("code"), Map.of());
        }
        return getTaskDetail(actor, wid, tid);
    }

    public List<Map<String, Object>> listTasks(Principal actor, long wid) {
        Set<String> roles = auth.requireWorkspaceMember(actor, wid);
        return repo.listTasks(wid, roles.contains("reviewer"), actor.userId());
    }

    public Map<String, Object> listTasksPaged(Principal actor, long wid, int page, int pageSize) {
        Set<String> roles = auth.requireWorkspaceMember(actor, wid);
        boolean all = roles.contains("reviewer");
        int safeSize = PageResult.clampPageSize(pageSize, 10, 100);
        long total = repo.countTasks(wid, all, actor.userId());
        int totalPages = PageResult.totalPages(total, safeSize);
        int safePage = Math.min(PageResult.clampPage(page), totalPages);
        int offset = (safePage - 1) * safeSize;
        var items = repo.listTasksPaged(wid, all, actor.userId(), safeSize, offset);
        return PageResult.of(items, total, safePage, safeSize);
    }

    public Map<String, Object> getTaskDetail(Principal actor, long wid, UUID tid) {
        var task = repo.findTaskDetail(tid, wid);
        Set<String> roles = auth.requireWorkspaceMember(actor, wid);
        if (((Number) task.get("created_by")).longValue() != actor.userId() && !roles.contains("reviewer")) {
            throw new ApiError(403, "FORBIDDEN", "无权查看他人的传输任务");
        }
        var objects = repo.listTransferObjects(tid);
        var batches = repo.findIngestBatchesByTask(tid);
        var out = new LinkedHashMap<String, Object>();
        out.put("task", task);
        out.put("objects", objects);
        out.put("receipt", batches.isEmpty() ? null : batches.get(0));
        return out;
    }

    public Map<String, Object> getReceipt(Principal actor, long wid, UUID tid) {
        var task = repo.findTaskCreator(tid, wid);
        Set<String> roles = auth.requireWorkspaceMember(actor, wid);
        if (((Number) task.get("created_by")).longValue() != actor.userId() && !roles.contains("reviewer")) {
            throw new ApiError(403, "FORBIDDEN", "无权查看该批次回执");
        }
        return repo.findIngestBatchByTask(tid);
    }

    public List<Map<String, Object>> getErrors(Principal actor, long wid, UUID tid) {
        var task = repo.findTaskCreator(tid, wid);
        Set<String> roles = auth.requireWorkspaceMember(actor, wid);
        if (((Number) task.get("created_by")).longValue() != actor.userId() && !roles.contains("reviewer")) {
            throw new ApiError(403, "FORBIDDEN", "无权查看该任务错误报告");
        }
        return repo.listTransferErrors(tid);
    }

    @Scheduled(fixedDelay = 600_000)
    public void scheduledCleanup() {
        try {
            repo.expireStaleTasks();
            Instant cutoff = Instant.now().minus(Duration.ofHours(cancelGcHours));
            store.cleanupExpiredStaging(cutoff);
        } catch (Exception ignored) {
        }
    }
}
