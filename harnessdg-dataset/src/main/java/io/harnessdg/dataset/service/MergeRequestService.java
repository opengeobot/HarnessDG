package io.harnessdg.dataset.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.harnessdg.auth.service.AuthService;
import io.harnessdg.common.exception.ApiError;
import io.harnessdg.common.model.Principal;
import io.harnessdg.common.service.AuditService;
import io.harnessdg.common.service.CasService;
import io.harnessdg.common.service.StorageService;
import io.harnessdg.common.service.WorkerRunner;
import io.harnessdg.common.spi.StructuredRowReader;
import io.harnessdg.dataset.repository.BranchAndMrRepository;
import io.harnessdg.dataset.repository.DatasetRepository;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import static io.harnessdg.common.exception.ApiError.check;

/**
 * File-level 3-way Merge Request engine (PRD §35.2 & §35.3):
 * - Auto-merges only single-sided changes and identical two-sided edits.
 * - Escalates delete/modify, same-path diff-content, and multi-LCA to CONFLICT (never silent target_wins).
 * - Invalidates approval whenever source head, target head, candidate digest, policy, overrides, or quality report changes.
 * - Uses TransactionTemplate so concurrent OUTDATED transitions commit cleanly before returning HTTP 409.
 */
@Service
public class MergeRequestService {
    public record ManifestFile(String subset, String split, String path, UUID assetId,
                               String sha256, long bytes, String modality, String sampleId) {
        public String key() {
            return subset + "/" + split + "/" + path;
        }
    }

    public record LcaResult(Long lcaId, boolean multiLca, List<Long> candidates) {}

    public record ConflictItem(String key, String kind, String message,
                               String baseSha, String sourceSha, String targetSha) {}

    public record ThreeWayResult(
            Map<String, ManifestFile> candidate,
            List<ConflictItem> conflicts,
            Map<String, Object> diffSummary,
            List<Map<String, Object>> resolutionLog
    ) {}

    private final BranchAndMrRepository repo;
    private final DatasetRepository datasetRepo;
    private final AuthService auth;
    private final AuditService audit;
    private final CasService cas;
    private final QualityGateService qualityGate;
    private final TransferService transfers;
    private final StructuredRowReader rowReader;
    private final StorageService store;
    private final WorkerRunner worker;
    private final TransactionTemplate tx;
    private final ObjectMapper mapper;

    @Value("${dg.governance.admin-bypass-sod:true}")
    boolean adminBypassSod = true;

    public MergeRequestService(BranchAndMrRepository repo, DatasetRepository datasetRepo, AuthService auth,
                               AuditService audit, CasService cas, QualityGateService qualityGate,
                               TransferService transfers, StructuredRowReader rowReader,
                               StorageService store, WorkerRunner worker,
                               TransactionTemplate tx, ObjectMapper mapper) {
        this.repo = repo;
        this.datasetRepo = datasetRepo;
        this.auth = auth;
        this.audit = audit;
        this.cas = cas;
        this.qualityGate = qualityGate;
        this.transfers = transfers;
        this.rowReader = rowReader;
        this.store = store;
        this.worker = worker;
        this.tx = tx;
        this.mapper = mapper;
    }

    // ---- Pure unit-testable 3-way helpers ----

    public static LcaResult findLca(Map<Long, List<Long>> parentGraph, Long sourceRevId, Long targetRevId) {
        if (sourceRevId == null || targetRevId == null) {
            return new LcaResult(null, false, List.of());
        }
        if (sourceRevId.equals(targetRevId)) {
            return new LcaResult(sourceRevId, false, List.of(sourceRevId));
        }
        Set<Long> srcAnc = ancestors(parentGraph, sourceRevId);
        Set<Long> tgtAnc = ancestors(parentGraph, targetRevId);
        Set<Long> common = new LinkedHashSet<>(srcAnc);
        common.retainAll(tgtAnc);
        if (common.isEmpty()) {
            return new LcaResult(null, false, List.of());
        }
        // Maximal common ancestors: none of them is a strict ancestor of another common ancestor
        List<Long> maximal = new ArrayList<>();
        for (Long c : common) {
            boolean dominated = false;
            for (Long other : common) {
                if (!c.equals(other) && ancestors(parentGraph, other).contains(c)) {
                    dominated = true;
                    break;
                }
            }
            if (!dominated) maximal.add(c);
        }
        if (maximal.size() > 1) {
            Collections.sort(maximal);
            return new LcaResult(null, true, maximal);
        }
        return new LcaResult(maximal.get(0), false, maximal);
    }

