package io.harnessdg.ai.provider;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.harnessdg.ai.etl.EtlOperatorCatalog;
import io.harnessdg.ai.etl.EtlPipelinePlanner;
import io.harnessdg.ai.etl.EtlStepExecutor;
import io.harnessdg.ai.etl.MultimodalExtractor;
import io.harnessdg.ai.spi.AiGovernanceProvider;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.stereotype.Component;

@Component
public class MultimodalEtlProvider implements AiGovernanceProvider {
    private final MultimodalExtractor extractor;
    private final EtlPipelinePlanner planner;
    private final EtlStepExecutor executor;
    private final ObjectMapper mapper;

    public MultimodalEtlProvider(MultimodalExtractor extractor, EtlPipelinePlanner planner,
                                 EtlStepExecutor executor, ObjectMapper mapper) {
        this.extractor = extractor;
        this.planner = planner;
        this.executor = executor;
        this.mapper = mapper;
    }

    @Override public String key() { return "multimodal_etl_engine"; }
    @Override public String displayName() { return "AI 多模态零代码 ETL 治理引擎"; }
    @Override public String description() {
        return "面向非技术人员的 AI 辅助多模态 ETL 引擎：统一抽取表格/文本/图像/音视频，执行 14 类可编排算子，输出质量评分对比、合规报告与零拷贝关联的规范数据集。";
    }
    @Override public Set<String> supportedJobTypes() { return Set.of("DERIVED_DATASET", "MASTER_DATA"); }
    @Override public Map<String, Object> configSchema() {
        return Map.of(
                "etl_steps", "有序加工步骤数组（留空则由 AI 自动探查并规划）",
                "output_format", "csv 或 jsonl"
        );
    }

    @Override
    public GovernanceResult execute(GovernanceContext ctx) {
        List<MultimodalExtractor.SourceRef> refs = ctx.sources().stream()
                .map(s -> new MultimodalExtractor.SourceRef(s.datasetId(), s.revisionId(), s.slug(), s.title(),
                        s.versionNumber(), s.fieldMappings() == null ? Map.of() : s.fieldMappings()))
                .toList();
        var extracted = extractor.extract(refs, false);

        List<Map<String, Object>> steps = EtlOperatorCatalog.sanitizeSteps(ctx.etlSteps());
        String rationale = "按用户编排的 ETL 加工流水线执行";
        String outFmt = ctx.outputFormat() == null ? "" : ctx.outputFormat().strip().toLowerCase(Locale.ROOT);
        boolean llmUsed = false;
        String llmModel = "";
        List<Map<String, Object>> traces = new ArrayList<>();
        traces.add(GovernanceCsvSupport.trace("multimodal_extract", "OK",
                "统一抽取模态 [" + String.join(", ", extracted.modalities()) + "]，共 " + extracted.records().size() + " 条记录、" + extracted.allAssets().size() + " 个资产"));

        if (steps.isEmpty()) {
            var planned = planner.plan(extracted.inspection(), ctx.aiPrompt(), ctx.jobType(), "", List.of(),
                    ctx.masterModelSpec(), ctx.skillSpec());
            steps = planned.etlSteps();
            rationale = planned.rationale();
            llmUsed = planned.llmUsed();
            llmModel = planned.model();
            if (outFmt.isEmpty()) outFmt = planned.recommendedOutputFormat();
            traces.add(GovernanceCsvSupport.trace("ai_etl_plan", planned.llmUsed() ? "OK" : "FALLBACK", rationale));
        }

        if (!Set.of("csv", "jsonl").contains(outFmt)) {
            outFmt = (extracted.modalities().contains("text") || extracted.modalities().contains("image")
                    || extracted.modalities().contains("audio") || extracted.modalities().contains("video")
                    || extracted.modalities().size() >= 2) ? "jsonl" : "csv";
        }

        var exec = executor.execute(ctx.workspaceId(), extracted.records(), extracted.allAssets(),
                steps, ctx.masterModelSpec(), false);
        traces.addAll(exec.traceSteps());

        // Serialize output records to CSV or JSONL
        byte[] outputBytes;
        String filename;
        if ("jsonl".equals(outFmt)) {
            outputBytes = toJsonlBytes(exec.records());
            filename = "curated_" + (ctx.masterDomain().isEmpty() ? "multimodal" : ctx.masterDomain()) + ".jsonl";
        } else {
            Set<String> headers = new LinkedHashSet<>();
            for (var r : exec.records()) headers.addAll(r.keySet());
            if (headers.isEmpty()) {
                headers.add("_modality");
                headers.add("_source_dataset");
            }
            List<Map<String, Object>> safeRows = exec.records().stream()
                    .map(this::ensureRowWithinByteLimit)
                    .toList();
            outputBytes = GovernanceCsvSupport.rowsToCsv(new ArrayList<>(headers), safeRows);
            filename = "curated_" + (ctx.masterDomain().isEmpty() ? "dataset" : ctx.masterDomain()) + ".csv";
        }

        double afterScore = ((Number) exec.afterQuality().get("overall_score")).doubleValue();
        double beforeScore = ((Number) exec.beforeQuality().get("overall_score")).doubleValue();

        Map<String, Object> qualityReport = new LinkedHashMap<>();
        qualityReport.put("before_quality", exec.beforeQuality());
        qualityReport.put("after_quality", exec.afterQuality());
        qualityReport.put("quality_delta", exec.qualityDelta());
        qualityReport.put("step_metrics", exec.stepMetrics());
        qualityReport.put("quality_gate", exec.qualityGate());
        qualityReport.put("rejected_count", exec.rejectedSamples().size());
        qualityReport.put("curated_asset_count", exec.curatedAssets().size());
        qualityReport.put("source_modalities", extracted.modalities());
        qualityReport.put("etl_steps", steps);

        String reportMd = buildReport(ctx, extracted, exec, rationale, outFmt, beforeScore, afterScore, llmUsed, llmModel);

        var summary = new LinkedHashMap<String, Object>();
        summary.put("input_rows", extracted.records().size());
        summary.put("output_rows", exec.records().size());
        summary.put("entity_count", exec.records().size());
        summary.put("source_count", ctx.sources().size());
        summary.put("source_modalities", extracted.modalities());
        summary.put("curated_asset_count", exec.curatedAssets().size());
        summary.put("quality_score_before", beforeScore);
        summary.put("quality_score_after", afterScore);
        summary.put("quality_delta", exec.qualityDelta());
        summary.put("output_format", outFmt);
        summary.put("plan_summary", rationale);
        summary.put("etl_step_count", steps.size());
        summary.put("llm_used", llmUsed);
        summary.put("model", llmModel);

        return new GovernanceResult(false, filename, outputBytes, reportMd, summary, traces,
                outFmt, afterScore, qualityReport, exec.curatedAssets());
    }

