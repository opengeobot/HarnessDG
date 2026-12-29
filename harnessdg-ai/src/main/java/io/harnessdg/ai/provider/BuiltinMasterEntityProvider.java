package io.harnessdg.ai.provider;

import io.harnessdg.ai.spi.AiGovernanceProvider;
import java.util.*;
import org.springframework.stereotype.Component;

@Component
public class BuiltinMasterEntityProvider implements AiGovernanceProvider {
    @Override public String key() { return "builtin_master_entity"; }
    @Override public String displayName() { return "内置实体主数据融合引擎"; }
    @Override public String description() { return "按实体主键（如受试者 subject_id、设备 device_id）跨多源数据集聚合冲突字段，生成黄金主题主数据集。"; }
    @Override public Set<String> supportedJobTypes() { return Set.of("MASTER_DATA"); }
    @Override public Map<String, Object> configSchema() {
        return Map.of("entity_key_field", "必填：实体主键字段名", "conflict_strategy", "latest_non_null（默认）或 first_non_null");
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
        byte[] csv = GovernanceCsvSupport.rowsToCsv(new ArrayList<>(headers), outRows);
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
        var steps = List.of(
                GovernanceCsvSupport.trace("analyze_sources", "OK", "输入 " + ctx.sources().size() + " 个源数据集，共 " + inputRows + " 行"),
                GovernanceCsvSupport.trace("execute_governance", "OK", "生成 " + outRows.size() + " 条实体主数据（冲突 " + conflicts + " 次）")
        );
        return new GovernanceResult(false, "master_" + ctx.masterDomain() + ".csv", csv, md.toString(), Map.of(
                "input_rows", inputRows, "entity_count", outRows.size(),
                "skipped_no_key", skippedNoKey, "conflicts_resolved", conflicts,
                "master_domain", ctx.masterDomain(), "entity_key_field", keyField
        ), steps);
    }
}
