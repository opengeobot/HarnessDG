package io.harnessdg.ai.etl;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.harnessdg.ai.repository.AiGovernanceRepository;
import io.harnessdg.ai.spi.AiGovernanceProvider.SourceAsset;
import io.harnessdg.common.service.StorageService;
import io.harnessdg.common.service.TextDecoding;
import io.harnessdg.common.service.WorkerRunner;
import io.harnessdg.common.spi.StructuredRowReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

@Component
public class MultimodalExtractor {
    private static final Pattern CN_PHONE = Pattern.compile("(?<!\\d)1[3-9]\\d{9}(?!\\d)");
    private static final Pattern EMAIL_PAT = Pattern.compile("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}");
    private static final Pattern CN_ID_CARD = Pattern.compile("(?<!\\d)[1-9]\\d{5}(19|20)\\d{2}(0[1-9]|1[0-2])(0[1-9]|[12]\\d|3[01])\\d{3}[\\dXx](?!\\d)");
    private static final Pattern INT_PAT = Pattern.compile("^-?\\d+$");
    private static final Pattern FLOAT_PAT = Pattern.compile("^-?\\d+(\\.\\d+)?$");
    private static final Set<String> NULL_TOKENS = Set.of("n/a", "na", "null", "none", "-", "nil", "nan");

    private static final long MAX_TEXT_READ_BYTES = 512 * 1024L;

    private final AiGovernanceRepository repo;
    private final StorageService store;
    private final WorkerRunner worker;
    private final ObjectMapper mapper;
    private final StructuredRowReader rowReader;

