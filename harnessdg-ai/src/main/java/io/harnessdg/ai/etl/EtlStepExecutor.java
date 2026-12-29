package io.harnessdg.ai.etl;

import io.harnessdg.ai.provider.GovernanceCsvSupport;
import io.harnessdg.ai.spi.AiGovernanceProvider.CuratedAssetRef;
import io.harnessdg.ai.spi.AiGovernanceProvider.SourceAsset;
import io.harnessdg.common.service.LlmService;
import io.harnessdg.dictionary.service.DictionaryService;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

@Component
public class EtlStepExecutor {
    private static final Pattern CN_PHONE = Pattern.compile("(?<!\\d)(1[3-9]\\d)(\\d{4})(\\d{4})(?!\\d)");
    private static final Pattern EMAIL_PAT = Pattern.compile("([A-Za-z0-9._%+-])([A-Za-z0-9._%+-]*)(@[A-Za-z0-9.-]+\\.[A-Za-z]{2,})");
    private static final Pattern CN_ID_CARD = Pattern.compile("(?<!\\d)([1-9]\\d{5})((?:19|20)\\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\\d|3[01])\\d{2})(\\d[\\dXx])(?!\\d)");
    private static final Pattern HTML_TAG = Pattern.compile("<[^>]+>");
    private static final Pattern MULTI_WS = Pattern.compile("[ \\t\\x0B\\f\\r]+");
    private static final Pattern MULTI_NL = Pattern.compile("\\n{3,}");
    private static final Pattern TOKEN_PLACEHOLDER = Pattern.compile("\\{([A-Za-z0-9_.-]+)}");
    private static final Set<String> NULL_TOKENS = Set.of("n/a", "na", "null", "none", "-", "nil", "nan");

    private final DictionaryService dicts;
    private final LlmService llm;

    public EtlStepExecutor(DictionaryService dicts, LlmService llm) {
        this.dicts = dicts;
        this.llm = llm;
    }

    public record ExecutionResult(
            List<Map<String, Object>> records,
            List<CuratedAssetRef> curatedAssets,
            Map<String, Object> beforeQuality,
            Map<String, Object> afterQuality,
            double qualityDelta,
            List<Map<String, Object>> stepMetrics,
            List<Map<String, Object>> beforeSamples,
            List<Map<String, Object>> afterSamples,
            List<Map<String, Object>> rejectedSamples,
            Map<String, Object> qualityGate,
            List<Map<String, Object>> traceSteps
    ) {}

    public ExecutionResult execute(long workspaceId,
                                   List<Map<String, Object>> rawRecords,
                                   List<SourceAsset> sourceAssets,
                                   List<Map<String, Object>> rawSteps,
                                   Map<String, Object> masterModelSpec,
                                   boolean previewMode) {
        List<Map<String, Object>> steps = EtlOperatorCatalog.sanitizeSteps(rawSteps);
        List<Map<String, Object>> working = deepCopyRecords(rawRecords);
        List<Map<String, Object>> beforeSamples = sliceSamples(working, 15);
        Map<String, Object> beforeQuality = computeQualityScore(working);

        Map<String, SourceAsset> assetById = new HashMap<>();
        for (SourceAsset sa : sourceAssets) {
            assetById.put(sa.assetId().toString(), sa);
        }

        List<Map<String, Object>> rejected = new ArrayList<>();
        List<Map<String, Object>> stepMetrics = new ArrayList<>();
        List<Map<String, Object>> traceSteps = new ArrayList<>();
        int llmTaggedCount = 0;

        for (var step : steps) {
            if (!Boolean.TRUE.equals(step.get("enabled"))) {
                continue;
            }
            long t0 = System.nanoTime();
            String stepId = Objects.toString(step.get("id"), "");
            String op = Objects.toString(step.get("op"), "");
            String title = Objects.toString(step.get("title"), op);
            @SuppressWarnings("unchecked")
            Map<String, Object> params = step.get("params") instanceof Map<?, ?> pm
                    ? (Map<String, Object>) pm : Map.of();

            int inCount = working.size();
            int affected = 0;
            int removed = 0;
            String summary = "";

            try {
                StepOutcome out = applyOperator(workspaceId, op, title, params, working, rejected,
                        masterModelSpec, previewMode);
                working = out.records();
                affected = out.affected();
                removed = out.removed();
                summary = out.summary();
                if ("llm_extract_tag".equals(op)) llmTaggedCount += out.affected();
                long ms = Math.max(0, (System.nanoTime() - t0) / 1_000_000L);
                var sm = new LinkedHashMap<String, Object>();
                sm.put("step_id", stepId);
                sm.put("op", op);
                sm.put("title", title);
                sm.put("input_count", inCount);
                sm.put("output_count", working.size());
                sm.put("affected_count", affected);
                sm.put("removed_count", removed);
                sm.put("duration_ms", ms);
                sm.put("status", "OK");
                sm.put("summary", summary);
                stepMetrics.add(sm);
                traceSteps.add(GovernanceCsvSupport.trace(op, "OK", title + "：" + summary));
            } catch (Exception ex) {
                long ms = Math.max(0, (System.nanoTime() - t0) / 1_000_000L);
                var sm = new LinkedHashMap<String, Object>();
                sm.put("step_id", stepId);
                sm.put("op", op);
                sm.put("title", title);
                sm.put("input_count", inCount);
                sm.put("output_count", working.size());
                sm.put("affected_count", 0);
                sm.put("removed_count", 0);
                sm.put("duration_ms", ms);
                sm.put("status", "WARN");
                sm.put("summary", "步骤执行异常已跳过：" + ex.getMessage());
                stepMetrics.add(sm);
                traceSteps.add(GovernanceCsvSupport.trace(op, "WARN", title + " 跳过：" + ex.getMessage()));
            }
        }

        // Collect surviving non-tabular assets for zero-copy linking into target dataset
        Set<String> keptAssetIds = new LinkedHashSet<>();
        List<CuratedAssetRef> curatedAssets = new ArrayList<>();
        for (var r : working) {
            String aid = Objects.toString(r.get("_asset_id"), "");
            if (!aid.isEmpty() && assetById.containsKey(aid) && keptAssetIds.add(aid)) {
                SourceAsset sa = assetById.get(aid);
                if (!"tabular".equals(sa.modality())) {
                    String srcSlug = Objects.toString(r.get("_source_dataset"), "")
                            .replaceAll("[^A-Za-z0-9_.-]+", "_")
                            .replaceAll("^_+|_+$", "");
                    String rel = sa.path().replaceFirst("^/+", "");
                    String safePath = srcSlug.isEmpty()
                            ? "curated/" + sa.modality() + "/" + rel
                            : "curated/" + sa.modality() + "/" + srcSlug + "/" + rel;
                    curatedAssets.add(new CuratedAssetRef(
                            sa.assetId(), sa.subset(), sa.split(), safePath, sa.modality(),
                            Objects.toString(r.get("sample_id"), sa.sampleId())));
                }
            }
        }

        Map<String, Object> afterQuality = computeQualityScore(working);
        double bScore = ((Number) beforeQuality.get("overall_score")).doubleValue();
        double aScore = ((Number) afterQuality.get("overall_score")).doubleValue();
        double delta = Math.round((aScore - bScore) * 10.0) / 10.0;

        Map<String, Object> qualityGate = buildQualityGate(working, afterQuality, masterModelSpec, llmTaggedCount);
        List<Map<String, Object>> afterSamples = sliceSamples(working, 15);
        List<Map<String, Object>> rejSamples = rejected.size() > 25 ? rejected.subList(0, 25) : rejected;

        return new ExecutionResult(working, curatedAssets, beforeQuality, afterQuality, delta,
                stepMetrics, beforeSamples, afterSamples, new ArrayList<>(rejSamples), qualityGate, traceSteps);
    }

