package io.harnessdg.dataset.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.harnessdg.auth.service.AuthService;
import io.harnessdg.common.exception.ApiError;
import io.harnessdg.common.model.Principal;
import io.harnessdg.common.service.AuditService;
import io.harnessdg.common.service.CasService;
import io.harnessdg.common.spi.StructuredRowReader;
import io.harnessdg.dataset.repository.BranchAndMrRepository;
import io.harnessdg.dataset.repository.DatasetRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import static io.harnessdg.common.exception.ApiError.check;

@Service
public class BranchService {
    private final BranchAndMrRepository repo;
    private final DatasetRepository datasetRepo;
    private final AuthService auth;
    private final AuditService audit;
    private final CasService cas;
    private final QualityGateService qualityGate;
    private final TransferService transfers;
    private final DatasetService datasets;
    private final StructuredRowReader rowReader;
    private final ObjectMapper mapper;

    public BranchService(BranchAndMrRepository repo, DatasetRepository datasetRepo, AuthService auth,
                         AuditService audit, CasService cas, QualityGateService qualityGate,
                         TransferService transfers, DatasetService datasets,
                         StructuredRowReader rowReader, ObjectMapper mapper) {
        this.repo = repo;
        this.datasetRepo = datasetRepo;
        this.auth = auth;
        this.audit = audit;
        this.cas = cas;
        this.qualityGate = qualityGate;
        this.transfers = transfers;
        this.datasets = datasets;
        this.rowReader = rowReader;
        this.mapper = mapper;
    }

    public List<Map<String, Object>> listBranches(Principal actor, long wid, long did) {
        Set<String> roles = auth.requireWorkspaceMember(actor, wid);
        repo.findDataset(wid, did);
        boolean includeContrib = roles.contains("editor") || roles.contains("reviewer") || actor.platformAdmin();
        return repo.listBranches(did, includeContrib);
    }

    @Transactional
    public Map<String, Object> createBranch(Principal actor, long wid, long did, Map<String, Object> body) {
        auth.requireWorkspaceRole(actor, wid, "editor");
        repo.lockDataset(wid, did);
        String name = Objects.toString(body.get("name"), "").strip();
        check(name.matches("[a-zA-Z0-9][a-zA-Z0-9._/-]{0,120}") && !name.contains(".."),
                "分支名称格式无效（允许字母、数字、点、下划线、短横线、斜杠）");
        check(!name.startsWith("contrib/"), 403, "FORBIDDEN", "contrib/ 前缀分支仅限外部投稿服务创建");
        if (repo.findBranchByName(did, name).isPresent()) {
            throw new ApiError(409, "BRANCH_EXISTS", "分支已存在：" + name);
        }

        Long fromRevId = null;
        if (body.get("from_revision_id") instanceof Number n) {
            fromRevId = n.longValue();
        } else if (body.get("from_branch") instanceof String fb && !fb.isBlank()) {
            var srcBranch = repo.findBranchByName(did, fb.strip())
                    .orElseThrow(() -> new ApiError(404, "NOT_FOUND", "源分支不存在：" + fb));
            fromRevId = srcBranch.get("head_revision_id") instanceof Number hn ? hn.longValue() : null;
        } else {
            var main = repo.findDefaultBranch(did);
            fromRevId = main.get("head_revision_id") instanceof Number hn ? hn.longValue() : null;
        }

        boolean isProtected = Boolean.TRUE.equals(body.get("is_protected"));
        boolean createDraft = body.get("create_draft") == null || Boolean.TRUE.equals(body.get("create_draft"));
        String policyJson = toJson(body.getOrDefault("merge_policy", Map.of()));
        long bid = repo.insertBranch(did, name, fromRevId, false, isProtected, false, policyJson, actor.userId());

        Long draftRid = null;
        if (createDraft && fromRevId != null) {
            var srcRev = repo.findRevision(did, fromRevId);
            if ("WITHDRAWN".equals(srcRev.get("state"))) {
                throw new ApiError(409, "CONFLICT", "已撤回版本不能作为分支派生源");
            }
            int nextNum = repo.maxRevisionNumber(did) + 1;
            String title = Objects.toString(body.get("title"), "");
            draftRid = repo.createDraftRevisionOnBranch(did, bid, fromRevId, nextNum, title, "从分支创建草稿 " + name, actor.userId());
            auth.recordContributor(draftRid, actor.userId(), "create_branch");
        }

        audit.record(wid, did, draftRid, actor, "branch_create", "dataset_branch", String.valueOf(bid),
                null, "SUCCESS", name + (fromRevId != null ? " (from rev " + fromRevId + ")" : ""),
                Map.of("is_protected", isProtected));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", bid);
        out.put("dataset_id", did);
        out.put("name", name);
        out.put("head_revision_id", fromRevId);
        out.put("draft_revision_id", draftRid);
        out.put("is_default", false);
        out.put("is_protected", isProtected);
        return out;
    }

