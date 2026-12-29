package io.harnessdg;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.*;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import static io.harnessdg.ApiError.check;

@RestController
@RequestMapping("/api/v2/workspaces/{wid}")
class DictionaryController {
    private final AuthService auth;
    private final DictionaryService dicts;
    private final JdbcTemplate db;
    private final AuditService audit;
    private final ObjectMapper mapper;

    DictionaryController(AuthService auth, DictionaryService dicts, JdbcTemplate db, AuditService audit, ObjectMapper mapper) {
        this.auth = auth;
        this.dicts = dicts;
        this.db = db;
        this.audit = audit;
        this.mapper = mapper;
    }

    @GetMapping("/dictionaries/options")
    Map<String, List<Map<String, Object>>> dictionaryOptions(@RequestAttribute(Principal.ATTR) Principal principal,
                                                             @PathVariable long wid,
                                                             @RequestParam(defaultValue = "") String codes) {
        auth.requireWorkspaceMember(principal, wid);
        List<String> requested = codes.isBlank() ? List.of() : Arrays.asList(codes.split(","));
        return dicts.getPublishedOptions(wid, requested);
    }

    @GetMapping("/dictionaries")
    List<Map<String, Object>> listDictionaries(@RequestAttribute(Principal.ATTR) Principal principal,
                                               @PathVariable long wid,
                                               @RequestParam(defaultValue = "") String q,
                                               @RequestParam(defaultValue = "") String category) {
        auth.requireWorkspaceMember(principal, wid);
        String kw = "%" + q.strip().toLowerCase(Locale.ROOT) + "%";
        return db.queryForList("""
                SELECT d.*,
                       u.display_name AS owner_name,
                       (SELECT max(v.version) FROM dict_version v WHERE v.dictionary_id=d.id AND v.state='PUBLISHED') AS published_version,
                       (SELECT v.version FROM dict_version v WHERE v.dictionary_id=d.id AND v.state='DRAFT' LIMIT 1) AS draft_version,
                       (SELECT v.id FROM dict_version v WHERE v.dictionary_id=d.id AND v.state='DRAFT' LIMIT 1) AS draft_version_id,
                       (SELECT count(*) FROM field_def f WHERE f.dictionary_id=d.id) AS ref_field_count,
                       (SELECT max(v.updated_at) FROM dict_version v WHERE v.dictionary_id=d.id) AS updated_at
                FROM dictionary d
                LEFT JOIN app_user u ON u.id = d.owner_id
                WHERE d.workspace_id = ?
                  AND (lower(d.code) LIKE ? OR lower(d.name) LIKE ? OR lower(d.category) LIKE ?)
                  AND (? = '' OR d.category = ?)
                ORDER BY d.id DESC
                """, wid, kw, kw, kw, category, category);
    }

    @PostMapping("/dictionaries")
    Map<String, Object> createDictionary(@RequestAttribute(Principal.ATTR) Principal principal,
                                         @PathVariable long wid,
                                         @RequestBody Map<String, String> body) {
        auth.requireWorkspaceRole(principal, wid, "dict_admin");
        return dicts.createDictionary(wid, principal, body);
    }

    @GetMapping("/dictionaries/{did}")
    Map<String, Object> getDictionary(@RequestAttribute(Principal.ATTR) Principal principal,
                                      @PathVariable long wid, @PathVariable long did) {
        auth.requireWorkspaceMember(principal, wid);
        var dict = db.queryForMap("SELECT * FROM dictionary WHERE id=? AND workspace_id=?", did, wid);
        var versions = db.queryForList("""
                SELECT v.*, u.display_name AS published_by_name,
                       (SELECT count(*) FROM dict_item i WHERE i.dict_version_id=v.id) AS item_count
                FROM dict_version v LEFT JOIN app_user u ON u.id = v.published_by
                WHERE v.dictionary_id = ? ORDER BY v.version DESC
                """, did);
        var refFields = db.queryForList("SELECT * FROM field_def WHERE workspace_id=? AND dictionary_id=? ORDER BY code", wid, did);
        return Map.of("dictionary", dict, "versions", versions, "referencing_fields", refFields);
    }