    private static Set<Long> ancestors(Map<Long, List<Long>> parentGraph, Long start) {
        Set<Long> visited = new LinkedHashSet<>();
        Deque<Long> stack = new ArrayDeque<>();
        stack.push(start);
        while (!stack.isEmpty()) {
            Long cur = stack.pop();
            if (!visited.add(cur)) continue;
            for (Long p : parentGraph.getOrDefault(cur, List.of())) {
                if (!visited.contains(p)) stack.push(p);
            }
        }
        return visited;
    }

    public static ThreeWayResult threeWayMergeFiles(
            Map<String, ManifestFile> base,
            Map<String, ManifestFile> source,
            Map<String, ManifestFile> target,
            boolean multiLca,
            Map<String, String> overrides
    ) {
        Map<String, ManifestFile> candidate = new TreeMap<>();
        List<ConflictItem> conflicts = new ArrayList<>();
        List<Map<String, Object>> resolutionLog = new ArrayList<>();
        Map<String, String> safeOverrides = overrides == null ? Map.of() : overrides;

        int added = 0, replaced = 0, removed = 0;
        Set<String> allKeys = new TreeSet<>();
        allKeys.addAll(base.keySet());
        allKeys.addAll(source.keySet());
        allKeys.addAll(target.keySet());

        if (multiLca && !safeOverrides.containsKey("__lca__")) {
            conflicts.add(new ConflictItem("__lca__", "MULTI_LCA",
                    "检测到多重公共祖先（LCA 不唯一），请人工核验并显式选择覆盖策略", "", "", ""));
        }

        for (String key : allKeys) {
            ManifestFile b = base.get(key);
            ManifestFile s = source.get(key);
            ManifestFile t = target.get(key);
            String bSha = shaOf(b);
            String sSha = shaOf(s);
            String tSha = shaOf(t);

            String override = safeOverrides.get(key);
            if (override != null && !override.isBlank()) {
                String choice = override.strip().toLowerCase(Locale.ROOT);
                switch (choice) {
                    case "source" -> {
                        if (s != null) {
                            candidate.put(key, s);
                            if (t == null) added++; else if (!Objects.equals(sSha, tSha)) replaced++;
                        } else if (t != null) {
                            removed++;
                        }
                    }
                    case "target" -> {
                        if (t != null) candidate.put(key, t);
                    }
                    case "delete" -> {
                        if (t != null) removed++;
                    }
                    default -> throw new ApiError(422, "INVALID_OVERRIDE", "不支持的冲突覆写选项：" + choice);
                }
                resolutionLog.add(Map.of("key", key, "resolution", choice, "source_sha", sSha, "target_sha", tSha));
                continue;
            }

            if (Objects.equals(sSha, tSha)) {
                // Both sides agree (both deleted or identical content)
                if (s != null) candidate.put(key, s);
            } else if (Objects.equals(bSha, tSha)) {
                // Only source changed
                if (s != null) {
                    candidate.put(key, s);
                    if (t == null) added++; else replaced++;
                } else {
                    removed++;
                }
            } else if (Objects.equals(bSha, sSha)) {
                // Only target changed
                if (t != null) candidate.put(key, t);
            } else if (s == null && t != null) {
                conflicts.add(new ConflictItem(key, "DELETE_MODIFY_CONFLICT",
                        "源分支已删除此文件，但目标分支已修改，禁止静默丢弃", bSha, "", tSha));
            } else if (s != null && t == null) {
                conflicts.add(new ConflictItem(key, "DELETE_MODIFY_CONFLICT",
                        "目标分支已删除此文件，但源分支已修改，禁止静默丢弃", bSha, sSha, ""));
            } else {
                conflicts.add(new ConflictItem(key, "SAME_PATH_DIFF_CONTENT",
                        "源分支与目标分支均修改了该路径且内容不同，需人工裁决", bSha, sSha, tSha));
            }
        }

        Map<String, Object> diff = new LinkedHashMap<>();
        diff.put("added", added);
        diff.put("replaced", replaced);
        diff.put("removed", removed);
        diff.put("conflict_count", conflicts.size());
        diff.put("total_candidate_files", candidate.size());
        return new ThreeWayResult(candidate, conflicts, diff, resolutionLog);
    }

    private static String shaOf(ManifestFile f) {
        return f == null ? "" : f.sha256().strip().toLowerCase(Locale.ROOT);
    }

