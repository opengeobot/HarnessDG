package io.harnessdg;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import org.springframework.core.io.*;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import static io.harnessdg.ApiError.check;

@RestController
@RequestMapping("/api/v2/workspaces/{wid}")
class DatasetController {
    private final DatasetService datasets;
    private final AuthService auth;
    private final AuditService audit;
    private final StorageService store;
    private final JdbcTemplate db;

    DatasetController(DatasetService datasets, AuthService auth, AuditService audit,
                      StorageService store, JdbcTemplate db) {
        this.datasets = datasets;
        this.auth = auth;
        this.audit = audit;
        this.store = store;
        this.db = db;
    }

    @GetMapping("/datasets/suggest-slug")
    Map<String, Object> suggestSlug(@RequestAttribute(Principal.ATTR) Principal principal,
                                    @PathVariable long wid,
                                    @RequestParam(defaultValue = "") String category) {
        auth.requireWorkspaceMember(principal, wid);
        return Map.of("slug", datasets.generateUniqueSlug(wid, category));
    }

    @GetMapping("/datasets")
    List<Map<String, Object>> list(@RequestAttribute(Principal.ATTR) Principal principal,
                                   @PathVariable long wid,
                                   @RequestParam(defaultValue = "") String q,
                                   @RequestParam(defaultValue = "") String modality,
                                   @RequestParam(defaultValue = "") String state,
                                   @RequestParam(defaultValue = "updated") String sort,
                                   @RequestParam(defaultValue = "") String category,
                                   @RequestParam(defaultValue = "") String tag,
                                   @RequestParam(defaultValue = "") String dataset_kind,
                                   @RequestParam(defaultValue = "") String master_domain) {
        return datasets.listDatasets(principal, wid, q, modality, state, sort, category, tag, dataset_kind, master_domain);
    }

    @PostMapping("/datasets")
    Map<String, Object> create(@RequestAttribute(Principal.ATTR) Principal principal,
                               @PathVariable long wid,
                               @RequestBody Map<String, Object> body) {
        Card card = new Card(
                Objects.toString(body.get("slug"), ""),
                Objects.toString(body.get("title"), ""),
                Objects.toString(body.get("modality"), "表格"),
                Objects.toString(body.get("category"), ""),
                Objects.toString(body.get("task"), ""),
                Objects.toString(body.get("summary"), ""),
                Objects.toString(body.get("readme_md"), ""),
                Objects.toString(body.get("source"), ""),
                Objects.toString(body.get("license"), ""),
                Objects.toString(body.get("tags"), "")
        );
        Long svId = body.get("schema_version_id") instanceof Number n ? n.longValue() : null;
        String kind = Objects.toString(body.get("dataset_kind"), "RAW");
        String domain = Objects.toString(body.get("master_domain"), "");
        String entityKey = Objects.toString(body.get("entity_key_field"), "");
        return datasets.createDataset(principal, wid, card, svId, kind, domain, entityKey);
    }

    @GetMapping("/datasets/{did}")
    Map<String, Object> get(@RequestAttribute(Principal.ATTR) Principal principal,
                            @PathVariable long wid, @PathVariable long did) {
        return datasets.getDataset(principal, wid, did);
    }

    @GetMapping("/datasets/{did}/revisions")
    Map<String, Object> revisions(@RequestAttribute(Principal.ATTR) Principal principal,
                                  @PathVariable long wid, @PathVariable long did) {
        return datasets.getDataset(principal, wid, did);
    }

    @GetMapping("/datasets/{did}/revisions/{rid}")
    Map<String, Object> revisionDetail(@RequestAttribute(Principal.ATTR) Principal principal,
                                       @PathVariable long wid, @PathVariable long did, @PathVariable long rid) {
        return datasets.getRevisionDetail(principal, wid, did, rid);
    }

