package io.harnessdg;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import static io.harnessdg.ApiError.check;

@Service
class AiGovernanceService {
    private final JdbcTemplate db;
    private final AuthService auth;
    private final AuditService audit;
    private final DatasetService datasets;
    private final StorageService store;
    private final WorkerRunner worker;
    private final TransferService transfers;
    private final ObjectMapper mapper;
    private final Map<String, AiGovernanceProvider> providers = new LinkedHashMap<>();

    AiGovernanceService(JdbcTemplate db, AuthService auth, AuditService audit, DatasetService datasets,
                        StorageService store, WorkerRunner worker, TransferService transfers,
                        ObjectMapper mapper, List<AiGovernanceProvider> providerBeans) {
        this.db = db;
        this.auth = auth;
        this.audit = audit;
        this.datasets = datasets;
        this.store = store;
        this.worker = worker;
        this.transfers = transfers;
        this.mapper = mapper;
        for (var p : providerBeans) {
            providers.put(p.key(), p);
        }
    }

    private String shortCode() {
        return "G-" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase(Locale.ROOT);
    }

    List<Map<String, Object>> listProviders(Principal actor, long wid) {
        auth.requireWorkspaceMember(actor, wid);
        List<Map<String, Object>> out = new ArrayList<>();
        for (var p : providers.values()) {
            var m = new LinkedHashMap<String, Object>();
            m.put("key", p.key());
            m.put("display_name", p.displayName());
            m.put("description", p.description());
            m.put("supported_job_types", p.supportedJobTypes());
            m.put("config_schema", p.configSchema());
            out.add(m);
        }
        return out;
    }

    private Map<String, Object> normalizeJob(Map<String, Object> raw) {
        var out = new LinkedHashMap<>(raw);
        for (String key : List.of("source_inputs", "pipeline_spec", "result_summary")) {
            Object v = out.get(key);
            if (v != null && !(v instanceof Map<?, ?>) && !(v instanceof List<?>)) {
                String txt = v.toString();
                try {
                    out.put(key, mapper.readValue(txt, Object.class));
                } catch (Exception ignored) {}
            }
        }
        return out;
    }

    List<Map<String, Object>> listJobs(Principal actor, long wid) {
        Set<String> roles = auth.requireWorkspaceMember(actor, wid);
        if (!datasets.canSeeDrafts(roles) && !roles.contains("reader")) {
            return List.of();
        }
        return db.queryForList("""
                SELECT j.*, u.display_name AS creator_name,
                       td.slug AS target_slug, tr.number AS target_version
                FROM ai_governance_job j
                JOIN app_user u ON u.id = j.created_by
                LEFT JOIN dataset td ON td.id = j.target_dataset_id
                LEFT JOIN revision tr ON tr.id = j.target_revision_id
                WHERE j.workspace_id = ?
                ORDER BY j.created_at DESC
                LIMIT 100
                """, wid).stream().map(this::normalizeJob).toList();
    }

    Map<String, Object> getJob(Principal actor, long wid, UUID jobId) {
        auth.requireWorkspaceMember(actor, wid);
        return normalizeJob(db.queryForMap("""
                SELECT j.*, u.display_name AS creator_name,
                       td.slug AS target_slug, tr.number AS target_version
                FROM ai_governance_job j
                JOIN app_user u ON u.id = j.created_by
                LEFT JOIN dataset td ON td.id = j.target_dataset_id
                LEFT JOIN revision tr ON tr.id = j.target_revision_id
                WHERE j.id = ? AND j.workspace_id = ?
                """, jobId, wid));
    }