    private record StepOutcome(List<Map<String, Object>> records, int affected, int removed, String summary) {}

    private StepOutcome applyOperator(long wid, String op, String title, Map<String, Object> params,
                                      List<Map<String, Object>> rows, List<Map<String, Object>> rejected,
                                      Map<String, Object> masterModelSpec, boolean previewMode) {
        return switch (op) {
            case "rename_align" -> opRenameAlign(rows, params, masterModelSpec);
            case "clean_text" -> opCleanText(rows, params);
            case "filter_rows" -> opFilterRows(rows, params, title, rejected);
            case "deduplicate" -> opDeduplicate(rows, params, title, rejected);
            case "fill_missing" -> opFillMissing(rows, params);
            case "dict_normalize" -> opDictNormalize(wid, rows, params);
            case "pii_mask" -> opPiiMask(rows, params);
            case "derive_field" -> opDeriveField(rows, params);
            case "text_chunk_clean" -> opTextChunkClean(rows, params, title, rejected);
            case "llm_extract_tag" -> opLlmExtractTag(rows, params, previewMode);
            case "image_quality_filter" -> opImageQualityFilter(rows, params, title, rejected);
            case "audio_video_filter" -> opAudioVideoFilter(rows, params, title, rejected);
            case "multimodal_align" -> opMultimodalAlign(rows, params, title, rejected);
            case "mdm_entity_merge" -> opMdmEntityMerge(rows, params, masterModelSpec, title, rejected);
            default -> new StepOutcome(rows, 0, 0, "未识别算子，已跳过");
        };
    }

    private StepOutcome opRenameAlign(List<Map<String, Object>> rows, Map<String, Object> params,
                                      Map<String, Object> mdmSpec) {
        Map<String, String> map = new LinkedHashMap<>();
        if (mdmSpec != null && mdmSpec.get("attributes") instanceof List<?> attrs) {
            for (Object ao : attrs) {
                if (ao instanceof Map<?, ?> am) {
                    String canon = Objects.toString(am.get("name"), "");
                    if (am.get("aliases") instanceof List<?> al) {
                        for (Object a : al) map.putIfAbsent(String.valueOf(a), canon);
                    }
                }
            }
        }
        if (params.get("mappings") instanceof Map<?, ?> pm) {
            for (var e : pm.entrySet()) {
                String src = String.valueOf(e.getKey()).strip();
                String dst = String.valueOf(e.getValue()).strip();
                if (!src.isEmpty() && !dst.isEmpty() && !src.equals(dst)) map.put(src, dst);
            }
        }
        if (map.isEmpty()) return new StepOutcome(rows, 0, 0, "未配置列映射规则");
        int affected = 0;
        List<Map<String, Object>> out = new ArrayList<>(rows.size());
        for (var r : rows) {
            var nr = new LinkedHashMap<String, Object>();
            boolean changed = false;
            for (var e : r.entrySet()) {
                String dst = map.getOrDefault(e.getKey(), e.getKey());
                if (!dst.equals(e.getKey())) changed = true;
                Object cur = nr.get(dst);
                if (cur == null || String.valueOf(cur).isBlank()) {
                    nr.put(dst, e.getValue());
                }
            }
            if (changed) affected++;
            out.add(nr);
        }
        return new StepOutcome(out, affected, 0, "完成 " + map.size() + " 条列映射规则，更新 " + affected + " 条记录");
    }

    private StepOutcome opCleanText(List<Map<String, Object>> rows, Map<String, Object> params) {
        Set<String> targetFields = toStringSet(params.get("fields"));
        boolean trim = !Boolean.FALSE.equals(params.get("trim"));
        boolean collapse = !Boolean.FALSE.equals(params.get("collapse_whitespace"));
        boolean normNull = !Boolean.FALSE.equals(params.get("normalize_null_tokens"));
        int affectedCells = 0;
        for (var r : rows) {
            for (var e : r.entrySet()) {
                String k = e.getKey();
                if (k.startsWith("_")) continue;
                if (!targetFields.isEmpty() && !targetFields.contains(k)) continue;
                if (!(e.getValue() instanceof String s)) continue;
                String v = s;
                if (trim) v = v.strip();
                if (collapse && !"content".equals(k)) v = MULTI_WS.matcher(v).replaceAll(" ");
                if (normNull && NULL_TOKENS.contains(v.strip().toLowerCase(Locale.ROOT))) v = "";
                if (!v.equals(s)) {
                    e.setValue(v);
                    affectedCells++;
                }
            }
        }
        return new StepOutcome(rows, affectedCells, 0, "清理并标准化 " + affectedCells + " 处字段值");
    }

