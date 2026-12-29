package io.harnessdg.dataset.service;

import io.harnessdg.auth.service.AuthService;
import io.harnessdg.common.exception.ApiError;
import io.harnessdg.common.model.Card;
import io.harnessdg.common.model.PageResult;
import io.harnessdg.common.model.Principal;
import io.harnessdg.common.service.AuditService;
import io.harnessdg.common.service.CasService;
import io.harnessdg.common.service.LocalLakeStore;
import io.harnessdg.common.service.StorageService;
import io.harnessdg.common.service.WorkerRunner;
import io.harnessdg.common.spi.StructuredRowReader;
import io.harnessdg.dataset.repository.DatasetRepository;
import io.harnessdg.dictionary.service.DictionaryService;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;
import static io.harnessdg.common.exception.ApiError.check;

@Service
public class DatasetService {
    private final DatasetRepository repo;
    private final AuthService auth;
    private final AuditService audit;
    private final DictionaryService dicts;
    private final StorageService store;
    private final WorkerRunner worker;
    private final TransferService transfers;
    private final StructuredRowReader rowReader;
    private final CasService cas;
    private final QualityGateService qualityGate;

    @Value("${dg.governance.admin-bypass-sod:true}")
    boolean adminBypassSod = true;

    public DatasetService(DatasetRepository repo, AuthService auth, AuditService audit, DictionaryService dicts,
                          StorageService store, WorkerRunner worker, TransferService transfers,
                          StructuredRowReader rowReader, CasService cas, QualityGateService qualityGate) {
        this.repo = repo;
        this.auth = auth;
        this.audit = audit;
        this.dicts = dicts;
        this.store = store;
        this.worker = worker;
        this.transfers = transfers;
        this.rowReader = rowReader;
        this.cas = cas;
        this.qualityGate = qualityGate;
    }

    public record DownloadAsset(String path, String sha256, long bytes, Path resolvedPath) {}

    public boolean canSeeDrafts(Set<String> roles) {
        return roles.contains("editor") || roles.contains("reviewer");
    }

    public Map<String, Object> suggestSlug(Principal actor, long wid, String category) {
        auth.requireWorkspaceMember(actor, wid);
        return Map.of("slug", generateUniqueSlug(wid, category));
    }

    public List<Map<String, Object>> listDatasets(Principal actor, long wid, String q, String modality, String state, String sort) {
        return listDatasets(actor, wid, q, modality, state, sort, "", "", "", "");
    }

    private String resolveOrder(String sort) {
        return switch (sort == null ? "" : sort) {
            case "title", "名称排序" -> "latest.title ASC, latest.dataset_id DESC";
            case "rows", "行数最多" -> "latest.rows DESC, latest.updated_at DESC";
            default -> "latest.updated_at DESC, latest.dataset_id DESC";
        };
    }

    public List<Map<String, Object>> listDatasets(Principal actor, long wid, String q, String modality, String state, String sort,
                                                  String category, String tag, String datasetKind, String masterDomain) {
        Set<String> roles = auth.requireWorkspaceMember(actor, wid);
        if (!canSeeDrafts(roles) && !roles.contains("reader")) {
            return List.of();
        }
        boolean showWorking = canSeeDrafts(roles);
        String kw = "%" + (q == null ? "" : q.strip().toLowerCase(Locale.ROOT)) + "%";
        return repo.listDatasets(
                wid, showWorking, kw,
                modality == null ? "" : modality.strip(),
                state == null ? "" : state.strip(),
                category == null ? "" : category.strip(),
                tag == null ? "" : tag.strip().toLowerCase(Locale.ROOT),
                datasetKind == null ? "" : datasetKind.strip().toUpperCase(Locale.ROOT),
                masterDomain == null ? "" : masterDomain.strip(),
                resolveOrder(sort)
        );
    }

    public Map<String, Object> listDatasetsPaged(Principal actor, long wid, String q, String modality, String state, String sort,
                                                 String category, String tag, String datasetKind, String masterDomain,
                                                 int page, int pageSize) {
        Set<String> roles = auth.requireWorkspaceMember(actor, wid);
        int safeSize = PageResult.clampPageSize(pageSize, 10, 100);
        if (!canSeeDrafts(roles) && !roles.contains("reader")) {
            var empty = PageResult.of(List.of(), 0L, 1, safeSize);
            empty.put("counts", Map.of("ALL", 0L, "DRAFT", 0L, "REVIEW", 0L, "PUBLISHED", 0L, "ARCHIVED", 0L));
            empty.put("facets", Map.of("tags", List.of()));
            return empty;
        }
        boolean showWorking = canSeeDrafts(roles);
        String kw = "%" + (q == null ? "" : q.strip().toLowerCase(Locale.ROOT)) + "%";
        String mod = modality == null ? "" : modality.strip();
        String st = state == null ? "" : state.strip();
        String cat = category == null ? "" : category.strip();
        String tg = tag == null ? "" : tag.strip().toLowerCase(Locale.ROOT);
        String kind = datasetKind == null ? "" : datasetKind.strip().toUpperCase(Locale.ROOT);
        String domain = masterDomain == null ? "" : masterDomain.strip();
        long total = repo.countDatasets(wid, showWorking, kw, mod, st, cat, tg, kind, domain);
        int totalPages = PageResult.totalPages(total, safeSize);
        int safePage = Math.min(PageResult.clampPage(page), totalPages);
        int offset = (safePage - 1) * safeSize;
        var items = repo.listDatasetsPage(wid, showWorking, kw, mod, st, cat, tg, kind, domain, resolveOrder(sort), safeSize, offset);
        var out = PageResult.of(items, total, safePage, safeSize);
        out.put("counts", repo.countDatasetStates(wid, showWorking));
        out.put("facets", Map.of("tags", repo.listDistinctTags(wid, showWorking)));
        return out;
    }

