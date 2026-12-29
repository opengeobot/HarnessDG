package io.harnessdg.ai.provider;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.harnessdg.ai.spi.AiGovernanceProvider;
import io.harnessdg.common.service.LlmService;
import java.util.*;
import org.springframework.stereotype.Component;

@Component
public class LlmAiAgentProvider implements AiGovernanceProvider {
    private final LlmService llm;
    private final ObjectMapper mapper;

    public LlmAiAgentProvider(LlmService llm, ObjectMapper mapper) {
        this.llm = llm;
        this.mapper = mapper;
    }

    @Override public String key() { return "llm_ai_agent"; }
    @Override public String displayName() { return "AI 数据治理智能体 (DeepSeek LLM)"; }
    @Override public String description() {
        return "结合大模型语义理解、可复用 SKILL 与主数据模型（MDM）规范，自动规划字段映射与融合规则，并以可审计的确定性引擎执行与核验。";
    }
    @Override public Set<String> supportedJobTypes() { return Set.of("DERIVED_DATASET", "MASTER_DATA"); }
    @Override public Map<String, Object> configSchema() {
        return Map.of(
                "dedup_by", "可选：去重键字段（派生模式）",
                "conflict_strategy", "latest_non_null / first_non_null / most_complete",
                "trim_whitespace", "布尔值：是否清理字段首尾空白",
                "normalize_key_case", "none / upper / lower"
        );
    }