    private static final int MAX_SERIALIZED_ROW_BYTES = 60 * 1024;
    private static final String TRUNCATED_SUFFIX = "…[truncated]";

    private byte[] toJsonlBytes(List<Map<String, Object>> records) {
        if (records.isEmpty()) return new byte[0];
        Set<String> unionKeys = new LinkedHashSet<>();
        for (var r : records) {
            unionKeys.addAll(r.keySet());
        }
        StringBuilder sb = new StringBuilder();
        for (var r : records) {
            Map<String, Object> aligned = new LinkedHashMap<>();
            for (String k : unionKeys) {
                aligned.put(k, r.get(k));
            }
            Map<String, Object> safe = ensureRowWithinByteLimit(aligned);
            try {
                sb.append(mapper.writeValueAsString(safe)).append('\n');
            } catch (Exception ignored) {}
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private Map<String, Object> ensureRowWithinByteLimit(Map<String, Object> row) {
        try {
            byte[] encoded = mapper.writeValueAsBytes(row);
            if (encoded.length <= MAX_SERIALIZED_ROW_BYTES) {
                return row;
            }
            Map<String, Object> copy = new LinkedHashMap<>(row);
            int guard = 0;
            while (guard++ < 32) {
                encoded = mapper.writeValueAsBytes(copy);
                if (encoded.length <= MAX_SERIALIZED_ROW_BYTES) break;
                int excess = encoded.length - MAX_SERIALIZED_ROW_BYTES;
                String longestKey = null;
                int longestBytes = 0;
                for (var e : copy.entrySet()) {
                    if (e.getValue() instanceof String s) {
                        int blen = s.getBytes(StandardCharsets.UTF_8).length;
                        if (blen > longestBytes) {
                            longestBytes = blen;
                            longestKey = e.getKey();
                        }
                    }
                }
                if (longestKey == null || longestBytes <= 64) break;
                String cur = (String) copy.get(longestKey);
                int targetBytes = Math.max(32, longestBytes - excess - 256);
                copy.put(longestKey, truncateUtf8(cur, targetBytes) + TRUNCATED_SUFFIX);
            }
            return copy;
        } catch (Exception ex) {
            return row;
        }
    }

    private static String truncateUtf8(String s, int maxBytes) {
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= maxBytes) return s;
        int end = maxBytes;
        while (end > 0 && (bytes[end] & 0xC0) == 0x80) end--;
        return new String(bytes, 0, end, StandardCharsets.UTF_8);
    }

    private String buildReport(GovernanceContext ctx, MultimodalExtractor.ExtractionResult extracted,
                               EtlStepExecutor.ExecutionResult exec, String rationale, String outFmt,
                               double beforeScore, double afterScore, boolean llmUsed, String llmModel) {
        StringBuilder md = new StringBuilder();
        md.append("# ").append(ctx.name()).append("\n\n");
        md.append("> ").append(rationale).append("\n\n");
        md.append("## 一、加工与治理概览\n\n");
        md.append("- **任务编号**：`").append(ctx.jobCode()).append("`\n");
        md.append("- **治理模式**：`").append(ctx.jobType()).append("`\n");
        md.append("- **执行引擎**：`multimodal_etl_engine`").append(llmUsed ? "（AI 规划模型 `" + llmModel + "`）" : "").append("\n");
        md.append("- **输入模态**：").append(String.join("、", extracted.modalities())).append("\n");
        md.append("- **输出格式**：`").append(outFmt.toUpperCase(Locale.ROOT)).append("`");
        if (!exec.curatedAssets().isEmpty()) {
            md.append("（另零拷贝关联 **").append(exec.curatedAssets().size()).append("** 个合格多模态原件）");
        }
        md.append("\n- **记录规模**：").append(extracted.records().size()).append(" → **").append(exec.records().size()).append("** 条\n");
        md.append("- **综合质量评分**：").append(beforeScore).append(" → **").append(afterScore)
                .append("**（").append(exec.qualityDelta() >= 0 ? "+" : "").append(exec.qualityDelta()).append("）\n\n");

        md.append("## 二、治理前后四维质量评分对比\n\n| 质量维度 | 治理前 | 治理后 |\n|---|---|---|\n");
        md.append("| 完整性 (Completeness) | ").append(exec.beforeQuality().get("completeness")).append(" | ").append(exec.afterQuality().get("completeness")).append(" |\n");
        md.append("| 唯一性 (Uniqueness) | ").append(exec.beforeQuality().get("uniqueness")).append(" | ").append(exec.afterQuality().get("uniqueness")).append(" |\n");
        md.append("| 规范与脱敏 (Standardization) | ").append(exec.beforeQuality().get("standardization")).append(" | ").append(exec.afterQuality().get("standardization")).append(" |\n");
        md.append("| 多模态有效性 (Validity) | ").append(exec.beforeQuality().get("multimodal_validity")).append(" | ").append(exec.afterQuality().get("multimodal_validity")).append(" |\n");
        md.append("| **综合得分** | **").append(beforeScore).append("** | **").append(afterScore).append("** |\n\n");

        if (!exec.stepMetrics().isEmpty()) {
            md.append("## 三、ETL 加工步骤漏斗\n\n| 步骤 | 算子 | 输入 | 输出 | 影响 | 移除 | 耗时 | 说明 |\n|---|---|---|---|---|---|---|---|\n");
            for (var sm : exec.stepMetrics()) {
                md.append("| ").append(sm.get("title")).append(" | `").append(sm.get("op")).append("` | ")
                        .append(sm.get("input_count")).append(" | ").append(sm.get("output_count")).append(" | ")
                        .append(sm.get("affected_count")).append(" | ").append(sm.get("removed_count")).append(" | ")
                        .append(sm.get("duration_ms")).append("ms | ").append(sm.get("summary")).append(" |\n");
            }
            md.append("\n");
        }

        md.append("## 四、上游来源血缘\n\n| 标识 | 名称 | 版本 | 输入行数 |\n|---|---|---|---|\n");
        for (var s : ctx.sources()) {
            md.append("| `").append(s.slug()).append("` | ").append(s.title()).append(" | v")
                    .append(s.versionNumber()).append(" | ").append(s.rows().size()).append(" |\n");
        }
        return md.toString();
    }
}
