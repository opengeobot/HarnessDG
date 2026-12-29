package io.harnessdg.dataset.service;

import java.util.*;

/**
 * Pure, unit-testable opt-in 3-way row-level merge engine for stable-PK tabular datasets (PRD §35.2).
 * Never silently overwrites: missing/duplicate PK, delete/modify, and unconfigured field conflicts
 * all escalate to explicit CONFLICT items. Resolution audit samples capped at 100 entries.
 */
public class RowLevelMergeEngine {
    public static final int MAX_AUDIT_SAMPLES = 100;

    public record RowMergePolicy(
            String primaryKey,
            String conflictStrategy, // "", "latest_non_null", "latest_timestamp", "most_complete", "source_priority"
            String timestampField,
            Map<String, String> fieldOverrides
    ) {}

    public record RowConflict(String pk, String kind, String field, String message) {}

    public record RowMergeResult(
            boolean hasConflicts,
            List<RowConflict> conflicts,
            List<String> columns,
            List<Map<String, Object>> mergedRows,
            List<Map<String, Object>> auditSamples
    ) {}

    public static RowMergeResult merge(
            List<Map<String, Object>> baseRows,
            List<Map<String, Object>> sourceRows,
            List<Map<String, Object>> targetRows,
            RowMergePolicy policy
    ) {
        String pk = policy == null || policy.primaryKey() == null ? "" : policy.primaryKey().strip();
        if (pk.isEmpty()) {
            return new RowMergeResult(true,
                    List.of(new RowConflict("", "MISSING_PRIMARY_KEY", "", "未声明稳定主键字段，无法启用行级合并")),
                    List.of(), List.of(), List.of());
        }
        String strategy = policy.conflictStrategy() == null ? "" : policy.conflictStrategy().strip().toLowerCase(Locale.ROOT);
        String tsField = policy.timestampField() == null ? "" : policy.timestampField().strip();
        Map<String, String> overrides = policy.fieldOverrides() == null ? Map.of() : policy.fieldOverrides();

        List<RowConflict> conflicts = new ArrayList<>();
        Map<String, Map<String, Object>> baseIdx = indexByPk(baseRows, pk, "base", conflicts);
        Map<String, Map<String, Object>> srcIdx = indexByPk(sourceRows, pk, "source", conflicts);
        Map<String, Map<String, Object>> tgtIdx = indexByPk(targetRows, pk, "target", conflicts);
        if (!conflicts.isEmpty()) {
            return new RowMergeResult(true, conflicts, List.of(), List.of(), List.of());
        }

        Set<String> allCols = new LinkedHashSet<>();
        for (var m : Arrays.asList(baseRows, sourceRows, targetRows)) {
            if (m == null) continue;
            for (var r : m) allCols.addAll(r.keySet());
        }
        List<String> columns = new ArrayList<>(allCols);

        Set<String> allPks = new TreeSet<>();
        allPks.addAll(baseIdx.keySet());
        allPks.addAll(srcIdx.keySet());
        allPks.addAll(tgtIdx.keySet());

        List<Map<String, Object>> merged = new ArrayList<>();
        List<Map<String, Object>> audit = new ArrayList<>();

        for (String key : allPks) {
            Map<String, Object> b = baseIdx.get(key);
            Map<String, Object> s = srcIdx.get(key);
            Map<String, Object> t = tgtIdx.get(key);

            if (s == null && t == null) {
                continue; // deleted on both sides
            } else if (b == null && s != null && t == null) {
                merged.add(normalizeRow(columns, s));
            } else if (b == null && s == null && t != null) {
                merged.add(normalizeRow(columns, t));
            } else if (b != null && s == null && t != null) {
                if (rowsEqual(columns, b, t)) {
                    continue; // source deleted unchanged row
                }
                conflicts.add(new RowConflict(key, "ROW_DELETE_MODIFY_CONFLICT", "",
                        "源分支删除了主键 " + key + "，但目标分支已修改该行"));
            } else if (b != null && s != null && t == null) {
                if (rowsEqual(columns, b, s)) {
                    continue; // target deleted unchanged row
                }
                conflicts.add(new RowConflict(key, "ROW_DELETE_MODIFY_CONFLICT", "",
                        "目标分支删除了主键 " + key + "，但源分支已修改该行"));
            } else {
                // Both source & target present
                if (rowsEqual(columns, s, t)) {
                    merged.add(normalizeRow(columns, s));
                    continue;
                }
                Map<String, Object> outRow = new LinkedHashMap<>();
                for (String col : columns) {
                    String bv = valStr(b == null ? null : b.get(col));
                    String sv = valStr(s.get(col));
                    String tv = valStr(t.get(col));

                    if (Objects.equals(sv, tv)) {
                        outRow.put(col, s.get(col));
                    } else if (b != null && Objects.equals(bv, tv)) {
                        outRow.put(col, s.get(col)); // only source changed
                    } else if (b != null && Objects.equals(bv, sv)) {
                        outRow.put(col, t.get(col)); // only target changed
                    } else {
                        String fieldChoice = overrides.get(col);
                        Object resolved;
                        String usedStrategy;
                        if ("source".equalsIgnoreCase(fieldChoice)) {
                            resolved = s.get(col);
                            usedStrategy = "field_override:source";
                        } else if ("target".equalsIgnoreCase(fieldChoice)) {
                            resolved = t.get(col);
                            usedStrategy = "field_override:target";
                        } else if ("source_priority".equals(strategy)) {
                            resolved = s.get(col);
                            usedStrategy = strategy;
                        } else if ("latest_non_null".equals(strategy)) {
                            resolved = !sv.isEmpty() ? s.get(col) : t.get(col);
                            usedStrategy = strategy;
                        } else if ("most_complete".equals(strategy)) {
                            int sScore = nonEmptyCount(columns, s);
                            int tScore = nonEmptyCount(columns, t);
                            resolved = sScore >= tScore ? s.get(col) : t.get(col);
                            usedStrategy = strategy;
                        } else if ("latest_timestamp".equals(strategy) && !tsField.isEmpty()) {
                            String sts = valStr(s.get(tsField));
                            String tts = valStr(t.get(tsField));
                            resolved = sts.compareTo(tts) >= 0 ? s.get(col) : t.get(col);
                            usedStrategy = strategy;
                        } else {
                            conflicts.add(new RowConflict(key, "ROW_FIELD_CONFLICT", col,
                                    "主键 " + key + " 的字段 " + col + " 存在双边冲突 (src=" + sv + ", tgt=" + tv + ")"));
                            continue;
                        }
                        outRow.put(col, resolved);
                        if (audit.size() < MAX_AUDIT_SAMPLES) {
                            Map<String, Object> sample = new LinkedHashMap<>();
                            sample.put("pk", key);
                            sample.put("field", col);
                            sample.put("base", bv);
                            sample.put("source", sv);
                            sample.put("target", tv);
                            sample.put("resolved", valStr(resolved));
                            sample.put("strategy", usedStrategy);
                            audit.add(sample);
                        }
                    }
                }
                merged.add(outRow);
            }
        }
        return new RowMergeResult(!conflicts.isEmpty(), conflicts, columns, merged, audit);
    }

