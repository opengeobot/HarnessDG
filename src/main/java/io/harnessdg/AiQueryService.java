package io.harnessdg;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import static io.harnessdg.ApiError.check;

@Service
class AiQueryService {
    private static final Pattern FIELD_NAME = Pattern.compile("[A-Za-z0-9_.\\u4e00-\\u9fff-]{1,64}");
    private static final Set<String> VALID_OPS = Set.of(
            "eq", "neq", "in", "contains", "gt", "gte", "lt", "lte", "is_null", "not_null"
    );

    private final JdbcTemplate db;
    private final AuthService auth;
    private final AuditService audit;
    private final DictionaryService dicts;
    private final DatasetService datasets;
    private final ObjectMapper mapper;

    AiQueryService(JdbcTemplate db, AuthService auth, AuditService audit, DictionaryService dicts,
                   DatasetService datasets, ObjectMapper mapper) {
        this.db = db;
        this.auth = auth;
        this.audit = audit;
        this.dicts = dicts;
        this.datasets = datasets;
        this.mapper = mapper;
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
        boolean showWorking = datasets.canSeeDrafts(roles);
        if (revId != null) {
            return db.queryForMap("""
                    SELECT * FROM catalog
                    WHERE workspace_id = ? AND dataset_id = ? AND id = ?
                      AND (? OR (NOT archived AND state = 'PUBLISHED'))
                    """, wid, did, revId, showWorking);
        }
        var rows = db.queryForList("""
                SELECT * FROM catalog
                WHERE workspace_id = ? AND dataset_id = ?
                  AND (? OR (NOT archived AND state = 'PUBLISHED'))
                ORDER BY (CASE WHEN state = 'PUBLISHED' THEN 1 ELSE 0 END) DESC, number DESC
                LIMIT 1
                """, wid, did, showWorking);
        if (rows.isEmpty()) throw new ApiError(404, "NOT_FOUND", "找不到该数据集或没有访问权限");
        return rows.get(0);
    }