    private StepOutcome opFilterRows(List<Map<String, Object>> rows, Map<String, Object> params,
                                     String title, List<Map<String, Object>> rejected) {
        boolean dropEmpty = !Boolean.FALSE.equals(params.get("drop_empty_rows"));
        String field = Objects.toString(params.get("field"), "").strip();
        String op = Objects.toString(params.get("op"), "not_null").strip().toLowerCase(Locale.ROOT);
        String val = Objects.toString(params.get("value"), "").strip();
        List<Map<String, Object>> out = new ArrayList<>();
        int removed = 0;
        for (var r : rows) {
            boolean empty = r.entrySet().stream()
                    .filter(e -> !e.getKey().startsWith("_"))
                    .allMatch(e -> e.getValue() == null || String.valueOf(e.getValue()).isBlank());
            if (dropEmpty && empty) {
                removed++;
                recordReject(rejected, title, "全空无效记录", r);
                continue;
            }
            if (!field.isEmpty()) {
                Object fv = r.get(field);
                String fs = fv == null ? "" : String.valueOf(fv).strip();
                boolean keep = switch (op) {
                    case "eq" -> fs.equals(val);
                    case "neq" -> !fs.equals(val);
                    case "contains" -> fs.toLowerCase(Locale.ROOT).contains(val.toLowerCase(Locale.ROOT));
                    case "not_null" -> !fs.isEmpty();
                    case "is_null" -> fs.isEmpty();
                    case "gt" -> compareNum(fs, val) > 0;
                    case "gte" -> compareNum(fs, val) >= 0;
                    case "lt" -> compareNum(fs, val) < 0;
                    case "lte" -> compareNum(fs, val) <= 0;
                    default -> true;
                };
                if (!keep) {
                    removed++;
                    recordReject(rejected, title, "不满足过滤条件 " + field + " " + op + " " + val, r);
                    continue;
                }
            }
            out.add(r);
        }
        return new StepOutcome(out, removed, removed, "过滤移除 " + removed + " 条记录，保留 " + out.size() + " 条");
    }

    private StepOutcome opDeduplicate(List<Map<String, Object>> rows, Map<String, Object> params,
                                      String title, List<Map<String, Object>> rejected) {
        List<String> keys = toStringList(params.get("keys"));
        String keep = Objects.toString(params.get("keep"), "first").strip().toLowerCase(Locale.ROOT);
        Map<String, Map<String, Object>> kept = new LinkedHashMap<>();
        int removed = 0;
        for (var r : rows) {
            String sig;
            if (!keys.isEmpty()) {
                StringBuilder sb = new StringBuilder();
                for (String k : keys) {
                    sb.append(k).append('=').append(Objects.toString(r.get(k), "").strip().toLowerCase(Locale.ROOT)).append('|');
                }
                sig = sb.toString();
            } else if (r.get("sha256") != null && !String.valueOf(r.get("sha256")).isBlank()) {
                sig = "sha:" + r.get("sha256");
            } else {
                StringBuilder sb = new StringBuilder(Objects.toString(r.get("_modality"), "")).append('|');
                new TreeMap<>(r).forEach((k, v) -> {
                    if (!k.startsWith("_")) sb.append(k).append('=').append(v == null ? "" : String.valueOf(v).strip()).append(';');
                });
                sig = sb.toString();
            }
            if (kept.containsKey(sig)) {
                removed++;
                if ("last".equals(keep)) {
                    recordReject(rejected, title, "重复记录（保留较新）", kept.get(sig));
                    kept.put(sig, r);
                } else {
                    recordReject(rejected, title, "重复记录（按 " + (keys.isEmpty() ? "内容/哈希" : String.join(",", keys)) + "）", r);
                }
            } else {
                kept.put(sig, r);
            }
        }
        return new StepOutcome(new ArrayList<>(kept.values()), removed, removed,
                "去除重复 " + removed + " 条，剩余唯一 " + kept.size() + " 条");
    }

    private StepOutcome opFillMissing(List<Map<String, Object>> rows, Map<String, Object> params) {
        Map<String, String> defaults = new LinkedHashMap<>();
        if (params.get("field_defaults") instanceof Map<?, ?> fm) {
            fm.forEach((k, v) -> defaults.put(String.valueOf(k), v == null ? "" : String.valueOf(v)));
        }
        String strategy = Objects.toString(params.get("strategy"), "none").strip().toLowerCase(Locale.ROOT);
        Set<String> fields = toStringSet(params.get("fields"));

        // Precompute mode / mean for eligible columns
        Map<String, String> computedFill = new HashMap<>(defaults);
        if (("mode".equals(strategy) || "mean".equals(strategy)) && !rows.isEmpty()) {
            Set<String> allCols = new LinkedHashSet<>();
            for (var r : rows) {
                for (String k : r.keySet()) {
                    if (!k.startsWith("_") && (fields.isEmpty() || fields.contains(k))) allCols.add(k);
                }
            }
            for (String col : allCols) {
                if (computedFill.containsKey(col)) continue;
                if ("mean".equals(strategy)) {
                    List<Double> nums = new ArrayList<>();
                    for (var r : rows) {
                        Object v = r.get(col);
                        if (v != null && !String.valueOf(v).isBlank()) {
                            try { nums.add(Double.parseDouble(String.valueOf(v).strip())); } catch (Exception ignored) { nums.clear(); break; }
                        }
                    }
                    if (!nums.isEmpty()) {
                        double avg = nums.stream().mapToDouble(Double::doubleValue).average().orElse(0.0);
                        computedFill.put(col, String.valueOf(Math.round(avg * 100.0) / 100.0));
                    }
                } else {
                    Map<String, Integer> freq = new LinkedHashMap<>();
                    for (var r : rows) {
                        String s = Objects.toString(r.get(col), "").strip();
                        if (!s.isEmpty()) freq.merge(s, 1, Integer::sum);
                    }
                    freq.entrySet().stream().max(Map.Entry.comparingByValue())
                            .ifPresent(e -> computedFill.put(col, e.getKey()));
                }
            }
        }

        int filled = 0;
        for (var r : rows) {
            for (var e : computedFill.entrySet()) {
                String col = e.getKey();
                if (!r.containsKey(col) && !defaults.containsKey(col)) continue;
                String cur = Objects.toString(r.get(col), "").strip();
                if (cur.isEmpty() && !e.getValue().isEmpty()) {
                    r.put(col, e.getValue());
                    filled++;
                }
            }
        }
        return new StepOutcome(rows, filled, 0, "填充缺失单元格 " + filled + " 处（策略 " + strategy + "）");
    }