    @PatchMapping("/datasets/{did}/revisions/{rid}")
    Map<String, Object> updateCard(@RequestAttribute(Principal.ATTR) Principal principal,
                                   @PathVariable long wid, @PathVariable long did, @PathVariable long rid,
                                   @RequestHeader(value = "If-Match", required = false) String ifMatch,
                                   @RequestBody Map<String, Object> body) {
        Card card = new Card(
                Objects.toString(body.get("slug"), null),
                Objects.toString(body.get("title"), ""),
                Objects.toString(body.get("modality"), "表格"),
                Objects.toString(body.get("category"), ""),
                Objects.toString(body.get("task"), ""),
                Objects.toString(body.get("summary"), ""),
                Objects.toString(body.get("readme_md"), ""),
                Objects.toString(body.get("source"), ""),
                Objects.toString(body.get("license"), ""),
                Objects.toString(body.get("tags"), "")
        );
        Long expectedGen = null;
        if (body.get("expected_generation") instanceof Number n) expectedGen = n.longValue();
        else if (ifMatch != null && !ifMatch.isBlank()) {
            try { expectedGen = Long.parseLong(ifMatch.replace("\"", "").strip()); } catch (NumberFormatException ignored) {}
        }
        String changeSummary = body.containsKey("change_summary") ? Objects.toString(body.get("change_summary"), "") : null;
        return datasets.updateCard(principal, wid, did, rid, card, expectedGen, changeSummary);
    }

    @PutMapping("/datasets/{did}/revisions/{rid}/readme")
    Map<String, Object> updateReadme(@RequestAttribute(Principal.ATTR) Principal principal,
                                     @PathVariable long wid, @PathVariable long did, @PathVariable long rid,
                                     @RequestBody Map<String, Object> body) {
        String readmeMd = Objects.toString(body.get("readme_md"), "");
        Long expectedGen = body.get("expected_generation") instanceof Number n ? n.longValue() : null;
        return datasets.updateReadme(principal, wid, did, rid, readmeMd, expectedGen);
    }

    @GetMapping("/datasets/{did}/revisions/{rid}/spec")
    Map<String, Object> spec(@RequestAttribute(Principal.ATTR) Principal principal,
                             @PathVariable long wid, @PathVariable long did, @PathVariable long rid) {
        Set<String> roles = auth.requireWorkspaceMember(principal, wid);
        boolean showWorking = datasets.canSeeDrafts(roles);
        return db.queryForMap("""
                SELECT r.id AS revision_id, r.generation, r.schema_version_id, r.spec_digest, r.spec_snapshot
                FROM revision r JOIN dataset d ON d.id=r.dataset_id
                WHERE r.id=? AND d.id=? AND d.workspace_id=? AND (? OR (NOT d.archived AND r.state='PUBLISHED'))
                """, rid, did, wid, showWorking);
    }

    @GetMapping("/datasets/{did}/revisions/{rid}/manifest")
    Map<String, Object> manifest(@RequestAttribute(Principal.ATTR) Principal principal,
                                 @PathVariable long wid, @PathVariable long did, @PathVariable long rid,
                                 @RequestParam(defaultValue = "") String subset,
                                 @RequestParam(defaultValue = "") String split,
                                 @RequestParam(defaultValue = "") String path,
                                 @RequestParam(defaultValue = "false") boolean includeRelated) {
        Set<String> roles = auth.requireWorkspaceMember(principal, wid);
        boolean showWorking = datasets.canSeeDrafts(roles);
        var rev = db.queryForMap("""
                SELECT r.id, r.number, r.state, r.generation, r.manifest_digest, r.spec_digest, r.spec_snapshot
                FROM revision r JOIN dataset d ON d.id=r.dataset_id
                WHERE r.id=? AND d.id=? AND d.workspace_id=? AND (? OR (NOT d.archived AND r.state='PUBLISHED'))
                """, rid, did, wid, showWorking);
        var files = datasets.listManifest(rid, subset, split, path);
        List<Map<String, Object>> related = List.of();
        if (includeRelated && !files.isEmpty()) {
            related = db.queryForList("""
                    SELECT DISTINCT m.id AS entry_id, m.asset_id AS id, m.subset, m.split, m.path,
                           m.modality, m.sample_id, a.sha256, a.bytes, a.kind
                    FROM sample_link sl
                    JOIN manifest_entry src ON src.id = sl.source_entry_id
                    JOIN manifest_entry m ON m.id = sl.target_entry_id
                    JOIN asset a ON a.id = m.asset_id
                    WHERE sl.revision_id = ?
                      AND (? = '' OR src.subset = ?)
                      AND (? = '' OR src.split = ?)
                    """, rid, subset, subset, split, split);
        }
        var out = new LinkedHashMap<String, Object>();
        out.put("revision", rev);
        out.put("files", files);
        out.put("related", related);
        return out;
    }