    Map<String, Object> workspaceContext(Principal actor, long wid) {
        Set<String> roles = auth.requireWorkspaceMember(actor, wid);
        var ws = db.queryForMap("SELECT id, code, name, description FROM workspace WHERE id=?", wid);
        var options = dicts.getPublishedOptions(wid, List.of());
        var schemas = db.queryForList("""
                SELECT s.id, s.code, s.name, s.description,
                       (SELECT max(sv.version) FROM schema_version sv WHERE sv.schema_id=s.id AND sv.state='PUBLISHED') AS published_version
                FROM dataset_schema s WHERE s.workspace_id=? ORDER BY s.code
                """, wid);
        boolean canData = datasets.canSeeDrafts(roles) || roles.contains("reader");
        Map<String, Object> summary = new LinkedHashMap<>();
        if (canData) {
            boolean showWorking = datasets.canSeeDrafts(roles);
            var stat = db.queryForMap("""
                    SELECT count(*) AS total_datasets,
                           count(*) FILTER (WHERE dataset_kind='RAW') AS raw_datasets,
                           count(*) FILTER (WHERE dataset_kind='DERIVED') AS derived_datasets,
                           count(*) FILTER (WHERE dataset_kind='MASTER_DATA') AS master_datasets
                    FROM dataset d
                    WHERE d.workspace_id = ?
                      AND (? OR (NOT d.archived AND EXISTS (
                          SELECT 1 FROM revision r WHERE r.dataset_id=d.id AND r.state='PUBLISHED'
                      )))
                    """, wid, showWorking);
            summary.putAll(stat);
            summary.put("by_category", db.queryForList("""
                    SELECT coalesce(nullif(latest.category, ''), '未分类') AS category, count(*) AS count
                    FROM (
                        SELECT DISTINCT ON (c.dataset_id) c.category, c.archived, c.state
                        FROM catalog c WHERE c.workspace_id = ?
                        AND (? OR (NOT c.archived AND c.state = 'PUBLISHED'))
                        ORDER BY c.dataset_id, c.number DESC
                    ) latest
                    GROUP BY 1 ORDER BY 2 DESC, 1 ASC
                    """, wid, showWorking));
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
        out.put("version", "2.1.0");
        out.put("workspace", ws);
        out.put("roles", roles);
        out.put("dictionaries", options);
        out.put("master_domains", options.getOrDefault("master_domain", List.of()));
        out.put("schemas", schemas);
        out.put("datasets_summary", summary);
        out.put("query_grammar", queryGrammar);
        return out;
    }

    Map<String, Object> exploreCatalog(Principal actor, long wid, String q, String category, String tag,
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

    Map<String, Object> datasetProfile(Principal actor, long wid, long did, Long revId) {
        var card = resolveVisibleRevision(actor, wid, did, revId);
        long rid = ((Number) card.get("id")).longValue();
        var files = datasets.listManifest(rid, "", "", "");

        // Compute column profile over up to 2,000 structured rows
        var rawPayloads = db.queryForList("""
                SELECT dr.payload::text
                FROM data_row dr JOIN manifest_entry m ON m.asset_id = dr.asset_id
                WHERE m.revision_id = ?
                ORDER BY m.id, dr.ordinal
                LIMIT 2000
                """, String.class, rid);
        List<Map<String, Object>> sampleRows = new ArrayList<>();
        Map<String, Integer> nonNull = new LinkedHashMap<>();
        Map<String, Set<String>> distinct = new LinkedHashMap<>();
        for (int i = 0; i < rawPayloads.size(); i++) {
            try {
                Map<String, Object> row = mapper.readValue(rawPayloads.get(i), new TypeReference<>() {});
                if (sampleRows.size() < 5) sampleRows.add(row);
                for (var e : row.entrySet()) {
                    nonNull.putIfAbsent(e.getKey(), 0);
                    distinct.putIfAbsent(e.getKey(), new LinkedHashSet<>());
                    Object val = e.getValue();
                    if (val != null && !String.valueOf(val).isBlank()) {
                        nonNull.merge(e.getKey(), 1, Integer::sum);
                        if (distinct.get(e.getKey()).size() < 50) {
                            distinct.get(e.getKey()).add(String.valueOf(val));
                        }
                    }
                }
            } catch (Exception ignored) {}
        }
        int scanned = rawPayloads.size();
        List<Map<String, Object>> dataProfile = new ArrayList<>();
        for (var k : nonNull.keySet()) {
            int nn = nonNull.get(k);
            double nullRate = scanned == 0 ? 0.0 : Math.round(((scanned - nn) * 10000.0) / scanned) / 10000.0;
            var col = new LinkedHashMap<String, Object>();
            col.put("column", k);
            col.put("non_null", nn);
            col.put("null_rate", nullRate);
            col.put("distinct_count_sampled", distinct.get(k).size());
            col.put("sample_values", distinct.get(k).stream().limit(5).toList());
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
    Map<String, Object> queryRows(Principal actor, long wid, long did, Map<String, Object> body) {
        long t0 = System.nanoTime();
        Long revId = body.get("revision_id") instanceof Number n ? n.longValue() : null;
        var card = resolveVisibleRevision(actor, wid, did, revId);
        if (Boolean.TRUE.equals(card.get("archived"))) {
            throw new ApiError(409, "DATASET_ARCHIVED", "数据集已归档");
        }
        long rid = ((Number) card.get("id")).longValue();
        int limit = body.get("limit") instanceof Number n ? Math.max(1, Math.min(200, n.intValue())) : 20;
        int offset = body.get("offset") instanceof Number n ? Math.max(0, n.intValue()) : 0;

        StringBuilder where = new StringBuilder(" WHERE m.revision_id = ?");
        List<Object> params = new ArrayList<>();
        params.add(rid);

        String subset = Objects.toString(body.get("subset"), "").strip();
        if (!subset.isEmpty()) {
            where.append(" AND m.subset = ?");
            params.add(subset);
        }
        String split = Objects.toString(body.get("split"), "").strip();
        if (!split.isEmpty()) {
            where.append(" AND m.split = ?");
            params.add(split);
        }
        String assetId = Objects.toString(body.get("asset_id"), "").strip();
        if (!assetId.isEmpty()) {
            where.append(" AND m.asset_id = ?::uuid");
            params.add(assetId);
        }
        String search = Objects.toString(body.get("search"), "").strip();
        if (!search.isEmpty()) {
            where.append(" AND lower(dr.payload::text) LIKE ?");
            params.add("%" + search.toLowerCase(Locale.ROOT) + "%");
        }
        if (body.get("filters") instanceof List<?> filters) {
            for (Object fo : filters) {
                if (!(fo instanceof Map<?, ?> fm)) continue;
                String field = validateField(Objects.toString(fm.get("field"), ""));
                String op = Objects.toString(fm.get("op"), "eq").strip().toLowerCase(Locale.ROOT);
                check(VALID_OPS.contains(op), "不支持的过滤操作符：" + op);
                Object val = fm.get("value");
                switch (op) {
                    case "eq" -> {
                        where.append(" AND dr.payload->>? = ?");
                        params.add(field);
                        params.add(val == null ? "" : String.valueOf(val));
                    }
                    case "neq" -> {
                        where.append(" AND coalesce(dr.payload->>?, '') <> ?");
                        params.add(field);
                        params.add(val == null ? "" : String.valueOf(val));
                    }
                    case "contains" -> {
                        where.append(" AND lower(coalesce(dr.payload->>?, '')) LIKE ?");
                        params.add(field);
                        params.add("%" + (val == null ? "" : String.valueOf(val).toLowerCase(Locale.ROOT)) + "%");
                    }
                    case "in" -> {
                        check(val instanceof List<?> vl && !vl.isEmpty(), "in 操作符需要非空数组");
                        List<?> vl = (List<?>) val;
                        String placeholders = String.join(",", Collections.nCopies(vl.size(), "?"));
                        where.append(" AND dr.payload->>? IN (").append(placeholders).append(")");
                        params.add(field);
                        for (Object item : vl) params.add(String.valueOf(item));
                    }
                    case "gt", "gte", "lt", "lte" -> {
                        String sqlOp = switch (op) {
                            case "gt" -> ">";
                            case "gte" -> ">=";
                            case "lt" -> "<";
                            default -> "<=";
                        };
                        BigDecimal num;
                        try {
                            num = new BigDecimal(String.valueOf(val));
                        } catch (Exception ex) {
                            throw new ApiError(422, "VALIDATION_ERROR", "数值比较操作符需要合法数字：" + val);
                        }
                        where.append(" AND (dr.payload->>?) ~ '^-?[0-9]+(\\.[0-9]+)?$' AND (dr.payload->>?)::numeric ").append(sqlOp).append(" ?");
                        params.add(field);
                        params.add(field);
                        params.add(num);
                    }
                    case "is_null" -> {
                        where.append(" AND coalesce(dr.payload->>?, '') = ''");
                        params.add(field);
                    }
                    case "not_null" -> {
                        where.append(" AND coalesce(dr.payload->>?, '') <> ''");
                        params.add(field);
                    }
                }
            }
        }

        String fromSql = " FROM data_row dr JOIN manifest_entry m ON m.asset_id = dr.asset_id" + where;
        Long totalMatched = db.queryForObject("SELECT count(*)" + fromSql, Long.class, params.toArray());

        List<String> selectFields = new ArrayList<>();
        if (body.get("select") instanceof List<?> sel) {
            for (Object s : sel) {
                String sf = validateField(String.valueOf(s));
                selectFields.add(sf);
            }
        }

        String groupBy = Objects.toString(body.get("group_by"), "").strip();
        List<Map<String, Object>> groups = List.of();
        if (!groupBy.isEmpty()) {
            String gf = validateField(groupBy);
            String aggExpr = "count(*) AS value";
            String aggType = "count";
            String aggField = "";
            List<Object> grpParams = new ArrayList<>();
            grpParams.add(gf);
            if (body.get("agg") instanceof Map<?, ?> aggMap) {
                aggType = Objects.toString(aggMap.get("op"), "count").strip().toLowerCase(Locale.ROOT);
                aggField = Objects.toString(aggMap.get("field"), "").strip();
                if (!"count".equals(aggType)) {
                    check(Set.of("min", "max", "avg").contains(aggType), "不支持的聚合函数：" + aggType);
                    String af = validateField(aggField);
                    aggExpr = aggType + "(CASE WHEN (dr.payload->>?) ~ '^-?[0-9]+(\\.[0-9]+)?$' THEN (dr.payload->>?)::numeric ELSE NULL END) AS value";
                    grpParams.add(af);
                    grpParams.add(af);
                }
            }
            grpParams.addAll(params);
            grpParams.add(limit);
            String grpSql = "SELECT coalesce(dr.payload->>?, '(空)') AS group_key, count(*) AS row_count, " + aggExpr
                    + fromSql + " GROUP BY 1 ORDER BY row_count DESC, 1 ASC LIMIT ?";
            groups = db.queryForList(grpSql, grpParams.toArray());
        }

        List<Object> rowParams = new ArrayList<>(params);
        rowParams.add(limit);
        rowParams.add(offset);
        var rawRows = db.queryForList(
                "SELECT m.path, dr.ordinal, dr.payload::text AS payload" + fromSql + " ORDER BY m.id, dr.ordinal LIMIT ? OFFSET ?",
                rowParams.toArray());
        List<Map<String, Object>> rows = new ArrayList<>();
        Set<String> cols = new LinkedHashSet<>(selectFields);
        for (var r : rawRows) {
            try {
                Map<String, Object> parsed = mapper.readValue((String) r.get("payload"), new TypeReference<>() {});
                if (selectFields.isEmpty()) {
                    cols.addAll(parsed.keySet());
                    rows.add(parsed);
                } else {
                    Map<String, Object> proj = new LinkedHashMap<>();
                    for (String sf : selectFields) proj.put(sf, parsed.get(sf));
                    rows.add(proj);
                }
            } catch (Exception ignored) {}
        }

        long execMs = Math.max(0, (System.nanoTime() - t0) / 1_000_000L);
        audit.record(wid, did, rid, actor, "ai_query", "dataset", String.valueOf(did),
                null, "SUCCESS", "AI查询 matched=" + totalMatched + " returned=" + rows.size(),
                Map.of("exec_ms", execMs, "limit", limit));

        var out = new LinkedHashMap<String, Object>();
        out.put("dataset_id", did);
        out.put("revision_id", rid);
        out.put("version", "v" + card.get("number"));
        out.put("total_matched", totalMatched == null ? 0 : totalMatched);
        out.put("returned", rows.size());
        out.put("columns", new ArrayList<>(cols));
        out.put("rows", rows);
        out.put("groups", groups);
        out.put("execution_ms", execMs);
        return out;
    }

    Map<String, Object> getLineage(Principal actor, long wid, long did) {
        resolveVisibleRevision(actor, wid, did, null);
        return datasets.getDatasetLineage(wid, did);
    }
}