    private StepOutcome opDictNormalize(long wid, List<Map<String, Object>> rows, Map<String, Object> params) {
        Map<String, String> fieldDicts = new LinkedHashMap<>();
        if (params.get("field_dicts") instanceof Map<?, ?> fm) {
            fm.forEach((k, v) -> fieldDicts.put(String.valueOf(k), String.valueOf(v)));
        }
        if (fieldDicts.isEmpty() || wid <= 0) {
            return new StepOutcome(rows, 0, 0, "未配置字段-字典映射");
        }
        Map<String, List<Map<String, Object>>> dictOpts = dicts.getPublishedOptions(wid, new ArrayList<>(fieldDicts.values()));
        Map<String, Map<String, String>> lookup = new HashMap<>();
        for (var e : dictOpts.entrySet()) {
            Map<String, String> m = new HashMap<>();
            for (var item : e.getValue()) {
                String code = Objects.toString(item.get("code"), "");
                String label = Objects.toString(item.get("label"), "");
                m.put(code.toLowerCase(Locale.ROOT), code);
                if (!label.isEmpty()) m.put(label.toLowerCase(Locale.ROOT), code);
                String aliases = Objects.toString(item.get("aliases"), "");
                for (String a : aliases.split("[,，|]")) {
                    String t = a.strip();
                    if (!t.isEmpty()) m.put(t.toLowerCase(Locale.ROOT), code);
                }
            }
            lookup.put(e.getKey(), m);
        }
        int affected = 0;
        for (var r : rows) {
            for (var fd : fieldDicts.entrySet()) {
                String field = fd.getKey();
                Map<String, String> m = lookup.get(fd.getValue());
                if (m == null || !r.containsKey(field)) continue;
                String cur = Objects.toString(r.get(field), "").strip();
                if (cur.isEmpty()) continue;
                String mapped = m.get(cur.toLowerCase(Locale.ROOT));
                if (mapped != null && !mapped.equals(cur)) {
                    r.put(field, mapped);
                    affected++;
                }
            }
        }
        return new StepOutcome(rows, affected, 0, "按数据字典归一化 " + affected + " 处编码值");
    }

    private StepOutcome opPiiMask(List<Map<String, Object>> rows, Map<String, Object> params) {
        Set<String> targetFields = toStringSet(params.get("fields"));
        boolean maskPhone = !Boolean.FALSE.equals(params.get("mask_phone"));
        boolean maskEmail = !Boolean.FALSE.equals(params.get("mask_email"));
        boolean maskId = !Boolean.FALSE.equals(params.get("mask_id_card"));
        int maskedCells = 0;

        for (var r : rows) {
            for (var e : r.entrySet()) {
                String k = e.getKey();
                if (k.startsWith("_")) continue;
                if (!targetFields.isEmpty() && !targetFields.contains(k)) continue;
                if (!(e.getValue() instanceof String s) || s.isEmpty()) continue;
                String v = s;
                if (maskId) v = CN_ID_CARD.matcher(v).replaceAll("$1**********$3");
                if (maskPhone) v = CN_PHONE.matcher(v).replaceAll("$1****$3");
                if (maskEmail) v = EMAIL_PAT.matcher(v).replaceAll("$1***$3");
                if (!v.equals(s)) {
                    e.setValue(v);
                    maskedCells++;
                }
            }
        }
        return new StepOutcome(rows, maskedCells, 0, "完成敏感信息 (PII) 脱敏 " + maskedCells + " 处");
    }

    private StepOutcome opDeriveField(List<Map<String, Object>> rows, Map<String, Object> params) {
        String target = Objects.toString(params.get("target_field"), "derived_value").strip();
        String source = Objects.toString(params.get("source_field"), "").strip();
        String transform = Objects.toString(params.get("transform"), "upper").strip().toLowerCase(Locale.ROOT);
        String template = Objects.toString(params.get("template"), "");
        int affected = 0;
        for (var r : rows) {
            String srcVal = Objects.toString(r.get(source), "");
            Object out = switch (transform) {
                case "upper" -> srcVal.toUpperCase(Locale.ROOT);
                case "lower" -> srcVal.toLowerCase(Locale.ROOT);
                case "length" -> srcVal.length();
                case "word_count" -> srcVal.isBlank() ? 0 : srcVal.strip().split("\\s+").length;
                case "template" -> {
                    Matcher m = TOKEN_PLACEHOLDER.matcher(template);
                    StringBuilder sb = new StringBuilder();
                    while (m.find()) {
                        m.appendReplacement(sb, Matcher.quoteReplacement(Objects.toString(r.get(m.group(1)), "")));
                    }
                    m.appendTail(sb);
                    yield sb.toString();
                }
                default -> srcVal;
            };
            r.put(target, out);
            affected++;
        }
        return new StepOutcome(rows, affected, 0, "生成衍生字段 " + target + "（" + affected + " 条）");
    }

