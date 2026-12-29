package io.harnessdg.ai.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.harnessdg.ai.repository.AiQueryRepository;
import io.harnessdg.auth.service.AuthService;
import io.harnessdg.common.exception.ApiError;
import io.harnessdg.common.model.Principal;
import io.harnessdg.common.service.AuditService;
import io.harnessdg.common.service.LlmService;
import io.harnessdg.common.service.StorageService;
import io.harnessdg.common.service.TextDecoding;
import io.harnessdg.common.spi.StructuredRowReader;
import io.harnessdg.dataset.service.DatasetService;
import io.harnessdg.dictionary.service.DictionaryService;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;
import static io.harnessdg.common.exception.ApiError.check;

@Service
public class AiQueryService {
    private static final Pattern FIELD_NAME = Pattern.compile("[A-Za-z0-9_.\\u4e00-\\u9fff-]{1,64}");
    private static final Pattern INT_PAT = Pattern.compile("^-?\\d+$");
    private static final Pattern FLOAT_PAT = Pattern.compile("^-?\\d+(\\.\\d+)?([eE][+-]?\\d+)?$");
    private static final Pattern DATE_PAT = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}([T\\s]\\d{2}:\\d{2}.*)?$");
    private static final Set<String> VALID_OPS = Set.of(
            "eq", "neq", "in", "contains", "gt", "gte", "lt", "lte", "is_null", "not_null"
    );

    private final AiQueryRepository repo;
    private final AuthService auth;
    private final AuditService audit;
    private final DictionaryService dicts;
    private final DatasetService datasets;
    private final StorageService store;
    private final LlmService llm;
    private final ObjectMapper mapper;
    private final StructuredRowReader rowReader;

    public AiQueryService(AiQueryRepository repo, AuthService auth, AuditService audit, DictionaryService dicts,
                          DatasetService datasets, StorageService store, LlmService llm, ObjectMapper mapper,
                          StructuredRowReader rowReader) {
        this.repo = repo;
        this.auth = auth;
        this.audit = audit;
        this.dicts = dicts;
        this.datasets = datasets;
        this.store = store;
        this.llm = llm;
        this.mapper = mapper;
        this.rowReader = rowReader;
    }

    private String validateField(String raw) {
        String f = raw == null ? "" : raw.strip();
        check(FIELD_NAME.matcher(f).matches(), "非法字段名：" + raw);
        return f;
    }

    private List<String> splitTags(String tags) {
        if (tags == null || tags.isBlank()) return List.of();
        return Arrays.stream(tags.split("[,，]"))
                .map(String::strip)
                .filter(s -> !s.isEmpty())
                .distinct()
                .toList();
    }

    private String excerpt(String md, int maxLen) {
        if (md == null || md.isBlank()) return "";
        String clean = md.replaceAll("\\s+", " ").strip();
        return clean.length() <= maxLen ? clean : clean.substring(0, maxLen) + "…";
    }

    private Map<String, Object> resolveVisibleRevision(Principal actor, long wid, long did, Long revId) {
        Set<String> roles = auth.requireWorkspaceMember(actor, wid);
        if (!datasets.canSeeDrafts(roles) && !roles.contains("reader")) {
            throw new ApiError(403, "FORBIDDEN", "当前角色无权读取业务数据集");
        }
        auth.assertDatasetAcl(actor, wid, did, "QUERY");
        boolean showWorking = datasets.canSeeDrafts(roles);
        if (revId != null) {
            return repo.findVisibleRevisionById(wid, did, revId, showWorking);
        }
        var rows = repo.findLatestVisibleRevision(wid, did, showWorking);
        if (rows.isEmpty()) throw new ApiError(404, "NOT_FOUND", "找不到该数据集或没有访问权限");
        return rows.get(0);
    }

    public Map<String, Object> workspaceContext(Principal actor, long wid) {
        Set<String> roles = auth.requireWorkspaceMember(actor, wid);
        var ws = repo.findWorkspace(wid);
        var options = dicts.getPublishedOptions(wid, List.of());
        var schemas = repo.listSchemas(wid);
        boolean canData = datasets.canSeeDrafts(roles) || roles.contains("reader");
        Map<String, Object> summary = new LinkedHashMap<>();
        if (canData) {
            boolean showWorking = datasets.canSeeDrafts(roles);
            summary.putAll(repo.countDatasetsSummary(wid, showWorking));
            summary.put("by_category", repo.countByCategory(wid, showWorking));
        } else {
            summary.put("total_datasets", 0);
            summary.put("raw_datasets", 0);
            summary.put("derived_datasets", 0);
            summary.put("master_datasets", 0);
            summary.put("by_category", List.of());
        }

        var queryGrammar = new LinkedHashMap<String, Object>();
        queryGrammar.put("endpoints", Map.of(
                "context", "/api/v2/workspaces/" + wid + "/ai/context",
                "catalog", "/api/v2/workspaces/" + wid + "/ai/catalog",
                "profile", "/api/v2/workspaces/" + wid + "/ai/datasets/{dataset_id}/profile",
                "query", "/api/v2/workspaces/" + wid + "/ai/datasets/{dataset_id}/query",
                "lineage", "/api/v2/workspaces/" + wid + "/ai/datasets/{dataset_id}/lineage",
                "governance_providers", "/api/v2/workspaces/" + wid + "/ai/governance/providers",
                "governance_jobs", "/api/v2/workspaces/" + wid + "/ai/governance/jobs"
        ));
        queryGrammar.put("filter_ops", VALID_OPS);
        queryGrammar.put("agg_ops", List.of("count", "min", "max", "avg"));
        queryGrammar.put("example_query", Map.of(
                "filters", List.of(Map.of("field", "class_code", "op", "eq", "value", "WATER")),
                "select", List.of("sample_id", "class_code", "score"),
                "limit", 20,
                "offset", 0
        ));

        var out = new LinkedHashMap<String, Object>();
        out.put("platform", "HarnessDG AI for Science Data Platform");
        out.put("version", "2.3.0");
        out.put("workspace", ws);
        out.put("roles", roles);
        out.put("dictionaries", options);
        out.put("master_domains", options.getOrDefault("master_domain", List.of()));
        out.put("schemas", schemas);
        out.put("datasets_summary", summary);
        out.put("query_grammar", queryGrammar);
        return out;
    }

    public Map<String, Object> exploreCatalog(Principal actor, long wid, String q, String category, String tag,
                                              String modality, String task, String datasetKind, String masterDomain,
                                              String state, int limit, int offset) {
        int safeLimit = Math.max(1, Math.min(200, limit));
        int safeOffset = Math.max(0, offset);
        var all = datasets.listDatasets(actor, wid, q, modality, state, "updated", category, tag, datasetKind, masterDomain);
        String taskKw = task == null ? "" : task.strip().toLowerCase(Locale.ROOT);
        List<Map<String, Object>> filtered = all.stream()
                .filter(d -> taskKw.isEmpty() || Objects.toString(d.get("task"), "").toLowerCase(Locale.ROOT).contains(taskKw))
                .toList();
        int total = filtered.size();
        int from = Math.min(safeOffset, total);
        int to = Math.min(from + safeLimit, total);
        List<Map<String, Object>> items = new ArrayList<>();
        for (var d : filtered.subList(from, to)) {
            var item = new LinkedHashMap<String, Object>();
            item.put("dataset_id", d.get("dataset_id"));
            item.put("slug", d.get("slug"));
            item.put("title", d.get("title"));
            item.put("dataset_kind", d.get("dataset_kind"));
            item.put("master_domain", d.get("master_domain"));
            item.put("entity_key_field", d.get("entity_key_field"));
            item.put("category", d.get("category"));
            item.put("modality", d.get("modality"));
            item.put("task", d.get("task"));
            item.put("source", d.get("source"));
            item.put("license", d.get("license"));
            item.put("tags", splitTags(Objects.toString(d.get("tags"), "")));
            item.put("summary", d.get("summary"));
            item.put("readme_excerpt", excerpt(Objects.toString(d.get("readme_md"), ""), 240));
            item.put("files", d.get("files"));
            item.put("bytes", d.get("bytes"));
            item.put("rows", d.get("rows"));
            item.put("samples", d.get("samples"));
            item.put("upstream_count", d.get("upstream_count"));
            item.put("downstream_count", d.get("downstream_count"));
            item.put("revision_id", d.get("id"));
            item.put("version", "v" + d.get("number"));
            item.put("state", d.get("state"));
            item.put("updated_at", d.get("updated_at"));
            items.add(item);
        }
        return Map.of("total", total, "limit", safeLimit, "offset", safeOffset, "items", items);
    }

    public Map<String, Object> datasetProfile(Principal actor, long wid, long did, Long revId) {
        var card = resolveVisibleRevision(actor, wid, did, revId);
        long rid = ((Number) card.get("id")).longValue();
        var files = datasets.listManifest(rid, "", "", "");

        var rawPayloads = rowReader.sampleRevisionRows(rid, 2000);
        List<Map<String, Object>> sampleRows = new ArrayList<>();
        Map<String, Integer> nonNull = new LinkedHashMap<>();
        Map<String, Set<String>> distinct = new LinkedHashMap<>();
        Map<String, Map<String, Integer>> freq = new LinkedHashMap<>();
        Map<String, List<Double>> nums = new LinkedHashMap<>();
        Map<String, int[]> typeCounts = new LinkedHashMap<>();
        for (int i = 0; i < rawPayloads.size(); i++) {
            try {
                Map<String, Object> row = mapper.readValue(rawPayloads.get(i), new TypeReference<>() {});
                if (sampleRows.size() < 5) sampleRows.add(row);
                for (var e : row.entrySet()) {
                    String k = e.getKey();
                    nonNull.putIfAbsent(k, 0);
                    distinct.putIfAbsent(k, new LinkedHashSet<>());
                    freq.putIfAbsent(k, new LinkedHashMap<>());
                    nums.putIfAbsent(k, new ArrayList<>());
                    typeCounts.putIfAbsent(k, new int[5]);
                    Object val = e.getValue();
                    if (val != null && !String.valueOf(val).isBlank()) {
                        String s = String.valueOf(val).strip();
                        nonNull.merge(k, 1, Integer::sum);
                        if (distinct.get(k).size() < 200) distinct.get(k).add(s);
                        if (freq.get(k).size() < 100 || freq.get(k).containsKey(s)) freq.get(k).merge(s, 1, Integer::sum);
                        int[] tc = typeCounts.get(k);
                        if ("true".equalsIgnoreCase(s) || "false".equalsIgnoreCase(s)) tc[2]++;
                        else if (DATE_PAT.matcher(s).matches()) tc[3]++;
                        else if (INT_PAT.matcher(s).matches()) {
                            tc[0]++;
                            try { nums.get(k).add(Double.parseDouble(s)); } catch (Exception ignored) {}
                        } else if (FLOAT_PAT.matcher(s).matches()) {
                            tc[1]++;
                            try { nums.get(k).add(Double.parseDouble(s)); } catch (Exception ignored) {}
                        } else tc[4]++;
                    }
                }
            } catch (Exception ignored) {}
        }
        int scanned = rawPayloads.size();
        List<Map<String, Object>> dataProfile = new ArrayList<>();
        for (var k : nonNull.keySet()) {
            int nn = nonNull.get(k);
            double nullRate = scanned == 0 ? 0.0 : Math.round(((scanned - nn) * 10000.0) / scanned) / 10000.0;
            int[] tc = typeCounts.get(k);
            String inferredType = "string";
            if (nn > 0) {
                if (tc[0] == nn) inferredType = "integer";
                else if (tc[0] + tc[1] == nn) inferredType = "float";
                else if (tc[2] == nn) inferredType = "boolean";
                else if (tc[3] == nn) inferredType = "date";
            }
            var col = new LinkedHashMap<String, Object>();
            col.put("column", k);
            col.put("inferred_type", inferredType);
            col.put("non_null", nn);
            col.put("null_rate", nullRate);
            col.put("distinct_count_sampled", distinct.get(k).size());
            col.put("sample_values", distinct.get(k).stream().limit(5).toList());
            var topValues = freq.get(k).entrySet().stream()
                    .sorted((a, b) -> Integer.compare(b.getValue(), a.getValue()))
                    .limit(3)
                    .map(en -> Map.<String, Object>of("value", en.getKey(), "count", en.getValue()))
                    .toList();
            col.put("top_values", topValues);
            List<Double> numList = nums.get(k);
            if ((inferredType.equals("integer") || inferredType.equals("float")) && !numList.isEmpty()) {
                DoubleSummaryStatistics stats = numList.stream().mapToDouble(Double::doubleValue).summaryStatistics();
                col.put("min", Math.round(stats.getMin() * 10000.0) / 10000.0);
                col.put("max", Math.round(stats.getMax() * 10000.0) / 10000.0);
                col.put("mean", Math.round(stats.getAverage() * 10000.0) / 10000.0);
            }
            dataProfile.add(col);
        }

        var datasetInfo = new LinkedHashMap<String, Object>();
        datasetInfo.put("dataset_id", card.get("dataset_id"));
        datasetInfo.put("slug", card.get("slug"));
        datasetInfo.put("title", card.get("title"));
        datasetInfo.put("dataset_kind", card.get("dataset_kind"));
        datasetInfo.put("master_domain", card.get("master_domain"));
        datasetInfo.put("entity_key_field", card.get("entity_key_field"));
        datasetInfo.put("category", card.get("category"));
        datasetInfo.put("modality", card.get("modality"));
        datasetInfo.put("task", card.get("task"));
        datasetInfo.put("source", card.get("source"));
        datasetInfo.put("license", card.get("license"));
        datasetInfo.put("archived", card.get("archived"));
        datasetInfo.put("owner_name", card.get("owner_name"));

        var revInfo = new LinkedHashMap<String, Object>();
        revInfo.put("id", rid);
        revInfo.put("number", card.get("number"));
        revInfo.put("version", "v" + card.get("number"));
        revInfo.put("state", card.get("state"));
        revInfo.put("generation", card.get("generation"));
        revInfo.put("manifest_digest", card.get("manifest_digest"));
        revInfo.put("spec_digest", card.get("spec_digest"));
        revInfo.put("updated_at", card.get("updated_at"));

        var manifestSummary = new LinkedHashMap<String, Object>();
        manifestSummary.put("files", card.get("files"));
        manifestSummary.put("bytes", card.get("bytes"));
        manifestSummary.put("rows", card.get("rows"));
        manifestSummary.put("missing_rows", card.get("missing_rows"));
        manifestSummary.put("duplicate_rows", card.get("duplicate_rows"));
        manifestSummary.put("samples", card.get("samples"));
        manifestSummary.put("profiled_rows", scanned);

        var out = new LinkedHashMap<String, Object>();
        out.put("dataset", datasetInfo);
        out.put("revision", revInfo);
        out.put("summary", card.get("summary"));
        out.put("readme_md", card.get("readme_md"));
        out.put("tags", splitTags(Objects.toString(card.get("tags"), "")));
        Object rawSnap = card.get("spec_snapshot");
        Object parsedSnap = Map.of();
        if (rawSnap != null) {
            try {
                parsedSnap = mapper.readValue(rawSnap.toString(), Object.class);
            } catch (Exception ignored) {
                parsedSnap = rawSnap.toString();
            }
        }
        out.put("spec_snapshot", parsedSnap);
        out.put("manifest_summary", manifestSummary);
        out.put("files", files);
        out.put("data_profile", dataProfile);
        out.put("sample_rows", sampleRows);
        out.put("lineage", datasets.getDatasetLineage(wid, did));
        return out;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> generateDatasetReadme(Principal actor, long wid, long did, long rid, String focusPrompt) {
        auth.requireWorkspaceRole(actor, wid, "editor");
        var profile = datasetProfile(actor, wid, did, rid);
        var ds = (Map<String, Object>) profile.get("dataset");
        var rev = (Map<String, Object>) profile.get("revision");
        var ms = (Map<String, Object>) profile.get("manifest_summary");
        var files = (List<Map<String, Object>>) profile.get("files");
        var dataProfile = (List<Map<String, Object>>) profile.get("data_profile");
        var sampleRows = (List<Map<String, Object>>) profile.get("sample_rows");
        var wsRow = repo.findWorkspaceBrief(wid);

        List<String> textSnippets = new ArrayList<>();
        for (var ta : repo.listSmallTextAssets(rid)) {
            try {
                Path p = store.resolveVerified((String) ta.get("storage_key"), ((String) ta.get("sha256")).strip());
                byte[] bytes = Files.readAllBytes(p);
                String text = TextDecoding.decodeUtf8OrGb18030(bytes, Math.min(bytes.length, 1500));
                textSnippets.add("文件 `" + ta.get("path") + "` 摘要:\n" + text);
            } catch (Exception ignored) {}
        }

        String focus = focusPrompt == null ? "" : focusPrompt.strip();
        String fallbackMd = buildFallbackReadme(ds, rev, ms, files, dataProfile, wsRow);

        if (!llm.isConfigured()) {
            audit.record(wid, did, rid, actor, "ai_generate_readme", "revision", String.valueOf(rid),
                    null, "SUCCESS", "模板兜底生成（未配置 LLM）", Map.of("llm_used", false));
            return Map.of("readme_md", fallbackMd, "model", "", "latency_ms", 0, "llm_used", false,
                    "fallback_reason", "尚未配置大模型连接");
        }

        try {
            StringBuilder prompt = new StringBuilder();
            prompt.append("请严格基于以下真实上传的数据集元数据、文件清单、字段统计画像与样例行，编写一份专业、准确、结构清晰的中文 Markdown 数据集说明文档（参考 ModelScope PrevisWorld 数据集介绍风格）。\n");
            prompt.append("硬性要求：\n");
            prompt.append("1. 只依据下方提供的真实数据事实，严禁编造论文链接、作者单位、未出现的指标或虚构文件。\n");
            prompt.append("2. 包含以下章节：# 标题与一句话引用摘要、## 一、数据集概述、## 二、核心特点与适用场景、## 三、数据规模与目录结构（表格）、## 四、字段与数据格式说明（表格，写明类型/空值率/统计范围与业务含义推测）、## 五、快速使用与 AI 探索（给出真实 hdg/Python 示例）、## 六、数据来源与授权协议、## 七、引用方式 (Citation BibTeX)。\n");
            prompt.append("3. 直接输出 Markdown 正文，不要在最外层包裹 ```markdown。\n");
            if (!focus.isEmpty()) prompt.append("4. 额外侧重点：").append(focus).append("\n");
            prompt.append("\n### 基本信息\n");
            prompt.append("工作区：").append(wsRow.get("name")).append(" (").append(wsRow.get("code")).append(")\n");
            prompt.append("数据集名称：").append(ds.get("title")).append("\n");
            prompt.append("唯一标识：").append(ds.get("slug")).append("\n");
            prompt.append("形态：").append(ds.get("dataset_kind")).append(" | 分类：").append(ds.get("category"))
                    .append(" | 模态：").append(ds.get("modality")).append(" | 任务：").append(ds.get("task")).append("\n");
            prompt.append("来源：").append(ds.get("source")).append(" | 授权：").append(ds.get("license")).append("\n");
            prompt.append("版本：").append(rev.get("version")).append(" | 简介：").append(profile.get("summary")).append("\n");
            prompt.append("文件数：").append(ms.get("files")).append(" | 总字节：").append(ms.get("bytes"))
                    .append(" | 结构化总行：").append(ms.get("rows")).append("\n");
            prompt.append("\n### 文件清单（最多前 15 个）\n");
            prompt.append(mapper.writeValueAsString(files.stream().limit(15).toList()));
            prompt.append("\n\n### 字段统计画像\n");
            prompt.append(mapper.writeValueAsString(dataProfile));
            prompt.append("\n\n### 样例数据（最多前 5 行）\n");
            prompt.append(mapper.writeValueAsString(sampleRows));
            if (!textSnippets.isEmpty()) {
                prompt.append("\n\n### 文本文件内容摘录\n").append(String.join("\n---\n", textSnippets));
            }

            String sys = "你是资深 AI for Science 科学数据平台的数据文档专家，擅长参考 ModelScope 规范撰写准确、严谨、结构化的数据集介绍。";
            var reply = llm.chat(sys, prompt.toString(), 0.3, 2400);
            String md = reply.content();
            if (md.startsWith("```markdown") && md.endsWith("```")) {
                md = md.substring("```markdown".length(), md.length() - 3).strip();
            } else if (md.startsWith("```md") && md.endsWith("```")) {
                md = md.substring("```md".length(), md.length() - 3).strip();
            }
            if (md.length() < 40) md = fallbackMd;
            audit.record(wid, did, rid, actor, "ai_generate_readme", "revision", String.valueOf(rid),
                    null, "SUCCESS", "LLM 自动生成数据集说明（" + reply.resolvedModel() + ", " + reply.latencyMs() + "ms）",
                    Map.of("llm_used", true, "model", reply.resolvedModel(), "latency_ms", reply.latencyMs(), "chars", md.length()));
            return Map.of("readme_md", md, "model", reply.resolvedModel(), "latency_ms", reply.latencyMs(),
                    "llm_used", true, "fallback_reason", "");
        } catch (Exception ex) {
            audit.record(wid, did, rid, actor, "ai_generate_readme", "revision", String.valueOf(rid),
                    null, "SUCCESS", "LLM 不可用，已降级生成结构化草稿", Map.of("llm_used", false));
            return Map.of("readme_md", fallbackMd, "model", llm.getModel(), "latency_ms", 0,
                    "llm_used", false, "fallback_reason", ex.getMessage() == null ? "大模型调用失败" : ex.getMessage());
        }
    }

    private String buildFallbackReadme(Map<String, Object> ds, Map<String, Object> rev,
                                       Map<String, Object> ms, List<Map<String, Object>> files,
                                       List<Map<String, Object>> dataProfile,
                                       Map<String, Object> wsRow) {
        StringBuilder sb = new StringBuilder();
        sb.append("# ").append(ds.get("title")).append("\n\n");
        sb.append("> ").append(Objects.toString(ds.get("task"), "科学数据研究")).append(" · ")
                .append(ds.get("modality")).append(" · `").append(ds.get("slug")).append("`\n\n");
        sb.append("## 一、数据集概述\n\n");
        sb.append("本数据集包含 **").append(ms.get("files")).append("** 个逻辑文件（总容量 ")
                .append(ms.get("bytes")).append(" 字节）与 **").append(ms.get("rows"))
                .append("** 条结构化记录，当前版本为 `").append(rev.get("version")).append("`。\n\n");
        sb.append("## 二、数据规模与目录结构\n\n| 路径 | 子集 | 分片 | 字节 | 行数 |\n|---|---|---|---|---|\n");
        for (var f : files.stream().limit(10).toList()) {
            sb.append("| `").append(f.get("path")).append("` | ").append(f.get("subset")).append(" | ")
                    .append(f.get("split")).append(" | ").append(f.get("bytes")).append(" | ")
                    .append(f.get("row_count")).append(" |\n");
        }
        if (!dataProfile.isEmpty()) {
            sb.append("\n## 三、字段统计画像\n\n| 字段 | 推断类型 | 空值率 | 采样基数 | 示例值 |\n|---|---|---|---|---|\n");
            for (var c : dataProfile) {
                sb.append("| `").append(c.get("column")).append("` | ").append(c.get("inferred_type"))
                        .append(" | ").append(Math.round(((Number) c.get("null_rate")).doubleValue() * 1000) / 10.0)
                        .append("% | ").append(c.get("distinct_count_sampled")).append(" | ")
                        .append(c.get("sample_values")).append(" |\n");
            }
        }
        sb.append("\n## 四、快速使用\n\n```bash\nhdg pull ").append(ds.get("slug"))
                .append(" --workspace ").append(wsRow.get("code"))
                .append(" --version ").append(rev.get("version")).append(" --out ./data --resume\n```\n");
        sb.append("\n## 五、来源与授权\n\n- **数据来源**：").append(ds.get("source"))
                .append("\n- **授权协议**：").append(ds.get("license")).append("\n");
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> queryRows(Principal actor, long wid, long did, Map<String, Object> body) {
        long t0 = System.nanoTime();
        Long revId = body.get("revision_id") instanceof Number n ? n.longValue() : null;
        var card = resolveVisibleRevision(actor, wid, did, revId);
        if (Boolean.TRUE.equals(card.get("archived"))) {
            throw new ApiError(409, "DATASET_ARCHIVED", "数据集已归档");
        }
        datasets.assertNoWithdrawnDirectUpstream(wid, did);
        long rid = ((Number) card.get("id")).longValue();
        int limit = body.get("limit") instanceof Number n ? Math.max(1, Math.min(200, n.intValue())) : 20;
        int offset = body.get("offset") instanceof Number n ? Math.max(0, n.intValue()) : 0;

        String subset = Objects.toString(body.get("subset"), "").strip();
        String split = Objects.toString(body.get("split"), "").strip();
        String assetId = Objects.toString(body.get("asset_id"), "").strip();
        String search = Objects.toString(body.get("search"), "").strip().toLowerCase(Locale.ROOT);

        List<Map<String, Object>> parsedFilters = new ArrayList<>();
        if (body.get("filters") instanceof List<?> filters) {
            for (Object fo : filters) {
                if (!(fo instanceof Map<?, ?> fm)) continue;
                String field = validateField(Objects.toString(fm.get("field"), ""));
                String op = Objects.toString(fm.get("op"), "eq").strip().toLowerCase(Locale.ROOT);
                check(VALID_OPS.contains(op), "不支持的过滤操作符：" + op);
                Object val = fm.get("value");
                if ("in".equals(op)) {
                    check(val instanceof List<?> vl && !vl.isEmpty(), "in 操作符需要非空数组");
                } else if (Set.of("gt", "gte", "lt", "lte").contains(op)) {
                    try {
                        new BigDecimal(String.valueOf(val));
                    } catch (Exception ex) {
                        throw new ApiError(422, "VALIDATION_ERROR", "数值比较操作符需要合法数字：" + val);
                    }
                }
                Map<String, Object> pf = new LinkedHashMap<>();
                pf.put("field", field);
                pf.put("op", op);
                pf.put("value", val);
                parsedFilters.add(pf);
            }
        }

        List<String> selectFields = new ArrayList<>();
        if (body.get("select") instanceof List<?> sel) {
            for (Object s : sel) selectFields.add(validateField(String.valueOf(s)));
        }

        String groupBy = Objects.toString(body.get("group_by"), "").strip();
        String gf = groupBy.isEmpty() ? "" : validateField(groupBy);
        String aggType = "count";
        String af = "";
        if (!gf.isEmpty() && body.get("agg") instanceof Map<?, ?> aggMap) {
            aggType = Objects.toString(aggMap.get("op"), "count").strip().toLowerCase(Locale.ROOT);
            if (!"count".equals(aggType)) {
                check(Set.of("min", "max", "avg").contains(aggType), "不支持的聚合函数：" + aggType);
                af = validateField(Objects.toString(aggMap.get("field"), ""));
            }
        }

        // Single-pass global evaluation over unified StructuredRowReader (covers PG + Parquet + mixed revisions).
        // avg is accumulated as sum / valid_count (never averaged over group averages).
        long totalMatched = 0L;
        List<Map<String, Object>> pageRows = new ArrayList<>();
        Set<String> cols = new LinkedHashSet<>(selectFields);
        Map<String, long[]> grpCounts = new LinkedHashMap<>();
        Map<String, BigDecimal> grpSums = new LinkedHashMap<>();
        Map<String, BigDecimal> grpMins = new LinkedHashMap<>();
        Map<String, BigDecimal> grpMaxs = new LinkedHashMap<>();

        // Resolve matching assetIds preserving manifest entry_id order for stable pagination
        List<UUID> allowedAssets = null;
        if (!subset.isEmpty() || !split.isEmpty() || !assetId.isEmpty()) {
            LinkedHashSet<UUID> ordered = new LinkedHashSet<>();
            for (var f : datasets.listManifest(rid, subset, split, "")) {
                UUID fid = (UUID) f.get("id");
                if (!assetId.isEmpty() && !fid.toString().equals(assetId)) continue;
                ordered.add(fid);
            }
            allowedAssets = new ArrayList<>(ordered);
        }

        final long[] matchedRef = {0L};
        final int finalLimit = limit;
        final int finalOffset = offset;
        final String finalSearch = search;
        final String finalGf = gf;
        final String finalAgg = aggType;
        final String finalAf = af;

        java.util.function.Consumer<String> rowConsumer = json -> {
            Map<String, Object> parsed;
            try {
                parsed = mapper.readValue(json, new TypeReference<>() {});
            } catch (Exception ignored) {
                return;
            }
            if (!finalSearch.isEmpty() && !json.toLowerCase(Locale.ROOT).contains(finalSearch)) return;
            for (var pf : parsedFilters) {
                String f = (String) pf.get("field");
                String op = (String) pf.get("op");
                Object val = pf.get("value");
                if (!matchesFilter(parsed.get(f), op, val)) return;
            }
            long idx = matchedRef[0]++;
            if (!finalGf.isEmpty()) {
                Object gv = parsed.get(finalGf);
                String gk = (gv == null || String.valueOf(gv).isEmpty()) ? "(空)" : String.valueOf(gv);
                long[] cc = grpCounts.computeIfAbsent(gk, k -> new long[2]);
                cc[0]++;
                if (!"count".equals(finalAgg)) {
                    Object av = parsed.get(finalAf);
                    BigDecimal num = tryDecimal(av);
                    if (num != null) {
                        cc[1]++;
                        grpSums.merge(gk, num, BigDecimal::add);
                        grpMins.merge(gk, num, BigDecimal::min);
                        grpMaxs.merge(gk, num, BigDecimal::max);
                    }
                }
            }
            if (idx >= finalOffset && pageRows.size() < finalLimit) {
                if (selectFields.isEmpty()) {
                    cols.addAll(parsed.keySet());
                    pageRows.add(parsed);
                } else {
                    Map<String, Object> proj = new LinkedHashMap<>();
                    for (String sf : selectFields) proj.put(sf, parsed.get(sf));
                    pageRows.add(proj);
                }
            }
        };

        if (allowedAssets != null) {
            for (UUID fid : allowedAssets) {
                int p = 1;
                while (true) {
                    var rp = rowReader.readAssetRowsPage(fid, p, 200);
                    if (rp.rows().isEmpty()) break;
                    for (var r : rp.rows()) {
                        try { rowConsumer.accept(mapper.writeValueAsString(r)); } catch (Exception ignored) {}
                    }
                    if ((long) p * 200 >= rp.total()) break;
                    p++;
                }
            }
        } else {
            rowReader.streamRevisionRows(rid, 2000, rowConsumer);
        }
        totalMatched = matchedRef[0];

        List<Map<String, Object>> groups = new ArrayList<>();
        if (!gf.isEmpty()) {
            var sorted = new ArrayList<>(grpCounts.entrySet());
            sorted.sort((a, b) -> {
                int cmp = Long.compare(b.getValue()[0], a.getValue()[0]);
                return cmp != 0 ? cmp : a.getKey().compareTo(b.getKey());
            });
            for (int i = 0; i < Math.min(limit, sorted.size()); i++) {
                var en = sorted.get(i);
                String gk = en.getKey();
                long rcnt = en.getValue()[0];
                long vcnt = en.getValue()[1];
                Object aggVal = switch (aggType) {
                    case "count" -> rcnt;
                    case "min" -> grpMins.get(gk);
                    case "max" -> grpMaxs.get(gk);
                    case "avg" -> vcnt == 0 ? null : grpSums.get(gk).divide(BigDecimal.valueOf(vcnt), 6, java.math.RoundingMode.HALF_UP);
                    default -> rcnt;
                };
                Map<String, Object> gm = new LinkedHashMap<>();
                gm.put("group_key", gk);
                gm.put("row_count", rcnt);
                gm.put("value", aggVal);
                groups.add(gm);
            }
        }

        long execMs = Math.max(0, (System.nanoTime() - t0) / 1_000_000L);
        audit.record(wid, did, rid, actor, "ai_query", "dataset", String.valueOf(did),
                null, "SUCCESS", "AI查询 matched=" + totalMatched + " returned=" + pageRows.size(),
                Map.of("exec_ms", execMs, "limit", limit));

        var out = new LinkedHashMap<String, Object>();
        out.put("dataset_id", did);
        out.put("revision_id", rid);
        out.put("version", "v" + card.get("number"));
        out.put("total_matched", totalMatched);
        out.put("returned", pageRows.size());
        out.put("columns", new ArrayList<>(cols));
        out.put("rows", pageRows);
        out.put("groups", groups);
        out.put("execution_ms", execMs);
        return out;
    }

    private static BigDecimal tryDecimal(Object v) {
        if (v == null) return null;
        String s = String.valueOf(v).strip();
        if (!FLOAT_PAT.matcher(s).matches()) return null;
        try { return new BigDecimal(s); } catch (Exception e) { return null; }
    }

    private static boolean matchesFilter(Object rawVal, String op, Object filterVal) {
        String s = rawVal == null ? "" : String.valueOf(rawVal);
        return switch (op) {
            case "eq" -> rawVal != null && s.equals(filterVal == null ? "" : String.valueOf(filterVal));
            case "neq" -> !s.equals(filterVal == null ? "" : String.valueOf(filterVal));
            case "contains" -> s.toLowerCase(Locale.ROOT).contains(filterVal == null ? "" : String.valueOf(filterVal).toLowerCase(Locale.ROOT));
            case "in" -> {
                if (!(filterVal instanceof List<?> vl)) yield false;
                yield rawVal != null && vl.stream().anyMatch(item -> s.equals(String.valueOf(item)));
            }
            case "gt", "gte", "lt", "lte" -> {
                BigDecimal left = tryDecimal(rawVal);
                BigDecimal right = tryDecimal(filterVal);
                if (left == null || right == null) yield false;
                int cmp = left.compareTo(right);
                yield switch (op) {
                    case "gt" -> cmp > 0;
                    case "gte" -> cmp >= 0;
                    case "lt" -> cmp < 0;
                    default -> cmp <= 0;
                };
            }
            case "is_null" -> s.isEmpty();
            case "not_null" -> !s.isEmpty();
            default -> false;
        };
    }

    public Map<String, Object> getLineage(Principal actor, long wid, long did) {
        resolveVisibleRevision(actor, wid, did, null);
        return datasets.getDatasetLineage(wid, did);
    }
}