    @Override
    @SuppressWarnings("unchecked")
    public GovernanceResult execute(GovernanceContext ctx) {
        List<Map<String, Object>> steps = new ArrayList<>();
        boolean isMaster = "MASTER_DATA".equals(ctx.jobType());
        Map<String, Object> mdmSpec = ctx.masterModelSpec() == null ? Map.of() : ctx.masterModelSpec();
        Map<String, Object> skillSpec = ctx.skillSpec() == null ? Map.of() : ctx.skillSpec();
        List<Map<String, Object>> canonicalAttrs = mdmSpec.get("attributes") instanceof List<?> l
                ? (List<Map<String, Object>>) l : List.of();
        Map<String, Object> matchingRules = mdmSpec.get("matching_rules") instanceof Map<?, ?> m
                ? (Map<String, Object>) m : Map.of();
        Map<String, Object> survRules = mdmSpec.get("survivorship_rules") instanceof Map<?, ?> m
                ? (Map<String, Object>) m : Map.of();
        Map<String, Object> qualRules = mdmSpec.get("quality_rules") instanceof Map<?, ?> m
                ? (Map<String, Object>) m : Map.of();

        Set<String> allCols = new LinkedHashSet<>();
        List<Map<String, Object>> sourceSummaries = new ArrayList<>();
        int totalInputRows = 0;
        for (var s : ctx.sources()) {
            totalInputRows += s.rows().size();
            Set<String> sCols = new LinkedHashSet<>();
            List<Map<String, Object>> sample = new ArrayList<>();
            for (int i = 0; i < s.rows().size(); i++) {
                var r = s.rows().get(i);
                sCols.addAll(r.keySet());
                allCols.addAll(r.keySet());
                if (sample.size() < 3) {
                    var slim = new LinkedHashMap<String, Object>();
                    for (var e : r.entrySet()) {
                        String v = e.getValue() == null ? "" : String.valueOf(e.getValue());
                        slim.put(e.getKey(), v.length() > 120 ? v.substring(0, 120) + "…" : v);
                    }
                    sample.add(slim);
                }
            }
            sourceSummaries.add(Map.of("slug", s.slug(), "version", "v" + s.versionNumber(),
                    "row_count", s.rows().size(), "columns", new ArrayList<>(sCols), "sample", sample));
        }
        steps.add(GovernanceCsvSupport.trace("analyze_sources", "OK",
                "已分析 " + ctx.sources().size() + " 个源数据集，共 " + totalInputRows + " 行，" + allCols.size() + " 个原始列"));

        Map<String, String> colMap = new LinkedHashMap<>();
        if (ctx.pipelineSpec().get("column_mappings") instanceof Map<?, ?> preMap) {
            for (var e : preMap.entrySet()) {
                colMap.put(String.valueOf(e.getKey()), String.valueOf(e.getValue()));
            }
        }
        for (var a : canonicalAttrs) {
            String canonical = Objects.toString(a.get("name"), "");
            if (a.get("aliases") instanceof List<?> al) {
                for (Object rawAlias : al) {
                    String alias = String.valueOf(rawAlias);
                    if (allCols.contains(alias) && !allCols.contains(canonical)) {
                        colMap.putIfAbsent(alias, canonical);
                    } else if (allCols.contains(alias) && isMaster) {
                        colMap.putIfAbsent(alias, canonical);
                    }
                }
            }
        }

        String planSummary = isMaster ? "基于主数据模型别名规则执行实体主键归一化与黄金记录融合。" : "基于多源 Schema 融合与清洗规则生成派生数据集。";
        String dedupBy = Objects.toString(ctx.pipelineSpec().get("dedup_by"), "").strip();
        boolean dropEmpty = !Boolean.FALSE.equals(ctx.pipelineSpec().get("drop_empty_rows"));
        boolean trimWs = matchingRules.containsKey("trim_whitespace")
                ? Boolean.TRUE.equals(matchingRules.get("trim_whitespace"))
                : !Boolean.FALSE.equals(ctx.pipelineSpec().get("trim_whitespace"));
        String keyCase = Objects.toString(
                ctx.pipelineSpec().getOrDefault("normalize_key_case", matchingRules.getOrDefault("normalize_case", "none")),
                "none").toLowerCase(Locale.ROOT);
        String conflictStrategy = Objects.toString(
                ctx.pipelineSpec().getOrDefault("conflict_strategy", survRules.getOrDefault("default_strategy", "latest_non_null")),
                "latest_non_null");
        String qualityNotes = "";
        boolean llmUsed = false;
        String llmModel = "";

        if (llm.isConfigured()) {
            try {
                String sys = "你是 HarnessDG AI 数据治理智能体。请根据源数据集 Schema、样例数据、复用 SKILL 说明与主数据模型规范，严格输出一个合法 JSON 治理计划对象，不要包含额外解释。";
                StringBuilder usr = new StringBuilder();
                usr.append("治理模式：").append(ctx.jobType()).append("\n");
                usr.append("任务名称：").append(ctx.name()).append("\n");
                if (isMaster) {
                    usr.append("主数据主题域：").append(ctx.masterDomain()).append(" | 实体主键：").append(ctx.entityKeyField()).append("\n");
                    if (!canonicalAttrs.isEmpty()) {
                        usr.append("主数据模型标准属性：").append(mapper.writeValueAsString(canonicalAttrs)).append("\n");
                    }
                }
                if (!skillSpec.isEmpty()) {
                    usr.append("复用 SKILL (").append(skillSpec.get("code")).append("):\n")
                            .append(Objects.toString(skillSpec.get("skill_md"), "")).append("\n");
                }
                if (ctx.aiPrompt() != null && !ctx.aiPrompt().isBlank()) {
                    usr.append("用户治理指令：").append(ctx.aiPrompt()).append("\n");
                }
                usr.append("源数据集摘要：").append(mapper.writeValueAsString(sourceSummaries)).append("\n");
                usr.append("""

                        请输出如下 JSON（column_mappings 仅列出需要重命名的列，不要输出同名恒等映射如 "age":"age"）：
                        {
                          "plan_summary": "中文简要治理方案说明",
                          "column_mappings": {"原始列名": "标准目标列名"},
                          "dedup_by": "可选去重列名或空字符串",
                          "trim_whitespace": true,
                          "drop_empty_rows": true,
                          "normalize_key_case": "none|upper|lower",
                          "conflict_strategy": "latest_non_null|first_non_null|most_complete",
                          "quality_notes": "数据质量风险与建议（中文）"
                        }
                        """);
                var reply = llm.chat(sys, usr.toString(), 0.15, 2400);
                llmModel = reply.resolvedModel();
                String jsonStr = LlmService.extractJsonObject(reply.content());
                if (!jsonStr.isEmpty()) {
                    Map<String, Object> plan = mapper.readValue(jsonStr, new TypeReference<>() {});
                    llmUsed = true;
                    planSummary = Objects.toString(plan.get("plan_summary"), planSummary);
                    qualityNotes = Objects.toString(plan.get("quality_notes"), "");
                    if (plan.get("column_mappings") instanceof Map<?, ?> cm) {
                        for (var e : cm.entrySet()) {
                            String srcCol = String.valueOf(e.getKey()).strip();
                            String dstCol = String.valueOf(e.getValue()).strip();
                            if (allCols.contains(srcCol) && !dstCol.isEmpty() && !srcCol.equals(dstCol)) {
                                colMap.putIfAbsent(srcCol, dstCol);
                            }
                        }
                    }
                    if (dedupBy.isEmpty() && plan.get("dedup_by") != null) {
                        dedupBy = String.valueOf(plan.get("dedup_by")).strip();
                    }
                    if (plan.get("trim_whitespace") instanceof Boolean b) trimWs = b;
                    if (plan.get("drop_empty_rows") instanceof Boolean b) dropEmpty = b;
                    if (!ctx.pipelineSpec().containsKey("normalize_key_case") && plan.get("normalize_key_case") != null) {
                        String kc = String.valueOf(plan.get("normalize_key_case")).strip().toLowerCase(Locale.ROOT);
                        if (Set.of("none", "upper", "lower").contains(kc)) keyCase = kc;
                    }
                    if (!ctx.pipelineSpec().containsKey("conflict_strategy") && plan.get("conflict_strategy") != null) {
                        String cs = String.valueOf(plan.get("conflict_strategy")).strip();
                        if (Set.of("latest_non_null", "first_non_null", "most_complete").contains(cs)) conflictStrategy = cs;
                    }
                    steps.add(GovernanceCsvSupport.trace("llm_plan", "OK",
                            "LLM (" + llmModel + ", " + reply.latencyMs() + "ms) 生成治理计划，建议字段映射 " + colMap.size() + " 项"));
                } else {
                    steps.add(GovernanceCsvSupport.trace("llm_plan", "FALLBACK", "LLM 输出未包含有效 JSON，已平滑回退至规则/别名映射"));
                }
            } catch (Exception ex) {
                steps.add(GovernanceCsvSupport.trace("llm_plan", "FALLBACK", "LLM 规划异常，已回退规则映射：" + ex.getMessage()));
            }
        } else {
            steps.add(GovernanceCsvSupport.trace("llm_plan", "SKIPPED", "未配置大模型连接，采用内置规则与 MDM 别名映射"));
        }

        if (isMaster) {
            return executeMaster(ctx, steps, canonicalAttrs, colMap, trimWs, keyCase, conflictStrategy,
                    qualRules, planSummary, qualityNotes, llmUsed, llmModel, totalInputRows);
        } else {
            return executeDerived(ctx, steps, colMap, trimWs, dropEmpty, dedupBy,
                    planSummary, qualityNotes, llmUsed, llmModel, totalInputRows);
        }
    }

