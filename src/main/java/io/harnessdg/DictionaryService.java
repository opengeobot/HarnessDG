package io.harnessdg;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import static io.harnessdg.ApiError.check;

@Service
class DictionaryService {
    final JdbcTemplate db;
    final AuditService audit;
    final ObjectMapper mapper;

    DictionaryService(JdbcTemplate db, AuditService audit, ObjectMapper mapper) {
        this.db = db;
        this.audit = audit;
        this.mapper = mapper;
    }

    record ItemRow(String code, String label, String aliases, String parentCode, int sortOrder, String status, String description) {}
    record ValidationError(int line, String field, String code, String message) {}

    static List<ValidationError> validateItems(String structure, List<ItemRow> items, Set<String> protectedPublishedCodes) {
        List<ValidationError> errors = new ArrayList<>();
        Map<String, ItemRow> byCode = new LinkedHashMap<>();
        int line = 1;
        for (ItemRow item : items) {
            line++;
            String code = item.code() == null ? "" : item.code().strip();
            String label = item.label() == null ? "" : item.label().strip();
            String parent = item.parentCode() == null ? "" : item.parentCode().strip();
            String status = item.status() == null || item.status().isBlank() ? "ACTIVE" : item.status().strip().toUpperCase(Locale.ROOT);
            if (!code.matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,63}")) {
                errors.add(new ValidationError(line, "code", code, "代码格式无效（字母/数字开头，允许 _ . -，最长 64）"));
            }
            if (label.isEmpty() || label.length() > 100) {
                errors.add(new ValidationError(line, "label", code, "显示名称必填且不超过 100 字符"));
            }
            if (!Set.of("ACTIVE", "DISABLED").contains(status)) {
                errors.add(new ValidationError(line, "status", code, "状态仅允许 ACTIVE 或 DISABLED"));
            }
            if (byCode.containsKey(code)) {
                errors.add(new ValidationError(line, "code", code, "字典内代码重复：" + code));
            } else if (!code.isEmpty()) {
                byCode.put(code, new ItemRow(code, label,
                        item.aliases() == null ? "" : item.aliases().strip(),
                        parent, item.sortOrder(), status,
                        item.description() == null ? "" : item.description().strip()));
            }
        }
        // Published referenced codes cannot be deleted
        for (String reqCode : protectedPublishedCodes) {
            if (!byCode.containsKey(reqCode)) {
                errors.add(new ValidationError(0, "code", reqCode, "已发布且被引用的代码禁止删除：" + reqCode + "（可设为 DISABLED 停用）"));
            }
        }
        if ("TREE".equals(structure)) {
            int rowNum = 1;
            for (ItemRow item : byCode.values()) {
                rowNum++;
                if (!item.parentCode().isEmpty()) {
                    if (item.parentCode().equals(item.code())) {
                        errors.add(new ValidationError(rowNum, "parent_code", item.code(), "父项不能指向自身"));
                    } else if (!byCode.containsKey(item.parentCode())) {
                        errors.add(new ValidationError(rowNum, "parent_code", item.code(), "父项不存在：" + item.parentCode()));
                    } else if ("ACTIVE".equals(item.status()) && "DISABLED".equals(byCode.get(item.parentCode()).status())) {
                        errors.add(new ValidationError(rowNum, "status", item.code(), "停用父项 " + item.parentCode() + " 前须先处理有效子项 " + item.code()));
                    }
                }
            }
            // Cycle detection
            for (String start : byCode.keySet()) {
                Set<String> visited = new HashSet<>();
                String cur = start;
                while (cur != null && !cur.isEmpty() && byCode.containsKey(cur)) {
                    if (!visited.add(cur)) {
                        errors.add(new ValidationError(0, "parent_code", start, "检测到循环父子关系：" + start));
                        break;
                    }
                    cur = byCode.get(cur).parentCode();
                }
            }
        }
        return errors;
    }

    static List<Map<String, Object>> diffItems(List<Map<String, Object>> baseItems, List<Map<String, Object>> draftItems) {
        Map<String, Map<String, Object>> base = new LinkedHashMap<>();
        for (var b : baseItems) base.put((String) b.get("code"), b);
        List<Map<String, Object>> out = new ArrayList<>();
        for (var d : draftItems) {
            String code = (String) d.get("code");
            var row = new LinkedHashMap<>(d);
            if (!base.containsKey(code)) {
                row.put("change", "新增代码");
                row.put("change_type", "ADDED");
            } else {
                var b = base.get(code);
                String oldStatus = (String) b.get("status");
                String newStatus = (String) d.get("status");
                String oldLabel = (String) b.get("label");
                String newLabel = (String) d.get("label");
                if ("ACTIVE".equals(oldStatus) && "DISABLED".equals(newStatus)) {
                    row.put("change", "停止新增");
                    row.put("change_type", "DISABLED");
                } else if (!Objects.equals(oldLabel, newLabel)) {
                    row.put("change", "原名「" + oldLabel + "」");
                    row.put("change_type", "RENAMED");
                } else {
                    row.put("change", "沿用");
                    row.put("change_type", "UNCHANGED");
                }
            }
            out.add(row);
        }
        return out;
    }

    static List<ItemRow> parseItemsCsv(InputStream in) throws IOException {
        List<String> lines = new ArrayList<>();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                lines.add(line);
            }
        }
        if (lines.isEmpty()) throw new ApiError(422, "VALIDATION_ERROR", "CSV 文件为空");
        String headerLine = lines.get(0);
        if (headerLine.startsWith("\uFEFF")) headerLine = headerLine.substring(1);
        List<String> headers = splitCsvLine(headerLine);
        Map<String, Integer> idx = new HashMap<>();
        for (int i = 0; i < headers.size(); i++) {
            idx.put(headers.get(i).strip().toLowerCase(Locale.ROOT), i);
        }
        check(idx.containsKey("code") && idx.containsKey("label"), "CSV 表头至少需要包含 code 与 label 列");
        List<ItemRow> result = new ArrayList<>();
        for (int i = 1; i < lines.size(); i++) {
            String raw = lines.get(i);
            if (raw.isBlank()) continue;
            List<String> cols = splitCsvLine(raw);
            String code = getCol(cols, idx, "code");
            String label = getCol(cols, idx, "label");
            String aliases = getCol(cols, idx, "aliases");
            String parent = getCol(cols, idx, "parent_code");
            String sortStr = getCol(cols, idx, "sort_order");
            int sort = i * 10;
            if (!sortStr.isBlank()) {
                try {
                    sort = Integer.parseInt(sortStr.strip());
                } catch (NumberFormatException ignored) {
                    sort = i * 10;
                }
            }
            String status = getCol(cols, idx, "status");
            String desc = getCol(cols, idx, "description");
            result.add(new ItemRow(code, label, aliases, parent, sort, status.isBlank() ? "ACTIVE" : status, desc));
        }
        return result;
    }

    private static String getCol(List<String> cols, Map<String, Integer> idx, String name) {
        Integer i = idx.get(name);
        return (i == null || i >= cols.size()) ? "" : cols.get(i);
    }

    static List<String> splitCsvLine(String line) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inQuote = false;
        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (inQuote) {
                if (ch == '"') {
                    if (i + 1 < line.length() && line.charAt(i + 1) == '"') {
                        cur.append('"');
                        i++;
                    } else {
                        inQuote = false;
                    }
                } else {
                    cur.append(ch);
                }
            } else if (ch == '"') {
                inQuote = true;
            } else if (ch == ',') {
                out.add(cur.toString());
                cur.setLength(0);
            } else {
                cur.append(ch);
            }
        }
        out.add(cur.toString());
        return out;
    }

    static String csvEscape(String value) {
        String s = value == null ? "" : value;
        if (s.contains(",") || s.contains("\"") || s.contains("\n") || s.contains("\r")) {
            return "\"" + s.replace("\"", "\"\"") + "\"";
        }
        return s;
    }

    @Transactional
    Map<String, Object> createDictionary(long wid, Principal actor, Map<String, String> body) {
        String code = Card.clean(body.get("code"), 64);
        String name = Card.clean(body.get("name"), 100);
        String category = Card.clean(body.getOrDefault("category", "业务"), 64);
        String desc = Card.clean(body.get("description"), 1000);
        String structure = Card.clean(body.getOrDefault("structure", "FLAT"), 10).toUpperCase(Locale.ROOT);
        check(code.matches("[a-z0-9][a-z0-9_-]{1,63}"), "字典编码需为小写字母或数字开头，允许 _ -，长度 2–64");
        check(!name.isEmpty(), "请输入字典名称");
        check(Set.of("FLAT", "TREE").contains(structure), "结构仅支持 FLAT 或 TREE");

        long dictId = db.queryForObject("""
                INSERT INTO dictionary(workspace_id, code, name, category, description, structure, owner_id)
                VALUES (?,?,?,?,?,?,?) RETURNING id
                """, Long.class, wid, code, name, category.isEmpty() ? "业务" : category, desc, structure, actor.userId());
        long verId = db.queryForObject("""
                INSERT INTO dict_version(dictionary_id, version, state, note) VALUES (?, 1, 'DRAFT', '初始草稿') RETURNING id
                """, Long.class, dictId);
        audit.record(wid, null, null, actor, "dict_create", "dictionary", String.valueOf(dictId),
                null, "SUCCESS", code + " · " + name, Map.of("version_id", verId));
        return Map.of("id", dictId, "code", code, "draft_version_id", verId);
    }

    @Transactional
    Map<String, Object> createDraftVersion(long wid, long dictId, Integer fromVersion, Principal actor) {
        var dict = db.queryForMap("SELECT * FROM dictionary WHERE id=? AND workspace_id=? FOR UPDATE", dictId, wid);
        Integer existingDraft = db.queryForObject(
                "SELECT count(*) FROM dict_version WHERE dictionary_id=? AND state='DRAFT'", Integer.class, dictId);
        if (existingDraft != null && existingDraft > 0) {
            throw new ApiError(409, "CONFLICT", "当前字典已存在草稿版本，请直接编辑该草稿");
        }
        Integer maxVer = db.queryForObject("SELECT coalesce(max(version),0) FROM dict_version WHERE dictionary_id=?", Integer.class, dictId);
        int nextVer = (maxVer == null ? 0 : maxVer) + 1;
        Long srcVerId = null;
        if (fromVersion != null) {
            srcVerId = db.queryForObject(
                    "SELECT id FROM dict_version WHERE dictionary_id=? AND version=?", Long.class, dictId, fromVersion);
        } else {
            var pubs = db.queryForList(
                    "SELECT id FROM dict_version WHERE dictionary_id=? AND state='PUBLISHED' ORDER BY version DESC LIMIT 1",
                    Long.class, dictId);
            if (!pubs.isEmpty()) srcVerId = pubs.get(0);
        }
        String note = fromVersion != null ? "从 v" + fromVersion + " 复制回退草稿" : "从最新生效版派生";
        long newVerId = db.queryForObject("""
                INSERT INTO dict_version(dictionary_id, version, state, note) VALUES (?,?, 'DRAFT', ?) RETURNING id
                """, Long.class, dictId, nextVer, note);
        if (srcVerId != null) {
            db.update("""
                    INSERT INTO dict_item(dict_version_id, code, label, aliases, parent_code, sort_order, status, description)
                    SELECT ?, code, label, aliases, parent_code, sort_order, status, description
                    FROM dict_item WHERE dict_version_id = ?
                    """, newVerId, srcVerId);
        }
        audit.record(wid, null, null, actor, "dict_fork", "dictionary", String.valueOf(dictId),
                null, "SUCCESS", dict.get("code") + " v" + nextVer + " (" + note + ")", Map.of("version_id", newVerId));
        return Map.of("id", newVerId, "version", nextVer, "state", "DRAFT");
    }

    Set<String> publishedCodes(long dictId) {
        var list = db.queryForList("""
                SELECT DISTINCT i.code FROM dict_item i
                JOIN dict_version v ON v.id = i.dict_version_id
                WHERE v.dictionary_id = ? AND v.state = 'PUBLISHED'
                """, String.class, dictId);
        return new LinkedHashSet<>(list);
    }

    @Transactional
    Map<String, Object> replaceItems(long wid, long dictId, long versionId, List<ItemRow> items, Principal actor, boolean dryRun) {
        var ver = db.queryForMap("""
                SELECT v.*, d.structure, d.code AS dict_code, d.workspace_id
                FROM dict_version v JOIN dictionary d ON d.id = v.dictionary_id
                WHERE v.id=? AND d.id=? AND d.workspace_id=? FOR UPDATE OF v
                """, versionId, dictId, wid);
        if (!"DRAFT".equals(ver.get("state"))) {
            throw new ApiError(409, "CONFLICT", "仅草稿状态的字典版本可编辑");
        }
        var errors = validateItems((String) ver.get("structure"), items, publishedCodes(dictId));
        var prevPubs = db.queryForList("""
                SELECT id FROM dict_version WHERE dictionary_id=? AND state='PUBLISHED' ORDER BY version DESC LIMIT 1
                """, Long.class, dictId);
        List<Map<String, Object>> baseItems = prevPubs.isEmpty() ? List.of() :
                db.queryForList("SELECT code, label, aliases, parent_code, sort_order, status, description FROM dict_item WHERE dict_version_id=? ORDER BY sort_order, code", prevPubs.get(0));
        List<Map<String, Object>> previewRows = items.stream().map(i -> {
            var m = new LinkedHashMap<String, Object>();
            m.put("code", i.code() == null ? "" : i.code().strip());
            m.put("label", i.label() == null ? "" : i.label().strip());
            m.put("aliases", i.aliases() == null ? "" : i.aliases().strip());
            m.put("parent_code", i.parentCode() == null ? "" : i.parentCode().strip());
            m.put("sort_order", i.sortOrder());
            m.put("status", i.status() == null || i.status().isBlank() ? "ACTIVE" : i.status().strip().toUpperCase(Locale.ROOT));
            m.put("description", i.description() == null ? "" : i.description().strip());
            return (Map<String, Object>) m;
        }).toList();
        var diff = diffItems(baseItems, previewRows);
        if (!errors.isEmpty() || dryRun) {
            var out = new LinkedHashMap<String, Object>();
            out.put("ok", errors.isEmpty());
            out.put("dry_run", dryRun);
            out.put("errors", errors);
            out.put("preview", diff);
            if (!errors.isEmpty() && !dryRun) {
                throw new ApiError(422, "DICT_VALIDATION_FAILED",
                        "字典校验未通过（共 " + errors.size() + " 处错误），整批未生效",
                        false, Map.of("errors", errors));
            }
            return out;
        }
        db.update("DELETE FROM dict_item WHERE dict_version_id=?", versionId);
        for (var i : previewRows) {
            db.update("""
                    INSERT INTO dict_item(dict_version_id, code, label, aliases, parent_code, sort_order, status, description)
                    VALUES (?,?,?,?,?,?,?,?)
                    """, versionId, i.get("code"), i.get("label"), i.get("aliases"),
                    i.get("parent_code"), i.get("sort_order"), i.get("status"), i.get("description"));
        }
        db.update("UPDATE dict_version SET updated_at=now() WHERE id=?", versionId);
        audit.record(wid, null, null, actor, "dict_items_save", "dict_version", String.valueOf(versionId),
                null, "SUCCESS", ver.get("dict_code") + " v" + ver.get("version") + " · " + previewRows.size() + " 项", Map.of());
        return Map.of("ok", true, "count", previewRows.size(), "preview", diff);
    }

    Map<String, Object> impact(long wid, long dictId, long versionId) {
        var ver = db.queryForMap("""
                SELECT v.*, d.code AS dict_code, d.name AS dict_name, d.workspace_id
                FROM dict_version v JOIN dictionary d ON d.id = v.dictionary_id
                WHERE v.id=? AND d.id=? AND d.workspace_id=?
                """, versionId, dictId, wid);
        var draftItems = db.queryForList("""
                SELECT code, label, aliases, parent_code, sort_order, status, description
                FROM dict_item WHERE dict_version_id=? ORDER BY sort_order, code
                """, versionId);
        var prevPubs = db.queryForList("""
                SELECT id, version FROM dict_version WHERE dictionary_id=? AND state='PUBLISHED' AND version < ?
                ORDER BY version DESC LIMIT 1
                """, dictId, ver.get("version"));
        Integer baseVer = prevPubs.isEmpty() ? null : (Integer) prevPubs.get(0).get("version");
        List<Map<String, Object>> baseItems = prevPubs.isEmpty() ? List.of() :
                db.queryForList("SELECT code, label, aliases, parent_code, sort_order, status, description FROM dict_item WHERE dict_version_id=? ORDER BY sort_order, code", prevPubs.get(0).get("id"));
        var diff = diffItems(baseItems, draftItems);
        List<String> newlyDisabled = diff.stream()
                .filter(d -> "DISABLED".equals(d.get("change_type")))
                .map(d -> (String) d.get("code"))
                .toList();

        // Referencing fields, schemas, datasets, revisions, active uploads
        var refFields = db.queryForList("SELECT id, code, name FROM field_def WHERE workspace_id=? AND dictionary_id=?", wid, dictId);
        var refSchemas = db.queryForList("""
                SELECT DISTINCT s.id, s.code, s.name, sv.version
                FROM schema_field sf
                JOIN field_def f ON f.id = sf.field_id
                JOIN schema_version sv ON sv.id = sf.schema_version_id
                JOIN dataset_schema s ON s.id = sv.schema_id
                WHERE f.dictionary_id = ?
                """, dictId);
        String dictCode = (String) ver.get("dict_code");
        int affectedDatasets = Optional.ofNullable(db.queryForObject("""
                SELECT count(DISTINCT r.dataset_id) FROM revision r
                JOIN dataset d ON d.id = r.dataset_id
                WHERE d.workspace_id = ? AND r.spec_snapshot::text LIKE ?
                """, Integer.class, wid, "%\"" + dictCode + "\"%")).orElse(0);
        int affectedRevisions = Optional.ofNullable(db.queryForObject("""
                SELECT count(*) FROM revision r
                JOIN dataset d ON d.id = r.dataset_id
                WHERE d.workspace_id = ? AND r.spec_snapshot::text LIKE ?
                """, Integer.class, wid, "%\"" + dictCode + "\"%")).orElse(0);
        int activeTasks = Optional.ofNullable(db.queryForObject("""
                SELECT count(*) FROM upload_task t
                JOIN revision r ON r.id = t.revision_id
                WHERE t.workspace_id = ? AND r.spec_snapshot::text LIKE ?
                  AND t.state IN ('PREFLIGHT','PENDING_CONFIRM','TRANSFERRING','PAUSED','UPLOADED','VERIFYING','INGESTING')
                """, Integer.class, wid, "%\"" + dictCode + "\"%")).orElse(0);

        // Count exact records referencing newly disabled codes (stats only — never leaks sample values to dict_admin)
        int affectedRecords = 0;
        Map<String, Integer> disabledCodeCounts = new LinkedHashMap<>();
        if (!newlyDisabled.isEmpty() && !refFields.isEmpty()) {
            for (String code : newlyDisabled) {
                int codeCount = 0;
                for (var f : refFields) {
                    String fCode = (String) f.get("code");
                    Integer c = db.queryForObject("""
                            SELECT count(*) FROM data_row dr
                            JOIN manifest_entry me ON me.asset_id = dr.asset_id
                            JOIN revision r ON r.id = me.revision_id
                            JOIN dataset d ON d.id = r.dataset_id
                            WHERE d.workspace_id = ? AND r.state IN ('DRAFT','REVIEW','PUBLISHED')
                              AND dr.payload->>? = ?
                            """, Integer.class, wid, fCode, code);
                    codeCount += (c == null ? 0 : c);
                }
                disabledCodeCounts.put(code, codeCount);
                affectedRecords += codeCount;
            }
        }
        var out = new LinkedHashMap<String, Object>();
        out.put("dictionary_id", dictId);
        out.put("dict_code", dictCode);
        out.put("dict_name", ver.get("dict_name"));
        out.put("version", ver.get("version"));
        out.put("base_version", baseVer);
        out.put("state", ver.get("state"));
        out.put("items", diff);
        out.put("newly_disabled_codes", newlyDisabled);
        out.put("disabled_code_counts", disabledCodeCounts);
        out.put("referencing_fields", refFields);
        out.put("referencing_schemas", refSchemas);
        out.put("affected_datasets", affectedDatasets);
        out.put("affected_revisions", affectedRevisions);
        out.put("active_upload_tasks", activeTasks);
        out.put("affected_records", affectedRecords);
        return out;
    }

    @Transactional
    Map<String, Object> publish(long wid, long dictId, long versionId, String note, Principal actor) {
        var ver = db.queryForMap("""
                SELECT v.*, d.structure, d.code AS dict_code
                FROM dict_version v JOIN dictionary d ON d.id = v.dictionary_id
                WHERE v.id=? AND d.id=? AND d.workspace_id=? FOR UPDATE OF v
                """, versionId, dictId, wid);
        if (!"DRAFT".equals(ver.get("state"))) {
            throw new ApiError(409, "CONFLICT", "仅草稿版本可发布");
        }
        var rawItems = db.queryForList("""
                SELECT code, label, aliases, parent_code, sort_order, status, description
                FROM dict_item WHERE dict_version_id=? ORDER BY sort_order, code
                """, versionId);
        check(!rawItems.isEmpty(), "字典至少包含一个条目才可发布");
        List<ItemRow> items = rawItems.stream().map(m -> new ItemRow(
                (String) m.get("code"), (String) m.get("label"), (String) m.get("aliases"),
                (String) m.get("parent_code"), ((Number) m.get("sort_order")).intValue(),
                (String) m.get("status"), (String) m.get("description")
        )).toList();
        var errors = validateItems((String) ver.get("structure"), items, publishedCodes(dictId));
        if (!errors.isEmpty()) {
            throw new ApiError(422, "DICT_VALIDATION_FAILED", "发布前检查未通过", false, Map.of("errors", errors));
        }
        db.update("""
                UPDATE dict_version SET state='PUBLISHED', note=?, published_by=?, published_at=now(), updated_at=now()
                WHERE id=?
                """, note == null ? "" : note.strip(), actor.userId(), versionId);
        audit.record(wid, null, null, actor, "dict_publish", "dict_version", String.valueOf(versionId),
                null, "SUCCESS", ver.get("dict_code") + " v" + ver.get("version") + (note == null || note.isBlank() ? "" : " · " + note), Map.of());
        return Map.of("ok", true, "version_id", versionId, "state", "PUBLISHED");
    }

    Map<String, Object> buildSpecSnapshot(long schemaVersionId) {
        var sv = db.queryForMap("""
                SELECT sv.*, s.code AS schema_code, s.name AS schema_name, s.allowed_modalities,
                       s.sample_id_field, s.media_ref_field, s.allow_duplicate_files, s.workspace_id
                FROM schema_version sv JOIN dataset_schema s ON s.id = sv.schema_id
                WHERE sv.id = ?
                """, schemaVersionId);
        var fields = db.queryForList("""
                SELECT f.id AS field_id, f.code, f.name, f.data_type, f.precision_scale, f.unit,
                       (f.required OR sf.required) AS required, sf.unique_in_subset,
                       f.min_value, f.max_value, f.description, f.example,
                       sf.dict_version_id, d.code AS dict_code, d.name AS dict_name, dv.version AS dict_version
                FROM schema_field sf
                JOIN field_def f ON f.id = sf.field_id
                LEFT JOIN dict_version dv ON dv.id = sf.dict_version_id
                LEFT JOIN dictionary d ON d.id = dv.dictionary_id
                WHERE sf.schema_version_id = ?
                ORDER BY sf.sort_order, f.code
                """, schemaVersionId);
        Map<String, Object> dictionaries = new LinkedHashMap<>();
        for (var f : fields) {
            Long dvId = (Long) f.get("dict_version_id");
            if (dvId != null) {
                String dCode = (String) f.get("dict_code");
                var items = db.queryForList("""
                        SELECT code, label, aliases, parent_code, status
                        FROM dict_item WHERE dict_version_id = ? ORDER BY sort_order, code
                        """, dvId);
                var dSnap = new LinkedHashMap<String, Object>();
                dSnap.put("dict_version_id", dvId);
                dSnap.put("code", dCode);
                dSnap.put("name", f.get("dict_name"));
                dSnap.put("version", f.get("dict_version"));
                dSnap.put("items", items);
                dictionaries.put(dCode, dSnap);
            }
        }
        var snap = new LinkedHashMap<String, Object>();
        snap.put("schema_id", sv.get("schema_id"));
        snap.put("schema_version_id", schemaVersionId);
        snap.put("schema_code", sv.get("schema_code"));
        snap.put("schema_name", sv.get("schema_name"));
        snap.put("schema_version", sv.get("version"));
        snap.put("allowed_modalities", sv.get("allowed_modalities"));
        snap.put("sample_id_field", sv.get("sample_id_field"));
        snap.put("media_ref_field", sv.get("media_ref_field"));
        snap.put("allow_duplicate_files", sv.get("allow_duplicate_files"));
        snap.put("fields", fields);
        snap.put("dictionaries", dictionaries);
        return snap;
    }

    String digestSnapshot(Map<String, Object> snapshot) {
        try {
            String json = mapper.writeValueAsString(snapshot);
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(json.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