    private StepOutcome opTextChunkClean(List<Map<String, Object>> rows, Map<String, Object> params,
                                         String title, List<Map<String, Object>> rejected) {
        String srcField = Objects.toString(params.get("source_field"), "content").strip();
        int chunkSize = Math.max(100, Math.min(8000, MultimodalExtractor.asInt(params.getOrDefault("chunk_size", 1000))));
        int overlap = Math.max(0, Math.min(chunkSize / 2, MultimodalExtractor.asInt(params.getOrDefault("overlap", 100))));
        int minLen = Math.max(0, MultimodalExtractor.asInt(params.getOrDefault("min_length", 20)));
        boolean stripHtml = !Boolean.FALSE.equals(params.get("strip_html"));

        List<Map<String, Object>> out = new ArrayList<>();
        int removed = 0;
        int chunkedDocs = 0;
        for (var r : rows) {
            if (!r.containsKey(srcField)) {
                out.add(r);
                continue;
            }
            String text = Objects.toString(r.get(srcField), "");
            if (stripHtml) text = HTML_TAG.matcher(text).replaceAll(" ");
            text = MULTI_WS.matcher(text).replaceAll(" ");
            text = MULTI_NL.matcher(text).replaceAll("\n\n").strip();
            if (text.length() < minLen) {
                removed++;
                recordReject(rejected, title, "文本过短（" + text.length() + " < " + minLen + " 字符）", r);
                continue;
            }
            if (text.length() <= chunkSize) {
                var nr = new LinkedHashMap<>(r);
                nr.put(srcField, text);
                nr.put("chunk_index", 0);
                nr.put("char_count", text.length());
                out.add(nr);
            } else {
                chunkedDocs++;
                int step = Math.max(1, chunkSize - overlap);
                int idx = 0;
                for (int start = 0; start < text.length(); start += step) {
                    int end = Math.min(text.length(), start + chunkSize);
                    String chunk = text.substring(start, end).strip();
                    if (chunk.length() >= minLen) {
                        var nr = new LinkedHashMap<>(r);
                        nr.put(srcField, chunk);
                        nr.put("chunk_index", idx++);
                        nr.put("char_count", chunk.length());
                        out.add(nr);
                    }
                    if (end == text.length()) break;
                }
            }
        }
        return new StepOutcome(out, chunkedDocs, removed,
                "切分长文本 " + chunkedDocs + " 份，过滤过短 " + removed + " 份，输出 " + out.size() + " 条语料");
    }

    private StepOutcome opLlmExtractTag(List<Map<String, Object>> rows, Map<String, Object> params, boolean previewMode) {
        String srcField = Objects.toString(params.get("source_field"), "content").strip();
        String targetField = Objects.toString(params.get("target_tag_field"), "ai_tags").strip();
        String instruction = Objects.toString(params.get("instruction"), "提取 2-4 个核心科学主题标签").strip();
        int maxLlmCalls = previewMode ? 5 : 20;
        int calls = 0;
        int tagged = 0;
        Map<String, String> cache = new HashMap<>();

        for (var r : rows) {
            String text = Objects.toString(r.get(srcField), "").strip();
            if (text.isEmpty()) continue;
            String snippet = text.length() > 600 ? text.substring(0, 600) : text;
            String tags;
            if (cache.containsKey(snippet)) {
                tags = cache.get(snippet);
            } else if (llm.isConfigured() && calls < maxLlmCalls) {
                calls++;
                try {
                    var reply = llm.chat(
                            "你是科研数据标签提取助手。请严格只输出逗号分隔的简短中文/英文标签（不要解释、不要引号）。",
                            "指令：" + instruction + "\n内容：" + snippet, 0.1, 64);
                    tags = reply.content().replaceAll("[\\n\\r]", ",").strip();
                    if (tags.isEmpty()) tags = ruleTags(snippet);
                } catch (Exception ex) {
                    tags = ruleTags(snippet);
                }
                cache.put(snippet, tags);
            } else {
                tags = ruleTags(snippet);
            }
            r.put(targetField, tags);
            tagged++;
        }
        return new StepOutcome(rows, tagged, 0,
                "完成打标 " + tagged + " 条（LLM 调用 " + calls + " 次，其余由规则补全）");
    }

    private String ruleTags(String text) {
        List<String> tags = new ArrayList<>();
        String low = text.toLowerCase(Locale.ROOT);
        if (low.contains("受试者") || low.contains("subject") || low.contains("patient") || low.contains("临床")) tags.add("临床受试者");
        if (low.contains("设备") || low.contains("传感器") || low.contains("device") || low.contains("sensor")) tags.add("科研设备");
        if (low.contains("图像") || low.contains("image") || low.contains("遥感") || low.contains("像素")) tags.add("视觉影像");
        if (low.contains("实验") || low.contains("观测") || low.contains("样本") || low.contains("sample")) tags.add("实验观测");
        if (low.contains("模型") || low.contains("训练") || low.contains("ai") || low.contains("deep")) tags.add("AI建模");
        if (tags.isEmpty()) tags.add("科学数据");
        return String.join(",", tags);
    }

    private StepOutcome opImageQualityFilter(List<Map<String, Object>> rows, Map<String, Object> params,
                                             String title, List<Map<String, Object>> rejected) {
        int minW = MultimodalExtractor.asInt(params.getOrDefault("min_width", 128));
        int minH = MultimodalExtractor.asInt(params.getOrDefault("min_height", 128));
        double maxRatio = MultimodalExtractor.asDouble(params.getOrDefault("max_aspect_ratio", 4.0));
        if (maxRatio <= 0) maxRatio = 10.0;
        boolean dropCorrupted = !Boolean.FALSE.equals(params.get("drop_corrupted"));
        Set<String> allowed = new HashSet<>();
        for (String s : toStringList(params.get("allowed_formats"))) allowed.add(s.toLowerCase(Locale.ROOT));

        List<Map<String, Object>> out = new ArrayList<>();
        int removed = 0;
        for (var r : rows) {
            if (!"image".equals(r.get("_modality"))) {
                out.add(r);
                continue;
            }
            boolean corrupted = Boolean.TRUE.equals(r.get("is_corrupted"));
            int w = MultimodalExtractor.asInt(r.get("width"));
            int h = MultimodalExtractor.asInt(r.get("height"));
            double ratio = MultimodalExtractor.asDouble(r.get("aspect_ratio"));
            String fmt = Objects.toString(r.get("format"), "").toLowerCase(Locale.ROOT);
            String reason = null;
            if (dropCorrupted && (corrupted || w <= 0 || h <= 0)) reason = "图像损坏或无法读取尺寸";
            else if (w < minW || h < minH) reason = "分辨率过低（" + w + "×" + h + " < " + minW + "×" + minH + "）";
            else if (!allowed.isEmpty() && !fmt.isEmpty() && !allowed.contains(fmt)) reason = "不允许的图像格式：" + fmt;
            else if (ratio > maxRatio) reason = "长宽比异常（" + ratio + " > " + maxRatio + "）";

            if (reason != null) {
                removed++;
                recordReject(rejected, title, reason, r);
            } else {
                out.add(r);
            }
        }
        return new StepOutcome(out, removed, removed, "筛除低质/异常图像 " + removed + " 张，保留合格图像");
    }