    private GovernanceResult executeDerived(GovernanceContext ctx, List<Map<String, Object>> steps,
                                            Map<String, String> colMap, boolean trimWs, boolean dropEmpty,
                                            String dedupBy, String planSummary, String qualityNotes,
                                            boolean llmUsed, String llmModel, int totalInputRows) {
        Set<String> headers = new LinkedHashSet<>();
        List<Map<String, Object>> outRows = new ArrayList<>();
        Set<String> seenKeys = new HashSet<>();
        int dropped = 0, deduped = 0;

        for (var s : ctx.sources()) {
            for (var rawRow : s.rows()) {
                Map<String, Object> nr = new LinkedHashMap<>();
                for (var e : rawRow.entrySet()) {
                    String targetCol = colMap.getOrDefault(e.getKey(), e.getKey());
                    Object val = e.getValue();
                    if (trimWs && val instanceof String str) val = str.strip();
                    Object existing = nr.get(targetCol);
                    if (existing == null || String.valueOf(existing).isBlank()) {
                        nr.put(targetCol, val);
                    }
                }
                if (dropEmpty && nr.values().stream().allMatch(v -> v == null || String.valueOf(v).isBlank())) {
                    dropped++;
                    continue;
                }
                if (!dedupBy.isEmpty()) {
                    String key = Objects.toString(nr.get(dedupBy), "").strip();
                    if (!key.isEmpty() && !seenKeys.add(key)) {
                        deduped++;
                        continue;
                    }
                }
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
        steps.add(GovernanceCsvSupport.trace("execute_governance", "OK",
                "输出 " + outRows.size() + " 行（过滤空行 " + dropped + "，去重 " + deduped + "，列映射 " + colMap.size() + " 项）"));

        byte[] csv = GovernanceCsvSupport.rowsToCsv(new ArrayList<>(headers), outRows);
        String md = buildReport(ctx, planSummary, qualityNotes, colMap, llmUsed, llmModel, totalInputRows,
                outRows.size(), Map.of("过滤空行", dropped, "去重行数", deduped), List.of(), steps);
        var summary = new LinkedHashMap<String, Object>();
        summary.put("input_rows", totalInputRows);
        summary.put("output_rows", outRows.size());
        summary.put("dropped_empty", dropped);
        summary.put("deduplicated", deduped);
        summary.put("source_count", ctx.sources().size());
        summary.put("column_mappings", colMap);
        summary.put("plan_summary", planSummary);
        summary.put("llm_used", llmUsed);
        summary.put("model", llmModel);
        return new GovernanceResult(false, "ai_derived_output.csv", csv, md, summary, steps);
    }

    private GovernanceResult executeMaster(GovernanceContext ctx, List<Map<String, Object>> steps,
                                           List<Map<String, Object>> canonicalAttrs,
                                           Map<String, String> colMap, boolean trimWs, String keyCase,
                                           String conflictStrategy, Map<String, Object> qualRules,
                                           String planSummary, String qualityNotes,
                                           boolean llmUsed, String llmModel, int totalInputRows) {
        String keyField = ctx.entityKeyField();
        Map<String, Map<String, Object>> entities = new LinkedHashMap<>();
        Map<String, Set<String>> entitySources = new LinkedHashMap<>();
        Set<String> headers = new LinkedHashSet<>();
        headers.add(keyField);
        for (var a : canonicalAttrs) {
            headers.add(Objects.toString(a.get("name"), ""));
        }

        int skippedNoKey = 0, conflicts = 0;
        for (var s : ctx.sources()) {
            for (var rawRow : s.rows()) {
                Map<String, Object> aligned = new LinkedHashMap<>();
                for (var e : rawRow.entrySet()) {
                    String targetCol = colMap.getOrDefault(e.getKey(), e.getKey());
                    Object val = e.getValue();
                    if (trimWs && val instanceof String str) val = str.strip();
                    Object existing = aligned.get(targetCol);
                    if (existing == null || String.valueOf(existing).isBlank()) {
                        aligned.put(targetCol, val);
                    }
                }
                String eKey = Objects.toString(aligned.get(keyField), "").strip();
                if ("upper".equals(keyCase)) eKey = eKey.toUpperCase(Locale.ROOT);
                else if ("lower".equals(keyCase)) eKey = eKey.toLowerCase(Locale.ROOT);
                if (eKey.isEmpty()) {
                    skippedNoKey++;
                    continue;
                }
                final String finalKey = eKey;
                Map<String, Object> golden = entities.computeIfAbsent(finalKey, k -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put(keyField, k);
                    return m;
                });
                entitySources.computeIfAbsent(finalKey, k -> new LinkedHashSet<>())
                        .add(s.slug() + "@v" + s.versionNumber());

                long newNonNullCount = aligned.values().stream().filter(v -> v != null && !String.valueOf(v).isBlank()).count();
                long oldNonNullCount = golden.values().stream().filter(v -> v != null && !String.valueOf(v).isBlank()).count();
                boolean preferNewOnMostComplete = "most_complete".equals(conflictStrategy) && newNonNullCount > oldNonNullCount;

                for (var e : aligned.entrySet()) {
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
                        if ("latest_non_null".equals(conflictStrategy) || preferNewOnMostComplete) {
                            golden.put(col, nv);
                        }
                    } else if (!hasOld) {
                        golden.put(col, nv);
                    }
                }
            }
        }

        headers.add("_master_domain");
        headers.add("_master_model");
        headers.add("_entity_sources");
        headers.add("_source_count");
        String modelTag = ctx.masterModelSpec() != null && ctx.masterModelSpec().get("model_code") != null
                ? ctx.masterModelSpec().get("model_code") + "@v" + ctx.masterModelSpec().get("version")
                : ctx.masterDomain();

        List<Map<String, Object>> outRows = new ArrayList<>();
        for (var entry : entities.entrySet()) {
            var row = new LinkedHashMap<>(entry.getValue());
            Set<String> srcs = entitySources.getOrDefault(entry.getKey(), Set.of());
            row.put("_master_domain", ctx.masterDomain());
            row.put("_master_model", modelTag);
            row.put("_entity_sources", String.join(";", srcs));
            row.put("_source_count", srcs.size());
            outRows.add(row);
        }

        double maxNullRate = qualRules.get("max_null_rate") instanceof Number n ? n.doubleValue() : 0.5;
        List<Map<String, Object>> conformance = new ArrayList<>();
        for (var a : canonicalAttrs) {
            String col = Objects.toString(a.get("name"), "");
            int nonNull = 0;
            for (var r : outRows) {
                Object v = r.get(col);
                if (v != null && !String.valueOf(v).isBlank()) nonNull++;
            }
            double nullRate = outRows.isEmpty() ? 0.0 : Math.round(((outRows.size() - nonNull) * 1000.0) / outRows.size()) / 1000.0;
            boolean req = Boolean.TRUE.equals(a.get("required"));
            boolean pass = req ? nullRate == 0.0 : nullRate <= maxNullRate;
            conformance.add(Map.of("attribute", col, "required", req, "non_null", nonNull,
                    "null_rate", nullRate, "status", pass ? "PASS" : "WARN"));
        }

        steps.add(GovernanceCsvSupport.trace("execute_governance", "OK",
                "融合生成 " + outRows.size() + " 条黄金实体记录（跳过无主键 " + skippedNoKey + "，消解冲突 " + conflicts + " 次）"));
        if (!conformance.isEmpty()) {
            long warnCount = conformance.stream().filter(c -> "WARN".equals(c.get("status"))).count();
            steps.add(GovernanceCsvSupport.trace("mdm_quality_check", warnCount == 0 ? "OK" : "WARN",
                    "已校验 " + conformance.size() + " 项主数据模型属性，告警项 " + warnCount + " 个"));
        }

        byte[] csv = GovernanceCsvSupport.rowsToCsv(new ArrayList<>(headers), outRows);
        String md = buildReport(ctx, planSummary, qualityNotes, colMap, llmUsed, llmModel, totalInputRows,
                outRows.size(), Map.of("跳过无主键", skippedNoKey, "冲突消解次数", conflicts, "冲突策略", conflictStrategy),
                conformance, steps);
        var summary = new LinkedHashMap<String, Object>();
        summary.put("input_rows", totalInputRows);
        summary.put("entity_count", outRows.size());
        summary.put("output_rows", outRows.size());
        summary.put("skipped_no_key", skippedNoKey);
        summary.put("conflicts_resolved", conflicts);
        summary.put("master_domain", ctx.masterDomain());
        summary.put("entity_key_field", keyField);
        summary.put("column_mappings", colMap);
        summary.put("mdm_conformance", conformance);
        summary.put("plan_summary", planSummary);
        summary.put("llm_used", llmUsed);
        summary.put("model", llmModel);
        return new GovernanceResult(false, "master_" + ctx.masterDomain() + ".csv", csv, md, summary, steps);
    }