    @PostMapping("/dictionaries/{did}/versions")
    Map<String, Object> forkDictionary(@RequestAttribute(Principal.ATTR) Principal principal,
                                       @PathVariable long wid, @PathVariable long did,
                                       @RequestBody(required = false) Map<String, Object> body) {
        auth.requireWorkspaceRole(principal, wid, "dict_admin");
        Integer fromVer = (body != null && body.get("from_version") instanceof Number n) ? n.intValue() : null;
        return dicts.createDraftVersion(wid, did, fromVer, principal);
    }

    @GetMapping("/dictionaries/{did}/versions/{vid}/items")
    List<Map<String, Object>> listItems(@RequestAttribute(Principal.ATTR) Principal principal,
                                        @PathVariable long wid, @PathVariable long did, @PathVariable long vid) {
        auth.requireWorkspaceMember(principal, wid);
        // Verify ownership
        db.queryForObject("""
                SELECT v.id FROM dict_version v JOIN dictionary d ON d.id=v.dictionary_id
                WHERE v.id=? AND d.id=? AND d.workspace_id=?
                """, Long.class, vid, did, wid);
        return db.queryForList("""
                SELECT code, label, aliases, parent_code, sort_order, status, description
                FROM dict_item WHERE dict_version_id=? ORDER BY sort_order, code
                """, vid);
    }

