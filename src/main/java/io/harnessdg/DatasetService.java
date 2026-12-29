package io.harnessdg;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.*;
import java.nio.file.Path;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;
import static io.harnessdg.ApiError.check;

@Service
class DatasetService {
    final JdbcTemplate db;
    final AuthService auth;
    final AuditService audit;
    final DictionaryService dicts;
    final StorageService store;
    final WorkerRunner worker;
    final TransferService transfers;
    final ObjectMapper mapper;

    DatasetService(JdbcTemplate db, AuthService auth, AuditService audit, DictionaryService dicts,
                   StorageService store, WorkerRunner worker, TransferService transfers, ObjectMapper mapper) {
        this.db = db;
        this.auth = auth;
        this.audit = audit;
        this.dicts = dicts;
        this.store = store;
        this.worker = worker;
        this.transfers = transfers;
        this.mapper = mapper;
    }

    boolean canSeeDrafts(Set<String> roles) {
        return roles.contains("editor") || roles.contains("reviewer");
    }

    List<Map<String, Object>> listDatasets(Principal actor, long wid, String q, String modality, String state, String sort) {
        return listDatasets(actor, wid, q, modality, state, sort, "", "", "", "");
    }

    List<Map<String, Object>> listDatasets(Principal actor, long wid, String q, String modality, String state, String sort,
                                           String category, String tag, String datasetKind, String masterDomain) {
        Set<String> roles = auth.requireWorkspaceMember(actor, wid);
        if (!canSeeDrafts(roles) && !roles.contains("reader")) {
            // dict_admin without data role sees empty business dataset list
            return List.of();
        }
        boolean showWorking = canSeeDrafts(roles);
        String order = switch (sort == null ? "" : sort) {
            case "title", "名称排序" -> "latest.title ASC, latest.dataset_id DESC";
            case "rows", "行数最多" -> "latest.rows DESC, latest.updated_at DESC";
            default -> "latest.updated_at DESC, latest.dataset_id DESC";
        };
        String kw = "%" + (q == null ? "" : q.strip().toLowerCase(Locale.ROOT)) + "%";
        String modFilter = modality == null ? "" : modality.strip();
        String stateFilter = state == null ? "" : state.strip();
        String catFilter = category == null ? "" : category.strip();
        String tagFilter = tag == null ? "" : tag.strip().toLowerCase(Locale.ROOT);
        String kindFilter = datasetKind == null ? "" : datasetKind.strip().toUpperCase(Locale.ROOT);
        String domainFilter = masterDomain == null ? "" : masterDomain.strip();

        return db.queryForList("""
                SELECT latest.*,
                       pub.number AS published_number,
                       pub.id AS published_revision_id
                FROM (
                    SELECT DISTINCT ON (c.dataset_id) c.*
                    FROM catalog c
                    WHERE c.workspace_id = ?
                      AND (? OR (NOT c.archived AND c.state = 'PUBLISHED'))
                    ORDER BY c.dataset_id,
                             CASE WHEN ? THEN c.number ELSE (CASE WHEN c.state = 'PUBLISHED' THEN c.number ELSE -1 END) END DESC
                ) latest
                LEFT JOIN revision pub ON pub.id = latest.default_revision_id AND pub.state = 'PUBLISHED'
                WHERE (lower(latest.title) LIKE ? OR lower(latest.slug) LIKE ? OR lower(latest.task) LIKE ?
                       OR lower(latest.owner_name) LIKE ? OR lower(latest.tags) LIKE ?
                       OR lower(latest.category) LIKE ? OR lower(latest.master_domain) LIKE ?
                       OR lower(latest.readme_md) LIKE ?)
                  AND (? = '' OR latest.modality = ?)
                  AND (? = '' OR (? = 'ARCHIVED' AND latest.archived) OR (NOT latest.archived AND latest.state = ?))
                  AND (? = '' OR latest.category = ?)
                  AND (? = '' OR lower(latest.tags) LIKE ?)
                  AND (? = '' OR latest.dataset_kind = ?)
                  AND (? = '' OR latest.master_domain = ?)
                ORDER BY\s""" + order,
                wid, showWorking, showWorking,
                kw, kw, kw, kw, kw, kw, kw, kw,
                modFilter, modFilter,
                stateFilter, stateFilter, stateFilter,
                catFilter, catFilter,
                tagFilter, "%" + tagFilter + "%",
                kindFilter, kindFilter,
                domainFilter, domainFilter);
    }

