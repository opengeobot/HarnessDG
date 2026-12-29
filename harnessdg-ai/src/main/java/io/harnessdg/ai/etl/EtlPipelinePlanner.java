package io.harnessdg.ai.etl;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.harnessdg.common.service.LlmService;
import java.util.*;
import org.springframework.stereotype.Component;

@Component
public class EtlPipelinePlanner {
    private final LlmService llm;
    private final ObjectMapper mapper;

    public EtlPipelinePlanner(LlmService llm, ObjectMapper mapper) {
        this.llm = llm;
        this.mapper = mapper;
    }

    public record PlanResult(
            boolean llmUsed,
            String model,
            long latencyMs,
            String rationale,
            String recommendedOutputFormat,
            List<Map<String, Object>> etlSteps,
            String fallbackReason
    ) {}

    @SuppressWarnings("unchecked")
    public PlanResult plan(Map<String, Object> inspection,
                           String userGoal,
                           String jobType,
                           String recipeKey,
                           List<Map<String, Object>> currentSteps,
                           Map<String, Object> masterModelSpec,
                           Map<String, Object> skillSpec) {
        String goal = userGoal == null ? "" : userGoal.strip();
        boolean isMaster = "MASTER_DATA".equalsIgnoreCase(jobType);
        List<String> modalities = inspection.get("modalities") instanceof List<?> ml
                ? ml.stream().map(String::valueOf).toList() : List.of("tabular");
        String defaultFmt = (modalities.contains("text") || modalities.contains("image")
                || modalities.contains("audio") || modalities.contains("video") || modalities.size() >= 2)
                ? "jsonl" : "csv";

        // Fast path: recipe selected without custom free-text goal or existing steps
        if (recipeKey != null && !recipeKey.isBlank() && goal.isEmpty() && (currentSteps == null || currentSteps.isEmpty())) {
            EtlOperatorCatalog.RecipeDef rec = EtlOperatorCatalog.getRecipe(recipeKey);
            if (rec != null) {
                List<Map<String, Object>> tailored = tailorStepsToInspection(rec.steps(), inspection, masterModelSpec);
                return new PlanResult(false, "", 0L,
                        "已应用快捷配方「" + rec.name() + "」，并结合当前探查结果自动预填字段参数。",
                        rec.outputFormat(), tailored, "");
            }
        }

        // Skill template fast seed if provided and no user goal
        if (skillSpec != null && !skillSpec.isEmpty() && goal.isEmpty() && (currentSteps == null || currentSteps.isEmpty())) {
            List<Map<String, Object>> tplSteps = EtlOperatorCatalog.sanitizeSteps(skillSpec.get("etl_steps_template"));
            if (!tplSteps.isEmpty()) {
                return new PlanResult(false, "", 0L,
                        "已加载治理技能「" + skillSpec.get("name") + "」的预设 ETL 加工流程。",
                        defaultFmt, tplSteps, "");
            }
        }

        List<Map<String, Object>> fallbackSteps = buildDeterministicFallback(inspection, isMaster, masterModelSpec, currentSteps, goal);

        if (!llm.isConfigured()) {
            return new PlanResult(false, "", 0L,
                    "未配置大模型连接，已基于多模态探查发现的问题自动编排推荐加工步骤。",
                    defaultFmt, fallbackSteps, "尚未配置大模型连接");
        }

        try {
            String sys = """
                    你是 HarnessDG「AI 辅助非技术人员多模态 ETL 数据加工」规划专家。
                    请根据源数据探查画像、发现的质量问题、用户自然语言目标（以及可选的已有步骤），
                    严格输出一个合法 JSON 对象，编排 2 到 7 个有序加工步骤。不要输出任何解释或 Markdown。
                    """;
            var allowedOps = EtlOperatorCatalog.operators().stream()
                    .map(d -> Map.of("op", d.op(), "name", d.name(), "modalities", d.modalities(), "params", d.defaultParams()))
                    .toList();
            StringBuilder usr = new StringBuilder();
            usr.append("治理模式：").append(isMaster ? "MASTER_DATA（构建主题主数据集）" : "DERIVED_DATASET（派生高质量数据集）").append("\n");
            usr.append("用户加工目标：").append(goal.isEmpty() ? "自动清洗、脱敏、去重并提升多模态数据质量至规范标准" : goal).append("\n");
            if (masterModelSpec != null && !masterModelSpec.isEmpty()) {
                usr.append("绑定主数据模型：").append(masterModelSpec.get("model_code"))
                        .append(" 主键=").append(masterModelSpec.get("entity_key_field"))
                        .append(" 属性=").append(mapper.writeValueAsString(masterModelSpec.get("attributes"))).append("\n");
            }
            if (skillSpec != null && !skillSpec.isEmpty()) {
                usr.append("复用 SKILL：").append(skillSpec.get("name")).append(" - ")
                        .append(Objects.toString(skillSpec.get("summary"), "")).append("\n");
            }
            if (currentSteps != null && !currentSteps.isEmpty()) {
                usr.append("当前已有步骤（请在保留合理步骤基础上按用户要求微调）：")
                        .append(mapper.writeValueAsString(currentSteps)).append("\n");
            }
            usr.append("多模态数据探查摘要：\n").append(mapper.writeValueAsString(inspection)).append("\n");
            usr.append("可用算子目录（只能使用以下 op）：\n").append(mapper.writeValueAsString(allowedOps)).append("\n");
            usr.append("""

                    严格输出如下 JSON 格式：
                    {
                      "rationale": "向非技术人员解释为何这样编排加工步骤（中文，2-3句）",
                      "recommended_output_format": "csv|jsonl",
                      "etl_steps": [
                        {"id":"s1","op":"clean_text","title":"中文步骤标题","enabled":true,"params":{}}
                      ]
                    }
                    """);

            var reply = llm.chat(sys, usr.toString(), 0.15, 2200);
            String jsonStr = LlmService.extractJsonObject(reply.content());
            if (!jsonStr.isEmpty()) {
                Map<String, Object> parsed = mapper.readValue(jsonStr, new TypeReference<>() {});
                List<Map<String, Object>> cleaned = EtlOperatorCatalog.sanitizeSteps(parsed.get("etl_steps"));
                if (!cleaned.isEmpty()) {
                    String fmt = Objects.toString(parsed.get("recommended_output_format"), defaultFmt).strip().toLowerCase(Locale.ROOT);
                    if (!Set.of("csv", "jsonl").contains(fmt)) fmt = defaultFmt;
                    return new PlanResult(true, reply.resolvedModel(), reply.latencyMs(),
                            Objects.toString(parsed.get("rationale"), "AI 已根据您的目标与数据问题生成可执行 ETL 加工流水线。"),
                            fmt, cleaned, "");
                }
            }
            return new PlanResult(false, llm.getModel(), reply.latencyMs(),
                    "大模型返回内容未能解析为合法步骤，已基于探查问题自动编排可执行流水线。",
                    defaultFmt, fallbackSteps, "LLM 输出格式不合法");
        } catch (Exception ex) {
            return new PlanResult(false, llm.getModel(), 0L,
                    "大模型调用暂不可用，已自动回退为基于探查诊断的推荐加工步骤。",
                    defaultFmt, fallbackSteps, ex.getMessage() == null ? "LLM 调用失败" : ex.getMessage());
        }
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> tailorStepsToInspection(List<Map<String, Object>> baseSteps,
                                                              Map<String, Object> inspection,
                                                              Map<String, Object> mdmSpec) {
        List<Map<String, Object>> out = new ArrayList<>();
        List<String> piiFields = inspection.get("detected_pii_fields") instanceof List<?> pl
                ? pl.stream().map(String::valueOf).toList() : List.of();
        for (var s : baseSteps) {
            var copy = new LinkedHashMap<>(s);
            var params = s.get("params") instanceof Map<?, ?> pm
                    ? new LinkedHashMap<>((Map<String, Object>) pm) : new LinkedHashMap<String, Object>();
            if ("pii_mask".equals(copy.get("op")) && !piiFields.isEmpty()) {
                params.put("fields", piiFields);
            } else if ("mdm_entity_merge".equals(copy.get("op")) && mdmSpec != null && mdmSpec.get("entity_key_field") != null) {
                params.put("entity_key_field", mdmSpec.get("entity_key_field"));
            }
            copy.put("params", params);
            out.add(copy);
        }
        return out;
    }

    private List<Map<String, Object>> buildDeterministicFallback(Map<String, Object> inspection,
                                                                 boolean isMaster,
                                                                 Map<String, Object> mdmSpec,
                                                                 List<Map<String, Object>> currentSteps,
                                                                 String goal) {
        List<Map<String, Object>> steps = new ArrayList<>();
        if (currentSteps != null && !currentSteps.isEmpty()) {
            steps.addAll(EtlOperatorCatalog.sanitizeSteps(currentSteps));
        } else {
            List<String> mods = inspection.get("modalities") instanceof List<?> ml
                    ? ml.stream().map(String::valueOf).toList() : List.of("tabular");
            List<String> piiFields = inspection.get("detected_pii_fields") instanceof List<?> pl
                    ? pl.stream().map(String::valueOf).toList() : List.of();
            int i = 1;
            if (mods.contains("tabular") || mods.contains("text")) {
                steps.add(EtlOperatorCatalog.step("s" + i++, "clean_text", "清理空白与占位空值",
                        Map.of("trim", true, "collapse_whitespace", true, "normalize_null_tokens", true)));
                steps.add(EtlOperatorCatalog.step("s" + i++, "filter_rows", "过滤全空无效记录",
                        Map.of("drop_empty_rows", true)));
            }
            if (mods.contains("text")) {
                steps.add(EtlOperatorCatalog.step("s" + i++, "text_chunk_clean", "文本降噪与智能切块",
                        Map.of("source_field", "content", "chunk_size", 1000, "overlap", 100, "min_length", 20, "strip_html", true)));
            }
            if (!piiFields.isEmpty() || goal.contains("脱敏") || goal.toLowerCase(Locale.ROOT).contains("pii")) {
                steps.add(EtlOperatorCatalog.step("s" + i++, "pii_mask", "敏感个人信息脱敏 (PII)",
                        Map.of("fields", piiFields, "mask_phone", true, "mask_email", true, "mask_id_card", true)));
            }
            if (mods.contains("image")) {
                steps.add(EtlOperatorCatalog.step("s" + i++, "image_quality_filter", "过滤低分辨率与损坏图像",
                        Map.of("min_width", 128, "min_height", 128, "allowed_formats", List.of("png", "jpeg", "webp", "gif", "tiff"), "max_aspect_ratio", 4.0, "drop_corrupted", true)));
            }
            if (mods.contains("audio") || mods.contains("video")) {
                steps.add(EtlOperatorCatalog.step("s" + i++, "audio_video_filter", "音视频时长与采样率质检",
                        Map.of("min_duration_sec", 0.5, "max_duration_sec", 3600.0, "min_sample_rate", 8000, "allowed_formats", List.of())));
            }
            steps.add(EtlOperatorCatalog.step("s" + i++, "deduplicate", "记录与媒体哈希去重",
                    Map.of("keys", List.of(), "keep", "first")));
            if (mods.size() >= 2) {
                steps.add(EtlOperatorCatalog.step("s" + i++, "multimodal_align", "多模态样本对齐",
                        Map.of("join_key", "sample_id", "fallback_by_stem", true, "keep_unmatched", true)));
            }
            if (isMaster) {
                String keyField = mdmSpec != null && mdmSpec.get("entity_key_field") != null
                        ? String.valueOf(mdmSpec.get("entity_key_field")) : "subject_id";
                steps.add(EtlOperatorCatalog.step("s" + i++, "mdm_entity_merge", "主数据实体融合 (MDM)",
                        Map.of("entity_key_field", keyField, "conflict_strategy", "latest_non_null", "normalize_case", "upper")));
            }
        }
        return steps;
    }
}
