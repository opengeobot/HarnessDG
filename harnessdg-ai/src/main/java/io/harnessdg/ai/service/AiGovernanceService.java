package io.harnessdg.ai.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.harnessdg.ai.etl.EtlOperatorCatalog;
import io.harnessdg.ai.repository.AiGovernanceRepository;
import io.harnessdg.ai.spi.AiGovernanceProvider;
import io.harnessdg.auth.service.AuthService;
import io.harnessdg.common.exception.ApiError;
import io.harnessdg.common.model.Card;
import io.harnessdg.common.model.PageResult;
import io.harnessdg.common.model.Principal;
import io.harnessdg.common.service.AuditService;
import io.harnessdg.common.service.StorageService;
import io.harnessdg.common.service.WorkerRunner;
import io.harnessdg.dataset.service.DatasetService;
import io.harnessdg.dataset.service.TransferService;
import java.io.ByteArrayInputStream;
import java.nio.file.Path;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import static io.harnessdg.common.exception.ApiError.check;

@Service
public class AiGovernanceService {
    private final AiGovernanceRepository repo;
    private final AuthService auth;
    private final AuditService audit;
    private final DatasetService datasets;
    private final StorageService store;
    private final WorkerRunner worker;
    private final TransferService transfers;
    private final MasterDataModelService mdm;
    private final GovernanceSkillService skills;
    private final TransactionTemplate tx;
    private final ObjectMapper mapper;
    private final io.harnessdg.common.spi.StructuredRowReader rowReader;
    private final io.harnessdg.common.service.CasService cas;
    private final Map<String, AiGovernanceProvider> providers = new LinkedHashMap<>();