    public static String computeCandidateDigest(Map<String, ManifestFile> candidate) {
        StringBuilder sb = new StringBuilder();
        candidate.forEach((k, f) -> sb.append(k).append('|').append(f.sha256().strip())
                .append('|').append(f.bytes()).append('|').append(f.sampleId()).append('\n'));
        return sha256Hex(sb.toString());
    }

    public static String computeApprovalDigest(long srcRevId, Long tgtBaseRevId, String candidateDigest,
                                               String policyJson, String overridesJson, String qualityDigest) {
        return sha256Hex(srcRevId + "|" + (tgtBaseRevId == null ? 0L : tgtBaseRevId)
                + "|" + safe(candidateDigest) + "|" + safe(policyJson)
                + "|" + safe(overridesJson) + "|" + safe(qualityDigest));
    }

    // ---- Service endpoints ----

    @Transactional
    @SuppressWarnings("unchecked")
    public Map<String, Object> createMergeRequest(Principal actor, long wid, long did, Map<String, Object> body) {
        auth.requireWorkspaceRole(actor, wid, "editor");
        repo.lockDataset(wid, did);
        long srcBranchId = requireLong(body, "source_branch_id");
        long tgtBranchId = body.get("target_branch_id") instanceof Number n
                ? n.longValue()
                : ((Number) repo.findDefaultBranch(did).get("id")).longValue();
        String title = Objects.toString(body.get("title"), "").strip();
        String desc = Objects.toString(body.get("description"), "").strip();
        Map<String, Object> reqPolicy = body.get("merge_policy") instanceof Map<?, ?> mp
                ? new LinkedHashMap<>((Map<String, Object>) mp) : Map.of();
        return createInternal(wid, did, srcBranchId, tgtBranchId, title, desc, actor.userId(),
                "user:" + actor.username(), actor, reqPolicy);
    }