    private String buildReport(GovernanceContext ctx, String planSummary, String qualityNotes,
                               Map<String, String> colMap, boolean llmUsed, String llmModel,
                               int inputRows, int outputRows, Map<String, Object> extra,
                               List<Map<String, Object>> conformance, List<Map<String, Object>> steps) {
        StringBuilder md = new StringBuilder();
        md.append("# ").append(ctx.name()).append("\n\n");
        md.append("> ").append(planSummary).append("\n\n");
        md.append("## 一、治理任务概览\n\n");
        md.append("- **治理任务编号**：`").append(ctx.jobCode()).append("`\n");
        md.append("- **治理模式**：`").append(ctx.jobType()).append("`\n");
        md.append("- **执行引擎**：`llm_ai_agent`").append(llmUsed ? ("（模型 `" + llmModel + "`）") : "（规则回退模式）").append("\n");
        if (ctx.skillSpec() != null && !ctx.skillSpec().isEmpty()) {
            md.append("- **复用技能 (SKILL)**：").append(ctx.skillSpec().get("name")).append(" (`").append(ctx.skillSpec().get("code")).append("`)\n");
        }
        if (ctx.masterModelSpec() != null && !ctx.masterModelSpec().isEmpty()) {
            md.append("- **绑定主数据模型**：").append(ctx.masterModelSpec().get("model_name"))
                    .append(" (`").append(ctx.masterModelSpec().get("model_code")).append("@v")
                    .append(ctx.masterModelSpec().get("version")).append("`)\n");
        }
        md.append("- **输入/输出规模**：").append(inputRows).append(" 行 → **").append(outputRows).append("** 行\n");
        for (var e : extra.entrySet()) {
            md.append("- **").append(e.getKey()).append("**：").append(e.getValue()).append("\n");
        }
        if (!colMap.isEmpty()) {
            md.append("\n## 二、语义字段映射表\n\n| 原始列名 | 标准目标列名 |\n|---|---|\n");
            for (var e : colMap.entrySet()) {
                md.append("| `").append(e.getKey()).append("` | `").append(e.getValue()).append("` |\n");
            }
        }
        if (!conformance.isEmpty()) {
            md.append("\n## 三、主数据模型合规核验\n\n| 模型属性 | 必填 | 非空数 | 空值率 | 状态 |\n|---|---|---|---|---|\n");
            for (var c : conformance) {
                md.append("| `").append(c.get("attribute")).append("` | ")
                        .append(Boolean.TRUE.equals(c.get("required")) ? "是" : "否").append(" | ")
                        .append(c.get("non_null")).append(" | ")
                        .append(Math.round(((Number) c.get("null_rate")).doubleValue() * 1000) / 10.0).append("% | ")
                        .append(c.get("status")).append(" |\n");
            }
        }
        if (!qualityNotes.isBlank()) {
            md.append("\n## 四、AI 质量风险与建议\n\n").append(qualityNotes).append("\n");
        }
        md.append("\n## 上游来源血缘\n\n| 标识 | 名称 | 版本 | 输入行数 |\n|---|---|---|---|\n");
        for (var s : ctx.sources()) {
            md.append("| `").append(s.slug()).append("` | ").append(s.title()).append(" | v")
                    .append(s.versionNumber()).append(" | ").append(s.rows().size()).append(" |\n");
        }
        return md.toString();
    }
}