    public List<Map<String, Object>> listBranchRevisions(Principal actor, long wid, long did, long bid) {
        Set<String> roles = auth.requireWorkspaceMember(actor, wid);
        repo.findDataset(wid, did);
        var branch = repo.findBranch(did, bid);
        boolean showWorking = roles.contains("editor") || roles.contains("reviewer") || actor.platformAdmin();
        if (Boolean.TRUE.equals(branch.get("is_contrib")) && !showWorking) {
            throw new ApiError(403, "FORBIDDEN", "无权查看隔离投稿分支");
        }
        return repo.listBranchRevisions(did, bid, showWorking);
    }

    @Transactional
    public Map<String, Object> updateProtection(Principal actor, long wid, long did, long bid, Map<String, Object> body) {
        auth.requireWorkspaceRole(actor, wid, "reviewer", "workspace_admin");
        repo.lockDataset(wid, did);
        var branch = repo.findBranch(did, bid);
        boolean isProtected = body.get("is_protected") == null
                ? Boolean.TRUE.equals(branch.get("is_protected"))
                : Boolean.TRUE.equals(body.get("is_protected"));
        String policyJson = body.get("merge_policy") != null
                ? toJson(body.get("merge_policy"))
                : Objects.toString(branch.get("merge_policy_json"), "{}");
        repo.updateBranchProtection(did, bid, isProtected, policyJson);
        audit.record(wid, did, null, actor, "branch_protection_update", "dataset_branch", String.valueOf(bid),
                null, "SUCCESS", branch.get("name") + " protected=" + isProtected, Map.of());
        return Map.of("id", bid, "is_protected", isProtected, "name", branch.get("name"));
    }

    @Transactional
    public Map<String, Object> fastPublish(Principal actor, long wid, long did, long bid, long rid) {
        auth.requireWorkspaceRole(actor, wid, "editor");
        repo.lockDataset(wid, did);
        var branch = repo.findBranch(did, bid);
        if (Boolean.TRUE.equals(branch.get("is_protected"))) {
            throw new ApiError(403, "PROTECTED_BRANCH_REQUIRES_MR",
                    "保护分支禁止直接快速发布，请通过提交审核或合并请求 (MR) 合入");
        }
        var rev = repo.findRevision(did, rid);
        if (((Number) rev.get("branch_id")).longValue() != bid) {
            throw new ApiError(409, "CONFLICT", "修订不属于指定分支");
        }
        if (!Set.of("DRAFT", "REVIEW").contains(String.valueOf(rev.get("state")))) {
            throw new ApiError(409, "CONFLICT", "仅草稿或待审修订可执行快速发布");
        }
        var files = datasetRepo.listManifest(rid, "", "", "");
        check(!files.isEmpty(), "至少添加一个文件");
        for (var f : files) {
            cas.assertNotCorrupt(wid, Objects.toString(f.get("sha256"), "").strip());
        }
        qualityGate.evaluateAndFreezeForPublish(actor, wid, did, rid);
        String manifestDigest = transfers.computeRevisionManifestDigest(rid);
        Long parentRid = rev.get("parent_revision_id") instanceof Number n ? n.longValue() : null;
        int num = ((Number) rev.get("number")).intValue();
        String commitDigest = DatasetService.computeCommitDigest(did, num, parentRid, manifestDigest,
                Objects.toString(rev.get("spec_digest"), ""), Objects.toString(rev.get("title"), ""));
        Long expectedHead = branch.get("head_revision_id") instanceof Number n ? n.longValue() : null;
        repo.publishRevisionDirect(rid, manifestDigest, commitDigest, actor.userId());
        int moved = repo.updateBranchHeadCas(bid, expectedHead, rid);
        if (moved != 1) {
            throw new ApiError(409, "CONCURRENT_HEAD_MOVED", "分支头已并发变更，请刷新后重试");
        }
        if (Boolean.TRUE.equals(branch.get("is_default"))) {
            repo.setDefaultRevision(did, rid);
            datasetRepo.propagateUpstreamStale(wid, did);
        }
        audit.record(wid, did, rid, actor, "branch_fast_publish", "dataset_branch", String.valueOf(bid),
                null, "SUCCESS", branch.get("name") + " -> v" + num,
                Map.of("manifest_digest", manifestDigest, "commit_digest", commitDigest));
        return Map.of("ok", true, "branch_id", bid, "revision_id", rid, "number", num,
                "state", "PUBLISHED", "manifest_digest", manifestDigest, "commit_digest", commitDigest);
    }

    public List<Map<String, Object>> listTags(Principal actor, long wid, long did) {
        auth.requireWorkspaceMember(actor, wid);
        repo.findDataset(wid, did);
        return repo.listTags(did);
    }