    private StepOutcome opAudioVideoFilter(List<Map<String, Object>> rows, Map<String, Object> params,
                                           String title, List<Map<String, Object>> rejected) {
        double minDur = MultimodalExtractor.asDouble(params.getOrDefault("min_duration_sec", 0.5));
        double maxDur = MultimodalExtractor.asDouble(params.getOrDefault("max_duration_sec", 3600.0));
        int minSr = MultimodalExtractor.asInt(params.getOrDefault("min_sample_rate", 8000));
        Set<String> allowed = new HashSet<>();
        for (String s : toStringList(params.get("allowed_formats"))) allowed.add(s.toLowerCase(Locale.ROOT));

        List<Map<String, Object>> out = new ArrayList<>();
        int removed = 0;
        for (var r : rows) {
            String mod = Objects.toString(r.get("_modality"), "");
            if (!"audio".equals(mod) && !"video".equals(mod)) {
                out.add(r);
                continue;
            }
            double dur = MultimodalExtractor.asDouble(r.get("duration_sec"));
            int sr = MultimodalExtractor.asInt(r.get("sample_rate"));
            String fmt = Objects.toString(r.get("format"), "").toLowerCase(Locale.ROOT);
            String reason = null;
            if (!allowed.isEmpty() && !fmt.isEmpty() && !allowed.contains(fmt)) reason = "不允许的媒体格式：" + fmt;
            else if (minDur > 0 && dur <= 0) reason = "未知或无效时长（无法确认有效媒体）";
            else if (dur > 0 && dur < minDur) reason = "时长过短（" + dur + "s < " + minDur + "s）";
            else if (dur > 0 && maxDur > 0 && dur > maxDur) reason = "时长超限（" + dur + "s > " + maxDur + "s）";
            else if ("audio".equals(mod) && sr > 0 && sr < minSr) reason = "采样率过低（" + sr + "Hz < " + minSr + "Hz）";

            if (reason != null) {
                removed++;
                recordReject(rejected, title, reason, r);
            } else {
                out.add(r);
            }
        }
        return new StepOutcome(out, removed, removed, "筛除异常音视频 " + removed + " 个");
    }

    private StepOutcome opMultimodalAlign(List<Map<String, Object>> rows, Map<String, Object> params,
                                          String title, List<Map<String, Object>> rejected) {
        String joinKey = Objects.toString(params.get("join_key"), "sample_id").strip();
        boolean fallbackStem = !Boolean.FALSE.equals(params.get("fallback_by_stem"));
        boolean keepUnmatched = !Boolean.FALSE.equals(params.get("keep_unmatched"));

        Map<String, Map<String, Object>> tabByKey = new HashMap<>();
        for (var r : rows) {
            if ("tabular".equals(r.get("_modality"))) {
                String k = Objects.toString(r.get(joinKey), "").strip();
                if (!k.isEmpty()) tabByKey.put(k.toLowerCase(Locale.ROOT), r);
            }
        }

        List<Map<String, Object>> out = new ArrayList<>();
        int alignedCount = 0;
        int removed = 0;
        for (var r : rows) {
            if ("tabular".equals(r.get("_modality"))) {
                out.add(r);
                continue;
            }
            String key = Objects.toString(r.get(joinKey), "").strip();
            Map<String, Object> match = key.isEmpty() ? null : tabByKey.get(key.toLowerCase(Locale.ROOT));
            if (match == null && fallbackStem) {
                String stem = MultimodalExtractor.fileStem(Objects.toString(r.get("_source_path"), ""));
                if (!stem.isEmpty()) match = tabByKey.get(stem.toLowerCase(Locale.ROOT));
            }
            if (match != null) {
                var merged = new LinkedHashMap<>(r);
                for (var e : match.entrySet()) {
                    if (!e.getKey().startsWith("_") && !merged.containsKey(e.getKey())) {
                        merged.put(e.getKey(), e.getValue());
                    }
                }
                merged.put("_aligned", true);
                out.add(merged);
                alignedCount++;
            } else if (keepUnmatched) {
                r.put("_aligned", false);
                out.add(r);
            } else {
                removed++;
                recordReject(rejected, title, "未找到匹配的结构化样本记录（" + joinKey + "）", r);
            }
        }
        return new StepOutcome(out, alignedCount, removed,
                "对齐多模态资产 " + alignedCount + " 项" + (removed > 0 ? "，移除未匹配 " + removed + " 项" : ""));
    }