    /** Called by isolated external contribution service (created_by = null, zero admin borrowing). */
    @Transactional
    public Map<String, Object> createMergeRequestFromContrib(long wid, long did, long srcBranchId, long tgtBranchId,
                                                             String title, String description, String actorLabel) {
        repo.lockDataset(wid, did);
        return createInternal(wid, did, srcBranchId, tgtBranchId, title, description, null, actorLabel, null, Map.of());
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> createInternal(long wid, long did, long srcBranchId, long tgtBranchId,
                                               String title, String desc, Long createdBy, String actorLabel,
                                               Principal actor, Map<String, Object> reqPolicy) {
        check(srcBranchId != tgtBranchId, "源分支与目标分支不能相同");
        var srcBranch = repo.findBranch(did, srcBranchId);
        var tgtBranch = repo.findBranch(did, tgtBranchId);
        Long srcRevId = asLong(srcBranch.get("head_revision_id"));
        if (srcRevId == null) {
            throw new ApiError(422, "EMPTY_SOURCE_BRANCH", "源分支尚无已发布修订，无法创建合并请求");
        }
        Long tgtBaseRevId = asLong(tgtBranch.get("head_revision_id"));
        Map<String, Object> mergedPolicy = new LinkedHashMap<>(parseObjectMap(tgtBranch.get("merge_policy_json")));
        if (reqPolicy != null && !reqPolicy.isEmpty()) mergedPolicy.putAll(reqPolicy);
        String policyJson = toJson(mergedPolicy);

        var graph = repo.loadParentGraphForDataset(did);
        LcaResult lca = findLca(graph, srcRevId, tgtBaseRevId);

        Map<String, ManifestFile> baseMap = lca.lcaId() == null ? Map.of() : loadManifestMap(lca.lcaId());
        Map<String, ManifestFile> srcMap = loadManifestMap(srcRevId);
        Map<String, ManifestFile> tgtMap = tgtBaseRevId == null ? Map.of() : loadManifestMap(tgtBaseRevId);

        ThreeWayResult res = threeWayMergeFiles(baseMap, srcMap, tgtMap, lca.multiLca(), Map.of());
        Map<String, ManifestFile> finalCandidate = new TreeMap<>(res.candidate());
        List<ConflictItem> finalConflicts = new ArrayList<>();
        List<Map<String, Object>> finalResLog = new ArrayList<>(res.resolutionLog());
        String mergeStrategy = "FILE_THREE_WAY";

        boolean rowMergeEnabled = Boolean.TRUE.equals(mergedPolicy.get("row_merge_enabled"));
        String pk = Objects.toString(mergedPolicy.get("primary_key"), "").strip();
        if (rowMergeEnabled && !pk.isEmpty() && !lca.multiLca()) {
            String cStrat = Objects.toString(mergedPolicy.get("conflict_strategy"), "").strip();
            String tsField = Objects.toString(mergedPolicy.get("timestamp_field"), "").strip();
            Map<String, String> fOverrides = mergedPolicy.get("field_overrides") instanceof Map<?, ?> fo
                    ? toStringMap(fo) : Map.of();
            var rmPolicy = new RowLevelMergeEngine.RowMergePolicy(pk, cStrat, tsField, fOverrides);
            for (ConflictItem ci : res.conflicts()) {
                ManifestFile sFile = srcMap.get(ci.key());
                ManifestFile tFile = tgtMap.get(ci.key());
                if ("SAME_PATH_DIFF_CONTENT".equals(ci.kind()) && sFile != null && tFile != null
                        && Set.of("csv", "json", "jsonl", "parquet").contains(sFile.modality().toLowerCase(Locale.ROOT))
                        && Set.of("csv", "json", "jsonl", "parquet").contains(tFile.modality().toLowerCase(Locale.ROOT))) {
                    ManifestFile bFile = baseMap.get(ci.key());
                    var bRows = bFile == null ? List.<Map<String, Object>>of() : rowReader.readAssetAllRows(bFile.assetId());
                    var sRows = rowReader.readAssetAllRows(sFile.assetId());
                    var tRows = rowReader.readAssetAllRows(tFile.assetId());
                    var rmRes = RowLevelMergeEngine.merge(bRows, sRows, tRows, rmPolicy);
                    if (rmRes.hasConflicts()) {
                        for (var rc : rmRes.conflicts()) {
                            finalConflicts.add(new ConflictItem(ci.key(), rc.kind(), rc.message(), ci.baseSha(), ci.sourceSha(), ci.targetSha()));
                        }
                    } else {
                        byte[] mergedCsv = renderMergedCsv(rmRes.columns(), rmRes.mergedRows());
                        StorageService.StoredObject stored = store.storeDirect(wid, new ByteArrayInputStream(mergedCsv), mergedCsv.length);
                        Path rawPath = store.resolveVerified(stored.storageKey(), stored.sha256());
                        datasetRepo.insertAsset(stored.assetId(), wid, stored.storageKey(), stored.sha256(), stored.bytes(), "csv");
                        cas.registerAssetInCas(wid, stored.assetId(), stored.storageKey(), stored.sha256());
                        var inspected = worker.inspectStructuredAndStageRows(stored.assetId(), rawPath, "csv", "{}", "", null);
                        datasetRepo.updateAssetCounts(stored.assetId(), inspected.rows(), inspected.missing(), inspected.duplicates());
                        if (inspected.rows() > 0) {
                            cas.materializeParquetForAsset(wid, stored.assetId(), stored.storageKey(), stored.sha256(), "csv", inspected.rows());
                        }
                        finalCandidate.put(ci.key(), new ManifestFile(sFile.subset(), sFile.split(), sFile.path(),
                                stored.assetId(), stored.sha256(), stored.bytes(), "csv", sFile.sampleId()));
                        finalResLog.addAll(rmRes.auditSamples());
                        mergeStrategy = "ROW_LEVEL_PK";
                    }
                } else {
                    finalConflicts.add(ci);
                }
            }
        } else {
            finalConflicts.addAll(res.conflicts());
        }

        Map<String, Object> diffSummary = new LinkedHashMap<>(res.diffSummary());
        diffSummary.put("conflict_count", finalConflicts.size());
        diffSummary.put("total_candidate_files", finalCandidate.size());
        diffSummary.put("merge_strategy", mergeStrategy);

        String candidateDigest = computeCandidateDigest(finalCandidate);
        var qrOpt = repo.findLatestQualityReport(srcRevId);
        Long qrId = qrOpt.map(m -> asLong(m.get("id"))).orElse(null);
        String qrDigest = qrOpt.map(m -> Objects.toString(m.get("report_digest"), "").strip()).orElse("");
        String state = !finalConflicts.isEmpty() ? "CONFLICT"
                : (qrOpt.map(m -> "BLOCKED".equals(m.get("gate_status"))).orElse(false) ? "BLOCKED" : "READY");

        String finalTitle = title.isEmpty() ? ("合并 " + srcBranch.get("name") + " -> " + tgtBranch.get("name")) : title;
        long mrId = repo.insertMergeRequest(wid, did, srcBranchId, tgtBranchId, srcRevId, tgtBaseRevId, lca.lcaId(),
                finalTitle, desc, state, policyJson,
                toJson(serializeCandidate(finalCandidate)), candidateDigest,
                toJson(diffSummary), toJson(finalConflicts),
                "{}", toJson(finalResLog), qrId, qrDigest, createdBy, actorLabel);
        if (!"FILE_THREE_WAY".equals(mergeStrategy)) {
            repo.updateMergeStrategy(mrId, mergeStrategy);
        }
        audit.record(wid, did, srcRevId, actor, "mr_create", "merge_request", String.valueOf(mrId),
                null, "SUCCESS", finalTitle + " [" + state + "/" + mergeStrategy + "]",
                Map.of("conflicts", finalConflicts.size(), "candidate_digest", candidateDigest));
        return repo.findMergeRequest(did, mrId);
    }

    public List<Map<String, Object>> listMergeRequests(Principal actor, long wid, long did, String state) {
        auth.requireWorkspaceMember(actor, wid);
        repo.findDataset(wid, did);
        return repo.listMergeRequests(did, state);
    }

    public Map<String, Object> getMergeRequest(Principal actor, long wid, long did, long mrId) {
        auth.requireWorkspaceMember(actor, wid);
        repo.findDataset(wid, did);
        var mr = repo.findMergeRequest(did, mrId);
        String state = String.valueOf(mr.get("state"));
        if (!Set.of("MERGED", "CLOSED").contains(state)) {
            boolean moved = !Objects.equals(asLong(mr.get("source_revision_id")), asLong(mr.get("current_source_head")))
                    || !Objects.equals(asLong(mr.get("target_base_rev_id")), asLong(mr.get("current_target_head")));
            if (moved && !"OUTDATED".equals(state)) {
                tx.executeWithoutResult(st -> repo.markMrOutdated(mrId));
                mr = repo.findMergeRequest(did, mrId);
            }
        }
        return mr;
    }

    @Transactional
    public Map<String, Object> refreshMergeRequest(Principal actor, long wid, long did, long mrId) {
        auth.requireWorkspaceRole(actor, wid, "editor", "reviewer");
        repo.lockDataset(wid, did);
        var mr = repo.lockMergeRequest(did, mrId);
        String oldState = String.valueOf(mr.get("state"));
        check(!Set.of("MERGED", "CLOSED").contains(oldState), 409, "CONFLICT", "已合入或已关闭的 MR 不可刷新");

        long srcBranchId = asLong(mr.get("source_branch_id"));
        long tgtBranchId = asLong(mr.get("target_branch_id"));
        Long newSrcRev = asLong(repo.findBranch(did, srcBranchId).get("head_revision_id"));
        Long newTgtHead = asLong(repo.findBranch(did, tgtBranchId).get("head_revision_id"));
        if (newSrcRev == null) {
            throw new ApiError(422, "EMPTY_SOURCE_BRANCH", "源分支尚无已发布修订");
        }
        Map<String, String> overrides = parseStringMap(mr.get("overrides_json"));
        var graph = repo.loadParentGraphForDataset(did);
        LcaResult lca = findLca(graph, newSrcRev, newTgtHead);
        ThreeWayResult res = threeWayMergeFiles(
                lca.lcaId() == null ? Map.of() : loadManifestMap(lca.lcaId()),
                loadManifestMap(newSrcRev),
                newTgtHead == null ? Map.of() : loadManifestMap(newTgtHead),
                lca.multiLca(), overrides);
        String candidateDigest = computeCandidateDigest(res.candidate());
        var qrOpt = repo.findLatestQualityReport(newSrcRev);
        Long qrId = qrOpt.map(m -> asLong(m.get("id"))).orElse(null);
        String qrDigest = qrOpt.map(m -> Objects.toString(m.get("report_digest"), "").strip()).orElse("");
        String newState = !res.conflicts().isEmpty() ? "CONFLICT"
                : (qrOpt.map(m -> "BLOCKED".equals(m.get("gate_status"))).orElse(false) ? "BLOCKED" : "READY");
        boolean changed = !candidateDigest.equals(safe(mr.get("candidate_digest")))
                || !Objects.equals(newSrcRev, asLong(mr.get("source_revision_id")))
                || !Objects.equals(newTgtHead, asLong(mr.get("target_base_rev_id")))
                || !qrDigest.equals(safe(mr.get("quality_report_digest")));

        repo.updateMergeRequestSnapshot(mrId, newSrcRev, newTgtHead, lca.lcaId(), newState,
                toJson(serializeCandidate(res.candidate())), candidateDigest,
                toJson(res.diffSummary()), toJson(res.conflicts()),
                toJson(overrides), toJson(res.resolutionLog()), qrId, qrDigest, changed);
        return repo.findMergeRequest(did, mrId);
    }

    @Transactional
    public Map<String, Object> overrideConflicts(Principal actor, long wid, long did, long mrId, Map<String, Object> body) {
        auth.requireWorkspaceRole(actor, wid, "editor", "reviewer");
        repo.lockDataset(wid, did);
        var mr = repo.lockMergeRequest(did, mrId);
        check(!Set.of("MERGED", "CLOSED").contains(String.valueOf(mr.get("state"))), 409, "CONFLICT", "已结束的 MR 不可修改冲突裁决");

        Map<String, String> overrides = new LinkedHashMap<>(parseStringMap(mr.get("overrides_json")));
        if (body.get("overrides") instanceof Map<?, ?> incoming) {
            incoming.forEach((k, v) -> overrides.put(String.valueOf(k), String.valueOf(v)));
        }
        long srcRevId = asLong(mr.get("source_revision_id"));
        Long tgtBaseRevId = asLong(mr.get("target_base_rev_id"));
        var graph = repo.loadParentGraphForDataset(did);
        LcaResult lca = findLca(graph, srcRevId, tgtBaseRevId);
        ThreeWayResult res = threeWayMergeFiles(
                lca.lcaId() == null ? Map.of() : loadManifestMap(lca.lcaId()),
                loadManifestMap(srcRevId),
                tgtBaseRevId == null ? Map.of() : loadManifestMap(tgtBaseRevId),
                lca.multiLca(), overrides);
        String candidateDigest = computeCandidateDigest(res.candidate());
        String newState = res.conflicts().isEmpty() ? "READY" : "CONFLICT";
        var qrOpt = repo.findLatestQualityReport(srcRevId);
        Long qrId = qrOpt.map(m -> asLong(m.get("id"))).orElse(null);
        String qrDigest = qrOpt.map(m -> Objects.toString(m.get("report_digest"), "").strip()).orElse("");

        // Any override change ALWAYS invalidates previous approval per PRD §35.3
        repo.updateMergeRequestSnapshot(mrId, srcRevId, tgtBaseRevId, lca.lcaId(), newState,
                toJson(serializeCandidate(res.candidate())), candidateDigest,
                toJson(res.diffSummary()), toJson(res.conflicts()),
                toJson(overrides), toJson(res.resolutionLog()), qrId, qrDigest, true);
        audit.record(wid, did, srcRevId, actor, "mr_override", "merge_request", String.valueOf(mrId),
                null, "SUCCESS", "overrides=" + overrides.size() + " state=" + newState, Map.of("overrides", overrides));
        return repo.findMergeRequest(did, mrId);
    }

    @Transactional
    public Map<String, Object> approveMergeRequest(Principal actor, long wid, long did, long mrId) {
        auth.requireWorkspaceRole(actor, wid, "reviewer");
        repo.lockDataset(wid, did);
        var mr = repo.lockMergeRequest(did, mrId);
        String state = String.valueOf(mr.get("state"));
        check("READY".equals(state), 409, "MR_NOT_READY", "当前 MR 状态为 " + state + "，仅 READY 可批准");

        long srcRevId = asLong(mr.get("source_revision_id"));
        Long createdBy = asLong(mr.get("created_by"));
        boolean enforceSod = !actor.platformAdmin() || !adminBypassSod;
        if (enforceSod) {
            if (createdBy != null && createdBy.equals(actor.userId())) {
                throw new ApiError(403, "SELF_REVIEW_FORBIDDEN", "职责分离：禁止批准本人发起的合并请求");
            }
            if (repo.countSelfWritesOnRevision(srcRevId, actor.userId()) > 0) {
                throw new ApiError(403, "SELF_REVIEW_FORBIDDEN", "职责分离：禁止批准本人参与编写的源修订");
            }
        }
        String approvedDigest = computeApprovalDigest(
                srcRevId,
                asLong(mr.get("target_base_rev_id")),
                safe(mr.get("candidate_digest")),
                safe(mr.get("merge_policy_json")),
                safe(mr.get("overrides_json")),
                safe(mr.get("quality_report_digest"))
        );
        repo.approveMr(mrId, actor.userId(), approvedDigest);
        audit.record(wid, did, srcRevId, actor, "mr_approve", "merge_request", String.valueOf(mrId),
                null, "SUCCESS", "approved_digest=" + approvedDigest.substring(0, 12), Map.of());
        return repo.findMergeRequest(did, mrId);
    }

    public Map<String, Object> mergeMergeRequest(Principal actor, long wid, long did, long mrId) {
        // Explicit TransactionTemplate so OUTDATED status commits cleanly before returning HTTP 409
        Map<String, Object> outcome = tx.execute(st -> {
            auth.requireWorkspaceRole(actor, wid, "editor", "reviewer");
            repo.lockDataset(wid, did);
            var mr = repo.lockMergeRequest(did, mrId);
            String state = String.valueOf(mr.get("state"));
            if ("MERGED".equals(state)) {
                return Map.of("_conflict", "MR_ALREADY_MERGED", "_msg", "合并请求已完成合入");
            }
            if (!"READY".equals(state)) {
                return Map.of("_conflict", "MR_NOT_READY", "_msg", "当前 MR 状态为 " + state + "，无法合入");
            }
            long srcBranchId = asLong(mr.get("source_branch_id"));
            long tgtBranchId = asLong(mr.get("target_branch_id"));
            var srcBranch = repo.findBranch(did, srcBranchId);
            var tgtBranch = repo.findBranch(did, tgtBranchId);

            long srcRevId = asLong(mr.get("source_revision_id"));
            Long tgtBaseRevId = asLong(mr.get("target_base_rev_id"));
            Long curSrcHead = asLong(srcBranch.get("head_revision_id"));
            Long curTgtHead = asLong(tgtBranch.get("head_revision_id"));

            if (!Objects.equals(srcRevId, curSrcHead) || !Objects.equals(tgtBaseRevId, curTgtHead)) {
                repo.markMrOutdated(mrId);
                return Map.of("_conflict", "MR_OUTDATED", "_msg", "源或目标分支头已变更，旧审批已自动失效，请刷新 MR 后重新审校");
            }

            boolean isProtected = Boolean.TRUE.equals(tgtBranch.get("is_protected"));
            if (isProtected) {
                Long approvedBy = asLong(mr.get("approved_by"));
                String storedApprovedDigest = safe(mr.get("approved_candidate_digest"));
                String currentDigest = computeApprovalDigest(
                        srcRevId, tgtBaseRevId,
                        safe(mr.get("candidate_digest")),
                        safe(mr.get("merge_policy_json")),
                        safe(mr.get("overrides_json")),
                        safe(mr.get("quality_report_digest"))
                );
                if (approvedBy == null || !currentDigest.equals(storedApprovedDigest)) {
                    repo.markMrOutdated(mrId);
                    return Map.of("_conflict", "APPROVAL_INVALIDATED", "_msg", "保护分支要求有效的当前候选审批，旧审批缺失或已失效");
                }
            }

            List<Map<String, Object>> candidateRaw = parseListMap(mr.get("candidate_manifest_json"));
            for (var item : candidateRaw) {
                cas.assertNotCorrupt(wid, safe(item.get("sha256")));
            }

            var srcRev = repo.findRevision(did, srcRevId);
            var metaRev = tgtBaseRevId != null ? repo.findRevision(did, tgtBaseRevId) : srcRev;
            int nextNum = repo.maxRevisionNumber(did) + 1;
            String title = Objects.toString(mr.get("title"), "合并 v" + srcRev.get("number"));
            long newRevId = repo.createMergedRevision(
                    did, tgtBranchId, tgtBaseRevId, srcRevId, nextNum, title,
                    "MR #" + mrId + " 合入", "",
                    Objects.toString(metaRev.get("spec_snapshot"), "{}"),
                    safe(metaRev.get("spec_digest")), "",
                    actor.userId());

            for (var item : candidateRaw) {
                repo.insertManifestEntryDirect(
                        newRevId,
                        UUID.fromString(String.valueOf(item.get("asset_id"))),
                        String.valueOf(item.get("subset")),
                        String.valueOf(item.get("split")),
                        String.valueOf(item.get("path")),
                        String.valueOf(item.get("modality")),
                        Objects.toString(item.get("sample_id"), "")
                );
            }

            // Rebuild matching sample_link rows so query and downloadable asset stay consistent
            if (tgtBaseRevId != null) {
                repo.copyMatchingSampleLinks(tgtBaseRevId, newRevId);
            }

            // Evaluate & freeze quality gate on merged revision
            qualityGate.evaluateAndFreezeForPublish(actor, wid, did, newRevId);
            String manifestDigest = transfers.computeRevisionManifestDigest(newRevId);
            String commitDigest = DatasetService.computeCommitDigest(did, nextNum, tgtBaseRevId, manifestDigest,
                    safe(metaRev.get("spec_digest")), title);
            repo.publishRevisionDirect(newRevId, manifestDigest, commitDigest, actor.userId());

            int moved = repo.updateBranchHeadCas(tgtBranchId, tgtBaseRevId, newRevId);
            if (moved != 1) {
                throw new ApiError(409, "CONCURRENT_HEAD_MOVED", "目标分支头已并发变更，请刷新 MR 后重试");
            }
            if (Boolean.TRUE.equals(tgtBranch.get("is_default"))) {
                repo.setDefaultRevision(did, newRevId);
                datasetRepo.propagateUpstreamStale(wid, did);
            }
            repo.markMrMerged(mrId, actor.userId(), newRevId);
            audit.record(wid, did, newRevId, actor, "mr_merge", "merge_request", String.valueOf(mrId),
                    null, "SUCCESS", title + " -> v" + nextNum,
                    Map.of("merged_revision_id", newRevId, "commit_digest", commitDigest));
            return repo.findMergeRequest(did, mrId);
        });

        if (outcome != null && outcome.containsKey("_conflict")) {
            throw new ApiError(409, String.valueOf(outcome.get("_conflict")), String.valueOf(outcome.get("_msg")));
        }
        return outcome;
    }

    private Map<String, ManifestFile> loadManifestMap(long revId) {
        Map<String, ManifestFile> out = new TreeMap<>();
        for (var r : repo.listManifestForMerge(revId)) {
            ManifestFile mf = new ManifestFile(
                    String.valueOf(r.get("subset")),
                    String.valueOf(r.get("split")),
                    String.valueOf(r.get("path")),
                    (UUID) r.get("asset_id"),
                    safe(r.get("sha256")),
                    ((Number) r.get("bytes")).longValue(),
                    String.valueOf(r.get("modality")),
                    Objects.toString(r.get("sample_id"), "")
            );
            out.put(mf.key(), mf);
        }
        return out;
    }

    private List<Map<String, Object>> serializeCandidate(Map<String, ManifestFile> candidate) {
        List<Map<String, Object>> list = new ArrayList<>();
        for (var f : candidate.values()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("subset", f.subset());
            m.put("split", f.split());
            m.put("path", f.path());
            m.put("asset_id", f.assetId().toString());
            m.put("sha256", f.sha256());
            m.put("bytes", f.bytes());
            m.put("modality", f.modality());
            m.put("sample_id", f.sampleId());
            list.add(m);
        }
        return list;
    }

    private Map<String, String> parseStringMap(Object raw) {
        if (raw == null) return Map.of();
        try {
            return mapper.readValue(raw.toString(), new TypeReference<>() {});
        } catch (Exception e) {
            return Map.of();
        }
    }

    private Map<String, Object> parseObjectMap(Object raw) {
        if (raw == null) return Map.of();
        try {
            return mapper.readValue(raw.toString(), new TypeReference<>() {});
        } catch (Exception e) {
            return Map.of();
        }
    }

    private static Map<String, String> toStringMap(Map<?, ?> raw) {
        Map<String, String> out = new LinkedHashMap<>();
        raw.forEach((k, v) -> out.put(String.valueOf(k), String.valueOf(v)));
        return out;
    }

    private static byte[] renderMergedCsv(List<String> cols, List<Map<String, Object>> rows) {
        StringBuilder sb = new StringBuilder();
        sb.append(String.join(",", cols.stream().map(MergeRequestService::csvEsc).toList())).append('\n');
        for (var r : rows) {
            List<String> vals = new ArrayList<>(cols.size());
            for (String c : cols) {
                Object v = r.get(c);
                vals.add(csvEsc(v == null ? "" : String.valueOf(v)));
            }
            sb.append(String.join(",", vals)).append('\n');
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static String csvEsc(String s) {
        if (s.contains(",") || s.contains("\"") || s.contains("\n") || s.contains("\r")) {
            return "\"" + s.replace("\"", "\"\"") + "\"";
        }
        return s;
    }

    private List<Map<String, Object>> parseListMap(Object raw) {
        if (raw == null) return List.of();
        try {
            return mapper.readValue(raw.toString(), new TypeReference<>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private String toJson(Object obj) {
        try { return mapper.writeValueAsString(obj); } catch (Exception e) { return "[]"; }
    }

    private static Long asLong(Object v) {
        return v instanceof Number n ? n.longValue() : null;
    }

    private static long requireLong(Map<String, Object> body, String key) {
        Object v = body.get(key);
        check(v instanceof Number, "缺少有效参数：" + key);
        return ((Number) v).longValue();
    }

    private static String safe(Object o) {
        return o == null ? "" : o.toString().strip();
    }

    private static String sha256Hex(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