    @Transactional
    public Map<String, Object> createTag(Principal actor, long wid, long did, Map<String, Object> body) {
        auth.requireWorkspaceRole(actor, wid, "editor", "reviewer");
        repo.lockDataset(wid, did);
        String name = Objects.toString(body.get("name"), "").strip();
        check(name.matches("[a-zA-Z0-9][a-zA-Z0-9._-]{0,120}"), "标签名称格式无效");
        check(body.get("revision_id") instanceof Number, "缺少 revision_id");
        long revId = ((Number) body.get("revision_id")).longValue();
        String note = Objects.toString(body.get("note"), "").strip();
        if (repo.findTagByName(did, name).isPresent()) {
            throw new ApiError(409, "TAG_IMMUTABLE", "标签已存在且不可移动：" + name);
        }
        var rev = repo.findRevision(did, revId);
        if (!"PUBLISHED".equals(String.valueOf(rev.get("state")))) {
            throw new ApiError(409, "CONFLICT", "仅已发布修订可创建不可变标签");
        }
        long id = repo.insertTag(did, name, revId, note, actor.userId());
        audit.record(wid, did, revId, actor, "tag_create", "dataset_tag", String.valueOf(id),
                null, "SUCCESS", name + " -> v" + rev.get("number"), Map.of());
        return Map.of("id", id, "dataset_id", did, "name", name, "revision_id", revId,
                "revision_number", rev.get("number"), "commit_digest", rev.get("commit_digest"));
    }

    public Map<String, Object> resolveTag(Principal actor, long wid, long did, String tagName) {
        auth.requireWorkspaceMember(actor, wid);
        repo.findDataset(wid, did);
        var tag = repo.findTagByName(did, tagName)
                .orElseThrow(() -> new ApiError(404, "NOT_FOUND", "标签不存在：" + tagName));
        if (Boolean.TRUE.equals(tag.get("archived"))) {
            throw new ApiError(409, "DATASET_ARCHIVED", "数据集已归档，禁止通过标签读取");
        }
        if ("WITHDRAWN".equals(String.valueOf(tag.get("revision_state")))) {
            throw new ApiError(409, "REVISION_WITHDRAWN", "标签指向的修订已撤回，拒绝读取：" + tagName);
        }
        return tag;
    }

    public Map<String, Object> getMultiHopLineage(Principal actor, long wid, long did, int depth) {
        auth.requireWorkspaceMember(actor, wid);
        repo.findDataset(wid, did);
        int safeDepth = Math.max(1, Math.min(10, depth));
        var upstream = repo.listMultiHopUpstream(wid, did, safeDepth);
        var downstream = repo.listMultiHopDownstream(wid, did, safeDepth);
        boolean withdrawnBlocked = upstream.stream()
                .anyMatch(r -> ((Number) r.get("hop")).intValue() == 1 && Boolean.TRUE.equals(r.get("is_withdrawn")));
        return Map.of(
                "dataset_id", did,
                "depth", safeDepth,
                "upstream_withdrawn_blocked", withdrawnBlocked,
                "upstream", upstream,
                "downstream", downstream
        );
    }