    private StepOutcome opMdmEntityMerge(List<Map<String, Object>> rows, Map<String, Object> params,
                                         Map<String, Object> mdmSpec, String title, List<Map<String, Object>> rejected) {
        String keyField = Objects.toString(params.get("entity_key_field"), "").strip();
        if (keyField.isEmpty() && mdmSpec != null) keyField = Objects.toString(mdmSpec.get("entity_key_field"), "").strip();
        if (keyField.isEmpty()) keyField = "subject_id";
        String strategy = Objects.toString(params.get("conflict_strategy"), "latest_non_null").strip();
        String normCase = Objects.toString(params.get("normalize_case"), "upper").strip().toLowerCase(Locale.ROOT);

        Map<String, String> aliasMap = new HashMap<>();
        if (mdmSpec != null && mdmSpec.get("attributes") instanceof List<?> attrs) {
            for (Object ao : attrs) {
                if (ao instanceof Map<?, ?> am) {
                    String canon = Objects.toString(am.get("name"), "");
                    if (am.get("aliases") instanceof List<?> al) {
                        for (Object a : al) aliasMap.put(String.valueOf(a), canon);
                    }
                }
            }
        }

        Map<String, Map<String, Object>> entities = new LinkedHashMap<>();
        Map<String, Set<String>> sources = new LinkedHashMap<>();
        int skipped = 0;
        int conflicts = 0;

        for (var raw : rows) {
            var r = new LinkedHashMap<String, Object>();
            for (var e : raw.entrySet()) {
                String k = aliasMap.getOrDefault(e.getKey(), e.getKey());
                Object cur = r.get(k);
                if (cur == null || String.valueOf(cur).isBlank()) r.put(k, e.getValue());
            }
            String eKey = Objects.toString(r.get(keyField), "").strip();
            if ("upper".equals(normCase)) eKey = eKey.toUpperCase(Locale.ROOT);
            else if ("lower".equals(normCase)) eKey = eKey.toLowerCase(Locale.ROOT);
            if (eKey.isEmpty()) {
                skipped++;
                recordReject(rejected, title, "缺少实体主键字段 " + keyField, raw);
                continue;
            }
            final String fk = eKey;
            final String finalKeyField = keyField;
            Map<String, Object> golden = entities.computeIfAbsent(fk, k -> {
                var m = new LinkedHashMap<String, Object>();
                m.put(finalKeyField, k);
                m.put("_modality", "tabular");
                return m;
            });
            sources.computeIfAbsent(fk, k -> new LinkedHashSet<>())
                    .add(Objects.toString(r.get("_source_dataset"), "src") + "@" + Objects.toString(r.get("_source_version"), "v1"));

            long newFilled = r.entrySet().stream().filter(en -> !en.getKey().startsWith("_") && en.getValue() != null && !String.valueOf(en.getValue()).isBlank()).count();
            long oldFilled = golden.entrySet().stream().filter(en -> !en.getKey().startsWith("_") && en.getValue() != null && !String.valueOf(en.getValue()).isBlank()).count();
            boolean preferNew = "most_complete".equals(strategy) && newFilled > oldFilled;

            for (var e : r.entrySet()) {
                String col = e.getKey();
                if (col.startsWith("_") || col.equals(keyField)) continue;
                Object nv = e.getValue();
                boolean hasNew = nv != null && !String.valueOf(nv).isBlank();
                if (!hasNew) continue;
                Object ov = golden.get(col);
                boolean hasOld = ov != null && !String.valueOf(ov).isBlank();
                if (hasOld && !String.valueOf(ov).equals(String.valueOf(nv))) {
                    conflicts++;
                    if ("latest_non_null".equals(strategy) || preferNew) golden.put(col, nv);
                } else if (!hasOld) {
                    golden.put(col, nv);
                }
            }
        }

        List<Map<String, Object>> out = new ArrayList<>();
        String modelTag = mdmSpec != null && mdmSpec.get("model_code") != null
                ? mdmSpec.get("model_code") + "@v" + mdmSpec.get("version") : "";
        for (var e : entities.entrySet()) {
            var m = new LinkedHashMap<>(e.getValue());
            Set<String> srcs = sources.getOrDefault(e.getKey(), Set.of());
            if (!modelTag.isEmpty()) m.put("_master_model", modelTag);
            m.put("_entity_sources", String.join(";", srcs));
            m.put("_source_count", srcs.size());
            out.add(m);
        }
        return new StepOutcome(out, conflicts, skipped,
                "融合生成 " + out.size() + " 条黄金实体（跳过无主键 " + skipped + "，消解冲突 " + conflicts + " 次）");
    }