    public AiGovernanceService(AiGovernanceRepository repo, AuthService auth, AuditService audit, DatasetService datasets,
                               StorageService store, WorkerRunner worker, TransferService transfers,
                               MasterDataModelService mdm, GovernanceSkillService skills,
                               TransactionTemplate tx, ObjectMapper mapper, List<AiGovernanceProvider> providerBeans) {
        this(repo, auth, audit, datasets, store, worker, transfers, mdm, skills, tx, mapper, providerBeans, null, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public AiGovernanceService(AiGovernanceRepository repo, AuthService auth, AuditService audit, DatasetService datasets,
                               StorageService store, WorkerRunner worker, TransferService transfers,
                               MasterDataModelService mdm, GovernanceSkillService skills,
                               TransactionTemplate tx, ObjectMapper mapper, List<AiGovernanceProvider> providerBeans,
                               io.harnessdg.common.spi.StructuredRowReader rowReader,
                               io.harnessdg.common.service.CasService cas) {
        this.repo = repo;
        this.auth = auth;
        this.audit = audit;
        this.datasets = datasets;
        this.store = store;
        this.worker = worker;
        this.transfers = transfers;
        this.mdm = mdm;
        this.skills = skills;
        this.tx = tx;
        this.mapper = mapper;
        this.rowReader = rowReader;
        this.cas = cas;
        for (var p : providerBeans) {
            if ("multimodal_etl_engine".equals(p.key())) providers.put(p.key(), p);
        }
        for (var p : providerBeans) {
            if ("llm_ai_agent".equals(p.key())) providers.putIfAbsent(p.key(), p);
        }
        for (var p : providerBeans) {
            providers.putIfAbsent(p.key(), p);
        }
    }

    private String shortCode() {
        return "G-" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase(Locale.ROOT);
    }

    public List<Map<String, Object>> listProviders(Principal actor, long wid) {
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
        for (String key : List.of("source_inputs", "pipeline_spec", "result_summary", "execution_log",
                "source_modalities", "etl_steps", "quality_report", "preview_snapshot")) {
            Object v = out.get(key);
            if (v != null && !(v instanceof Map<?, ?>) && !(v instanceof List<?>)) {
                try {
                    out.put(key, mapper.readValue(v.toString(), Object.class));
                } catch (Exception ignored) {}
            }
        }
        return out;
    }

    public List<Map<String, Object>> listJobs(Principal actor, long wid, String jobType, String state, String q) {
        Set<String> roles = auth.requireWorkspaceMember(actor, wid);
        if (!datasets.canSeeDrafts(roles) && !roles.contains("reader")) {
            return List.of();
        }
        String jt = jobType == null ? "" : jobType.strip().toUpperCase(Locale.ROOT);
        String st = state == null ? "" : state.strip().toUpperCase(Locale.ROOT);
        String kw = q == null ? "" : q.strip().toLowerCase(Locale.ROOT);
        return repo.listJobs(wid, jt, st, kw, "%" + kw + "%").stream().map(this::normalizeJob).toList();
    }

    public Map<String, Object> listJobsPaged(Principal actor, long wid, String jobType, String state, String q,
                                             int page, int pageSize) {
        Set<String> roles = auth.requireWorkspaceMember(actor, wid);
        int safeSize = PageResult.clampPageSize(pageSize, 10, 100);
        if (!datasets.canSeeDrafts(roles) && !roles.contains("reader")) {
            return PageResult.of(List.of(), 0L, 1, safeSize);
        }
        String jt = jobType == null ? "" : jobType.strip().toUpperCase(Locale.ROOT);
        String st = state == null ? "" : state.strip().toUpperCase(Locale.ROOT);
        String kw = q == null ? "" : q.strip().toLowerCase(Locale.ROOT);
        long total = repo.countJobs(wid, jt, st, kw, "%" + kw + "%");
        int totalPages = PageResult.totalPages(total, safeSize);
        int safePage = Math.min(PageResult.clampPage(page), totalPages);
        int offset = (safePage - 1) * safeSize;
        var items = repo.listJobsPaged(wid, jt, st, kw, "%" + kw + "%", safeSize, offset)
                .stream().map(this::normalizeJob).toList();
        return PageResult.of(items, total, safePage, safeSize);
    }

    public Map<String, Object> getJob(Principal actor, long wid, UUID jobId) {
        auth.requireWorkspaceMember(actor, wid);
        return normalizeJob(repo.findJobDetail(jobId, wid));
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> normalizeSources(long wid, Object raw) {
        List<Map<String, Object>> rawSources = raw instanceof List<?> list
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
        return normalizedSources;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> createJob(Principal actor, long wid, Map<String, Object> body) {
        UUID jobId = tx.execute(status -> {
            auth.requireWorkspaceRole(actor, wid, "editor");
            String jobType = Objects.toString(body.get("job_type"), "DERIVED_DATASET").strip().toUpperCase(Locale.ROOT);
            check(Set.of("DERIVED_DATASET", "MASTER_DATA").contains(jobType), "治理模式无效，仅支持 DERIVED_DATASET 或 MASTER_DATA");
            String name = Card.clean(Objects.toString(body.get("name"), ""), 120);
            check(!name.isEmpty(), "请输入治理任务名称");
            String desc = Card.clean(Objects.toString(body.get("description"), ""), 1000);
            String aiPrompt = Card.clean(Objects.toString(body.get("ai_prompt"), ""), 4000);

            Long skillId = body.get("skill_id") instanceof Number n ? n.longValue() : null;
            Map<String, Object> skillSpec = skillId != null ? skills.resolveAccessibleSkillSpec(wid, skillId) : Map.of();

            String defaultProvider = "MASTER_DATA".equals(jobType) ? "builtin_master_entity" : "builtin_merge_clean";
            if (!skillSpec.isEmpty() && skillSpec.get("recommended_provider") != null) {
                defaultProvider = String.valueOf(skillSpec.get("recommended_provider"));
            }
            String providerKey = Objects.toString(body.get("provider_key"), defaultProvider).strip();
            if (providerKey.isEmpty()) providerKey = defaultProvider;
            AiGovernanceProvider provider = providers.get(providerKey);
            check(provider != null, "未注册的 AI 治理扩展引擎：" + providerKey);
            check(provider.supportedJobTypes().contains(jobType), "引擎 " + providerKey + " 不支持模式 " + jobType);

            Long modelVersionId = body.get("master_model_version_id") instanceof Number n ? n.longValue() : null;
            Long modelId = null;
            String masterDomain = Card.clean(Objects.toString(body.get("master_domain"), ""), 64);
            String entityKeyField = Card.clean(Objects.toString(body.get("entity_key_field"), ""), 64);
            if (modelVersionId != null) {
                var mv = mdm.getPublishedVersionSpec(wid, modelVersionId);
                modelId = ((Number) mv.get("master_model_id")).longValue();
                masterDomain = Objects.toString(mv.get("master_domain"), masterDomain);
                entityKeyField = Objects.toString(mv.get("entity_key_field"), entityKeyField);
            }
            if ("MASTER_DATA".equals(jobType)) {
                check(!masterDomain.isEmpty(), "主题主数据集模式须选择主数据主题域或主数据模型");
                check(!entityKeyField.isEmpty(), "主题主数据集模式须指定实体主键字段或主数据模型");
            }

            List<Map<String, Object>> normalizedSources = normalizeSources(wid, body.get("source_inputs"));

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

            if (modelId != null && modelVersionId != null) {
                repo.bindDatasetMasterModel(targetDid, modelId, modelVersionId);
            }

            Map<String, Object> pipelineSpec = new LinkedHashMap<>();
            if (!skillSpec.isEmpty() && skillSpec.get("pipeline_template") instanceof Map<?, ?> tpl) {
                pipelineSpec.putAll((Map<String, Object>) tpl);
            }
            if (body.get("pipeline_spec") instanceof Map<?, ?> ps) {
                pipelineSpec.putAll((Map<String, Object>) ps);
            }

            List<Map<String, Object>> etlSteps = EtlOperatorCatalog.sanitizeSteps(body.get("etl_steps"));
            if (etlSteps.isEmpty() && !skillSpec.isEmpty()) {
                etlSteps = EtlOperatorCatalog.sanitizeSteps(skillSpec.get("etl_steps_template"));
            }
            List<String> sourceModalities = body.get("source_modalities") instanceof List<?> ml
                    ? ml.stream().map(String::valueOf).toList() : List.of();
            String outputFormat = Objects.toString(body.get("output_format"),
                    Objects.toString(pipelineSpec.get("output_format"), "csv")).strip().toLowerCase(Locale.ROOT);
            if (!Set.of("csv", "jsonl").contains(outputFormat)) outputFormat = "csv";
            Long targetSchemaVersionId = body.get("target_schema_version_id") instanceof Number n ? n.longValue() : null;

            UUID id = UUID.randomUUID();
            String code = shortCode();
            repo.insertJob(id, code, wid, jobType, name, desc, providerKey,
                    worker.toJson(normalizedSources), targetDid, targetRid, masterDomain, entityKeyField,
                    modelId, modelVersionId, skillId, aiPrompt, worker.toJson(pipelineSpec),
                    worker.toJson(sourceModalities), worker.toJson(etlSteps), outputFormat,
                    targetSchemaVersionId, actor.userId());

            if (skillId != null) skills.incrementUsage(skillId);

            audit.record(wid, targetDid, targetRid, actor, "ai_governance_create", "ai_governance_job",
                    id.toString(), null, "SUCCESS", code + " · " + jobType + " -> " + created.get("slug"),
                    Map.of("provider_key", providerKey, "source_count", normalizedSources.size()));
            return id;
        });

        if (Boolean.TRUE.equals(body.get("auto_run"))) {
            return runJob(actor, wid, jobId);
        }
        return getJob(actor, wid, jobId);
    }

    @Transactional
    public Map<String, Object> updateJob(Principal actor, long wid, UUID jobId, Map<String, Object> body) {
        auth.requireWorkspaceRole(actor, wid, "editor");
        var cur = repo.lockJob(jobId, wid);
        String curState = (String) cur.get("state");
        check(Set.of("DRAFT", "FAILED", "CANCELLED").contains(curState),
                "仅草稿、失败或已取消状态下的任务允许编辑；已完成任务请点击「复制」生成新任务");

        String jobType = (String) cur.get("job_type");
        String name = body.containsKey("name") ? Card.clean(Objects.toString(body.get("name"), ""), 120) : (String) cur.get("name");
        check(!name.isEmpty(), "治理任务名称不能为空");
        String desc = body.containsKey("description") ? Card.clean(Objects.toString(body.get("description"), ""), 1000) : Objects.toString(cur.get("description"), "");
        String aiPrompt = body.containsKey("ai_prompt") ? Card.clean(Objects.toString(body.get("ai_prompt"), ""), 4000) : Objects.toString(cur.get("ai_prompt"), "");
        String providerKey = body.containsKey("provider_key")
                ? Objects.toString(body.get("provider_key"), (String) cur.get("provider_key")).strip()
                : (String) cur.get("provider_key");
        AiGovernanceProvider provider = providers.get(providerKey);
        check(provider != null && provider.supportedJobTypes().contains(jobType), "治理引擎不支持当前任务模式：" + providerKey);

        Long skillId = cur.get("skill_id") instanceof Number n ? n.longValue() : null;
        if (body.containsKey("skill_id")) {
            skillId = body.get("skill_id") instanceof Number n ? n.longValue() : null;
            if (skillId != null) skills.resolveAccessibleSkillSpec(wid, skillId);
        }

        Long modelVersionId = cur.get("master_model_version_id") instanceof Number n ? n.longValue() : null;
        Long modelId = cur.get("master_model_id") instanceof Number n ? n.longValue() : null;
        String masterDomain = body.containsKey("master_domain")
                ? Card.clean(Objects.toString(body.get("master_domain"), ""), 64)
                : Objects.toString(cur.get("master_domain"), "");
        String entityKeyField = body.containsKey("entity_key_field")
                ? Card.clean(Objects.toString(body.get("entity_key_field"), ""), 64)
                : Objects.toString(cur.get("entity_key_field"), "");

        if (body.containsKey("master_model_version_id")) {
            modelVersionId = body.get("master_model_version_id") instanceof Number n ? n.longValue() : null;
            if (modelVersionId != null) {
                var mv = mdm.getPublishedVersionSpec(wid, modelVersionId);
                modelId = ((Number) mv.get("master_model_id")).longValue();
                masterDomain = Objects.toString(mv.get("master_domain"), masterDomain);
                entityKeyField = Objects.toString(mv.get("entity_key_field"), entityKeyField);
            } else {
                modelId = null;
            }
        }

        String srcJson = Objects.toString(cur.get("source_inputs"), "[]");
        if (body.containsKey("source_inputs")) {
            srcJson = worker.toJson(normalizeSources(wid, body.get("source_inputs")));
        }
        String specJson = Objects.toString(cur.get("pipeline_spec"), "{}");
        if (body.get("pipeline_spec") instanceof Map<?, ?> ps) {
            specJson = worker.toJson(ps);
        }
        String modsJson = Objects.toString(cur.get("source_modalities"), "[]");
        if (body.get("source_modalities") instanceof List<?> ml) {
            modsJson = worker.toJson(ml);
        }
        String stepsJson = Objects.toString(cur.get("etl_steps"), "[]");
        if (body.containsKey("etl_steps")) {
            stepsJson = worker.toJson(EtlOperatorCatalog.sanitizeSteps(body.get("etl_steps")));
        }
        String outFmt = Objects.toString(cur.get("output_format"), "csv");
        if (body.containsKey("output_format")) {
            String f = Objects.toString(body.get("output_format"), "csv").strip().toLowerCase(Locale.ROOT);
            if (Set.of("csv", "jsonl").contains(f)) outFmt = f;
        }
        Long targetSchemaVerId = cur.get("target_schema_version_id") instanceof Number n ? n.longValue() : null;
        if (body.containsKey("target_schema_version_id")) {
            targetSchemaVerId = body.get("target_schema_version_id") instanceof Number n ? n.longValue() : null;
        }

        repo.updateJobDraft(jobId, name, desc, providerKey, skillId, modelId, modelVersionId,
                masterDomain, entityKeyField, srcJson, specJson, aiPrompt,
                modsJson, stepsJson, outFmt, targetSchemaVerId);

        Long targetDid = cur.get("target_dataset_id") instanceof Number n ? n.longValue() : null;
        Long targetRid = cur.get("target_revision_id") instanceof Number n ? n.longValue() : null;
        if (targetDid != null && modelId != null) {
            repo.updateDatasetMasterModelAndDomain(targetDid, modelId, modelVersionId, masterDomain, entityKeyField);
        }
        if (targetRid != null) {
            repo.updateTargetDraftRevisionMeta(targetRid, name.length() > 100 ? name.substring(0, 100) : name, desc);
        }
        audit.record(wid, targetDid, targetRid, actor, "ai_governance_edit", "ai_governance_job",
                jobId.toString(), null, "SUCCESS", cur.get("code") + " 编辑更新", Map.of("provider_key", providerKey));
        return getJob(actor, wid, jobId);
    }

    @Transactional
    public Map<String, Object> cloneJob(Principal actor, long wid, UUID jobId, Map<String, Object> body) {
        auth.requireWorkspaceRole(actor, wid, "editor");
        var src = getJob(actor, wid, jobId);
        var req = new LinkedHashMap<String, Object>();
        req.put("job_type", src.get("job_type"));
        req.put("name", Card.clean(Objects.toString(body.get("name"), src.get("name") + "（副本）"), 120));
        req.put("description", Objects.toString(src.get("description"), ""));
        req.put("provider_key", src.get("provider_key"));
        req.put("source_inputs", src.get("source_inputs"));
        req.put("master_domain", Objects.toString(src.get("master_domain"), ""));
        req.put("entity_key_field", Objects.toString(src.get("entity_key_field"), ""));
        if (src.get("master_model_version_id") != null) req.put("master_model_version_id", src.get("master_model_version_id"));
        if (src.get("skill_id") != null) req.put("skill_id", src.get("skill_id"));
        req.put("ai_prompt", Objects.toString(src.get("ai_prompt"), ""));
        req.put("pipeline_spec", src.get("pipeline_spec"));
        req.put("source_modalities", src.get("source_modalities") instanceof List<?> l ? l : List.of());
        req.put("etl_steps", src.get("etl_steps") instanceof List<?> l ? l : List.of());
        req.put("output_format", Objects.toString(src.get("output_format"), "csv"));
        req.put("auto_run", Boolean.TRUE.equals(body.get("auto_run")));
        var cloned = createJob(actor, wid, req);
        audit.record(wid, null, null, actor, "ai_governance_clone", "ai_governance_job",
                Objects.toString(cloned.get("id"), ""), null, "SUCCESS",
                src.get("code") + " -> " + cloned.get("code"), Map.of("source_job_id", jobId.toString()));
        return cloned;
    }

    @Transactional
    public Map<String, Object> cancelJob(Principal actor, long wid, UUID jobId) {
        auth.requireWorkspaceRole(actor, wid, "editor");
        var cur = repo.lockJob(jobId, wid);
        String st = (String) cur.get("state");
        check(Set.of("DRAFT", "QUEUED", "FAILED").contains(st), "仅草稿、排队中或失败状态的任务允许取消");
        repo.setJobState(jobId, "CANCELLED");
        audit.record(wid, null, null, actor, "ai_governance_cancel", "ai_governance_job",
                jobId.toString(), null, "SUCCESS", String.valueOf(cur.get("code")), Map.of());
        return getJob(actor, wid, jobId);
    }

    @Transactional
    public Map<String, Object> deleteJob(Principal actor, long wid, UUID jobId) {
        auth.requireWorkspaceRole(actor, wid, "editor");
        var cur = repo.lockJob(jobId, wid);
        String st = (String) cur.get("state");
        check(Set.of("DRAFT", "FAILED", "CANCELLED").contains(st), "仅草稿、失败或已取消的任务允许删除；请先取消或克隆");
        repo.deleteJobCascadeRefs(jobId);
        audit.record(wid, null, null, actor, "ai_governance_delete", "ai_governance_job",
                jobId.toString(), null, "SUCCESS", String.valueOf(cur.get("code")), Map.of());
        return Map.of("ok", true, "deleted_id", jobId.toString());
    }

    @Transactional
    @SuppressWarnings("unchecked")
    public Map<String, Object> distillSkill(Principal actor, long wid, UUID jobId, Map<String, Object> body) {
        auth.requireWorkspaceRole(actor, wid, "editor");
        var job = getJob(actor, wid, jobId);
        String jobType = Objects.toString(job.get("job_type"), "DERIVED_DATASET");
        String code = Card.clean(Objects.toString(body.get("code"),
                "skill-" + UUID.randomUUID().toString().substring(0, 8)), 64).toLowerCase(Locale.ROOT);
        String name = Card.clean(Objects.toString(body.get("name"), job.get("name") + " 治理技能"), 120);
        String visibility = Objects.toString(body.get("visibility"), "WORKSPACE").toUpperCase(Locale.ROOT);
        String category = "MASTER_DATA".equals(jobType) ? "主数据建模" : "数据清洗";

        Map<String, Object> tpl = new LinkedHashMap<>();
        if (job.get("pipeline_spec") instanceof Map<?, ?> ps) tpl.putAll((Map<String, Object>) ps);
        if (job.get("result_summary") instanceof Map<?, ?> rs && rs.get("column_mappings") instanceof Map<?, ?> cm) {
            tpl.put("column_mappings", cm);
        }
        if ("MASTER_DATA".equals(jobType) && !Objects.toString(job.get("master_domain"), "").isEmpty()) {
            tpl.put("master_domain", job.get("master_domain"));
            tpl.put("entity_key_field", job.get("entity_key_field"));
        }

        StringBuilder md = new StringBuilder();
        md.append("# ").append(name).append("\n\n");
        md.append("> 从治理任务 `").append(job.get("code")).append("` 沉淀的可复用 AI 数据治理技能。\n\n");
        md.append("## 适用模式\n- **").append("MASTER_DATA".equals(jobType) ? "主题主数据集 (MASTER_DATA)" : "派生数据集 (DERIVED_DATASET)").append("**\n");
        if (job.get("master_model_name") != null) {
            md.append("- **绑定主数据模型**：`").append(job.get("master_model_code")).append("` v").append(job.get("master_model_version")).append("\n");
        }
        md.append("\n## 治理流程与提示词\n");
        String prompt = Objects.toString(job.get("ai_prompt"), "");
        md.append(prompt.isBlank() ? "- 加载源数据集字段与样本\n- 执行语义对齐、去空白与冲突消解\n- 输出可追溯报告与血缘\n" : prompt + "\n");
        if (job.get("result_summary") instanceof Map<?, ?> rs && rs.get("plan_summary") != null) {
            md.append("\n## 上次执行总结\n").append(rs.get("plan_summary")).append("\n");
        }

        var skillReq = new LinkedHashMap<String, Object>();
        skillReq.put("code", code);
        skillReq.put("name", name);
        skillReq.put("category", category);
        skillReq.put("applicable_mode", jobType);
        skillReq.put("visibility", visibility);
        skillReq.put("tags", "MASTER_DATA".equals(jobType) ? "主数据,MDM,沉淀技能" : "多源治理,沉淀技能");
        skillReq.put("summary", Objects.toString(job.get("description"), "由任务 " + job.get("code") + " 沉淀"));
        skillReq.put("skill_md", md.toString());
        skillReq.put("pipeline_template", tpl);
        skillReq.put("supported_modalities", job.get("source_modalities") instanceof List<?> ml && !ml.isEmpty() ? ml : List.of("tabular"));
        skillReq.put("etl_steps_template", job.get("etl_steps") instanceof List<?> el ? el : List.of());
        skillReq.put("recommended_provider", job.get("provider_key"));
        skillReq.put("source_job_id", jobId.toString());
        skillReq.put("publish_now", Boolean.TRUE.equals(body.get("publish_now")));

        var created = skills.createSkill(actor, wid, skillReq);
        audit.record(wid, null, null, actor, "skill_distill", "ai_governance_skill",
                Objects.toString(created.get("id"), ""), null, "SUCCESS",
                job.get("code") + " -> SKILL " + code, Map.of("job_id", jobId.toString()));
        return created;
    }

    private Map<String, Object> resolveSourceRevision(long wid, long did, Long rid) {
        if (rid != null) {
            return repo.findSourceRevision(wid, did, rid);
        }
        var rows = repo.findLatestSourceRevision(wid, did);
        if (rows.isEmpty()) throw new ApiError(404, "NOT_FOUND", "源数据集不存在或已归档：" + did);
        return rows.get(0);
    }

    private record PreparedRun(
            Map<String, Object> job,
            long targetDid,
            long targetRid,
            String providerKey,
            AiGovernanceProvider provider,
            List<AiGovernanceProvider.SourceSlice> slices,
            AiGovernanceProvider.GovernanceContext ctx
    ) {}

    public Map<String, Object> runJob(Principal actor, long wid, UUID jobId) {
        auth.requireWorkspaceRole(actor, wid, "editor");
        // Phase A: lock job, validate state, load context, mark RUNNING (commits before provider execution)
        PreparedRun prep = tx.execute(status -> {
            var job = repo.lockJob(jobId, wid);
            long targetDid = ((Number) job.get("target_dataset_id")).longValue();
            long targetRid = ((Number) job.get("target_revision_id")).longValue();
            String targetState = repo.findRevisionState(targetRid);
            if (!"DRAFT".equals(targetState)) {
                throw new ApiError(409, "TARGET_NOT_DRAFT", "目标数据集版本已脱离草稿态（" + targetState + "），请点击「复制」生成新任务再执行");
            }
            String providerKey = (String) job.get("provider_key");
            AiGovernanceProvider provider = providers.get(providerKey);
            if (provider == null) throw new ApiError(422, "PROVIDER_NOT_FOUND", "找不到治理引擎：" + providerKey);

            repo.setJobRunning(jobId);
            try {
                List<Map<String, Object>> sourceInputs = mapper.readValue(
                        Objects.toString(job.get("source_inputs"), "[]"), new TypeReference<>() {});
                Map<String, Object> pipelineSpec = mapper.readValue(
                        Objects.toString(job.get("pipeline_spec"), "{}"), new TypeReference<>() {});
                List<Map<String, Object>> etlSteps = mapper.readValue(
                        Objects.toString(job.get("etl_steps"), "[]"), new TypeReference<>() {});
                String outputFormat = Objects.toString(job.get("output_format"), "csv");

                Map<String, Object> skillSpec = job.get("skill_id") instanceof Number n
                        ? skills.resolveAccessibleSkillSpec(wid, n.longValue()) : Map.of();
                Map<String, Object> masterModelSpec = job.get("master_model_version_id") instanceof Number n
                        ? mdm.getPublishedVersionSpec(wid, n.longValue()) : Map.of();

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

                    List<Map<String, Object>> mappedRows = new ArrayList<>();
                    // multimodal_etl_engine reads directly from source snapshots via MultimodalExtractor; avoid double loading
                    if (!"multimodal_etl_engine".equals(providerKey)) {
                        java.util.function.Consumer<String> rowConsumer = json -> {
                            try {
                                Map<String, Object> row = mapper.readValue(json, new TypeReference<>() {});
                                if (!fieldMappings.isEmpty()) {
                                    Map<String, Object> renamed = new LinkedHashMap<>();
                                    for (var e : row.entrySet()) {
                                        renamed.put(fieldMappings.getOrDefault(e.getKey(), e.getKey()), e.getValue());
                                    }
                                    mappedRows.add(renamed);
                                } else {
                                    mappedRows.add(row);
                                }
                            } catch (Exception ex) {
                                throw new ApiError(422, "SOURCE_ROW_PARSE_ERROR", "源数据行解析失败：" + ex.getMessage());
                            }
                        };
                        if (rowReader != null) {
                            rowReader.streamRevisionRows(sRid, 2000, rowConsumer);
                        } else {
                            repo.streamRevisionRows(sRid, 2000, rowConsumer);
                        }
                    }
                    slices.add(new AiGovernanceProvider.SourceSlice(sDid, sSlug, sTitle, sRid, sVer, mappedRows, List.of(), fieldMappings));
                }

                var ctx = new AiGovernanceProvider.GovernanceContext(
                        jobId, (String) job.get("code"), (String) job.get("job_type"), (String) job.get("name"),
                        Objects.toString(job.get("master_domain"), ""),
                        Objects.toString(job.get("entity_key_field"), ""),
                        pipelineSpec, slices,
                        Objects.toString(job.get("ai_prompt"), ""),
                        skillSpec, masterModelSpec,
                        wid, etlSteps, outputFormat, Map.of()
                );
                return new PreparedRun(job, targetDid, targetRid, providerKey, provider, slices, ctx);
            } catch (ApiError ae) {
                throw ae;
            } catch (Exception ex) {
                throw new ApiError(500, "GOVERNANCE_PREPARE_FAILED", "AI 治理任务准备失败：" + ex.getMessage());
            }
        });

        try {
            // Phase B: run provider & store raw output outside DB transaction (no lock held during LLM calls)
            var res = prep.provider().execute(prep.ctx());
            if (res.externalPending()) {
                tx.executeWithoutResult(status ->
                        repo.setJobQueued(jobId, worker.toJson(res.summary()), worker.toJson(res.traceSteps())));
                return getJob(actor, wid, jobId);
            }

            String outKind = "jsonl".equalsIgnoreCase(res.outputFormat()) ? "jsonl" : "csv";
            byte[] outBytes = res.csvBytes();
            int expectedRows = res.summary().get("output_rows") instanceof Number n ? n.intValue() : 0;
            String entryPath = "governed/" + res.filename();
            StorageService.StoredObject stored = null;
            if (outBytes.length > 0) {
                stored = store.storeDirect(wid, new ByteArrayInputStream(outBytes), outBytes.length);
            } else if (expectedRows > 0) {
                throw new ApiError(422, "OUTPUT_STAGE_ERROR", "治理产物为空，但任务声明输出 " + expectedRows + " 行");
            }
            final StorageService.StoredObject finalStored = stored;

            // Phase C: stage rows, update manifest/curated links/digest/lineage, mark SUCCEEDED atomically
            tx.executeWithoutResult(status -> {
                var job = prep.job();
                long targetDid = prep.targetDid();
                long targetRid = prep.targetRid();
                int rows = 0, missing = 0, dup = 0;
                if (finalStored != null) {
                    Path rawPath = store.resolveVerified(finalStored.storageKey(), finalStored.sha256());
                    repo.insertAsset(finalStored.assetId(), wid, finalStored.storageKey(), finalStored.sha256(), finalStored.bytes(), outKind);
                    if (cas != null) {
                        cas.registerAssetInCas(wid, finalStored.assetId(), finalStored.storageKey(), finalStored.sha256());
                    }

                    var inspected = worker.inspectStructuredAndStageRows(finalStored.assetId(), rawPath, outKind, "{}", "", null);
                    if (inspected.error() != null) {
                        if (expectedRows > 0) {
                            throw new ApiError(422, "OUTPUT_STAGE_ERROR", "治理产物入库校验失败：" + inspected.error());
                        }
                    } else {
                        rows = inspected.rows();
                        missing = inspected.missing();
                        dup = inspected.duplicates();
                        if (expectedRows > 0 && rows != expectedRows) {
                            throw new ApiError(422, "OUTPUT_ROW_COUNT_MISMATCH",
                                    "治理产物行数不守恒：声明输出 " + expectedRows + " 行，实际入库 " + rows + " 行");
                        }
                    }
                    repo.updateAssetCounts(finalStored.assetId(), rows, missing, dup);
                    if (cas != null && rows > 0) {
                        cas.materializeParquetForAsset(wid, finalStored.assetId(), finalStored.storageKey(), finalStored.sha256(), outKind, rows);
                    }
                    repo.upsertGovernedEntry(targetRid, finalStored.assetId(), entryPath, outKind);
                }

                // Zero-copy link curated non-tabular multimodal assets into target dataset revision
                repo.deleteCuratedEntries(targetRid);
                if (res.curatedAssets() != null) {
                    for (var ca : res.curatedAssets()) {
                        repo.linkCuratedAsset(targetRid, ca.assetId(), ca.subset(), ca.split(), ca.path(), ca.modality(), ca.sampleId());
                    }
                }

                String newDigest = transfers.computeRevisionManifestDigest(targetRid);
                repo.updateTargetRevisionAfterRun(targetRid, res.reportMarkdown(), newDigest);

                String relType = "MASTER_DATA".equals(job.get("job_type")) ? "MASTER_ENTITY_MERGE" : "DERIVED_FROM";
                for (var s : prep.slices()) {
                    repo.insertLineage(wid, s.datasetId(), s.revisionId(), targetDid, targetRid, jobId, relType,
                            job.get("code") + " · " + prep.providerKey() + " (" + s.rows().size() + " 行)");
                }

                Map<String, Object> summary = new LinkedHashMap<>(res.summary());
                summary.put("asset_id", finalStored == null ? "" : finalStored.assetId().toString());
                summary.put("output_path", finalStored == null ? "" : entryPath);
                summary.put("output_rows", rows);
                summary.put("output_bytes", finalStored == null ? 0L : finalStored.bytes());
                summary.put("manifest_digest", newDigest);

                String qReportJson = worker.toJson(res.qualityReport() == null ? Map.of() : res.qualityReport());
                String usedStepsJson = res.qualityReport() != null && res.qualityReport().get("etl_steps") instanceof List<?> usedSteps
                        ? worker.toJson(usedSteps) : null;
                String usedModsJson = res.qualityReport() != null && res.qualityReport().get("source_modalities") instanceof List<?> usedMods
                        ? worker.toJson(usedMods) : null;

                repo.setJobSucceeded(jobId, worker.toJson(summary), worker.toJson(res.traceSteps()),
                        res.qualityScore(), qReportJson, usedStepsJson, usedModsJson, outKind);
                audit.record(wid, targetDid, targetRid, actor, "ai_governance_run", "ai_governance_job",
                        jobId.toString(), null, "SUCCESS", job.get("code") + " -> " + rows + " 行", summary);
            });
            return getJob(actor, wid, jobId);
        } catch (Exception ex) {
            String msg = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
            String safeMsg = msg.substring(0, Math.min(1000, msg.length()));
            tx.executeWithoutResult(status -> repo.setJobFailed(jobId, safeMsg));
            throw ex instanceof ApiError ae ? ae : new ApiError(500, "GOVERNANCE_FAILED", "AI 治理任务执行失败：" + safeMsg);
        }
    }

    @Transactional
    @SuppressWarnings("unchecked")
    public Map<String, Object> callbackJob(Principal actor, long wid, UUID jobId, Map<String, Object> body) {
        auth.requireWorkspaceRole(actor, wid, "editor");
        var job = repo.lockJob(jobId, wid);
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
                repo.updateTargetRevisionReadme(targetRid, Card.clean(readme, 64000));
            }
            try {
                List<Map<String, Object>> sourceInputs = mapper.readValue(
                        Objects.toString(job.get("source_inputs"), "[]"), new TypeReference<>() {});
                String relType = "MASTER_DATA".equals(job.get("job_type")) ? "MASTER_ENTITY_MERGE" : "DERIVED_FROM";
                for (var s : sourceInputs) {
                    repo.insertLineage(wid, ((Number) s.get("dataset_id")).longValue(),
                            ((Number) s.get("revision_id")).longValue(), targetDid, targetRid, jobId,
                            relType, job.get("code") + " · external_callback");
                }
            } catch (Exception ignored) {}
        }

        repo.setJobCallbackResult(jobId, nextState, worker.toJson(summary), errMsg);
        audit.record(wid, targetDid, targetRid, actor, "ai_governance_callback", "ai_governance_job",
                jobId.toString(), null, "SUCCEEDED".equals(nextState) ? "SUCCESS" : "FAILED",
                job.get("code") + " callback -> " + nextState, summary);
        return getJob(actor, wid, jobId);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> rerunWithLatest(Principal actor, long wid, UUID jobId) {
        auth.requireWorkspaceRole(actor, wid, "editor");
        tx.executeWithoutResult(status -> {
            var job = repo.lockJob(jobId, wid);
            long targetDid = ((Number) job.get("target_dataset_id")).longValue();
            long targetRid = ((Number) job.get("target_revision_id")).longValue();
            List<Map<String, Object>> oldSources;
            try {
                oldSources = mapper.readValue(Objects.toString(job.get("source_inputs"), "[]"), new TypeReference<>() {});
            } catch (Exception e) {
                throw new ApiError(500, "INTERNAL_ERROR", "解析任务源数据集配置失败");
            }
            List<Map<String, Object>> refreshedSources = new ArrayList<>();
            for (var s : oldSources) {
                long srcDid = ((Number) s.get("dataset_id")).longValue();
                var latestMain = repo.findMainPublishedRevision(wid, srcDid);
                if (latestMain.isEmpty()) {
                    throw new ApiError(409, "UPSTREAM_UNAVAILABLE", "上游数据集 " + srcDid + " 在 main 分支上无可用已发布版本");
                }
                var rev = latestMain.get(0);
                Map<String, Object> entry = new LinkedHashMap<>(s);
                entry.put("revision_id", ((Number) rev.get("id")).longValue());
                entry.put("version_number", ((Number) rev.get("number")).intValue());
                refreshedSources.add(entry);
            }
            String targetState = repo.findRevisionState(targetRid);
            long effectiveTargetRid = targetRid;
            if (!"DRAFT".equals(targetState)) {
                var forked = datasets.transitionRevision(actor, wid, targetDid, targetRid, "fork",
                        Map.of("note", "跟随上游最新主线版本重跑治理任务 " + job.get("code")));
                effectiveTargetRid = ((Number) forked.get("id")).longValue();
            }
            repo.updateJobForRerun(jobId, worker.toJson(refreshedSources), effectiveTargetRid);
            audit.record(wid, targetDid, effectiveTargetRid, actor, "ai_governance_rerun_latest",
                    "ai_governance_job", jobId.toString(), null, "SUCCESS",
                    job.get("code") + " rerun with latest main", Map.of("source_count", refreshedSources.size()));
        });
        Map<String, Object> result = runJob(actor, wid, jobId);
        tx.executeWithoutResult(status -> {
            var job = repo.findJobDetail(jobId, wid);
            long targetDid = ((Number) job.get("target_dataset_id")).longValue();
            long targetRid = ((Number) job.get("target_revision_id")).longValue();
            repo.refreshDownstreamLineageAfterRerun(wid, targetDid, targetRid, jobId);
        });
        return getJob(actor, wid, jobId);
    }

    private static Map<String, String> convertStringMap(Map<Object, Object> raw) {
        Map<String, String> out = new LinkedHashMap<>();
        for (var e : raw.entrySet()) out.put(String.valueOf(e.getKey()), String.valueOf(e.getValue()));
        return out;
    }
}
