package io.harnessdg.ai.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.harnessdg.ai.etl.EtlOperatorCatalog;
import io.harnessdg.ai.etl.EtlPipelinePlanner;
import io.harnessdg.ai.etl.EtlStepExecutor;
import io.harnessdg.ai.etl.MultimodalExtractor;
import io.harnessdg.ai.repository.AiGovernanceRepository;
import io.harnessdg.auth.service.AuthService;
import io.harnessdg.common.exception.ApiError;
import io.harnessdg.common.model.Principal;
import io.harnessdg.common.service.AuditService;
import java.util.*;
import org.springframework.stereotype.Service;
import static io.harnessdg.common.exception.ApiError.check;

@Service
public class AiEtlService {
    private final AiGovernanceRepository repo;
    private final AuthService auth;
    private final AuditService audit;
    private final MultimodalExtractor extractor;
    private final EtlPipelinePlanner planner;
    private final EtlStepExecutor executor;
    private final MasterDataModelService mdm;
    private final GovernanceSkillService skills;
    private final ObjectMapper mapper;

    public AiEtlService(AiGovernanceRepository repo, AuthService auth, AuditService audit,
                        MultimodalExtractor extractor, EtlPipelinePlanner planner,
                        EtlStepExecutor executor, MasterDataModelService mdm,
                        GovernanceSkillService skills, ObjectMapper mapper) {
        this.repo = repo;
        this.auth = auth;
        this.audit = audit;
        this.extractor = extractor;
        this.planner = planner;
        this.executor = executor;
        this.mdm = mdm;
        this.skills = skills;
        this.mapper = mapper;
    }

    public Map<String, Object> getCatalog(Principal actor, long wid) {
        auth.requireWorkspaceMember(actor, wid);
        return EtlOperatorCatalog.catalogPayload();
    }

