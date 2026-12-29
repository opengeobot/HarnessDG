package io.harnessdg.ai.provider;

import io.harnessdg.ai.spi.AiGovernanceProvider;
import java.util.*;
import org.springframework.stereotype.Component;

@Component
public class BuiltinMergeCleanProvider implements AiGovernanceProvider {
    @Override public String key() { return "builtin_merge_clean"; }
    @Override public String displayName() { return "内置多源融合清洗引擎"; }
    @Override public String description() { return "将 1..N 个源数据集的结构化记录合并、过滤空行、按字段去重并保留来源血缘列，生成新的派生数据集。"; }
    @Override public Set<String> supportedJobTypes() { return Set.of("DERIVED_DATASET"); }
    @Override public Map<String, Object> configSchema() {
        return Map.of("dedup_by", "可选：去重键字段（如 sample_id）", "drop_empty_rows", "布尔值：是否过滤全空记录");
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
        byte[] csv = GovernanceCsvSupport.rowsToCsv(new ArrayList<>(headers), outRows);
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
        var steps = List.of(
                GovernanceCsvSupport.trace("analyze_sources", "OK", "输入 " + ctx.sources().size() + " 个源数据集，共 " + inputRows + " 行"),
                GovernanceCsvSupport.trace("execute_governance", "OK", "输出 " + outRows.size() + " 行（过滤空行 " + dropped + "，去重 " + deduped + "）")
        );
        return new GovernanceResult(false, "derived_output.csv", csv, md.toString(), Map.of(
                "input_rows", inputRows, "output_rows", outRows.size(),
                "dropped_empty", dropped, "deduplicated", deduped,
                "source_count", ctx.sources().size()
        ), steps);
    }
}