    private static Map<String, Map<String, Object>> indexByPk(
            List<Map<String, Object>> rows, String pk, String side, List<RowConflict> conflicts) {
        Map<String, Map<String, Object>> idx = new LinkedHashMap<>();
        if (rows == null) return idx;
        for (int i = 0; i < rows.size(); i++) {
            Map<String, Object> r = rows.get(i);
            String key = valStr(r.get(pk));
            if (key.isEmpty()) {
                conflicts.add(new RowConflict("", "MISSING_OR_DUPLICATE_PK", pk,
                        side + " 第 " + (i + 1) + " 行缺少主键 " + pk));
                return idx;
            }
            if (idx.putIfAbsent(key, r) != null) {
                conflicts.add(new RowConflict(key, "MISSING_OR_DUPLICATE_PK", pk,
                        side + " 存在重复主键 " + key));
                return idx;
            }
        }
        return idx;
    }

    private static boolean rowsEqual(List<String> cols, Map<String, Object> a, Map<String, Object> b) {
        for (String c : cols) {
            if (!Objects.equals(valStr(a.get(c)), valStr(b.get(c)))) return false;
        }
        return true;
    }

    private static int nonEmptyCount(List<String> cols, Map<String, Object> row) {
        int n = 0;
        for (String c : cols) {
            if (!valStr(row.get(c)).isEmpty()) n++;
        }
        return n;
    }

    private static Map<String, Object> normalizeRow(List<String> cols, Map<String, Object> row) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (String c : cols) out.put(c, row.get(c));
        return out;
    }

    private static String valStr(Object o) {
        return o == null ? "" : String.valueOf(o).strip();
    }
}