    public String generateUniqueSlug(long wid, String category) {
        String wsCode = repo.findWorkspaceCode(wid);
        String ns = (wsCode == null ? "ds" : wsCode.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_-]", ""));
        if (ns.isEmpty() || !Character.isLetterOrDigit(ns.charAt(0))) ns = "ws" + wid;
        if (ns.length() > 32) ns = ns.substring(0, 32);
        String datePart = java.time.LocalDate.now(java.time.ZoneOffset.UTC)
                .format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE);
        for (int attempt = 0; attempt < 20; attempt++) {
            String rand = UUID.randomUUID().toString().replace("-", "").substring(0, 6);
            String candidate = ns + "/ds-" + datePart + "-" + rand;
            if (repo.countSlug(wid, candidate) == 0) return candidate;
        }
        return ns + "/ds-" + datePart + "-" + Long.toString(System.nanoTime(), 36);
    }

    @Transactional
    public Map<String, Object> createDataset(Principal actor, long wid, Card card, Long schemaVersionId) {
        return createDataset(actor, wid, card, schemaVersionId, "RAW", "", "");
    }

    @Transactional
    public Map<String, Object> createDataset(Principal actor, long wid, Card card, Long schemaVersionId,
                                             String datasetKind, String masterDomain, String entityKeyField) {
        auth.requireWorkspaceRole(actor, wid, "editor");
        String slug = (card.slug() == null || card.slug().isBlank()) ? generateUniqueSlug(wid, card.category()) : card.slug();
        check(slug.matches("[a-z0-9][a-z0-9_-]{0,39}/[a-z0-9][a-z0-9_-]{0,54}"),
                "标识格式为 team/name，使用小写字母、数字、短横线或下划线");
        String kind = (datasetKind == null || datasetKind.isBlank()) ? "RAW" : datasetKind.strip().toUpperCase(Locale.ROOT);
        check(Set.of("RAW", "DERIVED", "MASTER_DATA").contains(kind), "数据集形态无效");
        String domain = Card.clean(masterDomain, 64);
        String entityKey = Card.clean(entityKeyField, 64);
        long did = repo.insertDataset(wid, slug, actor.displayName(), actor.userId(), kind, domain, entityKey);

        String specJson = "{}";
        String specDigest = "";
        Long verifiedSvId = null;
        if (schemaVersionId != null) {
            repo.verifyPublishedSchemaVersion(schemaVersionId, wid);
            var snap = dicts.buildSpecSnapshot(schemaVersionId);
            specDigest = dicts.digestSnapshot(snap);
            specJson = worker.toJson(snap);
            verifiedSvId = schemaVersionId;
        }

        long rid = repo.insertInitialRevision(did, mainBranchId(did, actor.userId()),
                card.title(), card.modality(), card.category(), card.task(),
                card.summary(), card.readmeMd(), card.source(), card.license(), card.tags(),
                verifiedSvId, specJson, specDigest,
                computeCommitDigest(did, 1, null, "", specDigest, card.title()), actor.userId());
        auth.recordContributor(rid, actor.userId(), "create");
        audit.record(wid, did, rid, actor, "create", "dataset", String.valueOf(did),
                null, "SUCCESS", slug + " · " + kind,
                Map.of("schema_version_id", verifiedSvId == null ? 0 : verifiedSvId, "dataset_kind", kind, "category", card.category()));
        return Map.of("id", did, "slug", slug, "revision_id", rid, "number", 1, "generation", 1,
                "dataset_kind", kind, "master_domain", domain);
    }

    private long mainBranchId(long did, long actorId) {
        try {
            return ((Number) repo.findDefaultBranch(did).get("id")).longValue();
        } catch (Exception ignored) {
            return repo.insertBranch(did, "main", null, true, true, false, "{}", actorId);
        }
    }

    public static String computeCommitDigest(long did, int number, Long parentRevisionId,
                                             String manifestDigest, String specDigest, String title) {
        try {
            String raw = "v3.0|" + did + "|" + number + "|" + (parentRevisionId == null ? 0L : parentRevisionId)
                    + "|" + (manifestDigest == null ? "" : manifestDigest.strip())
                    + "|" + (specDigest == null ? "" : specDigest.strip())
                    + "|" + (title == null ? "" : title);
            byte[] d = MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(d);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public void assertNoWithdrawnDirectUpstream(long wid, long did) {
        if (repo.countWithdrawnDirectUpstreams(wid, did) > 0) {
            throw new ApiError(409, "UPSTREAM_WITHDRAWN",
                    "上游源版本已撤回，下游数据读取已实时阻断，请重跑治理任务更新上游引用");
        }
    }

    public Map<String, Object> getDataset(Principal actor, long wid, long did) {
        Set<String> roles = auth.requireWorkspaceMember(actor, wid);
        if (!canSeeDrafts(roles) && !roles.contains("reader")) {
            throw new ApiError(403, "FORBIDDEN", "当前角色无权查看业务数据集");
        }
        auth.assertDatasetAcl(actor, wid, did, "READ");
        boolean showWorking = canSeeDrafts(roles);
        var ds = repo.findDataset(did, wid);
        if ((boolean) ds.get("archived") && !showWorking) {
            throw new ApiError(404, "NOT_FOUND", "找不到该资源或没有访问权限");
        }
        var versions = repo.listDatasetVersions(did, showWorking);
        if (versions.isEmpty()) throw new ApiError(404, "NOT_FOUND", "未找到可见版本");
        var out = new LinkedHashMap<String, Object>();
        out.put("dataset", ds);
        out.put("versions", versions);
        return out;
    }

    public Map<String, Object> getRevisionDetail(Principal actor, long wid, long did, long rid) {
        Set<String> roles = auth.requireWorkspaceMember(actor, wid);
        if (!canSeeDrafts(roles) && !roles.contains("reader")) {
            throw new ApiError(403, "FORBIDDEN", "当前角色无权查看业务数据集");
        }
        auth.assertDatasetAcl(actor, wid, did, "READ");
        boolean showWorking = canSeeDrafts(roles);
        var card = repo.findCatalogRevision(rid, did, wid, showWorking);
        var versions = repo.listBriefVersions(did, wid, showWorking);
        var files = listManifest(rid, "", "", "");
        var blockers = computeBlockers(card, files);
        var batches = repo.listBatches(rid);
        var out = new LinkedHashMap<String, Object>();
        out.put("card", card);
        out.put("versions", versions);
        out.put("files", files);
        out.put("blockers", blockers);
        out.put("batches", batches);
        out.put("lineage", getDatasetLineage(wid, did));
        return out;
    }

    public Map<String, Object> getSpec(Principal actor, long wid, long did, long rid) {
        Set<String> roles = auth.requireWorkspaceMember(actor, wid);
        return repo.findRevisionSpec(rid, did, wid, canSeeDrafts(roles));
    }

    public Map<String, Object> getManifest(Principal actor, long wid, long did, long rid,
                                           String subset, String split, String path, boolean includeRelated) {
        Set<String> roles = auth.requireWorkspaceMember(actor, wid);
        auth.assertDatasetAcl(actor, wid, did, "READ");
        var rev = repo.findRevisionManifestMeta(rid, did, wid, canSeeDrafts(roles));
        var files = listManifest(rid, subset, split, path);
        List<Map<String, Object>> related = List.of();
        if (includeRelated && !files.isEmpty()) {
            related = repo.listRelatedEntries(rid, subset, split);
        }
        var out = new LinkedHashMap<String, Object>();
        out.put("revision", rev);
        out.put("files", files);
        out.put("related", related);
        return out;
    }

    public Map<String, Object> getDatasetLineage(long wid, long did) {
        return Map.of(
                "dataset_id", did,
                "upstream", repo.listUpstreamLineage(wid, did),
                "downstream", repo.listDownstreamLineage(wid, did)
        );
    }

    public List<Map<String, Object>> listManifest(long rid, String subset, String split, String pathPrefix) {
        return repo.listManifest(rid, subset, split, pathPrefix);
    }

    public List<String> computeBlockers(Map<String, Object> card, List<Map<String, Object>> files) {
        List<String> missing = new ArrayList<>();
        if (files.isEmpty()) missing.add("至少添加一个文件");
        boolean allowDup = false;
        Object snap = card.get("spec_snapshot");
        if (snap != null && snap.toString().contains("\"allow_duplicate_files\":true")) {
            allowDup = true;
        }
        if (!allowDup && files.stream().map(f -> ((String) f.get("sha256")).strip()).distinct().count() < files.size()) {
            missing.add("移除内容相同的重复文件");
        }
        if (Objects.toString(card.get("task"), "").isBlank()) missing.add("填写任务");
        if (Objects.toString(card.get("summary"), "").isBlank()) missing.add("填写简介及用途");
        if (Objects.toString(card.get("source"), "").isBlank()) missing.add("填写数据来源");
        if (Objects.toString(card.get("license"), "").isBlank()) missing.add("填写授权条件");
        return missing;
    }

    @Transactional
    public Map<String, Object> updateCard(Principal actor, long wid, long did, long rid, Card card, Long expectedGen, String changeSummary) {
        auth.requireWorkspaceRole(actor, wid, "editor");
        var rev = lockRevision(wid, did, rid, "DRAFT");
        long curGen = ((Number) rev.get("generation")).longValue();
        if (expectedGen != null && expectedGen != curGen) {
            throw new ApiError(409, "GENERATION_CONFLICT", "草稿代次已变化（当前 " + curGen + "），请刷新",
                    false, Map.of("current_generation", curGen));
        }
        check(card.slug() == null || card.slug().isBlank() || card.slug().equals(rev.get("slug")), "数据集标识不可变更");
        long newGen = curGen + 1;
        String summaryNote = changeSummary == null ? Objects.toString(rev.get("change_summary"), "") : Card.clean(changeSummary, 500);
        String readmeVal = card.readmeMd().isEmpty() ? Objects.toString(rev.get("readme_md"), "") : card.readmeMd();
        repo.updateRevisionCard(rid, card.title(), card.modality(), card.category(), card.task(), card.summary(),
                readmeVal, card.source(), card.license(), card.tags(), summaryNote, newGen);
        auth.recordContributor(rid, actor.userId(), "edit");
        audit.record(wid, did, rid, actor, "edit", "revision", String.valueOf(rid),
                null, "SUCCESS", card.title(), Map.of("generation", newGen));
        return Map.of("ok", true, "generation", newGen);
    }

    @Transactional
    public Map<String, Object> updateReadme(Principal actor, long wid, long did, long rid, String readmeMd, Long expectedGen) {
        auth.requireWorkspaceRole(actor, wid, "editor");
        var rev = lockRevision(wid, did, rid, "DRAFT");
        long curGen = ((Number) rev.get("generation")).longValue();
        if (expectedGen != null && expectedGen != curGen) {
            throw new ApiError(409, "GENERATION_CONFLICT", "草稿代次已变化（当前 " + curGen + "），请刷新",
                    false, Map.of("current_generation", curGen));
        }
        String cleanDoc = Card.clean(readmeMd, 64000);
        long newGen = curGen + 1;
        repo.updateRevisionReadme(rid, cleanDoc, newGen);
        auth.recordContributor(rid, actor.userId(), "edit");
        audit.record(wid, did, rid, actor, "edit_readme", "revision", String.valueOf(rid),
                null, "SUCCESS", "更新说明文档（" + cleanDoc.length() + " 字符）", Map.of("generation", newGen));
        return Map.of("ok", true, "generation", newGen, "length", cleanDoc.length());
    }

    @Transactional
    public Map<String, Object> uploadDirectFile(Principal actor, long wid, long did, long rid,
                                                MultipartFile file, String subset, String split, String relPath, String sampleId) throws IOException {
        auth.requireWorkspaceRole(actor, wid, "editor");
        subset = (subset == null || subset.isBlank()) ? "default" : subset.strip();
        split = (split == null || split.isBlank()) ? "other" : split.strip();
        String name = (relPath != null && !relPath.isBlank()) ? LocalLakeStore.normalizeEntryPath(relPath)
                : LocalLakeStore.normalizeEntryPath(Card.clean(file.getOriginalFilename(), 200));
        check(LocalLakeStore.isSafeRelativePath(name), "文件名或相对路径无效");
        check(subset.matches("[\\p{L}0-9_-]{1,64}"), "子集名仅允许字母、汉字、数字、下划线和短横线");
        check(Set.of("train", "validation", "test", "other").contains(split), "分片类型无效");
        if (file.getSize() > 64L * 1024 * 1024) throw new ApiError(413, "PAYLOAD_TOO_LARGE", "单文件直传上限 64 MiB，大文件请使用分块续传或客户端 SDK");
        check(!file.isEmpty(), "不接受空文件");

        var rev = lockRevision(wid, did, rid, "DRAFT");
        if (repo.countManifestPath(rid, subset, split, name) > 0) {
            throw new ApiError(409, "PATH_CONFLICT", "同子集与分片下已存在同名路径：" + name);
        }

        String kind = WorkerRunner.classifyKind(name);
        StorageService.StoredObject stored = store.storeDirect(wid, file.getInputStream(), file.getSize());
        Path rawPath = store.resolveVerified(stored.storageKey(), stored.sha256());

        repo.insertAsset(stored.assetId(), wid, stored.storageKey(), stored.sha256(), stored.bytes(), kind);
        cas.registerAssetInCas(wid, stored.assetId(), stored.storageKey(), stored.sha256());

        String specJson = Objects.toString(rev.get("spec_snapshot"), "{}");
        String specDigest = Objects.toString(rev.get("spec_digest"), "").strip();
        int rows = 0, missing = 0, dup = 0;
        if (WorkerRunner.isStructured(kind)) {
            var res = worker.inspectStructuredAndStageRows(stored.assetId(), rawPath, kind, specJson, specDigest, null);
            if (res.error() != null) {
                throw new ApiError(422, "STRUCTURE_ERROR", res.error());
            }
            if (!res.errors().isEmpty()) {
                var e0 = res.errors().get(0);
                throw new ApiError(422, e0.code(), "第 " + e0.line() + " 行（" + e0.field() + "）：" + e0.message(),
                        false, Map.of("errors", res.errors(), "line", e0.line(), "field", e0.field()));
            }
            rows = res.rows();
            missing = res.missing();
            dup = res.duplicates();
            repo.updateAssetCounts(stored.assetId(), rows, missing, dup);
            cas.materializeParquetForAsset(wid, stored.assetId(), stored.storageKey(), stored.sha256(), kind, rows);
        } else {
            Map<String, Object> meta = worker.inspectMedia(rawPath, kind);
            repo.updateAssetMetadata(stored.assetId(), worker.toJson(meta));
        }

        long entryId = repo.insertManifestEntry(rid, stored.assetId(), subset, split, name, kind, sampleId == null ? "" : sampleId.strip());
        long newGen = ((Number) rev.get("generation")).longValue() + 1;
        String newDigest = transfers.computeRevisionManifestDigest(rid);
        repo.updateRevisionDigestAndGen(rid, newGen, newDigest);
        auth.recordContributor(rid, actor.userId(), "upload");
        audit.record(wid, did, rid, actor, "upload", "manifest_entry", String.valueOf(entryId),
                null, "SUCCESS", name + " · " + stored.assetId(), Map.of("rows", rows, "generation", newGen));
        return Map.of("entry_id", entryId, "asset_id", stored.assetId(), "generation", newGen, "rows", rows, "sha256", stored.sha256());
    }

    @Transactional
    public Map<String, Object> applyChanges(Principal actor, long wid, long did, long rid, Map<String, Object> body) {
        auth.requireWorkspaceRole(actor, wid, "editor");
        var rev = lockRevision(wid, did, rid, "DRAFT");
        long curGen = ((Number) rev.get("generation")).longValue();
        if (body.get("expected_generation") instanceof Number n && n.longValue() != curGen) {
            throw new ApiError(409, "GENERATION_CONFLICT", "草稿代次已变化（当前 " + curGen + "），请刷新后重试",
                    false, Map.of("current_generation", curGen));
        }

        if (body.get("remove_entry_ids") instanceof List<?> remList && !remList.isEmpty()) {
            for (Object idObj : remList) {
                long entryId = ((Number) idObj).longValue();
                int refs = repo.countSampleLinks(rid, entryId);
                if (refs > 0 && !Boolean.TRUE.equals(body.get("force_remove_links"))) {
                    throw new ApiError(409, "DANGLING_REFERENCE",
                            "该文件仍被 " + refs + " 条样本关联引用，请先解除引用或移除关联标注",
                            false, Map.of("entry_id", entryId, "ref_count", refs));
                }
                String removed = repo.deleteManifestEntryReturning(entryId, rid);
                audit.record(wid, did, rid, actor, "unlink", "manifest_entry", String.valueOf(entryId),
                        null, "SUCCESS", removed, Map.of());
            }
        }

        if (body.get("upgrade_schema_version_id") instanceof Number svNum) {
            long targetSvId = svNum.longValue();
            repo.verifyPublishedSchemaVersion(targetSvId, wid);
            Map<String, Object> targetSnap = dicts.buildSpecSnapshot(targetSvId);
            String targetDigest = dicts.digestSnapshot(targetSnap);

            @SuppressWarnings("unchecked")
            Map<String, Object> mappings = body.get("value_mappings") instanceof Map<?, ?> mm
                    ? (Map<String, Object>) mm : Map.of();
            List<Map<String, Object>> violations = validateExistingRowsAgainstSpec(rid, targetSnap, mappings);
            if (!violations.isEmpty()) {
                throw new ApiError(422, "DICT_UPGRADE_BLOCKED",
                        "规范升级前检测到 " + violations.size() + " 条不兼容记录，请先修复或确认映射后再切换",
                        false, Map.of("affected_records", violations.size(), "violations", violations.subList(0, Math.min(50, violations.size()))));
            }
            repo.updateRevisionSpec(rid, targetSvId, worker.toJson(targetSnap), targetDigest);
            audit.record(wid, did, rid, actor, "spec_upgrade", "revision", String.valueOf(rid),
                    null, "SUCCESS", targetSnap.get("schema_code") + " v" + targetSnap.get("schema_version"),
                    Map.of("spec_digest", targetDigest));
        }

        long newGen = curGen + 1;
        String newDigest = transfers.computeRevisionManifestDigest(rid);
        repo.updateRevisionDigestAndGen(rid, newGen, newDigest);
        auth.recordContributor(rid, actor.userId(), "change");
        return Map.of("ok", true, "generation", newGen, "manifest_digest", newDigest);
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> validateExistingRowsAgainstSpec(long rid, Map<String, Object> spec, Map<String, Object> mappings) {
        List<Map<String, Object>> violations = new ArrayList<>();
        List<Map<String, Object>> fields = (List<Map<String, Object>>) spec.getOrDefault("fields", List.of());
        Map<String, Object> dictsMap = (Map<String, Object>) spec.getOrDefault("dictionaries", Map.of());
        for (var f : fields) {
            String fCode = (String) f.get("code");
            String dCode = (String) f.get("dict_code");
            if (dCode == null || !dictsMap.containsKey(dCode)) continue;
            Map<String, Object> dSnap = (Map<String, Object>) dictsMap.get(dCode);
            List<Map<String, Object>> items = (List<Map<String, Object>>) dSnap.getOrDefault("items", List.of());
            Set<String> active = new HashSet<>();
            for (var it : items) {
                if ("ACTIVE".equals(it.get("status"))) active.add((String) it.get("code"));
            }
            Map<String, Object> fieldMap = mappings.get(fCode) instanceof Map<?, ?> fm ? (Map<String, Object>) fm : Map.of();
            for (var r : rowReader.findFieldRowsForValidation(rid, fCode)) {
                String val = Objects.toString(r.value(), "");
                if (val.isEmpty()) continue;
                String mapped = fieldMap.containsKey(val) ? Objects.toString(fieldMap.get(val), val) : val;
                if (!active.contains(mapped)) {
                    violations.add(Map.of(
                            "path", r.path(), "line", r.ordinal(),
                            "field", fCode, "value", val,
                            "message", "值 " + val + " 在目标字典 " + dCode + " v" + dSnap.get("version") + " 中无效或已停用"
                    ));
                }
            }
        }
        return violations;
    }

    public Map<String, Object> diffRevisions(Principal actor, long wid, long did, long targetRid, Long baseRid) {
        Set<String> roles = auth.requireWorkspaceMember(actor, wid);
        if (!canSeeDrafts(roles) && !roles.contains("reader")) {
            throw new ApiError(403, "FORBIDDEN", "无权查看版本差异");
        }
        var target = repo.findCatalogRevisionAny(targetRid, did, wid);
        if (baseRid == null) {
            baseRid = (Long) target.get("parent_revision_id");
        }
        var targetFiles = listManifest(targetRid, "", "", "");
        var baseFiles = baseRid == null ? List.<Map<String, Object>>of() : listManifest(baseRid, "", "", "");
        Map<String, Map<String, Object>> baseByKey = new LinkedHashMap<>();
        for (var f : baseFiles) {
            baseByKey.put(f.get("subset") + "\0" + f.get("split") + "\0" + f.get("path"), f);
        }
        List<Map<String, Object>> added = new ArrayList<>();
        List<Map<String, Object>> replaced = new ArrayList<>();
        List<Map<String, Object>> removed = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (var f : targetFiles) {
            String key = f.get("subset") + "\0" + f.get("split") + "\0" + f.get("path");
            seen.add(key);
            if (!baseByKey.containsKey(key)) {
                added.add(f);
            } else if (!((String) baseByKey.get(key).get("sha256")).strip().equals(((String) f.get("sha256")).strip())) {
                replaced.add(f);
            }
        }
        for (var e : baseByKey.entrySet()) {
            if (!seen.contains(e.getKey())) removed.add(e.getValue());
        }
        var blockers = computeBlockers(target, targetFiles);
        var out = new LinkedHashMap<String, Object>();
        out.put("target_revision_id", targetRid);
        out.put("target_number", target.get("number"));
        out.put("target_state", target.get("state"));
        out.put("base_revision_id", baseRid);
        out.put("added_count", added.size());
        out.put("replaced_count", replaced.size());
        out.put("removed_count", removed.size());
        out.put("blocker_count", blockers.size());
        out.put("blockers", blockers);
        out.put("added", added);
        out.put("replaced", replaced);
        out.put("removed", removed);
        out.put("spec_digest", target.get("spec_digest"));
        out.put("change_summary", target.get("change_summary"));
        out.put("sample_count", target.get("samples"));
        out.put("row_count", target.get("rows"));
        return out;
    }

    private Map<String, Object> lockRevision(long wid, long did, long rid, String expectedState) {
        repo.lockDataset(did, wid);
        var rev = repo.findCatalogRevisionAny(rid, did, wid);
        if ((boolean) rev.get("archived") || !expectedState.equals(rev.get("state"))) {
            throw new ApiError(409, "CONFLICT", "版本状态已变化或数据集已归档，请刷新");
        }
        return rev;
    }

    @Transactional
    public Map<String, Object> transitionRevision(Principal actor, long wid, long did, long rid, String action, Map<String, Object> body) {
        String note = Card.clean(Objects.toString(body.get("note"), ""), 500);
        if ("fork".equals(action)) {
            auth.requireWorkspaceRole(actor, wid, "editor");
            var ds = repo.lockDatasetArchived(did, wid);
            if ((boolean) ds.get("archived")) throw new ApiError(409, "DATASET_ARCHIVED", "数据集已归档");
            var src = repo.findRevision(rid, did);
            if (!"PUBLISHED".equals(src.get("state")) && !"WITHDRAWN".equals(src.get("state"))) {
                throw new ApiError(409, "CONFLICT", "仅可从已发布版本派生新草稿");
            }
            if ("WITHDRAWN".equals(src.get("state"))) {
                throw new ApiError(409, "CONFLICT", "已撤回版本不能作为派生源");
            }
            int nextNum = repo.maxRevisionNumber(did) + 1;
            int maxPub = repo.maxPublishedRevisionNumber(did);
            boolean isRollback = ((Number) src.get("number")).intValue() < maxPub;
            Long rollbackFrom = isRollback ? rid : null;
            String changeSummary = isRollback
                    ? "从历史版本 v" + src.get("number") + " 回退派生" + (note.isEmpty() ? "" : "：" + note)
                    : (note.isEmpty() ? "来自 v" + src.get("number") : note);
            long newRid = repo.forkRevision(rid, nextNum, rollbackFrom, changeSummary, actor.userId());
            repo.copyManifestEntries(newRid, rid);
            String initCommitDigest = computeCommitDigest(did, nextNum, rid,
                    Objects.toString(src.get("manifest_digest"), ""),
                    Objects.toString(src.get("spec_digest"), ""),
                    Objects.toString(src.get("title"), ""));
            repo.updateRevisionCommitDigest(newRid, initCommitDigest);
            auth.recordContributor(newRid, actor.userId(), "fork");
            audit.record(wid, did, newRid, actor, isRollback ? "rollback_fork" : "fork",
                    "revision", String.valueOf(newRid), null, "SUCCESS",
                    changeSummary, Map.of("source_revision_id", rid, "branch_id", src.get("branch_id")));
            return Map.of("id", newRid, "number", nextNum, "state", "DRAFT", "generation", 1,
                    "branch_id", src.get("branch_id"), "commit_digest", initCommitDigest);
        }

        if ("submit".equals(action)) {
            auth.requireWorkspaceRole(actor, wid, "editor");
            var rev = lockRevision(wid, did, rid, "DRAFT");
            if (repo.countActiveTransfers(rid) > 0) {
                throw new ApiError(409, "ACTIVE_TRANSFERS", "仍有未完成的上传/入湖任务，请等待完成或取消后再提审");
            }
            var files = listManifest(rid, "", "", "");
            var blockers = computeBlockers(rev, files);
            check(blockers.isEmpty(), String.join("，", blockers));
            for (var f : files) {
                String fSha = ((String) f.get("sha256")).strip();
                cas.assertNotCorrupt(wid, fSha);
                store.resolveVerified(repo.findAssetStorageKey(f.get("id")), fSha);
            }
            qualityGate.assertGatePassedForSubmit(actor, wid, did, rid);
            String digest = transfers.computeRevisionManifestDigest(rid);
            long newGen = ((Number) rev.get("generation")).longValue() + 1;
            repo.submitRevision(rid, newGen, digest, actor.userId());
            long branchId = ((Number) rev.get("branch_id")).longValue();
            var branch = repo.findBranchById(did, branchId);
            if (Boolean.TRUE.equals(branch.get("is_protected"))) {
                Long baseHead = branch.get("head_revision_id") instanceof Number n ? n.longValue() : null;
                repo.upsertInternalMrForSubmit(wid, did, branchId, rid, baseHead,
                        "V2 提审 v" + rev.get("number") + " · " + Objects.toString(rev.get("title"), ""),
                        digest, actor.userId());
            }
            auth.recordContributor(rid, actor.userId(), "submit");
            audit.record(wid, did, rid, actor, "submit", "revision", String.valueOf(rid),
                    null, "SUCCESS", "提交审核", Map.of("generation", newGen, "branch_id", branchId));
            return Map.of("ok", true, "state", "REVIEW", "generation", newGen, "branch_id", branchId);
        }

        if ("reject".equals(action)) {
            auth.assertCanReview(actor, wid, did, rid);
            var rev = lockRevision(wid, did, rid, "REVIEW");
            check(!note.isBlank(), "请输入退回原因");
            long newGen = ((Number) rev.get("generation")).longValue() + 1;
            repo.rejectRevision(rid, note, newGen);
            audit.record(wid, did, rid, actor, "reject", "revision", String.valueOf(rid),
                    null, "SUCCESS", note, Map.of("generation", newGen));
            return Map.of("ok", true, "state", "DRAFT", "generation", newGen);
        }

        if ("publish".equals(action)) {
            auth.assertCanReview(actor, wid, did, rid);
            var rev = lockRevision(wid, did, rid, "REVIEW");
            var files = listManifest(rid, "", "", "");
            var blockers = computeBlockers(rev, files);
            check(blockers.isEmpty(), String.join("，", blockers));
            for (var f : files) {
                String fSha = ((String) f.get("sha256")).strip();
                cas.assertNotCorrupt(wid, fSha);
                store.resolveVerified(repo.findAssetStorageKey(f.get("id")), fSha);
            }
            qualityGate.evaluateAndFreezeForPublish(actor, wid, did, rid);
            String digest = transfers.computeRevisionManifestDigest(rid);
            Long parentRid = rev.get("parent_revision_id") instanceof Number n ? n.longValue() : null;
            int revNumber = ((Number) rev.get("number")).intValue();
            String commitDigest = computeCommitDigest(did, revNumber, parentRid, digest,
                    Objects.toString(rev.get("spec_digest"), ""), Objects.toString(rev.get("title"), ""));
            long branchId = ((Number) rev.get("branch_id")).longValue();
            var branch = repo.findBranchById(did, branchId);
            Long expectedHead = branch.get("head_revision_id") instanceof Number n ? n.longValue() : null;
            boolean isDefaultBranch = Boolean.TRUE.equals(branch.get("is_default"));
            repo.publishRevision(rid, digest, commitDigest, actor.userId());
            int moved = repo.updateBranchHeadCas(branchId, expectedHead, rid);
            if (moved != 1) {
                throw new ApiError(409, "CONCURRENT_HEAD_MOVED", "分支头已并发变更，请刷新后重新发布");
            }
            if (isDefaultBranch) {
                repo.setDefaultRevision(did, rid);
                repo.propagateUpstreamStale(wid, did);
            }
            repo.markInternalMrMerged(did, rid, branchId, actor.userId());
            audit.record(wid, did, rid, actor, "publish", "revision", String.valueOf(rid),
                    null, "SUCCESS", "审核发布 v" + rev.get("number"),
                    Map.of("manifest_digest", digest, "commit_digest", commitDigest, "branch_id", branchId));
            return Map.of("ok", true, "state", "PUBLISHED", "manifest_digest", digest,
                    "commit_digest", commitDigest, "branch_id", branchId);
        }

        if ("withdraw".equals(action)) {
            auth.requireWorkspaceRole(actor, wid, "reviewer");
            var rev = lockRevision(wid, did, rid, "PUBLISHED");
            check(!note.isBlank(), "请输入撤回原因");
            long branchId = ((Number) rev.get("branch_id")).longValue();
            var branch = repo.findBranchById(did, branchId);
            boolean isDefaultBranch = Boolean.TRUE.equals(branch.get("is_default"));
            repo.withdrawRevision(rid, note, actor.userId());
            var fallback = repo.findLatestPublishedRevisionOnBranch(branchId);
            Long newHead = fallback.isEmpty() ? null : fallback.get(0);
            Long curBranchHead = branch.get("head_revision_id") instanceof Number n ? n.longValue() : null;
            if (Objects.equals(curBranchHead, rid)) {
                repo.updateBranchHead(branchId, newHead);
            }
            if (isDefaultBranch) {
                repo.replaceDefaultRevision(did, newHead, rid);
            }
            repo.propagateUpstreamWithdrawn(wid, did, rid);
            audit.record(wid, did, rid, actor, "withdraw", "revision", String.valueOf(rid),
                    null, "SUCCESS", note,
                    Map.of("new_default_revision_id", newHead == null ? 0 : newHead, "branch_id", branchId));
            return Map.of("ok", true, "state", "WITHDRAWN",
                    "default_revision_id", newHead == null ? 0 : newHead, "branch_id", branchId);
        }
        throw new ApiError(400, "BAD_REQUEST", "无效操作");
    }

    @Transactional
    public Map<String, Object> archiveDataset(Principal actor, long wid, long did, boolean archive) {
        auth.requireWorkspaceRole(actor, wid, "reviewer");
        Boolean current = (Boolean) repo.lockDatasetArchived(did, wid).get("archived");
        if (Boolean.valueOf(archive).equals(current)) {
            throw new ApiError(409, "CONFLICT", "归档状态已变化，请刷新");
        }
        repo.updateDatasetArchived(did, archive);
        if (archive) {
            repo.pauseActiveUploadTasksForDataset(did);
        }
        audit.record(wid, did, null, actor, archive ? "archive" : "restore",
                "dataset", String.valueOf(did), null, "SUCCESS", archive ? "归档数据集" : "恢复数据集（已撤回版本仍保持撤回）", Map.of());
        return Map.of("ok", true, "archived", archive);
    }

    private Map<String, Object> visibleAsset(Principal principal, long wid, long did, long rid, UUID assetId) {
        Set<String> roles = auth.requireWorkspaceMember(principal, wid);
        if (!canSeeDrafts(roles) && !roles.contains("reader")) {
            throw new ApiError(403, "FORBIDDEN", "当前角色无权读取业务文件内容");
        }
        auth.assertDatasetAcl(principal, wid, did, "DOWNLOAD");
        return repo.findVisibleAsset(wid, did, rid, assetId, canSeeDrafts(roles));
    }

    public String getRowsJson(Principal principal, long wid, long did, long rid, UUID assetId, int page) {
        check(page >= 1 && page <= 50000, "页码无效");
        assertNoWithdrawnDirectUpstream(wid, did);
        var file = visibleAsset(principal, wid, did, rid, assetId);
        cas.assertNotCorrupt(wid, Objects.toString(file.get("sha256"), "").strip());
        var rowPage = rowReader.readAssetRowsPage(assetId, page, 20);
        audit.record(wid, did, rid, principal, "preview", "asset", assetId.toString(),
                null, "SUCCESS", file.get("path") + " · page " + page, Map.of());
        return "{\"total\":" + rowPage.total() + ",\"rows\":" + worker.toJson(rowPage.rows()) + "}";
    }

    public DownloadAsset prepareDownload(Principal principal, long wid, long did, long rid, UUID assetId, String rangeHeader) {
        assertNoWithdrawnDirectUpstream(wid, did);
        var file = visibleAsset(principal, wid, did, rid, assetId);
        String storageKey = (String) file.get("storage_key");
        String sha = ((String) file.get("sha256")).strip();
        long totalLen = ((Number) file.get("bytes")).longValue();
        Path path = cas.resolveForRead(wid, storageKey, sha, rangeHeader);
        audit.record(wid, did, rid, principal, "access", "asset", assetId.toString(),
                null, "SUCCESS", file.get("path") + (rangeHeader != null ? " · " + rangeHeader : ""),
                Map.of("sha256", sha));
        return new DownloadAsset((String) file.get("path"), sha, totalLen, path);
    }

    public Map<String, Object> clientVerify(Principal principal, long wid, long did, long rid, Map<String, Object> body) {
        auth.requireWorkspaceMember(principal, wid);
        audit.record(wid, did, rid, principal, "client_verify", "revision", String.valueOf(rid),
                null, Boolean.TRUE.equals(body.get("ok")) ? "SUCCESS" : "FAILED",
                Objects.toString(body.get("detail"), "客户端完成校验"), body);
        return Map.of("ok", true);
    }

    public Map<String, Object> reconcile(Principal principal, long wid) {
        auth.requireWorkspaceRole(principal, wid, "reviewer");
        return store.reconcile(wid, cas.listAllReferencedKeys(wid));
    }

    public List<Map<String, Object>> listEvents(Principal actor, long wid, Long datasetId, int limit) {
        Set<String> roles = auth.requireWorkspaceMember(actor, wid);
        int safeLimit = Math.max(1, Math.min(200, limit));
        if (actor.platformAdmin()) {
            return repo.listEventsAdmin(wid, datasetId, safeLimit);
        }
        if (roles.contains("reviewer")) {
            return repo.listEventsReviewer(wid, datasetId, safeLimit);
        }
        if (roles.contains("editor")) {
            return repo.listEventsEditor(wid, datasetId, actor.userId(), safeLimit);
        }
        if (roles.contains("dict_admin")) {
            return repo.listEventsDictAdmin(wid, safeLimit);
        }
        if (roles.contains("reader")) {
            return repo.listEventsReader(wid, actor.userId(), safeLimit);
        }
        throw new ApiError(403, "FORBIDDEN", "无权查阅审计日志");
    }

    public Map<String, Object> listEventsPaged(Principal actor, long wid, Long datasetId, String q, String outcome,
                                               int page, int pageSize) {
        Set<String> roles = auth.requireWorkspaceMember(actor, wid);
        String scope;
        if (actor.platformAdmin()) {
            scope = "ADMIN";
        } else if (roles.contains("reviewer")) {
            scope = "REVIEWER";
        } else if (roles.contains("editor")) {
            scope = "EDITOR";
        } else if (roles.contains("dict_admin")) {
            scope = "DICT_ADMIN";
        } else if (roles.contains("reader")) {
            scope = "READER";
        } else {
            throw new ApiError(403, "FORBIDDEN", "无权查阅审计日志");
        }
        int safeSize = PageResult.clampPageSize(pageSize, 15, 100);
        long total = repo.countEvents(scope, wid, datasetId, actor.userId(), q, outcome);
        int totalPages = PageResult.totalPages(total, safeSize);
        int safePage = Math.min(PageResult.clampPage(page), totalPages);
        int offset = (safePage - 1) * safeSize;
        var items = repo.listEventsPaged(scope, wid, datasetId, actor.userId(), q, outcome, safeSize, offset);
        return PageResult.of(items, total, safePage, safeSize);
    }
}