    @PostMapping("/datasets/{did}/revisions/{rid}/files")
    Map<String, Object> uploadDirect(@RequestAttribute(Principal.ATTR) Principal principal,
                                     @PathVariable long wid, @PathVariable long did, @PathVariable long rid,
                                     @RequestParam("file") MultipartFile file,
                                     @RequestParam(defaultValue = "default") String subset,
                                     @RequestParam(defaultValue = "other") String split,
                                     @RequestParam(defaultValue = "") String path,
                                     @RequestParam(defaultValue = "") String sampleId) throws IOException {
        return datasets.uploadDirectFile(principal, wid, did, rid, file, subset, split, path, sampleId);
    }

    @GetMapping("/datasets/{did}/revisions/{rid}/diff")
    Map<String, Object> diff(@RequestAttribute(Principal.ATTR) Principal principal,
                             @PathVariable long wid, @PathVariable long did, @PathVariable long rid,
                             @RequestParam(required = false) Long base) {
        return datasets.diffRevisions(principal, wid, did, rid, base);
    }

    @PostMapping("/datasets/{did}/revisions/{rid}/changes")
    Map<String, Object> changes(@RequestAttribute(Principal.ATTR) Principal principal,
                                @PathVariable long wid, @PathVariable long did, @PathVariable long rid,
                                @RequestBody Map<String, Object> body) {
        return datasets.applyChanges(principal, wid, did, rid, body);
    }

    @PostMapping("/datasets/{did}/revisions/{rid}/{action:fork|submit|reject|publish|withdraw}")
    Map<String, Object> action(@RequestAttribute(Principal.ATTR) Principal principal,
                               @PathVariable long wid, @PathVariable long did, @PathVariable long rid,
                               @PathVariable String action,
                               @RequestBody(required = false) Map<String, Object> body) {
        return datasets.transitionRevision(principal, wid, did, rid, action, body == null ? Map.of() : body);
    }

    @PostMapping("/datasets/{did}/{action:archive|restore}")
    Map<String, Object> archive(@RequestAttribute(Principal.ATTR) Principal principal,
                                @PathVariable long wid, @PathVariable long did, @PathVariable String action) {
        return datasets.archiveDataset(principal, wid, did, "archive".equals(action));
    }

    private Map<String, Object> visibleAsset(Principal principal, long wid, long did, long rid, UUID assetId) {
        Set<String> roles = auth.requireWorkspaceMember(principal, wid);
        if (!datasets.canSeeDrafts(roles) && !roles.contains("reader")) {
            throw new ApiError(403, "FORBIDDEN", "当前角色无权读取业务文件内容");
        }
        boolean showWorking = datasets.canSeeDrafts(roles);
        return db.queryForMap("""
                SELECT m.path, a.sha256, a.bytes, a.storage_key, a.row_count
                FROM manifest_entry m
                JOIN asset a ON a.id = m.asset_id
                JOIN revision r ON r.id = m.revision_id
                JOIN dataset d ON d.id = r.dataset_id
                WHERE d.workspace_id=? AND d.id=? AND r.id=? AND a.id=?
                  AND NOT d.archived AND r.state <> 'WITHDRAWN'
                  AND (? OR r.state = 'PUBLISHED')
                LIMIT 1
                """, wid, did, rid, assetId, showWorking);
    }