    public Map<String, Object> computeQualityScore(List<Map<String, Object>> rows) {
        if (rows.isEmpty()) {
            var m = new LinkedHashMap<String, Object>();
            m.put("completeness", 0.0);
            m.put("uniqueness", 100.0);
            m.put("standardization", 0.0);
            m.put("multimodal_validity", 100.0);
            m.put("overall_score", 0.0);
            m.put("record_count", 0);
            return m;
        }
        long totalCells = 0, filledCells = 0;
        long textCells = 0, cleanCells = 0;
        int mediaTotal = 0, mediaValid = 0;
        Set<String> seen = new HashSet<>();
        int dupCount = 0;

        for (var r : rows) {
            String mod = Objects.toString(r.get("_modality"), "tabular");
            StringBuilder sig = new StringBuilder(mod).append('|');
            for (var e : r.entrySet()) {
                String k = e.getKey();
                if (k.startsWith("_")) continue;
                Object v = e.getValue();
                String s = v == null ? "" : String.valueOf(v);
                sig.append(k).append('=').append(s.strip().toLowerCase(Locale.ROOT)).append(';');
                totalCells++;
                if (!s.isBlank() && !NULL_TOKENS.contains(s.strip().toLowerCase(Locale.ROOT))) filledCells++;
                if (v instanceof String && !s.isBlank()) {
                    textCells++;
                    boolean hasWsIssue = !s.equals(s.strip()) || (s.contains("  ") && !"content".equals(k));
                    boolean hasNullToken = NULL_TOKENS.contains(s.strip().toLowerCase(Locale.ROOT));
                    boolean hasPii = CN_PHONE.matcher(s).find() || EMAIL_PAT.matcher(s).find() || CN_ID_CARD.matcher(s).find();
                    if (!hasWsIssue && !hasNullToken && !hasPii) cleanCells++;
                }
            }
            if (!seen.add(sig.toString())) dupCount++;

            if ("image".equals(mod)) {
                mediaTotal++;
                int w = MultimodalExtractor.asInt(r.get("width"));
                int h = MultimodalExtractor.asInt(r.get("height"));
                if (!Boolean.TRUE.equals(r.get("is_corrupted")) && w >= 128 && h >= 128) mediaValid++;
            } else if ("audio".equals(mod) || "video".equals(mod)) {
                mediaTotal++;
                double d = MultimodalExtractor.asDouble(r.get("duration_sec"));
                if (d >= 0.5) mediaValid++;
            }
        }

        double completeness = totalCells == 0 ? 100.0 : round1((filledCells * 100.0) / totalCells);
        double uniqueness = round1(((rows.size() - dupCount) * 100.0) / rows.size());
        double standardization = textCells == 0 ? 100.0 : round1((cleanCells * 100.0) / textCells);
        double multimodalValidity = mediaTotal == 0 ? 100.0 : round1((mediaValid * 100.0) / mediaTotal);
        double overall = round1(completeness * 0.25 + uniqueness * 0.25 + standardization * 0.25 + multimodalValidity * 0.25);

        var out = new LinkedHashMap<String, Object>();
        out.put("completeness", completeness);
        out.put("uniqueness", uniqueness);
        out.put("standardization", standardization);
        out.put("multimodal_validity", multimodalValidity);
        out.put("overall_score", overall);
        out.put("record_count", rows.size());
        return out;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> buildQualityGate(List<Map<String, Object>> rows, Map<String, Object> afterQuality,
                                                 Map<String, Object> mdmSpec, int llmTagged) {
        double score = ((Number) afterQuality.get("overall_score")).doubleValue();
        List<Map<String, Object>> checks = new ArrayList<>();
        checks.add(check("non_empty_output", "输出结果非空", !rows.isEmpty(), "输出 " + rows.size() + " 条记录"));
        checks.add(check("uniqueness_gate", "唯一性 ≥ 95%", ((Number) afterQuality.get("uniqueness")).doubleValue() >= 95.0,
                "当前 " + afterQuality.get("uniqueness") + "%"));
        checks.add(check("standardization_gate", "规范化与脱敏 ≥ 90%", ((Number) afterQuality.get("standardization")).doubleValue() >= 90.0,
                "当前 " + afterQuality.get("standardization") + "%"));
        checks.add(check("multimodal_gate", "多模态资产有效性 ≥ 95%", ((Number) afterQuality.get("multimodal_validity")).doubleValue() >= 95.0,
                "当前 " + afterQuality.get("multimodal_validity") + "%"));
        if (llmTagged > 0) {
            checks.add(check("ai_enrichment", "AI 语义增强打标", true, "已打标 " + llmTagged + " 条记录"));
        }

        List<Map<String, Object>> conformance = new ArrayList<>();
        if (mdmSpec != null && mdmSpec.get("attributes") instanceof List<?> attrs) {
            Map<String, Object> qual = mdmSpec.get("quality_rules") instanceof Map<?, ?> qm
                    ? (Map<String, Object>) qm : Map.of();
            double maxNullRate = qual.get("max_null_rate") instanceof Number n ? n.doubleValue() : 0.5;
            for (Object ao : attrs) {
                if (!(ao instanceof Map<?, ?> a)) continue;
                String col = Objects.toString(a.get("name"), "");
                int nonNull = 0;
                for (var r : rows) {
                    Object v = r.get(col);
                    if (v != null && !String.valueOf(v).isBlank()) nonNull++;
                }
                double nullRate = rows.isEmpty() ? 0.0 : Math.round(((rows.size() - nonNull) * 1000.0) / rows.size()) / 1000.0;
                boolean req = Boolean.TRUE.equals(a.get("required"));
                boolean pass = req ? nullRate == 0.0 : nullRate <= maxNullRate;
                conformance.add(Map.of("attribute", col, "required", req, "non_null", nonNull,
                        "null_rate", nullRate, "status", pass ? "PASS" : "WARN"));
            }
        }

        boolean allPassed = checks.stream().allMatch(c -> Boolean.TRUE.equals(c.get("passed")));
        var out = new LinkedHashMap<String, Object>();
        out.put("passed", allPassed && score >= 80.0);
        out.put("checks", checks);
        out.put("mdm_conformance", conformance);
        out.put("summary", allPassed ? "全部质量门禁检查通过，可安全入库发布" : "存在待优化质量项，建议调整步骤参数后再入库");
        return out;
    }

    private Map<String, Object> check(String key, String label, boolean passed, String detail) {
        return Map.of("key", key, "label", label, "passed", passed, "detail", detail);
    }

    private void recordReject(List<Map<String, Object>> rejected, String stepTitle, String reason, Map<String, Object> row) {
        if (rejected.size() >= 100) return;
        var m = new LinkedHashMap<String, Object>();
        m.put("step", stepTitle);
        m.put("reason", reason);
        m.put("record", slimRecord(row));
        rejected.add(m);
    }

    public static List<Map<String, Object>> stratifiedSamples(List<Map<String, Object>> rows, int limit) {
        if (rows == null || rows.isEmpty() || limit <= 0) return List.of();
        Map<String, List<Map<String, Object>>> buckets = new LinkedHashMap<>();
        for (var r : rows) {
            String mod = Objects.toString(r.get("_modality"), "tabular");
            buckets.computeIfAbsent(mod, k -> new ArrayList<>()).add(r);
        }
        List<Map<String, Object>> out = new ArrayList<>(Math.min(limit, rows.size()));
        int round = 0;
        while (out.size() < limit) {
            boolean addedAny = false;
            for (var bucket : buckets.values()) {
                if (round < bucket.size() && out.size() < limit) {
                    out.add(slimRecord(bucket.get(round)));
                    addedAny = true;
                }
            }
            if (!addedAny) break;
            round++;
        }
        return out;
    }

    private List<Map<String, Object>> sliceSamples(List<Map<String, Object>> rows, int limit) {
        return stratifiedSamples(rows, limit);
    }

    private static Map<String, Object> slimRecord(Map<String, Object> row) {
        var m = new LinkedHashMap<String, Object>();
        for (var e : row.entrySet()) {
            Object v = e.getValue();
            if (v instanceof String s && s.length() > 160) {
                m.put(e.getKey(), s.substring(0, 160) + "…");
            } else {
                m.put(e.getKey(), v);
            }
        }
        return m;
    }

    private List<Map<String, Object>> deepCopyRecords(List<Map<String, Object>> src) {
        List<Map<String, Object>> out = new ArrayList<>(src.size());
        for (var r : src) out.add(new LinkedHashMap<>(r));
        return out;
    }

    private double compareNum(String a, String b) {
        try { return Double.compare(Double.parseDouble(a), Double.parseDouble(b)); } catch (Exception e) { return 0; }
    }

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    private static Set<String> toStringSet(Object raw) {
        return new LinkedHashSet<>(toStringList(raw));
    }

    private static List<String> toStringList(Object raw) {
        if (raw == null) return List.of();
        if (raw instanceof List<?> list) {
            return list.stream().map(String::valueOf).map(String::strip).filter(s -> !s.isEmpty()).toList();
        }
        if (raw instanceof String s && !s.isBlank()) {
            return Arrays.stream(s.split("[,，]")).map(String::strip).filter(x -> !x.isEmpty()).toList();
        }
        return List.of();
    }
}