    @Transactional
    @SuppressWarnings("unchecked")
    Map<String, Object> createJob(Principal actor, long wid, Map<String, Object> body) {
        auth.requireWorkspaceRole(actor, wid, "editor");
        String jobType = Objects.toString(body.get("job_type"), "DERIVED_DATASET").strip().toUpperCase(Locale.ROOT);
        check(Set.of("DERIVED_DATASET", "MASTER_DATA").contains(jobType), "治理模式无效，仅支持 DERIVED_DATASET 或 MASTER_DATA");
        String name = Card.clean(Objects.toString(body.get("name"), ""), 120);
        check(!name.isEmpty(), "请输入治理任务名称");
        String desc = Card.clean(Objects.toString(body.get("description"), ""), 1000);
        String defaultProvider = "MASTER_DATA".equals(jobType) ? "builtin_master_entity" : "builtin_merge_clean";
        String providerKey = Objects.toString(body.get("provider_key"), defaultProvider).strip();
        AiGovernanceProvider provider = providers.get(providerKey);
        check(provider != null, "未注册的 AI 治理扩展引擎：" + providerKey);
        check(provider.supportedJobTypes().contains(jobType), "引擎 " + providerKey + " 不支持模式 " + jobType);

        String masterDomain = Card.clean(Objects.toString(body.get("master_domain"), ""), 64);
        String entityKeyField = Card.clean(Objects.toString(body.get("entity_key_field"), ""), 64);
        if ("MASTER_DATA".equals(jobType)) {
            check(!masterDomain.isEmpty(), "主题主数据集模式须选择主数据主题域");
            check(!entityKeyField.isEmpty(), "主题主数据集模式须指定实体主键字段");
        }

        List<Map<String, Object>> rawSources = body.get("source_inputs") instanceof List<?> list
                ? (List<Map<String, Object>>) list : List.of();
        check(!rawSources.isEmpty(), "请至少选择一个源数据集");
        List<Map<String, Object>> normalizedSources = new ArrayList<>();
        for (var src : rawSources) {
            long srcDid = ((Number) src.get("dataset_id")).longValue();
            Long srcRid = src.get("revision_id") instanceof Number n ? n.longValue() : null;
            var resolved = resolveSourceRevision(wid, srcDid, srcRid);
            var item = new LinkedHashMap<String, Object>();
            item.put("dataset_id", srcDid);
            item.put("revision_id", resolved.get("id"));
            item.put("slug", resolved.get("slug"));
            item.put("title", resolved.get("title"));
            item.put("version_number", resolved.get("number"));
            if (src.get("field_mappings") instanceof Map<?, ?> fm) {
                item.put("field_mappings", fm);
            }
            normalizedSources.add(item);
        }

        String targetTitle = Card.clean(Objects.toString(body.get("target_title"), name), 100);
        String targetCategory = Card.clean(Objects.toString(body.get("target_category"),
                "MASTER_DATA".equals(jobType) ? "主题主数据" : "实验记录"), 64);
        String targetModality = Card.clean(Objects.toString(body.get("target_modality"), "表格"), 40);
        String targetTask = Card.clean(Objects.toString(body.get("target_task"),
                "MASTER_DATA".equals(jobType) ? "实体主数据融合" : "多模态对齐"), 80);
        String targetTags = Card.clean(Objects.toString(body.get("target_tags"),
                "MASTER_DATA".equals(jobType) ? "主题主数据,多源融合,AI治理产物" : "AI治理产物,多源融合"), 200);
        String targetLicense = Card.clean(Objects.toString(body.get("target_license"), "仅限内部科研"), 200);
        String targetKind = "MASTER_DATA".equals(jobType) ? "MASTER_DATA" : "DERIVED";
        String targetSlug = Card.clean(Objects.toString(body.get("target_slug"), ""), 96);

        Card card = new Card(targetSlug, targetTitle, targetModality, targetCategory, targetTask,
                desc.isEmpty() ? ("由 AI 治理任务「" + name + "」生成") : desc, "", "AI治理派生", targetLicense, targetTags);
        var created = datasets.createDataset(actor, wid, card, null, targetKind, masterDomain, entityKeyField);
        long targetDid = ((Number) created.get("id")).longValue();
        long targetRid = ((Number) created.get("revision_id")).longValue();

        Map<String, Object> pipelineSpec = body.get("pipeline_spec") instanceof Map<?, ?> ps
                ? new LinkedHashMap<>((Map<String, Object>) ps) : new LinkedHashMap<>();
        UUID jobId = UUID.randomUUID();
        String code = shortCode();
        db.update("""
                INSERT INTO ai_governance_job(
                    id, code, workspace_id, job_type, name, description, state, provider_key,
                    source_inputs, target_dataset_id, target_revision_id, master_domain, entity_key_field,
                    pipeline_spec, created_by
                ) VALUES (?,?,?,?,?,?,'DRAFT',?,?::jsonb,?,?,?,?,?::jsonb,?)
                """, jobId, code, wid, jobType, name, desc, providerKey,
                worker.toJson(normalizedSources), targetDid, targetRid, masterDomain, entityKeyField,
                worker.toJson(pipelineSpec), actor.userId());

        audit.record(wid, targetDid, targetRid, actor, "ai_governance_create", "ai_governance_job",
                jobId.toString(), null, "SUCCESS", code + " · " + jobType + " -> " + created.get("slug"),
                Map.of("provider_key", providerKey, "source_count", normalizedSources.size()));

        if (Boolean.TRUE.equals(body.get("auto_run"))) {
            return runJob(actor, wid, jobId);
        }
        return getJob(actor, wid, jobId);
    }