    public MultimodalExtractor(AiGovernanceRepository repo, StorageService store,
                               WorkerRunner worker, ObjectMapper mapper) {
        this(repo, store, worker, mapper, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public MultimodalExtractor(AiGovernanceRepository repo, StorageService store,
                               WorkerRunner worker, ObjectMapper mapper,
                               StructuredRowReader rowReader) {
        this.repo = repo;
        this.store = store;
        this.worker = worker;
        this.mapper = mapper;
        this.rowReader = rowReader;
    }

    public record SourceRef(long datasetId, long revisionId, String slug, String title, int versionNumber,
                            Map<String, String> fieldMappings) {
        public SourceRef(long datasetId, long revisionId, String slug, String title, int versionNumber) {
            this(datasetId, revisionId, slug, title, versionNumber, Map.of());
        }
    }

    public record ExtractionResult(
            List<String> modalities,
            List<Map<String, Object>> records,
            List<SourceAsset> allAssets,
            Map<String, Object> inspection
    ) {}

    public ExtractionResult extract(List<SourceRef> sources, boolean previewMode) {
        int rowLimitPerRev = previewMode ? 2000 : Integer.MAX_VALUE;
        int maxTextFilesPerRev = previewMode ? 30 : Integer.MAX_VALUE;
        long totalRowsAvailable = 0L;
        long totalRowsLoaded = 0L;
        boolean truncated = false;

        List<Map<String, Object>> records = new ArrayList<>();
        List<SourceAsset> allAssets = new ArrayList<>();
        Map<String, Integer> modalityCounts = new LinkedHashMap<>();
        Set<String> presentModalities = new LinkedHashSet<>();
        List<Map<String, Object>> sourceSummaries = new ArrayList<>();

        long totalBytes = 0L;
        int totalFiles = 0;

        for (SourceRef src : sources) {
            var assetRows = repo.listRevisionAssets(src.revisionId());
            int srcRecords = 0;
            int textFilesRead = 0;
            Set<String> srcModalities = new LinkedHashSet<>();

            for (var ar : assetRows) {
                totalFiles++;
                UUID assetId = (UUID) ar.get("asset_id");
                String subset = Objects.toString(ar.get("subset"), "default");
                String split = Objects.toString(ar.get("split"), "other");
                String path = Objects.toString(ar.get("path"), "");
                String kind = Objects.toString(ar.get("kind"), "binary").toLowerCase(Locale.ROOT);
                String modality = normalizeModality(kind);
                String sampleId = Objects.toString(ar.get("sample_id"), "");
                String storageKey = Objects.toString(ar.get("storage_key"), "");
                String sha = Objects.toString(ar.get("sha256"), "").strip();
                long bytes = ar.get("bytes") instanceof Number n ? n.longValue() : 0L;
                int rowCount = ar.get("row_count") instanceof Number n ? n.intValue() : 0;
                totalBytes += bytes;

                Map<String, Object> meta = parseMeta(ar.get("metadata"));
                if (meta.isEmpty() && Set.of("image", "audio", "video").contains(modality) && !storageKey.isEmpty()) {
                    try {
                        Path p = store.resolveVerified(storageKey, sha);
                        meta = worker.inspectMedia(p, modality);
                    } catch (Exception ignored) {}
                }

                SourceAsset sa = new SourceAsset(assetId, subset, split, path, modality, kind, sampleId,
                        storageKey, sha, bytes, rowCount, meta);
                allAssets.add(sa);
                srcModalities.add(modality);
                presentModalities.add(modality);
                modalityCounts.merge(modality, 1, Integer::sum);

                if ("text".equals(modality) && textFilesRead < maxTextFilesPerRev) {
                    textFilesRead++;
                    String content = "";
                    try {
                        Path p = store.resolveVerified(storageKey, sha);
                        byte[] buf = readHeadBytes(p, (int) MAX_TEXT_READ_BYTES);
                        content = TextDecoding.decodeUtf8OrGb18030(buf, buf.length);
                    } catch (Exception ignored) {}
                    var rec = new LinkedHashMap<String, Object>();
                    rec.put("_modality", "text");
                    rec.put("_asset_id", assetId.toString());
                    rec.put("_source_dataset", src.slug());
                    rec.put("_source_version", "v" + src.versionNumber());
                    rec.put("_source_path", path);
                    rec.put("sample_id", sampleId.isEmpty() ? fileStem(path) : sampleId);
                    rec.put("sha256", sha);
                    rec.put("bytes", bytes);
                    rec.put("content", content);
                    rec.put("char_count", content.length());
                    rec.put("line_count", content.isEmpty() ? 0 : content.split("\\r?\\n", -1).length);
                    records.add(rec);
                    srcRecords++;
                } else if ("image".equals(modality)) {
                    int width = asInt(meta.get("width"));
                    int height = asInt(meta.get("height"));
                    String fmt = Objects.toString(meta.get("format"), extOf(path));
                    boolean corrupted = width <= 0 || height <= 0;
                    double aspectRatio = corrupted ? 0.0 : Math.round((Math.max(width, height) * 100.0) / Math.min(width, height)) / 100.0;
                    var rec = new LinkedHashMap<String, Object>();
                    rec.put("_modality", "image");
                    rec.put("_asset_id", assetId.toString());
                    rec.put("_source_dataset", src.slug());
                    rec.put("_source_version", "v" + src.versionNumber());
                    rec.put("_source_path", path);
                    rec.put("sample_id", sampleId.isEmpty() ? fileStem(path) : sampleId);
                    rec.put("sha256", sha);
                    rec.put("bytes", bytes);
                    rec.put("format", fmt.toLowerCase(Locale.ROOT));
                    rec.put("width", width);
                    rec.put("height", height);
                    rec.put("aspect_ratio", aspectRatio);
                    rec.put("is_corrupted", corrupted);
                    records.add(rec);
                    srcRecords++;
                } else if ("audio".equals(modality) || "video".equals(modality)) {
                    double dur = asDouble(meta.get("duration_sec"));
                    int sampleRate = asInt(meta.get("sample_rate"));
                    int channels = asInt(meta.get("channels"));
                    String fmt = Objects.toString(meta.get("format"), extOf(path));
                    var rec = new LinkedHashMap<String, Object>();
                    rec.put("_modality", modality);
                    rec.put("_asset_id", assetId.toString());
                    rec.put("_source_dataset", src.slug());
                    rec.put("_source_version", "v" + src.versionNumber());
                    rec.put("_source_path", path);
                    rec.put("sample_id", sampleId.isEmpty() ? fileStem(path) : sampleId);
                    rec.put("sha256", sha);
                    rec.put("bytes", bytes);
                    rec.put("format", fmt.toLowerCase(Locale.ROOT));
                    rec.put("duration_sec", dur);
                    rec.put("sample_rate", sampleRate);
                    rec.put("channels", channels);
                    records.add(rec);
                    srcRecords++;
                } else if ("binary".equals(modality)) {
                    var rec = new LinkedHashMap<String, Object>();
                    rec.put("_modality", "binary");
                    rec.put("_asset_id", assetId.toString());
                    rec.put("_source_dataset", src.slug());
                    rec.put("_source_version", "v" + src.versionNumber());
                    rec.put("_source_path", path);
                    rec.put("sample_id", sampleId.isEmpty() ? fileStem(path) : sampleId);
                    rec.put("sha256", sha);
                    rec.put("bytes", bytes);
                    rec.put("format", extOf(path));
                    records.add(rec);
                    srcRecords++;
                }
            }

            // Tabular rows via unified StructuredRowReader (covers PG + Parquet + mixed revisions)
            Map<String, String> fieldMappings = src.fieldMappings() == null ? Map.of() : src.fieldMappings();
            int[] loadedForSrc = {0};
            long srcTotalRows = rowReader != null ? rowReader.countRevisionRows(src.revisionId()) : repo.countRevisionRows(src.revisionId());
            if (srcTotalRows <= 0 && !previewMode && rowReader == null) {
                var fallback = repo.listRevisionRows(src.revisionId(), 20000);
                srcTotalRows = fallback.size();
                for (String json : fallback) {
                    appendTabularRecord(records, src, fieldMappings, json);
                    loadedForSrc[0]++;
                }
            } else if (previewMode) {
                var rawRows = rowReader != null ? rowReader.sampleRevisionRows(src.revisionId(), rowLimitPerRev)
                        : repo.listRevisionRows(src.revisionId(), rowLimitPerRev);
                for (String json : rawRows) {
                    appendTabularRecord(records, src, fieldMappings, json);
                    loadedForSrc[0]++;
                }
                if (srcTotalRows > loadedForSrc[0]) truncated = true;
            } else {
                if (rowReader != null) {
                    rowReader.streamRevisionRows(src.revisionId(), 2000, json -> {
                        appendTabularRecord(records, src, fieldMappings, json);
                        loadedForSrc[0]++;
                    });
                } else {
                    repo.streamRevisionRows(src.revisionId(), 2000, json -> {
                        appendTabularRecord(records, src, fieldMappings, json);
                        loadedForSrc[0]++;
                    });
                }
            }
            srcRecords += loadedForSrc[0];
            totalRowsAvailable += srcTotalRows;
            totalRowsLoaded += loadedForSrc[0];

            var srcSummary = new LinkedHashMap<String, Object>();
            srcSummary.put("dataset_id", src.datasetId());
            srcSummary.put("revision_id", src.revisionId());
            srcSummary.put("slug", src.slug());
            srcSummary.put("title", src.title());
            srcSummary.put("version", "v" + src.versionNumber());
            srcSummary.put("modalities", new ArrayList<>(srcModalities));
            srcSummary.put("record_count", srcRecords);
            srcSummary.put("total_rows", srcTotalRows);
            srcSummary.put("sampled_rows", loadedForSrc[0]);
            srcSummary.put("preview_sampled", previewMode && srcTotalRows > loadedForSrc[0]);
            sourceSummaries.add(srcSummary);
        }

        List<String> mods = new ArrayList<>(presentModalities);
        if (mods.isEmpty()) mods.add("tabular");

        Map<String, Object> inspection = new LinkedHashMap<>(
                buildInspection(mods, modalityCounts, totalFiles, totalBytes, records, sourceSummaries));
        inspection.put("preview_sampled", previewMode && truncated);
        inspection.put("total_rows_available", totalRowsAvailable);
        inspection.put("total_rows_loaded", totalRowsLoaded);
        inspection.put("truncated", !previewMode && totalRowsLoaded < totalRowsAvailable);
        return new ExtractionResult(mods, records, allAssets, inspection);
    }

    private void appendTabularRecord(List<Map<String, Object>> records, SourceRef src,
                                     Map<String, String> fieldMappings, String json) {
        try {
            Map<String, Object> parsed = mapper.readValue(json, new TypeReference<>() {});
            var rec = new LinkedHashMap<String, Object>();
            rec.put("_modality", "tabular");
            rec.put("_source_dataset", src.slug());
            rec.put("_source_version", "v" + src.versionNumber());
            if (fieldMappings.isEmpty()) {
                rec.putAll(parsed);
            } else {
                for (var e : parsed.entrySet()) {
                    rec.put(fieldMappings.getOrDefault(e.getKey(), e.getKey()), e.getValue());
                }
            }
            records.add(rec);
        } catch (Exception ignored) {}
    }

    static byte[] readHeadBytes(Path p, int maxBytes) throws java.io.IOException {
        try (var in = Files.newInputStream(p); var out = new java.io.ByteArrayOutputStream(Math.min(maxBytes, 65536))) {
            byte[] chunk = new byte[8192];
            int remaining = maxBytes;
            while (remaining > 0) {
                int n = in.read(chunk, 0, Math.min(chunk.length, remaining));
                if (n < 0) break;
                out.write(chunk, 0, n);
                remaining -= n;
            }
            return out.toByteArray();
        }
    }

    private Map<String, Object> buildInspection(List<String> modalities, Map<String, Integer> modalityCounts,
                                                int totalFiles, long totalBytes,
                                                List<Map<String, Object>> records,
                                                List<Map<String, Object>> sourceSummaries) {
        Map<String, Integer> nonNull = new LinkedHashMap<>();
        Map<String, Integer> nullTokenCount = new LinkedHashMap<>();
        Map<String, Integer> trimNeeded = new LinkedHashMap<>();
        Map<String, Set<String>> samples = new LinkedHashMap<>();
        Map<String, int[]> types = new LinkedHashMap<>();
        Set<String> detectedPiiFields = new LinkedHashSet<>();

        int emptyRows = 0;
        int duplicateRows = 0;
        Set<String> seenRows = new HashSet<>();
        int lowResImages = 0;
        int corruptedImages = 0;
        int dupMediaHashes = 0;
        Set<String> seenMediaSha = new HashSet<>();
        int longTexts = 0;

        for (var r : records) {
            String mod = Objects.toString(r.get("_modality"), "tabular");
            StringBuilder rowSig = new StringBuilder(mod).append('|');
            boolean anyVal = false;
            for (var e : r.entrySet()) {
                String k = e.getKey();
                if (k.startsWith("_")) continue;
                Object v = e.getValue();
                String s = v == null ? "" : String.valueOf(v);
                rowSig.append(k).append('=').append(s.strip()).append(';');
                if (!s.isBlank()) anyVal = true;

                nonNull.putIfAbsent(k, 0);
                nullTokenCount.putIfAbsent(k, 0);
                trimNeeded.putIfAbsent(k, 0);
                samples.putIfAbsent(k, new LinkedHashSet<>());
                types.putIfAbsent(k, new int[3]);

                if (!s.isBlank()) {
                    String st = s.strip();
                    if (!s.equals(st) || s.contains("  ")) trimNeeded.merge(k, 1, Integer::sum);
                    if (NULL_TOKENS.contains(st.toLowerCase(Locale.ROOT))) {
                        nullTokenCount.merge(k, 1, Integer::sum);
                    } else {
                        nonNull.merge(k, 1, Integer::sum);
                        if (samples.get(k).size() < 3) {
                            samples.get(k).add(st.length() > 60 ? st.substring(0, 60) + "…" : st);
                        }
                        if (INT_PAT.matcher(st).matches()) types.get(k)[0]++;
                        else if (FLOAT_PAT.matcher(st).matches()) types.get(k)[1]++;
                        else types.get(k)[2]++;
                        if (CN_PHONE.matcher(st).find() || EMAIL_PAT.matcher(st).find() || CN_ID_CARD.matcher(st).find()) {
                            detectedPiiFields.add(k);
                        }
                    }
                }
            }
            if (!anyVal) emptyRows++;
            if (!seenRows.add(rowSig.toString())) duplicateRows++;

            if ("image".equals(mod)) {
                int w = asInt(r.get("width"));
                int h = asInt(r.get("height"));
                if (w <= 0 || h <= 0) corruptedImages++;
                else if (w < 128 || h < 128) lowResImages++;
                String sha = Objects.toString(r.get("sha256"), "");
                if (!sha.isEmpty() && !seenMediaSha.add(sha)) dupMediaHashes++;
            } else if ("audio".equals(mod) || "video".equals(mod)) {
                String sha = Objects.toString(r.get("sha256"), "");
                if (!sha.isEmpty() && !seenMediaSha.add(sha)) dupMediaHashes++;
            } else if ("text".equals(mod)) {
                String c = Objects.toString(r.get("content"), "");
                if (c.length() > 1000) longTexts++;
            }
        }

        int total = records.size();
        List<Map<String, Object>> columns = new ArrayList<>();
        int totalTrimNeeded = 0;
        int totalNullTokens = 0;
        int highNullCols = 0;
        for (String col : nonNull.keySet()) {
            int nn = nonNull.get(col);
            double nullRate = total == 0 ? 0.0 : Math.round(((total - nn) * 1000.0) / total) / 1000.0;
            if (nullRate >= 0.2) highNullCols++;
            totalTrimNeeded += trimNeeded.getOrDefault(col, 0);
            totalNullTokens += nullTokenCount.getOrDefault(col, 0);
            int[] tc = types.get(col);
            String inferred = "string";
            if (nn > 0) {
                if (tc[0] == nn) inferred = "integer";
                else if (tc[0] + tc[1] == nn) inferred = "float";
            }
            var cm = new LinkedHashMap<String, Object>();
            cm.put("column", col);
            cm.put("inferred_type", inferred);
            cm.put("non_null", nn);
            cm.put("null_rate", nullRate);
            cm.put("sample_values", new ArrayList<>(samples.get(col)));
            cm.put("has_pii", detectedPiiFields.contains(col));
            columns.add(cm);
        }

        // Build actionable issues for non-technical users
        List<Map<String, Object>> issues = new ArrayList<>();
        if (!detectedPiiFields.isEmpty()) {
            issues.add(issue("high", "privacy", "检测到潜在敏感个人信息 (PII)",
                    "字段 " + String.join(", ", detectedPiiFields) + " 包含疑似手机号、邮箱或身份证号，建议脱敏后再发布共享。",
                    "pii_mask", Map.of("fields", new ArrayList<>(detectedPiiFields), "mask_phone", true, "mask_email", true, "mask_id_card", true)));
        }
        if (corruptedImages > 0 || lowResImages > 0) {
            issues.add(issue("high", "image", "存在损坏或低分辨率图像",
                    "检测到损坏/无法解析图像 " + corruptedImages + " 张、低于 128×128 像素图像 " + lowResImages + " 张。",
                    "image_quality_filter", Map.of("min_width", 128, "min_height", 128, "drop_corrupted", true)));
        }
        if (duplicateRows > 0 || dupMediaHashes > 0) {
            issues.add(issue("medium", "uniqueness", "检测到重复记录或重复媒体文件",
                    "疑似重复记录 " + duplicateRows + " 条、重复媒体哈希 " + dupMediaHashes + " 个。",
                    "deduplicate", Map.of("keys", List.of(), "keep", "first")));
        }
        if (totalTrimNeeded > 0 || totalNullTokens > 0) {
            issues.add(issue("medium", "format", "存在多余空白或占位空值",
                    "发现 " + totalTrimNeeded + " 处首尾/连续空白，" + totalNullTokens + " 处 N/A/null/- 占位文本。",
                    "clean_text", Map.of("trim", true, "collapse_whitespace", true, "normalize_null_tokens", true)));
        }
        if (emptyRows > 0) {
            issues.add(issue("medium", "completeness", "存在全空无效记录",
                    "发现 " + emptyRows + " 条所有字段为空的记录，建议过滤。",
                    "filter_rows", Map.of("drop_empty_rows", true)));
        }
        if (longTexts > 0) {
            issues.add(issue("info", "text", "检测到超长文本文件",
                    "发现 " + longTexts + " 份超过 1000 字符的文本，建议切块降噪以便检索与 AI 训练。",
                    "text_chunk_clean", Map.of("source_field", "content", "chunk_size", 1000, "overlap", 100, "min_length", 20, "strip_html", true)));
        }
        if (highNullCols > 0) {
            issues.add(issue("info", "completeness", "部分字段缺失率较高",
                    "共有 " + highNullCols + " 个字段缺失率 ≥ 20%，可考虑填充默认值或众数。",
                    "fill_missing", Map.of("strategy", "mode")));
        }
        if (modalities.size() >= 2) {
            issues.add(issue("info", "multimodal", "检测到多模态数据混合输入",
                    "共识别模态：" + String.join("、", modalities) + "，建议添加多模态样本对齐步骤。",
                    "multimodal_align", Map.of("join_key", "sample_id", "fallback_by_stem", true, "keep_unmatched", true)));
        }

        // Detect possible synonym columns
        List<String> synCols = new ArrayList<>();
        for (String col : nonNull.keySet()) {
            if (Set.of("participant_id", "patient_id", "sub_id", "instrument_id", "sensor_id").contains(col.toLowerCase(Locale.ROOT))) {
                synCols.add(col);
            }
        }
        if (!synCols.isEmpty()) {
            issues.add(issue("info", "schema", "发现潜在同义主键列名",
                    "检测到字段 " + String.join(", ", synCols) + "，可在步骤中对齐至标准主数据主键。",
                    "rename_align", Map.of("mappings", Map.of())));
        }

        var out = new LinkedHashMap<String, Object>();
        out.put("modalities", modalities);
        out.put("modality_counts", modalityCounts);
        out.put("total_files", totalFiles);
        out.put("total_bytes", totalBytes);
        out.put("total_records", total);
        out.put("columns", columns);
        out.put("detected_pii_fields", new ArrayList<>(detectedPiiFields));
        out.put("issues", issues);
        out.put("source_summaries", sourceSummaries);
        return out;
    }

    private Map<String, Object> issue(String severity, String category, String title, String detail,
                                      String suggestedOp, Map<String, Object> suggestedParams) {
        var m = new LinkedHashMap<String, Object>();
        m.put("severity", severity);
        m.put("category", category);
        m.put("title", title);
        m.put("detail", detail);
        m.put("suggested_op", suggestedOp);
        m.put("suggested_params", suggestedParams);
        return m;
    }

    private Map<String, Object> parseMeta(Object raw) {
        if (raw == null) return Map.of();
        if (raw instanceof Map<?, ?> m) {
            var out = new LinkedHashMap<String, Object>();
            for (var e : m.entrySet()) out.put(String.valueOf(e.getKey()), e.getValue());
            return out;
        }
        try {
            return mapper.readValue(raw.toString(), new TypeReference<>() {});
        } catch (Exception ignored) {
            return Map.of();
        }
    }

    public static String normalizeModality(String kind) {
        return switch (kind == null ? "binary" : kind.toLowerCase(Locale.ROOT)) {
            case "csv", "json", "jsonl" -> "tabular";
            case "image" -> "image";
            case "audio" -> "audio";
            case "video" -> "video";
            case "text" -> "text";
            default -> "binary";
        };
    }

    public static String fileStem(String path) {
        if (path == null || path.isEmpty()) return "";
        int slash = path.lastIndexOf('/');
        String base = slash >= 0 ? path.substring(slash + 1) : path;
        int dot = base.lastIndexOf('.');
        return dot > 0 ? base.substring(0, dot) : base;
    }

    private static String extOf(String path) {
        if (path == null) return "";
        int dot = path.lastIndexOf('.');
        return dot >= 0 && dot < path.length() - 1 ? path.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
    }

    public static int asInt(Object v) {
        if (v instanceof Number n) return n.intValue();
        if (v == null) return 0;
        try { return (int) Math.round(Double.parseDouble(String.valueOf(v))); } catch (Exception e) { return 0; }
    }

    public static double asDouble(Object v) {
        if (v instanceof Number n) return n.doubleValue();
        if (v == null) return 0.0;
        try { return Double.parseDouble(String.valueOf(v)); } catch (Exception e) { return 0.0; }
    }
}