    String generateUniqueSlug(long wid, String category) {
        String wsCode = db.queryForObject("SELECT code FROM workspace WHERE id=?", String.class, wid);
        String ns = (wsCode == null ? "ds" : wsCode.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_-]", ""));
        if (ns.isEmpty() || !Character.isLetterOrDigit(ns.charAt(0))) ns = "ws" + wid;
        if (ns.length() > 32) ns = ns.substring(0, 32);
        String datePart = java.time.LocalDate.now(java.time.ZoneOffset.UTC)
                .format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE);
        for (int attempt = 0; attempt < 20; attempt++) {
            String rand = UUID.randomUUID().toString().replace("-", "").substring(0, 6);
            String candidate = ns + "/ds-" + datePart + "-" + rand;
            Integer exists = db.queryForObject(
                    "SELECT count(*) FROM dataset WHERE workspace_id=? AND slug=?",
                    Integer.class, wid, candidate);
            if (exists == null || exists == 0) return candidate;
        }
        return ns + "/ds-" + datePart + "-" + Long.toString(System.nanoTime(), 36);
    }

    @Transactional
    Map<String, Object> createDataset(Principal actor, long wid, Card card, Long schemaVersionId) {
        return createDataset(actor, wid, card, schemaVersionId, "RAW", "", "");
    }

    @Transactional
    Map<String, Object> createDataset(Principal actor, long wid, Card card, Long schemaVersionId,
                                      String datasetKind, String masterDomain, String entityKeyField) {
        auth.requireWorkspaceRole(actor, wid, "editor");
        String slug = (card.slug() == null || card.slug().isBlank()) ? generateUniqueSlug(wid, card.category()) : card.slug();
        check(slug.matches("[a-z0-9][a-z0-9_-]{0,39}/[a-z0-9][a-z0-9_-]{0,54}"),
                "标识格式为 team/name，使用小写字母、数字、短横线或下划线");
        String kind = (datasetKind == null || datasetKind.isBlank()) ? "RAW" : datasetKind.strip().toUpperCase(Locale.ROOT);
        check(Set.of("RAW", "DERIVED", "MASTER_DATA").contains(kind), "数据集形态无效");
        String domain = Card.clean(masterDomain, 64);
        String entityKey = Card.clean(entityKeyField, 64);
        long did = db.queryForObject("""
                INSERT INTO dataset(workspace_id, slug, owner_name, owner_id, dataset_kind, master_domain, entity_key_field)
                VALUES (?,?,?,?,?,?,?) RETURNING id
                """, Long.class, wid, slug, actor.displayName(), actor.userId(), kind, domain, entityKey);

        String specJson = "{}";
        String specDigest = "";
        Long verifiedSvId = null;
        if (schemaVersionId != null) {
            db.queryForObject("""
                    SELECT sv.id FROM schema_version sv JOIN dataset_schema s ON s.id=sv.schema_id
                    WHERE sv.id=? AND s.workspace_id=? AND sv.state='PUBLISHED'
                    """, Long.class, schemaVersionId, wid);
            var snap = dicts.buildSpecSnapshot(schemaVersionId);
            specDigest = dicts.digestSnapshot(snap);
            specJson = worker.toJson(snap);
            verifiedSvId = schemaVersionId;
        }

        long rid = db.queryForObject("""
                INSERT INTO revision(
                    dataset_id, number, state, generation, title, modality, category, task, summary, readme_md,
                    source, license, tags, schema_version_id, spec_snapshot, spec_digest, created_by
                ) VALUES (?,1,'DRAFT',1,?,?,?,?,?,?,?,?,?, ?,?::jsonb,?,?) RETURNING id
                """, Long.class, did, card.title(), card.modality(), card.category(), card.task(),
                card.summary(), card.readmeMd(), card.source(), card.license(), card.tags(),
                verifiedSvId, specJson, specDigest, actor.userId());
        auth.recordContributor(rid, actor.userId(), "create");
        audit.record(wid, did, rid, actor, "create", "dataset", String.valueOf(did),
                null, "SUCCESS", slug + " · " + kind,
                Map.of("schema_version_id", verifiedSvId == null ? 0 : verifiedSvId, "dataset_kind", kind, "category", card.category()));
        return Map.of("id", did, "slug", slug, "revision_id", rid, "number", 1, "generation", 1,
                "dataset_kind", kind, "master_domain", domain);
    }

    Map<String, Object> getDataset(Principal actor, long wid, long did) {
        Set<String> roles = auth.requireWorkspaceMember(actor, wid);
        if (!canSeeDrafts(roles) && !roles.contains("reader")) {
            throw new ApiError(403, "FORBIDDEN", "当前角色无权查看业务数据集");
        }
        boolean showWorking = canSeeDrafts(roles);
        var ds = db.queryForMap("SELECT * FROM dataset WHERE id=? AND workspace_id=?", did, wid);
        if ((boolean) ds.get("archived") && !showWorking) {
            throw new ApiError(404, "NOT_FOUND", "找不到该资源或没有访问权限");
        }
        var versions = db.queryForList("""
                SELECT r.id, r.number, r.state, r.generation, r.published_at, r.withdrawn_at, r.withdraw_reason,
                       r.manifest_digest, r.spec_digest, r.parent_revision_id, r.rollback_from_revision_id,
                       r.change_summary
                FROM revision r
                WHERE r.dataset_id = ? AND (? OR r.state = 'PUBLISHED')
                ORDER BY r.number DESC
                """, did, showWorking);
        if (versions.isEmpty()) throw new ApiError(404, "NOT_FOUND", "未找到可见版本");
        var out = new LinkedHashMap<String, Object>();
        out.put("dataset", ds);
        out.put("versions", versions);
        return out;
    }

    Map<String, Object> getRevisionDetail(Principal actor, long wid, long did, long rid) {
        Set<String> roles = auth.requireWorkspaceMember(actor, wid);
        if (!canSeeDrafts(roles) && !roles.contains("reader")) {
            throw new ApiError(403, "FORBIDDEN", "当前角色无权查看业务数据集");
        }
        boolean showWorking = canSeeDrafts(roles);
        var card = db.queryForMap("""
                SELECT * FROM catalog WHERE id=? AND dataset_id=? AND workspace_id=?
                  AND (? OR (NOT archived AND state='PUBLISHED'))
                """, rid, did, wid, showWorking);
        var versions = db.queryForList("""
                SELECT r.id, r.number, r.state, r.generation, r.parent_revision_id
                FROM revision r JOIN dataset d ON d.id=r.dataset_id
                WHERE d.id=? AND d.workspace_id=? AND (? OR (NOT d.archived AND r.state='PUBLISHED'))
                ORDER BY r.number DESC
                """, did, wid, showWorking);
        var files = listManifest(rid, "", "", "");
        var blockers = computeBlockers(card, files);
        var batches = db.queryForList("""
                SELECT id, code, source_label, new_generation, file_count, row_count, sample_count,
                       total_bytes, manifest_digest, created_at
                FROM ingest_batch WHERE revision_id=? ORDER BY id DESC LIMIT 20
                """, rid);
        var out = new LinkedHashMap<String, Object>();
        out.put("card", card);
        out.put("versions", versions);
        out.put("files", files);
        out.put("blockers", blockers);
        out.put("batches", batches);
        out.put("lineage", getDatasetLineage(wid, did));
        return out;
    }

    Map<String, Object> getDatasetLineage(long wid, long did) {
        var upstream = db.queryForList("""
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
        var downstream = db.queryForList("""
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
        return Map.of("dataset_id", did, "upstream", upstream, "downstream", downstream);
    }

    List<Map<String, Object>> listManifest(long rid, String subset, String split, String pathPrefix) {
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

    List<String> computeBlockers(Map<String, Object> card, List<Map<String, Object>> files) {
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
    Map<String, Object> updateCard(Principal actor, long wid, long did, long rid, Card card, Long expectedGen, String changeSummary) {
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
        db.update("""
                UPDATE revision SET title=?, modality=?, category=?, task=?, summary=?, readme_md=?, source=?, license=?, tags=?,
                change_summary=?, generation=?, updated_at=clock_timestamp() WHERE id=?
                """, card.title(), card.modality(), card.category(), card.task(), card.summary(), readmeVal, card.source(),
                card.license(), card.tags(), summaryNote, newGen, rid);
        auth.recordContributor(rid, actor.userId(), "edit");
        audit.record(wid, did, rid, actor, "edit", "revision", String.valueOf(rid),
                null, "SUCCESS", card.title(), Map.of("generation", newGen));
        return Map.of("ok", true, "generation", newGen);
    }

    @Transactional
    Map<String, Object> updateReadme(Principal actor, long wid, long did, long rid, String readmeMd, Long expectedGen) {
        auth.requireWorkspaceRole(actor, wid, "editor");
        var rev = lockRevision(wid, did, rid, "DRAFT");
        long curGen = ((Number) rev.get("generation")).longValue();
        if (expectedGen != null && expectedGen != curGen) {
            throw new ApiError(409, "GENERATION_CONFLICT", "草稿代次已变化（当前 " + curGen + "），请刷新",
                    false, Map.of("current_generation", curGen));
        }
        String cleanDoc = Card.clean(readmeMd, 64000);
        long newGen = curGen + 1;
        db.update("UPDATE revision SET readme_md=?, generation=?, updated_at=clock_timestamp() WHERE id=?",
                cleanDoc, newGen, rid);
        auth.recordContributor(rid, actor.userId(), "edit");
        audit.record(wid, did, rid, actor, "edit_readme", "revision", String.valueOf(rid),
                null, "SUCCESS", "更新说明文档（" + cleanDoc.length() + " 字符）", Map.of("generation", newGen));
        return Map.of("ok", true, "generation", newGen, "length", cleanDoc.length());
    }

    // Simple direct single-file upload endpoint for Web small-file UX (uses exact same LocalLakeStore + WorkerRunner + generation!)
    @Transactional
    Map<String, Object> uploadDirectFile(Principal actor, long wid, long did, long rid,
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
        Integer exists = db.queryForObject(
                "SELECT count(*) FROM manifest_entry WHERE revision_id=? AND subset=? AND split=? AND path=?",
                Integer.class, rid, subset, split, name);
        if (exists != null && exists > 0) {
            throw new ApiError(409, "PATH_CONFLICT", "同子集与分片下已存在同名路径：" + name);
        }

        String kind = WorkerRunner.classifyKind(name);
        StorageService.StoredObject stored = store.storeDirect(wid, file.getInputStream(), file.getSize());
        Path rawPath = store.resolveVerified(stored.storageKey(), stored.sha256());

        db.update("""
                INSERT INTO asset(id, workspace_id, storage_key, sha256, bytes, kind, row_count, missing_rows, duplicate_rows, metadata)
                VALUES (?,?,?,?,?,?,0,0,0,'{}'::jsonb)
                """, stored.assetId(), wid, stored.storageKey(), stored.sha256(), stored.bytes(), kind);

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
            db.update("UPDATE asset SET row_count=?, missing_rows=?, duplicate_rows=? WHERE id=?",
                    rows, missing, dup, stored.assetId());
        } else {
            Map<String, Object> meta = worker.inspectMedia(rawPath, kind);
            db.update("UPDATE asset SET metadata=?::jsonb WHERE id=?", worker.toJson(meta), stored.assetId());
        }

        long entryId = db.queryForObject("""
                INSERT INTO manifest_entry(revision_id, asset_id, subset, split, path, modality, sample_id)
                VALUES (?,?,?,?,?,?,?) RETURNING id
                """, Long.class, rid, stored.assetId(), subset, split, name, kind, sampleId == null ? "" : sampleId.strip());
        long newGen = ((Number) rev.get("generation")).longValue() + 1;
        String newDigest = transfers.computeRevisionManifestDigest(rid);
        db.update("UPDATE revision SET generation=?, manifest_digest=?, updated_at=clock_timestamp() WHERE id=?",
                newGen, newDigest, rid);
        auth.recordContributor(rid, actor.userId(), "upload");
        audit.record(wid, did, rid, actor, "upload", "manifest_entry", String.valueOf(entryId),
                null, "SUCCESS", name + " · " + stored.assetId(), Map.of("rows", rows, "generation", newGen));
        return Map.of("entry_id", entryId, "asset_id", stored.assetId(), "generation", newGen, "rows", rows, "sha256", stored.sha256());
    }

    @Transactional
    Map<String, Object> applyChanges(Principal actor, long wid, long did, long rid, Map<String, Object> body) {
        auth.requireWorkspaceRole(actor, wid, "editor");
        var rev = lockRevision(wid, did, rid, "DRAFT");
        long curGen = ((Number) rev.get("generation")).longValue();
        if (body.get("expected_generation") instanceof Number n && n.longValue() != curGen) {
            throw new ApiError(409, "GENERATION_CONFLICT", "草稿代次已变化（当前 " + curGen + "），请刷新后重试",
                    false, Map.of("current_generation", curGen));
        }

        // Remove manifest entries (with dangling reference check)
        if (body.get("remove_entry_ids") instanceof List<?> remList && !remList.isEmpty()) {
            for (Object idObj : remList) {
                long entryId = ((Number) idObj).longValue();
                Integer refs = db.queryForObject(
                        "SELECT count(*) FROM sample_link WHERE revision_id=? AND target_entry_id=?",
                        Integer.class, rid, entryId);
                if (refs != null && refs > 0 && !Boolean.TRUE.equals(body.get("force_remove_links"))) {
                    throw new ApiError(409, "DANGLING_REFERENCE",
                            "该文件仍被 " + refs + " 条样本关联引用，请先解除引用或移除关联标注",
                            false, Map.of("entry_id", entryId, "ref_count", refs));
                }
                String removed = db.queryForObject(
                        "DELETE FROM manifest_entry WHERE id=? AND revision_id=? RETURNING path || ' · ' || asset_id::text",
                        String.class, entryId, rid);
                audit.record(wid, did, rid, actor, "unlink", "manifest_entry", String.valueOf(entryId),
                        null, "SUCCESS", removed, Map.of());
            }
        }

        // Explicit schema / dictionary upgrade on draft (PRD §06 & D03)
        if (body.get("upgrade_schema_version_id") instanceof Number svNum) {
            long targetSvId = svNum.longValue();
            db.queryForObject("""
                    SELECT sv.id FROM schema_version sv JOIN dataset_schema s ON s.id=sv.schema_id
                    WHERE sv.id=? AND s.workspace_id=? AND sv.state='PUBLISHED'
                    """, Long.class, targetSvId, wid);
            Map<String, Object> targetSnap = dicts.buildSpecSnapshot(targetSvId);
            String targetDigest = dicts.digestSnapshot(targetSnap);

            // Check existing structured records against target schema/dictionary
            @SuppressWarnings("unchecked")
            Map<String, Object> mappings = body.get("value_mappings") instanceof Map<?, ?> mm
                    ? (Map<String, Object>) mm : Map.of();
            List<Map<String, Object>> violations = validateExistingRowsAgainstSpec(rid, targetSnap, mappings);
            if (!violations.isEmpty()) {
                throw new ApiError(422, "DICT_UPGRADE_BLOCKED",
                        "规范升级前检测到 " + violations.size() + " 条不兼容记录，请先修复或确认映射后再切换",
                        false, Map.of("affected_records", violations.size(), "violations", violations.subList(0, Math.min(50, violations.size()))));
            }
            db.update("""
                    UPDATE revision SET schema_version_id=?, spec_snapshot=?::jsonb, spec_digest=?
                    WHERE id=?
                    """, targetSvId, worker.toJson(targetSnap), targetDigest, rid);
            audit.record(wid, did, rid, actor, "spec_upgrade", "revision", String.valueOf(rid),
                    null, "SUCCESS", targetSnap.get("schema_code") + " v" + targetSnap.get("schema_version"),
                    Map.of("spec_digest", targetDigest));
        }

        long newGen = curGen + 1;
        String newDigest = transfers.computeRevisionManifestDigest(rid);
        db.update("UPDATE revision SET generation=?, manifest_digest=?, updated_at=clock_timestamp() WHERE id=?",
                newGen, newDigest, rid);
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
            var rows = db.queryForList("""
                    SELECT m.path, dr.ordinal, dr.payload->>? AS val
                    FROM data_row dr JOIN manifest_entry m ON m.asset_id = dr.asset_id
                    WHERE m.revision_id = ? AND jsonb_exists(dr.payload, ?)
                    """, fCode, rid, fCode);
            for (var r : rows) {
                String val = Objects.toString(r.get("val"), "");
                if (val.isEmpty()) continue;
                String mapped = fieldMap.containsKey(val) ? Objects.toString(fieldMap.get(val), val) : val;
                if (!active.contains(mapped)) {
                    violations.add(Map.of(
                            "path", r.get("path"), "line", r.get("ordinal"),
                            "field", fCode, "value", val,
                            "message", "值 " + val + " 在目标字典 " + dCode + " v" + dSnap.get("version") + " 中无效或已停用"
                    ));
                }
            }
        }
        return violations;
    }

    Map<String, Object> diffRevisions(Principal actor, long wid, long did, long targetRid, Long baseRid) {
        Set<String> roles = auth.requireWorkspaceMember(actor, wid);
        if (!canSeeDrafts(roles) && !roles.contains("reader")) {
            throw new ApiError(403, "FORBIDDEN", "无权查看版本差异");
        }
        var target = db.queryForMap("SELECT * FROM catalog WHERE id=? AND dataset_id=? AND workspace_id=?", targetRid, did, wid);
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

    Map<String, Object> lockRevision(long wid, long did, long rid, String expectedState) {
        db.queryForObject("SELECT id FROM dataset WHERE id=? AND workspace_id=? FOR UPDATE", Long.class, did, wid);
        var rev = db.queryForMap("SELECT * FROM catalog WHERE id=? AND dataset_id=? AND workspace_id=?", rid, did, wid);
        if ((boolean) rev.get("archived") || !expectedState.equals(rev.get("state"))) {
            throw new ApiError(409, "CONFLICT", "版本状态已变化或数据集已归档，请刷新");
        }
        return rev;
    }

    @Transactional
    Map<String, Object> transitionRevision(Principal actor, long wid, long did, long rid, String action, Map<String, Object> body) {
        String note = Card.clean(Objects.toString(body.get("note"), ""), 500);
        if ("fork".equals(action)) {
            auth.requireWorkspaceRole(actor, wid, "editor");
            var ds = db.queryForMap("SELECT archived FROM dataset WHERE id=? AND workspace_id=? FOR UPDATE", did, wid);
            if ((boolean) ds.get("archived")) throw new ApiError(409, "DATASET_ARCHIVED", "数据集已归档");
            var src = db.queryForMap("SELECT * FROM revision WHERE id=? AND dataset_id=?", rid, did);
            if (!"PUBLISHED".equals(src.get("state")) && !"WITHDRAWN".equals(src.get("state"))) {
                throw new ApiError(409, "CONFLICT", "仅可从已发布版本派生新草稿");
            }
            if ("WITHDRAWN".equals(src.get("state"))) {
                throw new ApiError(409, "CONFLICT", "已撤回版本不能作为派生源");
            }
            int nextNum = Optional.ofNullable(db.queryForObject("SELECT max(number) FROM revision WHERE dataset_id=?", Integer.class, did)).orElse(0) + 1;
            int maxPub = Optional.ofNullable(db.queryForObject("SELECT max(number) FROM revision WHERE dataset_id=? AND state='PUBLISHED'", Integer.class, did)).orElse(0);
            boolean isRollback = ((Number) src.get("number")).intValue() < maxPub;
            Long rollbackFrom = isRollback ? rid : null;
            String changeSummary = isRollback
                    ? "从历史版本 v" + src.get("number") + " 回退派生" + (note.isEmpty() ? "" : "：" + note)
                    : (note.isEmpty() ? "来自 v" + src.get("number") : note);
            long newRid = db.queryForObject("""
                    INSERT INTO revision(
                        dataset_id, number, state, generation, parent_revision_id, rollback_from_revision_id,
                        title, modality, category, task, summary, readme_md, source, license, tags,
                        schema_version_id, spec_snapshot, spec_digest, manifest_digest, change_summary, created_by
                    )
                    SELECT dataset_id, ?, 'DRAFT', 1, id, ?,
                           title, modality, category, task, summary, readme_md, source, license, tags,
                           schema_version_id, spec_snapshot, spec_digest, manifest_digest, ?, ?
                    FROM revision WHERE id=? RETURNING id
                    """, Long.class, nextNum, rollbackFrom, changeSummary, actor.userId(), rid);
            db.update("""
                    INSERT INTO manifest_entry(revision_id, asset_id, subset, split, path, modality, sample_id, batch_id)
                    SELECT ?, asset_id, subset, split, path, modality, sample_id, batch_id
                    FROM manifest_entry WHERE revision_id=?
                    """, newRid, rid);
            auth.recordContributor(newRid, actor.userId(), "fork");
            audit.record(wid, did, newRid, actor, isRollback ? "rollback_fork" : "fork",
                    "revision", String.valueOf(newRid), null, "SUCCESS",
                    changeSummary, Map.of("source_revision_id", rid));
            return Map.of("id", newRid, "number", nextNum, "state", "DRAFT", "generation", 1);
        }

        if ("submit".equals(action)) {
            auth.requireWorkspaceRole(actor, wid, "editor");
            var rev = lockRevision(wid, did, rid, "DRAFT");
            Integer activeTransfers = db.queryForObject("""
                    SELECT count(*) FROM upload_task WHERE revision_id=?
                      AND state IN ('TRANSFERRING','PAUSED','UPLOADED','VERIFYING','INGESTING')
                    """, Integer.class, rid);
            if (activeTransfers != null && activeTransfers > 0) {
                throw new ApiError(409, "ACTIVE_TRANSFERS", "仍有未完成的上传/入湖任务，请等待完成或取消后再提审");
            }
            var files = listManifest(rid, "", "", "");
            var blockers = computeBlockers(rev, files);
            check(blockers.isEmpty(), String.join("，", blockers));
            // Q07 verify raw asset integrity
            for (var f : files) {
                String key = db.queryForObject("SELECT storage_key FROM asset WHERE id=?", String.class, f.get("id"));
                store.resolveVerified(key, ((String) f.get("sha256")).strip());
            }
            String digest = transfers.computeRevisionManifestDigest(rid);
            long newGen = ((Number) rev.get("generation")).longValue() + 1;
            db.update("""
                    UPDATE revision SET state='REVIEW', note='', generation=?, manifest_digest=?, submitted_by=?, updated_at=clock_timestamp()
                    WHERE id=?
                    """, newGen, digest, actor.userId(), rid);
            auth.recordContributor(rid, actor.userId(), "submit");
            audit.record(wid, did, rid, actor, "submit", "revision", String.valueOf(rid),
                    null, "SUCCESS", "提交审核", Map.of("generation", newGen));
            return Map.of("ok", true, "state", "REVIEW", "generation", newGen);
        }

        if ("reject".equals(action)) {
            auth.assertCanReview(actor, wid, did, rid);
            var rev = lockRevision(wid, did, rid, "REVIEW");
            check(!note.isBlank(), "请输入退回原因");
            long newGen = ((Number) rev.get("generation")).longValue() + 1;
            db.update("""
                    UPDATE revision SET state='DRAFT', note=?, generation=?, updated_at=clock_timestamp()
                    WHERE id=?
                    """, note, newGen, rid);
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
                String key = db.queryForObject("SELECT storage_key FROM asset WHERE id=?", String.class, f.get("id"));
                store.resolveVerified(key, ((String) f.get("sha256")).strip());
            }
            String digest = transfers.computeRevisionManifestDigest(rid);
            db.update("""
                    UPDATE revision SET state='PUBLISHED', note='', manifest_digest=?,
                    published_by=?, published_at=clock_timestamp(), updated_at=clock_timestamp()
                    WHERE id=?
                    """, digest, actor.userId(), rid);
            db.update("UPDATE dataset SET default_revision_id=? WHERE id=?", rid, did);
            audit.record(wid, did, rid, actor, "publish", "revision", String.valueOf(rid),
                    null, "SUCCESS", "审核发布 v" + rev.get("number"), Map.of("manifest_digest", digest));
            return Map.of("ok", true, "state", "PUBLISHED", "manifest_digest", digest);
        }

        if ("withdraw".equals(action)) {
            auth.requireWorkspaceRole(actor, wid, "reviewer");
            var rev = lockRevision(wid, did, rid, "PUBLISHED");
            check(!note.isBlank(), "请输入撤回原因");
            db.update("""
                    UPDATE revision SET state='WITHDRAWN', withdraw_reason=?, withdrawn_by=?, withdrawn_at=clock_timestamp(),
                    updated_at=clock_timestamp() WHERE id=?
                    """, note, actor.userId(), rid);
            // Roll back default_revision_id to most recent remaining PUBLISHED revision (or NULL if none)
            var fallback = db.queryForList("""
                    SELECT id FROM revision WHERE dataset_id=? AND state='PUBLISHED' ORDER BY number DESC LIMIT 1
                    """, Long.class, did);
            Long newDefault = fallback.isEmpty() ? null : fallback.get(0);
            db.update("UPDATE dataset SET default_revision_id=? WHERE id=? AND default_revision_id=?", newDefault, did, rid);
            audit.record(wid, did, rid, actor, "withdraw", "revision", String.valueOf(rid),
                    null, "SUCCESS", note, Map.of("new_default_revision_id", newDefault == null ? 0 : newDefault));
            return Map.of("ok", true, "state", "WITHDRAWN", "default_revision_id", newDefault == null ? 0 : newDefault);
        }
        throw new ApiError(400, "BAD_REQUEST", "无效操作");
    }

    @Transactional
    Map<String, Object> archiveDataset(Principal actor, long wid, long did, boolean archive) {
        auth.requireWorkspaceRole(actor, wid, "reviewer");
        Boolean current = db.queryForObject(
                "SELECT archived FROM dataset WHERE id=? AND workspace_id=? FOR UPDATE", Boolean.class, did, wid);
        if (Boolean.valueOf(archive).equals(current)) {
            throw new ApiError(409, "CONFLICT", "归档状态已变化，请刷新");
        }
        db.update("UPDATE dataset SET archived=? WHERE id=?", archive, did);
        if (archive) {
            db.update("""
                    UPDATE upload_task SET state='PAUSED', error_code='DATASET_ARCHIVED',
                    error_message='数据集已归档，任务已暂停', updated_at=now()
                    WHERE dataset_id=? AND state IN ('PREFLIGHT','PENDING_CONFIRM','TRANSFERRING','UPLOADED')
                    """, did);
        }
        audit.record(wid, did, null, actor, archive ? "archive" : "restore",
                "dataset", String.valueOf(did), null, "SUCCESS", archive ? "归档数据集" : "恢复数据集（已撤回版本仍保持撤回）", Map.of());
        return Map.of("ok", true, "archived", archive);
    }

    List<Map<String, Object>> listEvents(Principal actor, long wid, Long datasetId, int limit) {
        Set<String> roles = auth.requireWorkspaceMember(actor, wid);
        int safeLimit = Math.max(1, Math.min(200, limit));
        if (actor.platformAdmin()) {
            return db.queryForList("""
                    SELECT e.*, d.slug, r.number FROM audit_event e
                    LEFT JOIN dataset d ON e.dataset_id = d.id
                    LEFT JOIN revision r ON e.revision_id = r.id
                    WHERE (e.workspace_id = ? OR e.workspace_id IS NULL)
                      AND (?::bigint IS NULL OR e.dataset_id = ?)
                    ORDER BY e.id DESC LIMIT ?
                    """, wid, datasetId, datasetId, safeLimit);
        }
        if (roles.contains("reviewer")) {
            return db.queryForList("""
                    SELECT e.*, d.slug, r.number FROM audit_event e
                    LEFT JOIN dataset d ON e.dataset_id = d.id
                    LEFT JOIN revision r ON e.revision_id = r.id
                    WHERE e.workspace_id = ? AND (?::bigint IS NULL OR e.dataset_id = ?)
                    ORDER BY e.id DESC LIMIT ?
                    """, wid, datasetId, datasetId, safeLimit);
        }
        if (roles.contains("editor")) {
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
                    """, wid, datasetId, datasetId, actor.userId(), actor.userId(), actor.userId(), safeLimit);
        }
        if (roles.contains("dict_admin")) {
            return db.queryForList("""
                    SELECT e.*, NULL::text AS slug, NULL::int AS number FROM audit_event e
                    WHERE e.workspace_id = ? AND e.resource_type IN ('dictionary','dict_version','field_def','dataset_schema','schema_version')
                    ORDER BY e.id DESC LIMIT ?
                    """, wid, safeLimit);
        }
        if (roles.contains("reader")) {
            return db.queryForList("""
                    SELECT e.*, d.slug, r.number FROM audit_event e
                    LEFT JOIN dataset d ON e.dataset_id = d.id
                    LEFT JOIN revision r ON e.revision_id = r.id
                    WHERE e.workspace_id = ? AND e.actor_id = ?
                    ORDER BY e.id DESC LIMIT ?
                    """, wid, actor.userId(), safeLimit);
        }
        throw new ApiError(403, "FORBIDDEN", "无权查阅审计日志");
    }
}