    private Map<String, Object> resolveSourceRevision(long wid, long did, Long rid) {
        if (rid != null) {
            return db.queryForMap("""
                    SELECT r.id, r.number, r.title, d.slug
                    FROM revision r JOIN dataset d ON d.id = r.dataset_id
                    WHERE d.workspace_id=? AND d.id=? AND r.id=? AND NOT d.archived
                    """, wid, did, rid);
        }
        var rows = db.queryForList("""
                SELECT r.id, r.number, r.title, d.slug
                FROM revision r JOIN dataset d ON d.id = r.dataset_id
                WHERE d.workspace_id=? AND d.id=? AND NOT d.archived
                ORDER BY (CASE WHEN r.state='PUBLISHED' THEN 1 ELSE 0 END) DESC, r.number DESC
                LIMIT 1
                """, wid, did);
        if (rows.isEmpty()) throw new ApiError(404, "NOT_FOUND", "源数据集不存在或已归档：" + did);
        return rows.get(0);
    }

    @Transactional
    Map<String, Object> runJob(Principal actor, long wid, UUID jobId) {
        auth.requireWorkspaceRole(actor, wid, "editor");
        var job = db.queryForMap("SELECT * FROM ai_governance_job WHERE id=? AND workspace_id=? FOR UPDATE", jobId, wid);
        String state = (String) job.get("state");
        if ("SUCCEEDED".equals(state)) {
            return getJob(actor, wid, jobId);
        }
        String providerKey = (String) job.get("provider_key");
        AiGovernanceProvider provider = providers.get(providerKey);
        if (provider == null) throw new ApiError(422, "PROVIDER_NOT_FOUND", "找不到治理引擎：" + providerKey);

        db.update("UPDATE ai_governance_job SET state='RUNNING', error_message='', updated_at=now() WHERE id=?", jobId);
        try {
            List<Map<String, Object>> sourceInputs = mapper.readValue(
                    Objects.toString(job.get("source_inputs"), "[]"), new TypeReference<>() {});
            Map<String, Object> pipelineSpec = mapper.readValue(
                    Objects.toString(job.get("pipeline_spec"), "{}"), new TypeReference<>() {});

            List<AiGovernanceProvider.SourceSlice> slices = new ArrayList<>();
            for (var src : sourceInputs) {
                long sDid = ((Number) src.get("dataset_id")).longValue();
                long sRid = ((Number) src.get("revision_id")).longValue();
                String sSlug = Objects.toString(src.get("slug"), "ds-" + sDid);
                String sTitle = Objects.toString(src.get("title"), sSlug);
                int sVer = ((Number) src.get("version_number")).intValue();
                @SuppressWarnings("unchecked")
                Map<String, String> fieldMappings = src.get("field_mappings") instanceof Map<?, ?> fm
                        ? convertStringMap((Map<Object, Object>) fm) : Map.of();

                var rawRows = db.queryForList("""
                        SELECT dr.payload::text
                        FROM data_row dr JOIN manifest_entry m ON m.asset_id = dr.asset_id
                        WHERE m.revision_id = ?
                        ORDER BY m.id, dr.ordinal
                        LIMIT 20000
                        """, String.class, sRid);
                List<Map<String, Object>> mappedRows = new ArrayList<>();
                for (String json : rawRows) {
                    Map<String, Object> row = mapper.readValue(json, new TypeReference<>() {});
                    if (!fieldMappings.isEmpty()) {
                        Map<String, Object> renamed = new LinkedHashMap<>();
                        for (var e : row.entrySet()) {
                            String newKey = fieldMappings.getOrDefault(e.getKey(), e.getKey());
                            renamed.put(newKey, e.getValue());
                        }
                        mappedRows.add(renamed);
                    } else {
                        mappedRows.add(row);
                    }
                }
                slices.add(new AiGovernanceProvider.SourceSlice(sDid, sSlug, sTitle, sRid, sVer, mappedRows));
            }

            var ctx = new AiGovernanceProvider.GovernanceContext(
                    jobId, (String) job.get("code"), (String) job.get("job_type"), (String) job.get("name"),
                    Objects.toString(job.get("master_domain"), ""),
                    Objects.toString(job.get("entity_key_field"), ""),
                    pipelineSpec, slices
            );
            var res = provider.execute(ctx);

            long targetDid = ((Number) job.get("target_dataset_id")).longValue();
            long targetRid = ((Number) job.get("target_revision_id")).longValue();

            if (res.externalPending()) {
                db.update("""
                        UPDATE ai_governance_job SET state='QUEUED', result_summary=?::jsonb, updated_at=now()
                        WHERE id=?
                        """, worker.toJson(res.summary()), jobId);
                return getJob(actor, wid, jobId);
            }

            // Persist governed CSV asset and attach to target draft revision
            byte[] csvBytes = res.csvBytes();
            StorageService.StoredObject stored = store.storeDirect(wid, new ByteArrayInputStream(csvBytes), csvBytes.length);
            Path rawPath = store.resolveVerified(stored.storageKey(), stored.sha256());
            db.update("""
                    INSERT INTO asset(id, workspace_id, storage_key, sha256, bytes, kind, row_count, missing_rows, duplicate_rows, metadata)
                    VALUES (?,?,?,?,?,'csv',0,0,0,'{}'::jsonb)
                    """, stored.assetId(), wid, stored.storageKey(), stored.sha256(), stored.bytes());

            var inspected = worker.inspectStructuredAndStageRows(stored.assetId(), rawPath, "csv", "{}", "", null);
            int rows = inspected.error() == null ? inspected.rows() : 0;
            int missing = inspected.error() == null ? inspected.missing() : 0;
            int dup = inspected.error() == null ? inspected.duplicates() : 0;
            db.update("UPDATE asset SET row_count=?, missing_rows=?, duplicate_rows=? WHERE id=?",
                    rows, missing, dup, stored.assetId());

            String entryPath = "governed/" + res.filename();
            db.update("""
                    INSERT INTO manifest_entry(revision_id, asset_id, subset, split, path, modality, sample_id)
                    VALUES (?,?,'default','other',?,'csv','')
                    ON CONFLICT (revision_id, subset, split, path) DO UPDATE SET asset_id = EXCLUDED.asset_id
                    """, targetRid, stored.assetId(), entryPath);

            String newDigest = transfers.computeRevisionManifestDigest(targetRid);
            db.update("""
                    UPDATE revision SET readme_md=?, manifest_digest=?, generation=generation+1, updated_at=clock_timestamp()
                    WHERE id=?
                    """, res.reportMarkdown(), newDigest, targetRid);

            // Record lineage edges
            String relType = "MASTER_DATA".equals(job.get("job_type")) ? "MASTER_ENTITY_MERGE" : "DERIVED_FROM";
            for (var s : slices) {
                db.update("""
                        INSERT INTO dataset_lineage(workspace_id, source_dataset_id, source_revision_id,
                            target_dataset_id, target_revision_id, job_id, relation_type, transform_summary)
                        VALUES (?,?,?,?,?,?,?,?)
                        ON CONFLICT DO NOTHING
                        """, wid, s.datasetId(), s.revisionId(), targetDid, targetRid, jobId, relType,
                        job.get("code") + " · " + providerKey + " (" + s.rows().size() + " 行)");
            }

            Map<String, Object> summary = new LinkedHashMap<>(res.summary());
            summary.put("asset_id", stored.assetId().toString());
            summary.put("output_path", entryPath);
            summary.put("output_rows", rows);
            summary.put("output_bytes", stored.bytes());
            summary.put("manifest_digest", newDigest);

            db.update("""
                    UPDATE ai_governance_job SET state='SUCCEEDED', result_summary=?::jsonb, finished_at=now(), updated_at=now()
                    WHERE id=?
                    """, worker.toJson(summary), jobId);
            audit.record(wid, targetDid, targetRid, actor, "ai_governance_run", "ai_governance_job",
                    jobId.toString(), null, "SUCCESS", job.get("code") + " -> " + rows + " 行", summary);
            return getJob(actor, wid, jobId);
        } catch (Exception ex) {
            String msg = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
            db.update("UPDATE ai_governance_job SET state='FAILED', error_message=?, finished_at=now(), updated_at=now() WHERE id=?",
                    msg.substring(0, Math.min(1000, msg.length())), jobId);
            throw ex instanceof ApiError ae ? ae : new ApiError(500, "GOVERNANCE_FAILED", "AI 治理任务执行失败：" + msg);
        }
    }