    private List<MultimodalExtractor.SourceRef> resolveSourceRefs(long wid, Object rawSources) {
        check(rawSources instanceof List<?> l && !l.isEmpty(), "请至少选择一个源数据集");
        List<?> list = (List<?>) rawSources;
        List<MultimodalExtractor.SourceRef> out = new ArrayList<>();
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> m)) continue;
            long did = ((Number) m.get("dataset_id")).longValue();
            Long rid = m.get("revision_id") instanceof Number n ? n.longValue() : null;
            Map<String, Object> rev;
            if (rid != null) {
                rev = repo.findSourceRevision(wid, did, rid);
            } else {
                var rows = repo.findLatestSourceRevision(wid, did);
                if (rows.isEmpty()) throw new ApiError(404, "NOT_FOUND", "源数据集不存在或已归档：" + did);
                rev = rows.get(0);
            }
            out.add(new MultimodalExtractor.SourceRef(
                    did, ((Number) rev.get("id")).longValue(),
                    Objects.toString(rev.get("slug"), "ds-" + did),
                    Objects.toString(rev.get("title"), ""),
                    ((Number) rev.get("number")).intValue()
            ));
        }
        check(!out.isEmpty(), "请至少选择一个有效的源数据集");
        return out;
    }

    public Map<String, Object> inspectSources(Principal actor, long wid, Map<String, Object> body) {
        auth.requireWorkspaceMember(actor, wid);
        var refs = resolveSourceRefs(wid, body.get("source_inputs"));
        var extracted = extractor.extract(refs, true);
        var samples = extracted.records().stream().limit(15).map(this::slim).toList();
        var out = new LinkedHashMap<String, Object>(extracted.inspection());
        out.put("sample_records", samples);
        out.put("before_quality", executor.computeQualityScore(extracted.records()));
        return out;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> planPipeline(Principal actor, long wid, Map<String, Object> body) {
        auth.requireWorkspaceRole(actor, wid, "editor");
        var refs = resolveSourceRefs(wid, body.get("source_inputs"));
        var extracted = extractor.extract(refs, true);
        String goal = Objects.toString(body.get("user_goal"), "");
        String jobType = Objects.toString(body.get("job_type"), "DERIVED_DATASET").toUpperCase(Locale.ROOT);
        String recipeKey = Objects.toString(body.get("recipe_key"), "");
        List<Map<String, Object>> currentSteps = EtlOperatorCatalog.sanitizeSteps(body.get("current_steps"));

        Long modelVerId = body.get("master_model_version_id") instanceof Number n ? n.longValue() : null;
        Map<String, Object> mdmSpec = modelVerId != null ? mdm.getPublishedVersionSpec(wid, modelVerId) : Map.of();
        Long skillId = body.get("skill_id") instanceof Number n ? n.longValue() : null;
        Map<String, Object> skillSpec = skillId != null ? skills.resolveAccessibleSkillSpec(wid, skillId) : Map.of();

        var plan = planner.plan(extracted.inspection(), goal, jobType, recipeKey, currentSteps, mdmSpec, skillSpec);
        audit.record(wid, null, null, actor, "ai_etl_plan", "ai_etl",
                recipeKey.isEmpty() ? jobType : recipeKey, null, "SUCCESS",
                "AI 规划 ETL 步骤 " + plan.etlSteps().size() + " 步" + (plan.llmUsed() ? " (" + plan.model() + ")" : " (规则)"),
                Map.of("llm_used", plan.llmUsed(), "step_count", plan.etlSteps().size(), "modalities", extracted.modalities()));

        var out = new LinkedHashMap<String, Object>();
        out.put("llm_used", plan.llmUsed());
        out.put("model", plan.model());
        out.put("latency_ms", plan.latencyMs());
        out.put("rationale", plan.rationale());
        out.put("recommended_output_format", plan.recommendedOutputFormat());
        out.put("etl_steps", plan.etlSteps());
        out.put("fallback_reason", plan.fallbackReason());
        out.put("inspection", extracted.inspection());
        return out;
    }

    public Map<String, Object> previewPipeline(Principal actor, long wid, Map<String, Object> body) {
        auth.requireWorkspaceMember(actor, wid);
        var refs = resolveSourceRefs(wid, body.get("source_inputs"));
        var extracted = extractor.extract(refs, true);
        List<Map<String, Object>> steps = EtlOperatorCatalog.sanitizeSteps(body.get("etl_steps"));

        Long modelVerId = body.get("master_model_version_id") instanceof Number n ? n.longValue() : null;
        Map<String, Object> mdmSpec = modelVerId != null ? mdm.getPublishedVersionSpec(wid, modelVerId) : Map.of();

        var exec = executor.execute(wid, extracted.records(), extracted.allAssets(), steps, mdmSpec, true);
        audit.record(wid, null, null, actor, "ai_etl_preview", "ai_etl",
                "preview", null, "SUCCESS",
                "试运行预览：质量 " + exec.beforeQuality().get("overall_score") + " → " + exec.afterQuality().get("overall_score"),
                Map.of("step_count", steps.size(), "input_count", extracted.records().size(), "output_count", exec.records().size()));

        var out = new LinkedHashMap<String, Object>();
        out.put("source_modalities", extracted.modalities());
        out.put("input_count", extracted.records().size());
        out.put("output_count", exec.records().size());
        out.put("curated_asset_count", exec.curatedAssets().size());
        out.put("before_quality", exec.beforeQuality());
        out.put("after_quality", exec.afterQuality());
        out.put("quality_delta", exec.qualityDelta());
        out.put("step_metrics", exec.stepMetrics());
        out.put("before_samples", exec.beforeSamples());
        out.put("after_samples", exec.afterSamples());
        out.put("rejected_samples", exec.rejectedSamples());
        out.put("quality_gate", exec.qualityGate());
        out.put("trace_steps", exec.traceSteps());
        return out;
    }

    public Map<String, Object> previewJob(Principal actor, long wid, UUID jobId) {
        auth.requireWorkspaceMember(actor, wid);
        var job = repo.findJobDetail(jobId, wid);
        try {
            List<Map<String, Object>> sourceInputs = mapper.readValue(
                    Objects.toString(job.get("source_inputs"), "[]"), new TypeReference<>() {});
            List<Map<String, Object>> etlSteps = mapper.readValue(
                    Objects.toString(job.get("etl_steps"), "[]"), new TypeReference<>() {});
            var req = new LinkedHashMap<String, Object>();
            req.put("source_inputs", sourceInputs);
            req.put("etl_steps", etlSteps);
            if (job.get("master_model_version_id") != null) {
                req.put("master_model_version_id", job.get("master_model_version_id"));
            }
            var preview = previewPipeline(actor, wid, req);
            double score = ((Number) ((Map<?, ?>) preview.get("after_quality")).get("overall_score")).doubleValue();
            repo.saveJobPreviewSnapshot(jobId, mapper.writeValueAsString(preview), score);
            return preview;
        } catch (ApiError ae) {
            throw ae;
        } catch (Exception ex) {
            throw new ApiError(500, "ETL_PREVIEW_FAILED", "任务预览失败：" + ex.getMessage());
        }
    }

    private Map<String, Object> slim(Map<String, Object> row) {
        var m = new LinkedHashMap<String, Object>();
        for (var e : row.entrySet()) {
            Object v = e.getValue();
            if (v instanceof String s && s.length() > 160) m.put(e.getKey(), s.substring(0, 160) + "…");
            else m.put(e.getKey(), v);
        }
        return m;
    }
}