    @PutMapping("/dictionaries/{did}/versions/{vid}/items")
    Map<String, Object> saveItems(@RequestAttribute(Principal.ATTR) Principal principal,
                                  @PathVariable long wid, @PathVariable long did, @PathVariable long vid,
                                  @RequestBody Map<String, Object> body) {
        auth.requireWorkspaceRole(principal, wid, "dict_admin");
        boolean dryRun = Boolean.TRUE.equals(body.get("dry_run"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> raw = (List<Map<String, Object>>) body.getOrDefault("items", List.of());
        List<DictionaryService.ItemRow> items = raw.stream().map(m -> new DictionaryService.ItemRow(
                Objects.toString(m.get("code"), ""),
                Objects.toString(m.get("label"), ""),
                Objects.toString(m.get("aliases"), ""),
                Objects.toString(m.get("parent_code"), ""),
                m.get("sort_order") instanceof Number n ? n.intValue() : 0,
                Objects.toString(m.get("status"), "ACTIVE"),
                Objects.toString(m.get("description"), "")
        )).toList();
        return dicts.replaceItems(wid, did, vid, items, principal, dryRun);
    }

    @GetMapping("/dictionaries/template")
    ResponseEntity<byte[]> csvTemplate(@RequestAttribute(Principal.ATTR) Principal principal, @PathVariable long wid) {
        auth.requireWorkspaceMember(principal, wid);
        String csv = "\uFEFFcode,label,aliases,parent_code,sort_order,status,description\n"
                + "WATER,水体,水面|湖泊,,10,ACTIVE,自然水域\n"
                + "ROAD,道路用地,公路|街道,,20,ACTIVE,硬化道路\n";
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"dictionary_template.csv\"")
                .contentType(MediaType.parseMediaType("text/csv;charset=UTF-8"))
                .body(csv.getBytes(StandardCharsets.UTF_8));
    }

    @PostMapping("/dictionaries/{did}/versions/{vid}/import")
    Map<String, Object> importCsv(@RequestAttribute(Principal.ATTR) Principal principal,
                                  @PathVariable long wid, @PathVariable long did, @PathVariable long vid,
                                  @RequestParam("file") MultipartFile file,
                                  @RequestParam(defaultValue = "false") boolean dryRun) throws IOException {
        auth.requireWorkspaceRole(principal, wid, "dict_admin");
        check(!file.isEmpty(), "CSV 文件不能为空");
        List<DictionaryService.ItemRow> items = DictionaryService.parseItemsCsv(file.getInputStream());
        return dicts.replaceItems(wid, did, vid, items, principal, dryRun);
    }

    @GetMapping("/dictionaries/{did}/versions/{vid}/export")
    ResponseEntity<byte[]> exportCsv(@RequestAttribute(Principal.ATTR) Principal principal,
                                     @PathVariable long wid, @PathVariable long did, @PathVariable long vid) {
        auth.requireWorkspaceMember(principal, wid);
        var ver = db.queryForMap("""
                SELECT v.version, v.state, d.code FROM dict_version v JOIN dictionary d ON d.id=v.dictionary_id
                WHERE v.id=? AND d.id=? AND d.workspace_id=?
                """, vid, did, wid);
        var items = db.queryForList("""
                SELECT code, label, aliases, parent_code, sort_order, status, description
                FROM dict_item WHERE dict_version_id=? ORDER BY sort_order, code
                """, vid);
        StringBuilder sb = new StringBuilder("\uFEFFcode,label,aliases,parent_code,sort_order,status,description,dict_version,dict_state\n");
        for (var i : items) {
            sb.append(DictionaryService.csvEscape((String) i.get("code"))).append(',')
              .append(DictionaryService.csvEscape((String) i.get("label"))).append(',')
              .append(DictionaryService.csvEscape((String) i.get("aliases"))).append(',')
              .append(DictionaryService.csvEscape((String) i.get("parent_code"))).append(',')
              .append(i.get("sort_order")).append(',')
              .append(DictionaryService.csvEscape((String) i.get("status"))).append(',')
              .append(DictionaryService.csvEscape((String) i.get("description"))).append(',')
              .append('v').append(ver.get("version")).append(',')
              .append(ver.get("state")).append('\n');
        }
        String fname = ver.get("code") + "_v" + ver.get("version") + ".csv";
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + fname + "\"")
                .contentType(MediaType.parseMediaType("text/csv;charset=UTF-8"))
                .body(sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    @GetMapping("/dictionaries/{did}/versions/{vid}/impact")
    Map<String, Object> impact(@RequestAttribute(Principal.ATTR) Principal principal,
                               @PathVariable long wid, @PathVariable long did, @PathVariable long vid) {
        auth.requireWorkspaceMember(principal, wid);
        return dicts.impact(wid, did, vid);
    }

    @PostMapping("/dictionaries/{did}/versions/{vid}/publish")
    Map<String, Object> publish(@RequestAttribute(Principal.ATTR) Principal principal,
                                @PathVariable long wid, @PathVariable long did, @PathVariable long vid,
                                @RequestBody(required = false) Map<String, String> body) {
        auth.requireWorkspaceRole(principal, wid, "dict_admin");
        return dicts.publish(wid, did, vid, body == null ? "" : body.get("note"), principal);
    }

    // --- Field Definitions ---
    @GetMapping("/fields")
    List<Map<String, Object>> listFields(@RequestAttribute(Principal.ATTR) Principal principal, @PathVariable long wid) {
        auth.requireWorkspaceMember(principal, wid);
        return db.queryForList("""
                SELECT f.*, d.code AS dict_code, d.name AS dict_name,
                       (SELECT max(v.version) FROM dict_version v WHERE v.dictionary_id=d.id AND v.state='PUBLISHED') AS dict_published_version
                FROM field_def f LEFT JOIN dictionary d ON d.id = f.dictionary_id
                WHERE f.workspace_id = ? ORDER BY f.code
                """, wid);
    }

    @PostMapping("/fields")
    @Transactional
    Map<String, Object> createField(@RequestAttribute(Principal.ATTR) Principal principal,
                                    @PathVariable long wid, @RequestBody Map<String, Object> body) {
        auth.requireWorkspaceRole(principal, wid, "dict_admin");
        String code = Card.clean(Objects.toString(body.get("code"), ""), 64);
        String name = Card.clean(Objects.toString(body.get("name"), ""), 100);
        String type = Objects.toString(body.get("data_type"), "string");
        check(code.matches("[a-zA-Z][a-zA-Z0-9_]{0,63}"), "字段代码格式无效");
        check(!name.isEmpty(), "请输入字段名称");
        check(Set.of("string", "integer", "decimal", "boolean", "path", "json").contains(type), "字段类型无效");
        Long dictId = body.get("dictionary_id") instanceof Number n ? n.longValue() : null;
        if (dictId != null) {
            db.queryForObject("SELECT id FROM dictionary WHERE id=? AND workspace_id=?", Long.class, dictId, wid);
        }
        BigDecimal min = parseDecimal(body.get("min_value"));
        BigDecimal max = parseDecimal(body.get("max_value"));
        long id = db.queryForObject("""
                INSERT INTO field_def(workspace_id, code, name, data_type, precision_scale, unit, required,
                    min_value, max_value, dictionary_id, description, example)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?) RETURNING id
                """, Long.class, wid, code, name, type,
                Card.clean(Objects.toString(body.get("precision_scale"), ""), 20),
                Card.clean(Objects.toString(body.get("unit"), ""), 32),
                Boolean.TRUE.equals(body.get("required")),
                min, max, dictId,
                Card.clean(Objects.toString(body.get("description"), ""), 500),
                Card.clean(Objects.toString(body.get("example"), ""), 200));
        audit.record(wid, null, null, principal, "field_create", "field_def", String.valueOf(id),
                null, "SUCCESS", code + " · " + name, Map.of());
        return Map.of("id", id, "code", code);
    }

    private BigDecimal parseDecimal(Object o) {
        if (o == null) return null;
        String s = o.toString().strip();
        if (s.isEmpty()) return null;
        try {
            return new BigDecimal(s);
        } catch (NumberFormatException ex) {
            throw new ApiError(422, "VALIDATION_ERROR", "数值范围格式无效：" + s);
        }
    }

    // --- Dataset Schemas / Templates ---
    @GetMapping("/schemas")
    List<Map<String, Object>> listSchemas(@RequestAttribute(Principal.ATTR) Principal principal, @PathVariable long wid) {
        auth.requireWorkspaceMember(principal, wid);
        return db.queryForList("""
                SELECT s.*,
                       (SELECT max(sv.version) FROM schema_version sv WHERE sv.schema_id=s.id AND sv.state='PUBLISHED') AS published_version,
                       (SELECT sv.id FROM schema_version sv WHERE sv.schema_id=s.id AND sv.state='PUBLISHED' ORDER BY sv.version DESC LIMIT 1) AS published_version_id,
                       (SELECT sv.id FROM schema_version sv WHERE sv.schema_id=s.id AND sv.state='DRAFT' LIMIT 1) AS draft_version_id
                FROM dataset_schema s WHERE s.workspace_id = ? ORDER BY s.id DESC
                """, wid);
    }

    @PostMapping("/schemas")
    @Transactional
    Map<String, Object> createSchema(@RequestAttribute(Principal.ATTR) Principal principal,
                                     @PathVariable long wid, @RequestBody Map<String, Object> body) {
        auth.requireWorkspaceRole(principal, wid, "dict_admin");
        String code = Card.clean(Objects.toString(body.get("code"), ""), 64);
        String name = Card.clean(Objects.toString(body.get("name"), ""), 100);
        check(code.matches("[a-z0-9][a-z0-9_-]{1,63}"), "模板编码格式无效");
        check(!name.isEmpty(), "请输入模板名称");
        long schemaId = db.queryForObject("""
                INSERT INTO dataset_schema(workspace_id, code, name, description, allowed_modalities,
                    sample_id_field, media_ref_field, allow_duplicate_files)
                VALUES (?,?,?,?,?,?,?,?) RETURNING id
                """, Long.class, wid, code, name,
                Card.clean(Objects.toString(body.get("description"), ""), 500),
                Card.clean(Objects.toString(body.get("allowed_modalities"), ""), 200),
                Card.clean(Objects.toString(body.get("sample_id_field"), ""), 64),
                Card.clean(Objects.toString(body.get("media_ref_field"), ""), 64),
                Boolean.TRUE.equals(body.get("allow_duplicate_files")));
        long svId = db.queryForObject("""
                INSERT INTO schema_version(schema_id, version, state) VALUES (?, 1, 'DRAFT') RETURNING id
                """, Long.class, schemaId);
        if (body.get("fields") instanceof List<?> list) {
            bindSchemaFields(wid, svId, list);
        }
        audit.record(wid, null, null, principal, "schema_create", "dataset_schema", String.valueOf(schemaId),
                null, "SUCCESS", code + " · " + name, Map.of("schema_version_id", svId));
        return Map.of("id", schemaId, "version_id", svId, "code", code);
    }

    private void bindSchemaFields(long wid, long svId, List<?> fields) {
        db.update("DELETE FROM schema_field WHERE schema_version_id=?", svId);
        int order = 10;
        for (Object item : fields) {
            if (!(item instanceof Map<?, ?> m)) continue;
            long fieldId = ((Number) m.get("field_id")).longValue();
            db.queryForObject("SELECT id FROM field_def WHERE id=? AND workspace_id=?", Long.class, fieldId, wid);
            Long dvId = m.get("dict_version_id") instanceof Number n ? n.longValue() : null;
            if (dvId != null) {
                db.queryForObject("""
                        SELECT v.id FROM dict_version v JOIN dictionary d ON d.id=v.dictionary_id
                        WHERE v.id=? AND d.workspace_id=?
                        """, Long.class, dvId, wid);
            }
            boolean req = Boolean.TRUE.equals(m.get("required"));
            boolean uniq = Boolean.TRUE.equals(m.get("unique_in_subset"));
            db.update("""
                    INSERT INTO schema_field(schema_version_id, field_id, dict_version_id, required, unique_in_subset, sort_order)
                    VALUES (?,?,?,?,?,?)
                    """, svId, fieldId, dvId, req, uniq, order);
            order += 10;
        }
    }

    @GetMapping("/schemas/{sid}/v/{n}")
    Map<String, Object> getSchemaVersion(@RequestAttribute(Principal.ATTR) Principal principal,
                                         @PathVariable long wid, @PathVariable long sid, @PathVariable int n) {
        auth.requireWorkspaceMember(principal, wid);
        long svId = db.queryForObject("""
                SELECT sv.id FROM schema_version sv JOIN dataset_schema s ON s.id=sv.schema_id
                WHERE s.id=? AND s.workspace_id=? AND sv.version=?
                """, Long.class, sid, wid, n);
        var snap = dicts.buildSpecSnapshot(svId);
        snap.put("spec_digest", dicts.digestSnapshot(snap));
        return snap;
    }

    @PostMapping("/schemas/{sid}/versions/{svId}/publish")
    @Transactional
    Map<String, Object> publishSchema(@RequestAttribute(Principal.ATTR) Principal principal,
                                      @PathVariable long wid, @PathVariable long sid, @PathVariable long svId) throws Exception {
        auth.requireWorkspaceRole(principal, wid, "dict_admin");
        db.queryForObject("""
                SELECT sv.id FROM schema_version sv JOIN dataset_schema s ON s.id=sv.schema_id
                WHERE sv.id=? AND s.id=? AND s.workspace_id=? FOR UPDATE OF sv
                """, Long.class, svId, sid, wid);
        var snap = dicts.buildSpecSnapshot(svId);
        String digest = dicts.digestSnapshot(snap);
        db.update("""
                UPDATE schema_version SET state='PUBLISHED', spec_digest=?, rules_json=?::jsonb, published_at=now()
                WHERE id=?
                """, digest, mapper.writeValueAsString(snap), svId);
        audit.record(wid, null, null, principal, "schema_publish", "schema_version", String.valueOf(svId),
                null, "SUCCESS", snap.get("schema_code") + " v" + snap.get("schema_version"), Map.of("spec_digest", digest));
        return Map.of("ok", true, "schema_version_id", svId, "spec_digest", digest);
    }
}