    @Transactional
    @SuppressWarnings("unchecked")
    Map<String, Object> callbackJob(Principal actor, long wid, UUID jobId, Map<String, Object> body) {
        auth.requireWorkspaceRole(actor, wid, "editor");
        var job = db.queryForMap("SELECT * FROM ai_governance_job WHERE id=? AND workspace_id=? FOR UPDATE", jobId, wid);
        String nextState = Objects.toString(body.get("state"), "SUCCEEDED").strip().toUpperCase(Locale.ROOT);
        check(Set.of("SUCCEEDED", "FAILED").contains(nextState), "回调状态仅支持 SUCCEEDED 或 FAILED");
        Map<String, Object> summary = body.get("result_summary") instanceof Map<?, ?> rs
                ? new LinkedHashMap<>((Map<String, Object>) rs) : new LinkedHashMap<>();
        String errMsg = Card.clean(Objects.toString(body.get("error_message"), ""), 1000);
        long targetDid = ((Number) job.get("target_dataset_id")).longValue();
        long targetRid = ((Number) job.get("target_revision_id")).longValue();

        if ("SUCCEEDED".equals(nextState)) {
            String readme = Objects.toString(body.get("readme_md"), "");
            if (!readme.isBlank()) {
                db.update("UPDATE revision SET readme_md=?, generation=generation+1, updated_at=clock_timestamp() WHERE id=?",
                        Card.clean(readme, 64000), targetRid);
            }
            try {
                List<Map<String, Object>> sourceInputs = mapper.readValue(
                        Objects.toString(job.get("source_inputs"), "[]"), new TypeReference<>() {});
                String relType = "MASTER_DATA".equals(job.get("job_type")) ? "MASTER_ENTITY_MERGE" : "DERIVED_FROM";
                for (var s : sourceInputs) {
                    db.update("""
                            INSERT INTO dataset_lineage(workspace_id, source_dataset_id, source_revision_id,
                                target_dataset_id, target_revision_id, job_id, relation_type, transform_summary)
                            VALUES (?,?,?,?,?,?,?,?) ON CONFLICT DO NOTHING
                            """, wid, ((Number) s.get("dataset_id")).longValue(),
                            ((Number) s.get("revision_id")).longValue(), targetDid, targetRid, jobId,
                            relType, job.get("code") + " · external_callback");
                }
            } catch (Exception ignored) {}
        }

        db.update("""
                UPDATE ai_governance_job SET state=?, result_summary=?::jsonb, error_message=?,
                finished_at=now(), updated_at=now() WHERE id=?
                """, nextState, worker.toJson(summary), errMsg, jobId);
        audit.record(wid, targetDid, targetRid, actor, "ai_governance_callback", "ai_governance_job",
                jobId.toString(), null, "SUCCEEDED".equals(nextState) ? "SUCCESS" : "FAILED",
                job.get("code") + " callback -> " + nextState, summary);
        return getJob(actor, wid, jobId);
    }

