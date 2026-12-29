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

    static final List<String> BUILTIN_OPTION_CODES = List.of(
            "ds_modality", "ds_category", "ds_task", "ds_source",
            "ds_license", "ds_tag", "ds_kind", "master_domain"
    );

    Map<String, List<Map<String, Object>>> getPublishedOptions(long wid, List<String> requestedCodes) {
        Set<String> codeSet = new LinkedHashSet<>(BUILTIN_OPTION_CODES);
        if (requestedCodes != null) {
            for (String c : requestedCodes) {
                if (c != null && !c.isBlank()) codeSet.add(c.strip());
            }
        }
        Map<String, List<Map<String, Object>>> out = new LinkedHashMap<>();
        for (String code : codeSet) {
            var rows = db.queryForList("""
                    SELECT i.code, i.label, i.aliases, i.description, i.sort_order
                    FROM dictionary d
                    JOIN dict_version v ON v.id = (
                        SELECT id FROM dict_version
                        WHERE dictionary_id = d.id AND state = 'PUBLISHED'
                        ORDER BY version DESC LIMIT 1
                    )
                    JOIN dict_item i ON i.dict_version_id = v.id
                    WHERE d.workspace_id = ? AND d.code = ? AND i.status = 'ACTIVE'
                    ORDER BY i.sort_order, i.code
                    """, wid, code);
            out.put(code, rows);
        }
        return out;
    }

    @Transactional
    void seedDefaultDictionaries(long wid, Long ownerId) {
        record SeedItem(String code, String label, int order, String desc) {}
        record SeedDict(String code, String name, String desc, List<SeedItem> items) {}
        List<SeedDict> seeds = List.of(
                new SeedDict("ds_modality", "数据模态", "控制数据集创建与筛选的主要模态下拉选项", List.of(
                        new SeedItem("表格", "表格", 10, "CSV / JSON / JSONL 结构化表数据"),
                        new SeedItem("图像", "图像", 20, "影像与显微图像数据"),
                        new SeedItem("文本", "文本", 30, "文献、报告与记录文本"),
                        new SeedItem("音频", "音频", 40, "声学与波形音频数据"),
                        new SeedItem("视频", "视频", 50, "实验与监测视频流"),
                        new SeedItem("多模态", "多模态", 60, "跨模态联合数据集"),
                        new SeedItem("光谱/遥感", "光谱/遥感", 70, "高光谱、遥感与波谱数据"),
                        new SeedItem("生物/组学", "生物/组学", 80, "基因、蛋白与临床组学数据"),
                        new SeedItem("点云/空间", "点云/空间", 90, "三维点云与空间矢量数据"),
                        new SeedItem("其他", "其他", 100, "其他科学数据模态")
                )),
                new SeedDict("ds_category", "数据分类", "控制数据集目录分类与筛选下拉选项", List.of(
                        new SeedItem("基础观测", "基础观测", 10, "原始台站与传感器观测数据"),
                        new SeedItem("实验记录", "实验记录", 20, "湿实验或台架实验记录"),
                        new SeedItem("遥感影像", "遥感影像", 30, "卫星与无人机遥感数据"),
                        new SeedItem("生命科学", "生命科学", 40, "生物医学与分子科学数据"),
                        new SeedItem("临床受试者", "临床受试者", 50, "临床队列与受试者记录"),
                        new SeedItem("设备监测", "设备监测", 60, "科研仪器与设备运行遥测"),
                        new SeedItem("仿真合成", "仿真合成", 70, "物理模拟与合成基准数据"),
                        new SeedItem("基准评测", "基准评测", 80, "AI 模型评测基准集"),
                        new SeedItem("主题主数据", "主题主数据", 90, "跨数据集融合生成的黄金主数据")
                )),
                new SeedDict("ds_task", "研究任务", "控制数据集研究任务下拉选项", List.of(
                        new SeedItem("地物分类", "地物分类", 10, "遥感或地表分类任务"),
                        new SeedItem("回归预测", "回归预测", 20, "连续物理量预测任务"),
                        new SeedItem("目标检测", "目标检测", 30, "定位与检测任务"),
                        new SeedItem("语义分割", "语义分割", 40, "像素级或体素级分割"),
                        new SeedItem("多模态对齐", "多模态对齐", 50, "跨模态表征与对齐"),
                        new SeedItem("实体主数据融合", "实体主数据融合", 60, "多源实体对齐与黄金主数据构建"),
                        new SeedItem("时序预测", "时序预测", 70, "观测序列预测与重构"),
                        new SeedItem("科学问答与检索", "科学问答与检索", 80, "面向科学文献与数据的 RAG 检索"),
                        new SeedItem("异常检测", "异常检测", 90, "仪器故障或离群观测检测"),
                        new SeedItem("其他", "其他", 100, "其他研究任务")
                )),
                new SeedDict("ds_source", "数据来源", "控制数据集来源下拉选项", List.of(
                        new SeedItem("实验室仪器采集", "实验室仪器采集", 10, "本机构实验室原始采集"),
                        new SeedItem("合作科研机构共享", "合作科研机构共享", 20, "合作单位授权共享"),
                        new SeedItem("公开科研库整理", "公开科研库整理", 30, "公开科学数据集清洗整理"),
                        new SeedItem("历史系统迁移", "历史系统迁移", 40, "存量业务系统迁移归档"),
                        new SeedItem("本地仿真合成", "本地仿真合成", 50, "本地脚本或物理仿真生成"),
                        new SeedItem("AI治理派生", "AI治理派生", 60, "由平台 AI 数据治理任务生成")
                )),
                new SeedDict("ds_license", "授权协议", "控制数据集授权条件与使用范围下拉选项", List.of(
                        new SeedItem("仅限内部科研", "仅限内部科研", 10, "仅限工作区授权成员科研使用"),
                        new SeedItem("CC-BY-4.0", "CC-BY-4.0", 20, "署名 4.0 国际许可协议"),
                        new SeedItem("CC0-1.0", "CC0-1.0", 30, "公共领域贡献声明"),
                        new SeedItem("MIT", "MIT", 40, "MIT 开源许可协议"),
                        new SeedItem("Apache-2.0", "Apache-2.0", 50, "Apache 2.0 许可协议"),
                        new SeedItem("受控审批使用", "受控审批使用", 60, "需单独审批并签署使用协议")
                )),
                new SeedDict("ds_tag", "数据标签", "控制数据集快捷打标签多选候选字典", List.of(
                        new SeedItem("高质量基准", "高质量基准", 10, "已通过人工与自动质检的基准集"),
                        new SeedItem("需脱敏", "需脱敏", 20, "含敏感信息，使用前需脱敏处理"),
                        new SeedItem("含时空坐标", "含时空坐标", 30, "记录包含时间戳或空间经纬度"),
                        new SeedItem("多源融合", "多源融合", 40, "由多个来源数据集融合构建"),
                        new SeedItem("AI治理产物", "AI治理产物", 50, "经 AI 治理流水线清洗或生成"),
                        new SeedItem("主题主数据", "主题主数据", 60, "面向核心实体的主题主数据集"),
                        new SeedItem("持续更新", "持续更新", 70, "持续采集与迭代的版本化数据集"),
                        new SeedItem("已校准", "已校准", 80, "完成仪器标定或标准编码映射")
                )),
                new SeedDict("ds_kind", "数据集形态", "区分原始数据、AI治理派生数据与主题主数据", List.of(
                        new SeedItem("RAW", "原始数据集", 10, "直接采集或导入的原始数据集"),
                        new SeedItem("DERIVED", "AI治理派生数据集", 20, "经 AI 治理流水线加工生成的新数据集"),
                        new SeedItem("MASTER_DATA", "主题主数据集", 30, "按核心实体融合构建的主题主数据集")
                )),
                new SeedDict("master_domain", "主数据主题域", "定义主题主数据集所属实体域，支持持续扩展", List.of(
                        new SeedItem("subject", "受试者主数据", 10, "以受试者唯一标识为核心的主数据集"),
                        new SeedItem("device", "设备主数据", 20, "以设备/仪器标识为核心的主数据集"),
                        new SeedItem("specimen", "样本/标本主数据", 30, "以标本或样本编号为核心的主数据集"),
                        new SeedItem("site", "观测站点主数据", 40, "以台站/采样点为核心的主数据集"),
                        new SeedItem("experiment", "实验批次主数据", 50, "以实验批次为主线的主数据集")
                ))
        );
        for (var sd : seeds) {
            db.update("""
                    INSERT INTO dictionary(workspace_id, code, name, category, description, structure, owner_id)
                    VALUES (?, ?, ?, '系统内置', ?, 'FLAT', ?)
                    ON CONFLICT (workspace_id, code) DO NOTHING
                    """, wid, sd.code(), sd.name(), sd.desc(), ownerId);
            Long dId = db.queryForObject("SELECT id FROM dictionary WHERE workspace_id=? AND code=?", Long.class, wid, sd.code());
            Integer vCnt = db.queryForObject("SELECT count(*) FROM dict_version WHERE dictionary_id=?", Integer.class, dId);
            if (vCnt == null || vCnt == 0) {
                Long vId = db.queryForObject("""
                        INSERT INTO dict_version(dictionary_id, version, state, note, published_by, published_at)
                        VALUES (?, 1, 'PUBLISHED', 'V2.1 系统预置', ?, now()) RETURNING id
                        """, Long.class, dId, ownerId);
                for (var it : sd.items()) {
                    db.update("""
                            INSERT INTO dict_item(dict_version_id, code, label, sort_order, status, description)
                            VALUES (?,?,?,?, 'ACTIVE', ?)
                            """, vId, it.code(), it.label(), it.order(), it.desc());
                }
            }
        }
    }
}