    @GetMapping("/datasets/{did}/revisions/{rid}/files/{assetId}/rows")
    ResponseEntity<String> rows(@RequestAttribute(Principal.ATTR) Principal principal,
                                @PathVariable long wid, @PathVariable long did,
                                @PathVariable long rid, @PathVariable UUID assetId,
                                @RequestParam(defaultValue = "1") int page) {
        check(page >= 1 && page <= 50000, "页码无效");
        var file = visibleAsset(principal, wid, did, rid, assetId);
        var list = db.queryForList("""
                SELECT payload::text FROM data_row WHERE asset_id=? AND ordinal>? ORDER BY ordinal LIMIT 20
                """, String.class, assetId, (page - 1) * 20);
        audit.record(wid, did, rid, principal, "preview", "asset", assetId.toString(),
                null, "SUCCESS", file.get("path") + " · page " + page, Map.of());
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON)
                .body("{\"total\":" + file.get("row_count") + ",\"rows\":[" + String.join(",", list) + "]}");
    }

    @GetMapping("/datasets/{did}/revisions/{rid}/files/{assetId}/content")
    ResponseEntity<Resource> download(@RequestAttribute(Principal.ATTR) Principal principal,
                                      @PathVariable long wid, @PathVariable long did,
                                      @PathVariable long rid, @PathVariable UUID assetId,
                                      @RequestHeader(value = "Range", required = false) String rangeHeader) throws IOException {
        var file = visibleAsset(principal, wid, did, rid, assetId);
        String storageKey = (String) file.get("storage_key");
        String sha = ((String) file.get("sha256")).strip();
        long totalLen = ((Number) file.get("bytes")).longValue();
        Path path = store.resolveVerified(storageKey, sha);

        audit.record(wid, did, rid, principal, "access", "asset", assetId.toString(),
                null, "SUCCESS", file.get("path") + (rangeHeader != null ? " · " + rangeHeader : ""),
                Map.of("sha256", sha));

        if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
            String spec = rangeHeader.substring(6).strip();
            String[] parts = spec.split("-", -1);
            long start, end;
            try {
                if (parts[0].isEmpty()) {
                    long suffix = Long.parseLong(parts[1]);
                    start = Math.max(0, totalLen - suffix);
                    end = totalLen - 1;
                } else {
                    start = Long.parseLong(parts[0]);
                    end = parts.length > 1 && !parts[1].isEmpty() ? Long.parseLong(parts[1]) : totalLen - 1;
                }
            } catch (NumberFormatException ex) {
                throw new ApiError(416, "RANGE_NOT_SATISFIABLE", "Range 区间无效");
            }
            if (start < 0 || start >= totalLen || end < start) {
                return ResponseEntity.status(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE)
                        .header(HttpHeaders.CONTENT_RANGE, "bytes */" + totalLen)
                        .build();
            }
            end = Math.min(end, totalLen - 1);
            long sliceLen = end - start + 1;
            InputStream rafIn = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS);
            long skipped = 0;
            while (skipped < start) {
                long s = rafIn.skip(start - skipped);
                if (s <= 0) break;
                skipped += s;
            }
            InputStream bounded = new FilterInputStream(rafIn) {
                long rem = sliceLen;
                @Override public int read(byte[] b, int off, int len) throws IOException {
                    if (rem <= 0) return -1;
                    int r = super.read(b, off, (int) Math.min(len, rem));
                    if (r > 0) rem -= r;
                    return r;
                }
                @Override public int read() throws IOException {
                    if (rem <= 0) return -1;
                    int r = super.read();
                    if (r >= 0) rem--;
                    return r;
                }
            };
            return ResponseEntity.status(HttpStatus.PARTIAL_CONTENT)
                    .header(HttpHeaders.CONTENT_RANGE, "bytes " + start + "-" + end + "/" + totalLen)
                    .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                    .header("X-Asset-Sha256", sha)
                    .contentLength(sliceLen)
                    .contentType(MediaType.APPLICATION_OCTET_STREAM)
                    .body(new InputStreamResource(bounded));
        }

        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + assetId + "\"")
                .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                .header("X-Asset-Sha256", sha)
                .contentLength(totalLen)
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .body(new FileSystemResource(path));
    }

    @PostMapping("/datasets/{did}/revisions/{rid}/client-verify")
    Map<String, Object> clientVerify(@RequestAttribute(Principal.ATTR) Principal principal,
                                     @PathVariable long wid, @PathVariable long did, @PathVariable long rid,
                                     @RequestBody Map<String, Object> body) {
        auth.requireWorkspaceMember(principal, wid);
        audit.record(wid, did, rid, principal, "client_verify", "revision", String.valueOf(rid),
                null, Boolean.TRUE.equals(body.get("ok")) ? "SUCCESS" : "FAILED",
                Objects.toString(body.get("detail"), "客户端完成校验"), body);
        return Map.of("ok", true);
    }

    @GetMapping("/events")
    List<Map<String, Object>> events(@RequestAttribute(Principal.ATTR) Principal principal,
                                     @PathVariable long wid,
                                     @RequestParam(required = false) Long dataset,
                                     @RequestParam(defaultValue = "200") int limit) {
        return datasets.listEvents(principal, wid, dataset, limit);
    }

    @PostMapping("/reconcile")
    Map<String, Object> reconcile(@RequestAttribute(Principal.ATTR) Principal principal, @PathVariable long wid) {
        auth.requireWorkspaceRole(principal, wid, "reviewer");
        var keys = db.queryForList("SELECT storage_key FROM asset WHERE workspace_id=?", String.class, wid);
        return store.reconcile(wid, keys);
    }
}