    private static Map<String, String> convertStringMap(Map<Object, Object> raw) {
        Map<String, String> out = new LinkedHashMap<>();
        for (var e : raw.entrySet()) {
            out.put(String.valueOf(e.getKey()), String.valueOf(e.getValue()));
        }
        return out;
    }

    static byte[] rowsToCsv(List<String> headers, List<Map<String, Object>> rows) {
        StringBuilder sb = new StringBuilder("\uFEFF");
        for (int i = 0; i < headers.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(DictionaryService.csvEscape(headers.get(i)));
        }
        sb.append('\n');
        for (var row : rows) {
            for (int i = 0; i < headers.size(); i++) {
                if (i > 0) sb.append(',');
                Object val = row.get(headers.get(i));
                sb.append(DictionaryService.csvEscape(val == null ? "" : String.valueOf(val)));
            }
            sb.append('\n');
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    @Component
    static class BuiltinMergeCleanProvider implements AiGovernanceProvider {
        @Override public String key() { return "builtin_merge_clean"; }
        @Override public String displayName() { return "内置多源融合清洗引擎"; }
        @Override public String description() { return "将 1..N 个源数据集的结构化记录合并、过滤空行、按字段去重并保留来源血缘列，生成新的派生数据集。"; }
        @Override public Set<String> supportedJobTypes() { return Set.of("DERIVED_DATASET"); }
        @Override public Map<String, Object> configSchema() {
            return Map.of(
                    "dedup_by", "可选：去重键字段（如 sample_id）",
                    "drop_empty_rows", "布尔值：是否过滤全空记录",
                    "select_fields", "可选数组：仅保留指定字段"
            );
        }

        @Override
        public GovernanceResult execute(GovernanceContext ctx) {
            String dedupBy = Objects.toString(ctx.pipelineSpec().get("dedup_by"), "").strip();
            boolean dropEmpty = !Boolean.FALSE.equals(ctx.pipelineSpec().get("drop_empty_rows"));
            Set<String> headers = new LinkedHashSet<>();
            List<Map<String, Object>> outRows = new ArrayList<>();
            Set<String> seenKeys = new HashSet<>();
            int inputRows = 0, dropped = 0, deduped = 0;

            for (var s : ctx.sources()) {
                for (var r : s.rows()) {
                    inputRows++;
                    if (dropEmpty && r.values().stream().allMatch(v -> v == null || String.valueOf(v).isBlank())) {
                        dropped++;
                        continue;
                    }
                    if (!dedupBy.isEmpty()) {
                        String key = Objects.toString(r.get(dedupBy), "");
                        if (!key.isEmpty() && !seenKeys.add(key)) {
                            deduped++;
                            continue;
                        }
                    }
                    Map<String, Object> nr = new LinkedHashMap<>(r);
                    nr.put("_source_dataset", s.slug());
                    nr.put("_source_version", "v" + s.versionNumber());
                    headers.addAll(nr.keySet());
                    outRows.add(nr);
                }
            }
            if (headers.isEmpty()) {
                headers.add("_source_dataset");
                headers.add("_source_version");
            }
            List<String> headerList = new ArrayList<>(headers);
            byte[] csv = rowsToCsv(headerList, outRows);
            StringBuilder md = new StringBuilder();
            md.append("# ").append(ctx.name()).append("\n\n");
            md.append("- **数据集形态**：AI 治理派生数据集 (`DERIVED_DATASET`)\n");
            md.append("- **治理任务**：`").append(ctx.jobCode()).append("` · 引擎 `").append(key()).append("`\n");
            md.append("- **输入源数量**：").append(ctx.sources().size()).append(" 个数据集（共 ").append(inputRows).append(" 行）\n");
            md.append("- **输出记录数**：").append(outRows.size()).append(" 行（过滤空行 ").append(dropped).append("，去重 ").append(deduped).append("）\n\n");
            md.append("## 上游来源血缘\n\n| 标识 | 名称 | 版本 | 输入行数 |\n|---|---|---|---|\n");
            for (var s : ctx.sources()) {
                md.append("| `").append(s.slug()).append("` | ").append(s.title()).append(" | v")
                        .append(s.versionNumber()).append(" | ").append(s.rows().size()).append(" |\n");
            }
            return new GovernanceResult(false, "derived_output.csv", csv, md.toString(), Map.of(
                    "input_rows", inputRows, "output_rows", outRows.size(),
                    "dropped_empty", dropped, "deduplicated", deduped,
                    "source_count", ctx.sources().size()
            ));
        }
    }

    @Component
    static class BuiltinMasterEntityProvider implements AiGovernanceProvider {
        @Override public String key() { return "builtin_master_entity"; }
        @Override public String displayName() { return "内置实体主数据融合引擎"; }
        @Override public String description() { return "按实体主键（如受试者 subject_id、设备 device_id）跨多源数据集聚合冲突字段，生成黄金主题主数据集。"; }
        @Override public Set<String> supportedJobTypes() { return Set.of("MASTER_DATA"); }
        @Override public Map<String, Object> configSchema() {
            return Map.of(
                    "entity_key_field", "必填：实体主键字段名",
                    "conflict_strategy", "latest_non_null（默认）或 first_non_null"
            );
        }

        @Override
        public GovernanceResult execute(GovernanceContext ctx) {
            String keyField = ctx.entityKeyField();
            String strategy = Objects.toString(ctx.pipelineSpec().get("conflict_strategy"), "latest_non_null");
            Map<String, Map<String, Object>> entities = new LinkedHashMap<>();
            Map<String, Set<String>> entitySources = new LinkedHashMap<>();
            Set<String> headers = new LinkedHashSet<>();
            headers.add(keyField);
            int inputRows = 0, skippedNoKey = 0, conflicts = 0;

            for (var s : ctx.sources()) {
                for (var r : s.rows()) {
                    inputRows++;
                    String eKey = Objects.toString(r.get(keyField), "").strip();
                    if (eKey.isEmpty()) {
                        skippedNoKey++;
                        continue;
                    }
                    Map<String, Object> golden = entities.computeIfAbsent(eKey, k -> {
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put(keyField, k);
                        return m;
                    });
                    entitySources.computeIfAbsent(eKey, k -> new LinkedHashSet<>())
                            .add(s.slug() + "@v" + s.versionNumber());
                    for (var e : r.entrySet()) {
                        String col = e.getKey();
                        if (col.equals(keyField)) continue;
                        headers.add(col);
                        Object nv = e.getValue();
                        boolean hasNew = nv != null && !String.valueOf(nv).isBlank();
                        if (!hasNew) continue;
                        Object ov = golden.get(col);
                        boolean hasOld = ov != null && !String.valueOf(ov).isBlank();
                        if (hasOld && !String.valueOf(ov).equals(String.valueOf(nv))) {
                            conflicts++;
                            if (!"first_non_null".equals(strategy)) {
                                golden.put(col, nv);
                            }
                        } else if (!hasOld) {
                            golden.put(col, nv);
                        }
                    }
                }
            }
            headers.add("_master_domain");
            headers.add("_entity_sources");
            headers.add("_source_count");
            List<Map<String, Object>> outRows = new ArrayList<>();
            for (var entry : entities.entrySet()) {
                var row = new LinkedHashMap<>(entry.getValue());
                Set<String> srcs = entitySources.getOrDefault(entry.getKey(), Set.of());
                row.put("_master_domain", ctx.masterDomain());
                row.put("_entity_sources", String.join(";", srcs));
                row.put("_source_count", srcs.size());
                outRows.add(row);
            }
            byte[] csv = rowsToCsv(new ArrayList<>(headers), outRows);
            StringBuilder md = new StringBuilder();
            md.append("# ").append(ctx.name()).append("\n\n");
            md.append("- **数据集形态**：主题主数据集 (`MASTER_DATA`)\n");
            md.append("- **主数据主题域**：`").append(ctx.masterDomain()).append("`\n");
            md.append("- **实体主键字段**：`").append(keyField).append("`\n");
            md.append("- **冲突融合策略**：`").append(strategy).append("`（冲突字段次 ").append(conflicts).append("）\n");
            md.append("- **融合结果**：输入 ").append(inputRows).append(" 行 → 生成 **").append(outRows.size())
                    .append("** 条唯一黄金实体记录（跳过无主键 ").append(skippedNoKey).append(" 行）\n\n");
            md.append("## 源数据集血缘\n\n| 标识 | 名称 | 版本 | 输入行数 |\n|---|---|---|---|\n");
            for (var s : ctx.sources()) {
                md.append("| `").append(s.slug()).append("` | ").append(s.title()).append(" | v")
                        .append(s.versionNumber()).append(" | ").append(s.rows().size()).append(" |\n");
            }
            return new GovernanceResult(false, "master_" + ctx.masterDomain() + ".csv", csv, md.toString(), Map.of(
                    "input_rows", inputRows, "entity_count", outRows.size(),
                    "skipped_no_key", skippedNoKey, "conflicts_resolved", conflicts,
                    "master_domain", ctx.masterDomain(), "entity_key_field", keyField
            ));
        }
    }

    @Component
    static class ExternalAiAgentProvider implements AiGovernanceProvider {
        @Override public String key() { return "external_ai_agent"; }
        @Override public String displayName() { return "外部 AI Agent / 管线扩展口"; }
        @Override public String description() { return "预留 SPI 扩展点：创建任务与目标数据集草稿并置为排队态，由外部 LLM Agent 或科研 Python 管线拉取源数据、回写结果并回调完成。"; }
        @Override public Set<String> supportedJobTypes() { return Set.of("DERIVED_DATASET", "MASTER_DATA"); }
        @Override public Map<String, Object> configSchema() {
            return Map.of("agent_endpoint", "可选：外部 Agent 标识", "prompt", "可选：治理指令说明");
        }

        @Override
        public GovernanceResult execute(GovernanceContext ctx) {
            return new GovernanceResult(true, "", new byte[0], "", Map.of(
                    "status", "WAITING_EXTERNAL_AGENT",
                    "source_count", ctx.sources().size(),
                    "instruction", "请通过 SDK 拉取源数据集，上传治理产物至目标草稿后调用 /ai/governance/jobs/{jobId}/callback"
            ));
        }
    }
}