    public Map<String, Object> streamBatches(Principal actor, long wid, long did, String ref, Map<String, Object> body) {
        Set<String> roles = auth.requireWorkspaceMember(actor, wid);
        if (!datasets.canSeeDrafts(roles) && !roles.contains("reader")) {
            throw new ApiError(403, "FORBIDDEN", "当前角色无权读取业务数据集");
        }
        auth.assertDatasetAcl(actor, wid, did, "READ");
        datasets.assertNoWithdrawnDirectUpstream(wid, did);
        var ds = repo.findDataset(wid, did);
        if (Boolean.TRUE.equals(ds.get("archived"))) {
            throw new ApiError(409, "DATASET_ARCHIVED", "数据集已归档");
        }
        boolean showWorking = datasets.canSeeDrafts(roles);
        Map<String, Object> rev = resolveRef(did, ref, showWorking);
        long rid = ((Number) rev.get("id")).longValue();
        for (var f : datasetRepo.listManifest(rid, "", "", "")) {
            cas.assertNotCorrupt(wid, Objects.toString(f.get("sha256"), "").strip());
        }

        int numShards = body.get("num_shards") instanceof Number n ? Math.max(1, n.intValue()) : 1;
        int shardId = body.get("shard_id") instanceof Number n ? n.intValue() : 0;
        check(shardId >= 0 && shardId < numShards, "shard_id 越界");
        int cursor = body.get("cursor") instanceof Number n ? Math.max(0, n.intValue()) : 0;
        int batchSize = body.get("batch_size") instanceof Number n ? Math.max(1, Math.min(2000, n.intValue())) : 256;
        long seed = body.get("seed") instanceof Number n ? n.longValue() : 0L;
        int epoch = body.get("epoch") instanceof Number n ? n.intValue() : 0;

        List<Map<String, Object>> shardRows = new ArrayList<>();
        long[] idx = {0L};
        rowReader.streamRevisionRows(rid, 500, jsonLine -> {
            long cur = idx[0]++;
            if (cur % numShards == shardId) {
                try {
                    shardRows.add(mapper.readValue(jsonLine, new TypeReference<>() {}));
                } catch (Exception ignored) {}
            }
        });
        if (seed != 0L || epoch != 0) {
            Collections.shuffle(shardRows, new Random(seed ^ (epoch * 0x9E3779B97F4A7C15L) ^ (shardId * 31L)));
        }
        int totalShardRows = shardRows.size();
        int end = Math.min(totalShardRows, cursor + batchSize);
        List<Map<String, Object>> slice = cursor >= totalShardRows ? List.of() : shardRows.subList(cursor, end);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("dataset_id", did);
        out.put("revision_id", rid);
        out.put("number", rev.get("number"));
        out.put("commit_digest", Objects.toString(rev.get("commit_digest"), "").strip());
        out.put("manifest_digest", Objects.toString(rev.get("manifest_digest"), "").strip());
        out.put("spec_digest", Objects.toString(rev.get("spec_digest"), "").strip());
        out.put("rule_version", QualityGateService.RULE_VERSION);
        out.put("shard_id", shardId);
        out.put("num_shards", numShards);
        out.put("cursor", cursor);
        out.put("next_cursor", end);
        out.put("total_shard_rows", totalShardRows);
        out.put("has_more", end < totalShardRows);
        out.put("rows", slice);
        return out;
    }

    private Map<String, Object> resolveRef(long did, String rawRef, boolean showWorking) {
        String ref = rawRef == null ? "" : rawRef.strip();
        if (ref.isEmpty() || "main".equals(ref)) {
            var main = repo.findDefaultBranch(did);
            Long hid = main.get("head_revision_id") instanceof Number n ? n.longValue() : null;
            if (hid == null) throw new ApiError(404, "NOT_FOUND", "默认分支暂无已发布版本");
            return repo.findRevision(did, hid);
        }
        // Tag lookup
        var tagOpt = repo.findTagByName(did, ref);
        if (tagOpt.isPresent()) {
            var tag = tagOpt.get();
            if ("WITHDRAWN".equals(String.valueOf(tag.get("revision_state")))) {
                throw new ApiError(409, "REVISION_WITHDRAWN", "标签指向的修订已撤回：" + ref);
            }
            return repo.findRevision(did, ((Number) tag.get("revision_id")).longValue());
        }
        // Branch lookup
        var brOpt = repo.findBranchByName(did, ref);
        if (brOpt.isPresent()) {
            var br = brOpt.get();
            if (Boolean.TRUE.equals(br.get("is_contrib")) && !showWorking) {
                throw new ApiError(403, "FORBIDDEN", "无权读取隔离投稿分支");
            }
            Long hid = br.get("head_revision_id") instanceof Number n ? n.longValue() : null;
            if (hid == null) throw new ApiError(404, "NOT_FOUND", "分支暂无已发布版本：" + ref);
            return repo.findRevision(did, hid);
        }
        // v<N> version number
        if (ref.matches("v\\d+")) {
            int num = Integer.parseInt(ref.substring(1));
            var main = repo.findDefaultBranch(did);
            for (var r : repo.listBranchRevisions(did, ((Number) main.get("id")).longValue(), showWorking)) {
                if (((Number) r.get("number")).intValue() == num) {
                    if ("WITHDRAWN".equals(String.valueOf(r.get("state")))) {
                        throw new ApiError(409, "REVISION_WITHDRAWN", "修订已撤回：" + ref);
                    }
                    return repo.findRevision(did, ((Number) r.get("id")).longValue());
                }
            }
        }
        // numeric revision id
        if (ref.matches("\\d+")) {
            var rev = repo.findRevision(did, Long.parseLong(ref));
            if ("WITHDRAWN".equals(String.valueOf(rev.get("state")))) {
                throw new ApiError(409, "REVISION_WITHDRAWN", "修订已撤回：" + ref);
            }
            if (!showWorking && !"PUBLISHED".equals(String.valueOf(rev.get("state")))) {
                throw new ApiError(403, "FORBIDDEN", "无权读取未发布修订");
            }
            return rev;
        }
        throw new ApiError(404, "NOT_FOUND", "无法解析引用：" + ref);
    }

    private String toJson(Object o) {
        try { return mapper.writeValueAsString(o); } catch (Exception e) { return "{}"; }
    }
}
